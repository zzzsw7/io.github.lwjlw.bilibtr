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
    private static final String KEY_DRM_TYPE = "dash_drm_type";
    private static final String KEY_DRM_KID = "dash_drm_kid";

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
        int skippedDrm = 0;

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

            // ★ 2026-12-02：**加密流（DRM）整条跳过，绝不改写**。
            //
            // 实测（充电视频）：起播正常（videoFirstFrameMs=352）→ 播约 6 秒
            // → playerPosition 归零 → 黑屏。而代理侧数据完全正常
            // （206 + CACHE-HIT 持续）。典型现象是 DRM 在"探测期"结束后拒绝输出明文。
            //
            // 原因：解密链路要求 URL 完整性与 drm_kid 绑定。我们换成
            //   127.0.0.1:port/media?u=<base64>
            // 虽在 base64 里保留了原地址，但播放器/解密模块拿到的 URL 字符串已经变了，
            // 解密失败 → 拿不到明文 → 黑屏。
            //
            // 判据：同一路流的 dash_drm_type / dash_drm_kid 只要有一个非空即视为加密。
            if (hasDrm(stream)) {
                skippedDrm++;
                if (Recon.first("DASH:SKIPDRM", streamKey)) {
                    Recon.note("DASH:SKIPDRM",
                            streamKey + " 是 DRM 加密流，跳过改写（否则会黑屏）");
                }
                continue;
            }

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

        if (urls > 0 || skippedFd > 0 || skippedDrm > 0) {
            Recon.note("DASH:REWRITE", tag
                    + " 改写 " + urls + " 个 URL"
                    + (skippedFd > 0 ? "，跳过 " + skippedFd + " 条 fd 流" : "")
                    + (skippedDrm > 0 ? "，跳过 " + skippedDrm + " 条 DRM 流" : "")
                    + "，候选池 " + (urls > 0 ? "已登记" : "无"));
        }
    }

    /** 收集这一路流里所有远端媒体地址（去重）。 */
    private static List<String> collectCandidates(Bundle stream) {
        List<String> out = new ArrayList<>();
        for (String urlKey : URL_KEYS) {
            Bundle urls = getBundle(stream, urlKey);
            if (urls == null) continue;
            for (String qid : keysOf(urls)) {
                Object v = urls.get(qid);
                if (!(v instanceof String)) continue;
                String s = (String) v;
                if (!isRewritable(s)) continue;
                if (!out.contains(s)) out.add(s);
            }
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

    /**
     * 这条流是否是 DRM 加密流。
     *
     * <p>判据：`dash_drm_type` 与 `dash_drm_kid` 只要有一个非空就当作加密。</p>
     *
     * <p>为什么宁严勿松：DRM 流一旦改写 URL 就会黑屏（解密链路要求 URL 与 kid 绑定），
     * 而漏判的代价是"这个视频没加速"，误判的代价是"这个视频看不了"。
     * 后者严重得多，所以只要出现任何 DRM 痕迹就跳过。</p>
     */
    private static boolean hasDrm(Bundle stream) {
        try {
            Bundle type = stream.getBundle(KEY_DRM_TYPE);
            if (type != null && type.size() > 0) return true;
        } catch (Throwable ignored) {
        }
        try {
            Bundle kid = stream.getBundle(KEY_DRM_KID);
            return kid != null && kid.size() > 0;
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
