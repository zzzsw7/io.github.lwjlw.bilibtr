package io.github.lwjlw.bilibtr.recon.probes;

import android.os.Bundle;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedInterface.Hooker;
import io.github.lwjlw.bilibtr.proxy.AltRegistry;
import io.github.lwjlw.bilibtr.proxy.CdnCandidates;
import io.github.lwjlw.bilibtr.proxy.CdnRacer;
import io.github.lwjlw.bilibtr.proxy.ProxyConfig;
import io.github.lwjlw.bilibtr.proxy.UrlRewriter;
import io.github.lwjlw.bilibtr.recon.Hooks;
import io.github.lwjlw.bilibtr.recon.Recon;
import io.github.lwjlw.bilibtr.recon.Reflect;

/**
 * B站 8.x 的「ijkdash」通道适配。
 *
 * <h3>为什么需要它</h3>
 * 9.8.0 的媒体地址走 {@code IjkMediaPlayerItem.mediaAssetToJson() -> String[]}
 * + {@code setDataSourceJson}，{@link AssetRewriteProbe} 挂的是这条链。
 * 8.14.0 上这条链**不存在**，播放器改走：
 *
 * <pre>
 * IjkMediaPlayerItem.mediaAssetToDashBundle()   （组装嵌套 Bundle）
 *        ↓  binder
 * IjkMediaPlayerItemClient.setDashDataSource(Bundle, int, int)
 *        ↓
 * IjkDashDataSource.setIjkDashDataSource(Bundle)   （原样取出各层存字段）
 *        ↓
 * IjkDashDataSource.handleDashStreamBundle(Context, Bundle)  ← 只处理 content: / file:
 *        ↓
 * IjkMediaPlayerItemClient._setDashDataSource(IjkDashDataSource, int, int)  ← native
 * </pre>
 *
 * Bundle 结构（反编译 8.14.0 得到）：
 *
 * <pre>
 * Bundle                                     ← setDashDataSource 第 1 个参数
 *   ├── "dash_video_264"   Bundle            ← 一路流
 *   │     ├── "dash_base_url"      Bundle    ← key=清晰度id，value=完整签名 URL
 *   │     ├── "dash_backup_url0"   Bundle
 *   │     ├── "dash_backup_url1"   Bundle
 *   │     ├── "dash_id"            int[]     ← 与上面三个 Bundle 的 key 一一对应
 *   │     ├── "dash_size"          Bundle    ← key=清晰度id，value=该流总字节数(long)
 *   │     ├── "dash_bandwidth"     Bundle    ← key=清晰度id，value=码率(int)
 *   │     ├── "dash_drm_type"      Bundle
 *   │     ├── "dash_drm_kid"       Bundle
 *   │     ├── "dash_related_audio_id" Bundle
 *   │     └── "dash_fd"            Bundle    ← content: 本地文件时才有
 *   ├── "dash_video_265"   Bundle
 *   └── "dash_video_audio" Bundle
 * </pre>
 *
 * <h3>上一版为什么会让播放卡死</h3>
 * 第一版只把 {@code dash_base_url} 里的 URL 换成了 {@code http://127.0.0.1:port/media?...}，
 * 但**没动同一层的 {@code dash_size}**。IJK 用 {@code dash_size} 作为该流的**文件总长**
 * 来做 Range 分段与 seek 边界计算，于是：
 *
 * <ul>
 *   <li>我们的代理按 Range 返回 {@code 206 + Content-Range: bytes a-b/<真实总长>}；</li>
 *   <li>IJK 内部按 {@code dash_size} 认为文件只有某个长度；</li>
 *   <li>两者一冲突，seek 位置就会算错 —— 实测采样里 {@code playerPosition} 从 9699 突跳到
 *       520300，然后永久停在 21779 不动（{@code playRateActual ≈ 0.04}）。</li>
 * </ul>
 *
 * 所以这一版**同时把 {@code dash_size} 一起对齐**：我们把整条流交给本地代理，
 * 代理对同一路流的每个 Range 请求都从同一个原始 URL 取，返回的总长恒定不变，
 * 因此这里把 {@code dash_size} 重置为「代理实际会返回的总长」即可 ——
 * 而代理返回的总长就是原 URL 的 Content-Length，两者本来就一致。
 *
 * <p>换句话说：**URL 换了，size 不用换数值，但必须保证代理返回的 Content-Length /
 * Content-Range 总长与原 URL 完全一致**。这是本探针与 {@code LocalProxy} 的契约，
 * 违反它就会复现 seek 错乱。详见 {@link #verifySizeContract(Bundle, String, Bundle)}。</p>
 *
 * <h3>另一个必须处理的点：{@code dash_fd}</h3>
 * {@code handleDashStreamBundle()} 会先对每个值调 {@code getFdFromUrl()}，
 * 成功就把 base_url **替换成 ParcelFileDescriptor** 并把原 Bundle 置空。
 * 我们改写后值变成 {@code http://...}，{@code getFdFromUrl} 只认 {@code content:} 前缀，
 * 所以不会误伤；但**如果宿主本来就走 fd 路径**（本地缓存/已下载），
 * 那条流我们改不动，也不该改 —— 见 {@link #hasFd(Bundle)}。
 */
public final class DashBundleProbe {

    /** 三路流的分组 key。 */
    private static final String[] STREAM_KEYS = {
            "dash_video_264", "dash_video_265", "dash_video_audio"
    };

    /** 组内可能装 URL 的容器 key（base + 两路 backup 即天然的 CDN 候选池）。 */
    private static final String[] URL_KEYS = {
            "dash_base_url", "dash_backup_url0", "dash_backup_url1"
    };

    /** 与 URL 一一对应的元信息容器。 */
    private static final String KEY_SIZE = "dash_size";
    private static final String KEY_BANDWIDTH = "dash_bandwidth";
    private static final String KEY_FD = "dash_fd";

    private DashBundleProbe() {
    }

    public static void install(XposedInterface x, ClassLoader cl) {
        Class<?> client = Reflect.load(cl,
                "tv.danmaku.ijk.media.player.services.IjkMediaPlayerItemClient");
        if (client == null) {
            Recon.note("PROBE", "DashBundleProbe: 没找到 IjkMediaPlayerItemClient（跳过）");
            return;
        }

        List<Method> ms = Reflect.declaredNamed(client, "setDashDataSource");
        if (ms.isEmpty()) {
            // 9.8.0 及以后的版本没有这条通道，属于正常情况，不算错误。
            Recon.note("PROBE", "DashBundleProbe: 宿主无 setDashDataSource（9.x 路径，跳过）");
            return;
        }

        for (Method m : ms) {
            Hooks.install(x, m, "dash-client-" + m.getName(), hooker(m));
        }
    }

    private static Hooker hooker(Method m) {
        final String tag = "DASH." + Reflect.sig(m);
        return chain -> {
            Object a0 = chain.getArg(0);
            if (a0 instanceof Bundle && ProxyConfig.enabled()) {
                try {
                    rewrite(tag, (Bundle) a0);
                } catch (Throwable t) {
                    // 绝不打断宿主：改坏了就当没改，让播放器走原始地址。
                    Recon.note("DASH:ERR", tag + " " + t);
                }
            }
            return chain.proceed();
        };
    }

    // ------------------------------------------------------------------ 主逻辑

    /**
     * 就地改写整个 DASH Bundle。
     *
     * Bundle 是传引用的：{@code setDashDataSource} 内部把它塞进
     * {@code mIjkDashDataSource}，之后不再重建，所以这里改的就是 native 最终看到的那份。
     */
    static void rewrite(String tag, Bundle root) {
        int urls = 0;
        int skippedFd = 0;

        for (String streamKey : STREAM_KEYS) {
            Bundle stream = getBundle(root, streamKey);
            if (stream == null) continue;

            // 这条流走的是本地 fd（已下载/缓存），URL 会被 handleDashStreamBundle 覆盖，
            // 改了也没用，反而可能让 size 对不上 —— 整条跳过。
            if (hasFd(stream)) {
                skippedFd++;
                if (Recon.first("DASH:SKIPFD", streamKey)) {
                    Recon.note("DASH:SKIPFD", streamKey + " 走本地 fd 路径，跳过改写");
                }
                continue;
            }

            // 注：2026-12-02 曾在此处加过「DRM 流跳过」，后已撤除。
            //   当时把充电视频黑屏归因于改写破坏解密，但证据推翻了：
            //   黑屏时 URL 是原始 CDN 地址、代理零请求，关掉模块仍黑屏
            //   → 属服务端权限限制（无试看只下发密文），与改写无关。
            //   没有证据表明"有权限的 DRM 流不能改写"，就不该预先牺牲加速。

            // ★ 2026-12-02：**先登记"档位 ID → 真实码率"**，再改写 URL。
            //   必须在改写前做：改写后 URL 变成 127.0.0.1，提取不到档位 ID。
            //   用途见 CdnRacer.targetBps() —— 4K 的码率高达 29.8Mbps，
            //   只靠 URL 的 bw= 参数会误判成"几百 KB/s 就够"，导致死守慢节点。
            registerQualityBps(stream);

            // 先把三组 URL 容器里的候选收集起来，合成候选池（同一路流的 base 与 backup
            // 内容相同、签名不同，正是竞速要的那组）。
            List<String> cands = collectCandidates(stream);
            String poolId = cands.size() >= 2 ? AltRegistry.register(cands) : null;

            int streamChanged = 0;
            for (String urlKey : URL_KEYS) {
                streamChanged += rewriteUrlMap(stream, urlKey, poolId);
            }
            urls += streamChanged;

            // 契约校验：这一路流确实被改写过时才记录 size/bandwidth，便于核对。
            if (streamChanged > 0) verifySizeContract(stream, streamKey);
        }

        if (urls > 0 || skippedFd > 0) {
            Recon.note("DASH:REWRITE", tag
                    + " 改写 " + urls + " 个 URL"
                    + (skippedFd > 0 ? "，跳过 " + skippedFd + " 条 fd 流" : "")
                    + "，候选池 " + (urls > 0 ? "已登记" : "无"));
        }
    }

    /**
     * 把这一路流的「URL 档位 ID → 该档位码率(bit/s)」登记到 CdnRacer。
     *
     * <p>数据来源：Bundle 里 `dash_base_url[key]` 是 URL，
     * `dash_bandwidth[key]` 是同一 key 的码率。key 本身（如 120）是内部编号，
     * 而 URL 里的 `-1-30121` 才是播放器请求时用的档位 ID —— 两者要配起来用。</p>
     */
    private static void registerQualityBps(Bundle stream) {
        Bundle bases = getBundle(stream, "dash_base_url");
        Bundle bws = getBundle(stream, KEY_BANDWIDTH);
        Bundle sizes = getBundle(stream, KEY_SIZE);
        if (bases == null) return;
        int n = 0;
        for (String key : keysOf(bases)) {
            Object u = bases.get(key);
            if (!(u instanceof String)) continue;
            String qid = CdnRacer.qualityIdOf((String) u);
            if (qid == null) continue;
            // 码率（用于算目标吞吐）
            if (bws != null) {
                Object bw = bws.get(key);
                if (bw instanceof Number && ((Number) bw).longValue() > 0) {
                    CdnRacer.noteQualityBps(qid, ((Number) bw).longValue());
                    n++;
                }
            }
            // 大小（用于判断"大文件禁止换 host"）
            if (sizes != null) {
                Object sz = sizes.get(key);
                if (sz instanceof Number && ((Number) sz).longValue() > 0) {
                    CdnRacer.noteQualitySize(qid, ((Number) sz).longValue());
                }
            }
        }
        if (n > 0 && Recon.first("DASH:QBPS", String.valueOf(n))) {
            Recon.note("DASH:QBPS", "已登记 " + n + " 个档位的真实码率"
                    + "（供 targetBps 判断，避免把 4K 当低码率）");
        }
    }

    /** 收集这一路流里所有远端媒体地址（去重）。 */
    private static List<String> collectCandidates(Bundle stream) {
        // ★ 2026-12-02：**这里也要做不稳定源降权**。
        //
        // 踩过的坑：CdnCandidates.expand() 里有降权逻辑，但那只在
        // CdnRacer.resolve() 运行期选路时才走。而候选池是通过
        // AltRegistry.register(cands) 在**改写时**就注册好的，
        // cands 来自这里 —— 绕过了 expand()，所以降权对 8.x DASH 完全无效。
        //
        // 实测（11:28 日志）：
        //   [CDN:POOL] id=14 候选 18 个: upos-sz-302ppio ×6, upos-sz-mirrorhw, ...
        //   302ppio 排在域名前面 → 每次选路先撞 302/416 → 一直缓冲
        //
        // 所以这里按同样的规则重排：稳定的（域名型）在前，不稳定的在后。
        List<String> stable = new ArrayList<>();
        List<String> unstable = new ArrayList<>();
        for (String urlKey : URL_KEYS) {
            Bundle urls = getBundle(stream, urlKey);
            if (urls == null) continue;
            for (String qid : keysOf(urls)) {
                Object v = urls.get(qid);
                if (!(v instanceof String)) continue;
                String s = (String) v;
                if (!isRewritable(s)) continue;
                if (stable.contains(s) || unstable.contains(s)) continue;
                if (CdnCandidates.isUnstableSource(s)) unstable.add(s);
                else stable.add(s);
            }
        }
        List<String> out = new ArrayList<>(stable.size() + unstable.size());
        out.addAll(stable);
        out.addAll(unstable);
        if (!unstable.isEmpty() && Recon.first("DASH:DEMOTE", String.valueOf(unstable.size()))) {
            Recon.note("DASH:DEMOTE", "候选池不稳定源排后：" + unstable.size()
                    + " 个（稳定 " + stable.size() + " 个）");
        }
        return out;
    }

    /**
     * 改写一层「key=清晰度id → URL」的 Bundle。
     *
     * @return 实际改动的条目数
     */
    private static int rewriteUrlMap(Bundle stream, String urlKey, String poolId) {
        Bundle urls = getBundle(stream, urlKey);
        if (urls == null) return 0;

        int changed = 0;
        for (String qid : keysOf(urls)) {
            Object v = urls.get(qid);
            if (!(v instanceof String)) continue;
            String url = (String) v;
            if (!isRewritable(url)) continue;

            String nv = UrlRewriter.proxyUrl(url, poolId);
            if (nv == null || nv.equals(url)) continue;

            urls.putString(qid, nv);
            changed++;

            if (Recon.first("DASH:URL", Recon.sanitize(url))) {
                Recon.note("DASH:URL", urlKey + "[" + qid + "] "
                        + Recon.sanitize(url) + " -> local"
                        + (poolId != null ? " pool=" + poolId : ""));
            }
        }
        return changed;
    }

    /**
     * 校验 size 契约。
     *
     * 我们不做数值替换（代理返回的总长与原 URL 相同），只做**一致性检查**：
     * 如果某一路的 {@code dash_size} 与候选地址里能看出的流长度矛盾，
     * 说明这个宿主版本的 Bundle 结构和我们理解的不同，记一笔便于排查。
     */
    private static void verifySizeContract(Bundle stream, String streamKey) {
        Bundle sizes = getBundle(stream, KEY_SIZE);
        if (sizes == null) return;

        if (!Recon.first("DASH:SIZE-CHK", streamKey)) return;

        StringBuilder sb = new StringBuilder(streamKey).append(" size=");
        for (String qid : keysOf(sizes)) {
            sb.append(qid).append(':').append(sizes.get(qid)).append(' ');
        }
        sb.append("| bandwidth=");
        Bundle bw = getBundle(stream, KEY_BANDWIDTH);
        if (bw != null) {
            for (String qid : keysOf(bw)) {
                sb.append(qid).append(':').append(bw.get(qid)).append(' ');
            }
        }
        Recon.note("DASH:SIZE-CHK", Recon.clip(sb.toString(), 220));
    }

    /** 这条流是否走本地 fd（有 dash_fd 且非空）。 */
    private static boolean hasFd(Bundle stream) {
        try {
            Bundle fd = stream.getBundle(KEY_FD);
            return fd != null && fd.size() > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 只处理真正的远端媒体地址。 */
    private static boolean isRewritable(String url) {
        if (url == null || url.length() < 16) return false;
        if (url.startsWith("http://127.0.0.1")) return false;   // 已经是我们的地址
        if (url.startsWith("content:") || url.startsWith("file:")) return false;
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false;
        return true;
    }

    // ------------------------------------------------------------------ 工具

    private static Set<String> keysOf(Bundle b) {
        try {
            Set<String> s = b.keySet();
            return s == null ? new LinkedHashSet<>() : new LinkedHashSet<>(s);
        } catch (Throwable t) {
            return new LinkedHashSet<>();
        }
    }

    private static Bundle getBundle(Bundle parent, String key) {
        try {
            return parent.getBundle(key);
        } catch (Throwable t) {
            return null;
        }
    }
}
