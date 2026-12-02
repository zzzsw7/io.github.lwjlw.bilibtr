package io.github.lwjlw.bilibtr.proxy;

import android.util.Base64;

import java.nio.charset.StandardCharsets;

import io.github.lwjlw.bilibtr.recon.Recon;

/**
 * URL 改写器：把媒体直链换成 `http://127.0.0.1:<port>/media?u=<base64>&k=...`。
 *
 * 两种形态都要处理：
 *   - **纯 URL 字符串**（例如某个字段直接是地址）；
 *   - **JSON / 半结构化文本里嵌的 URL**（B站 的 `mediaAssetToJson()` 就是把整个
 *     媒体资产序列化成 String[]，里面每一路流的 baseUrl / backupUrl 都是完整签名地址）。
 *
 * 后者不能用 JSON 解析器（结构随版本变），用"扫 http 开头、按 JSON 字符串边界收尾"的方式最稳。
 *
 * 护栏：只改白名单内的视频字节地址；签名 query 原样进 base64，不外发。
 */
public final class UrlRewriter {

    private UrlRewriter() {
    }

    /** 单个纯 URL → 本地代理地址；不是媒体地址就返回 null。 */
    public static String proxyUrl(String original) {
        return proxyUrl(original, null);
    }

    /**
     * 单个纯 URL → 本地代理地址。
     *
     * @param poolId 候选池 id（同一条目里还有别的带签名地址时登记得到）；
     *               代理据此拿到整组候选去竞速。没有则传 null。
     */
    public static String proxyUrl(String original, String poolId) {
        if (original == null || original.length() < 16) return null;
        // ★ 2026-12-02：**IJK 内部协议包装串整条放行，绝不改写**。
        //
        // 实测黑屏根因（B站 8.14.0 的 P2P 流）：
        //   播放器给的串是
        //     ijkio:cache:ffio:ijkhttphook:ijkp2p:http://upos-sz-302ppio.../xxx-1-448.mp4
        //   rewriteText 用 indexOf("http") 扫描，**先命中了 `ijkhttphook` 里的 `http`**，
        //   把 "httphook:ijkp2p:http://..." 整段当成 URL 去替换，结果变成
        //     ijkio:cache:ffio:ijkhttp://127.0.0.1:20388/media?u=...
        //   `ijkhttphook:` 被劈成 `ijk` + 代理地址 → 协议链断裂 → IJK 读不到任何数据 → 黑屏。
        //
        // 为什么不干脆改内层 http：`ijkp2p:` 层需要原始 CDN 地址做节点发现/打洞，
        // 换成 127.0.0.1 会让 P2P 失效（等于把它降级成普通 HTTP）。
        // 这类流交给 IJK 自己处理更稳妥——它们本来也不是多 CDN 加速的目标。
        if (isIjkProtocolChain(original)) {
            if (Recon.first("REWRITE:SKIP-IJK", Recon.sanitize(original))) {
                Recon.note("REWRITE:SKIP-IJK",
                        "IJK 协议串，跳过改写：" + Recon.clip(original, 80));
            }
            return null;
        }
        // ★ 2026-12-02：**DRM 加密流整条放行，绝不改写**。
        //
        // 实测（充电视频）：起播正常（videoFirstFrameMs=352）→ 播约 6 秒
        // → playerPosition 归零 → 黑屏。代理侧数据完全正常（206 + CACHE-HIT 持续），
        // 说明不是取不到数据，而是解密失败。
        //
        // 解密链路要求 URL 与 drm_kid 绑定；换成 127.0.0.1 后字符串变了 → 解密失败。
        // 这里做最后一道保险（DashBundleProbe 已在 Bundle 层按 drm 字段拦过，
        // 但 9.x 的 String[] 通道没有那些字段，只能靠 URL 特征判断）。
        if (isDrmUrl(original)) {
            if (Recon.first("REWRITE:SKIP-DRM", Recon.sanitize(original))) {
                Recon.note("REWRITE:SKIP-DRM",
                        "DRM 地址，跳过改写：" + Recon.clip(Recon.sanitize(original), 100));
            }
            return null;
        }
        // ★ 2026-12-01：先解包"我们的代理地址被换回 CDN 主机名"的形态（见 unwrapProxy）
        original = unwrapProxy(original);
        if (original == null || original.length() < 16) return null;
        if (original.startsWith("http://127.0.0.1")) return null;
        if (!Recon.isVideoByteUrl(original)) return null;
        int port = LocalProxy.ensureStarted();
        if (port <= 0) return null;
        String b64 = Base64.encodeToString(original.getBytes(StandardCharsets.UTF_8),
                Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        String url = "http://127.0.0.1:" + port + "/media?u=" + b64 + "&k=" + kindOf(original);
        if (poolId != null) url = url + "&id=" + poolId;
        return url;
    }

    /**
     * 是否是 DRM 加密流的地址。
     *
     * <p>URL 层面的可判据（B站 的加密内容会用这些特征）：</p>
     * <ul>
     *   <li>`.m4s` 路径里带 `drm` / `enc` 标记；</li>
     *   <li>query 里带 `drm` / `kid` / `hdnts`（Akamai 的 DRM token）。</li>
     * </ul>
     *
     * <p>宁严勿松：漏判 = 这个视频少一层加速；误判 = 这个视频黑屏看不了。
     * 后者严重得多。</p>
     */
    static boolean isDrmUrl(String url) {
        if (url == null) return false;
        int q = url.indexOf('?');
        // 只看 path 部分判断路径标记，避免 query 里的随机串误命中
        String path = (q > 0 ? url.substring(0, q) : url).toLowerCase();
        if (path.contains("/drm/") || path.contains("_drm.") || path.endsWith("/drm")) return true;
        // `.enc.mp4` / `.enc.m4s` 这类
        if (path.endsWith(".enc") || path.contains(".enc.")) return true;
        // query 里的 DRM 签名参数（Akamai hdnts、kid）
        if (q > 0) {
            String query = url.substring(q + 1).toLowerCase();
            for (String kv : query.split("&")) {
                int e = kv.indexOf('=');
                String k = e > 0 ? kv.substring(0, e) : kv;
                if ("kid".equals(k) || "hdnts".equals(k) || "drm_type".equals(k)
                        || "drm_kid".equals(k)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 是不是 IJK 的「协议包装串」。
     *
     * 形如：
     * <pre>
     *   ijkio:cache:ffio:ijkhttphook:ijkp2p:http://...
     *   ijklivehook:http://...
     *   ijklivehook:http://...
     *   ijkdash
     * </pre>
     *
     * 判据：**`http` 之前还带着 `ijk` 前缀链**。
     * 单纯以 `http://` 开头的普通地址不算（那些正常走代理）。
     */
    static boolean isIjkProtocolChain(String s) {
        if (s == null) return false;
        int p = indexOfRealUrl(s, 0);
        // 找不到 http(s) 起点 → 不是 URL 串；但形如 "ijkdash" 这种纯标识也放行
        if (p < 0) return s.startsWith("ijk");
        // http 前若含 "ijk"（例如 ijkhttphook / ijkp2p / ijklivehook），说明是包装串
        return s.lastIndexOf("ijk", p) >= 0;
    }

    /**
     * 从 [from] 开始找**真正的 URL 起点**（`http://` 或 `https://`），
     * 且要求它前面不是字母数字（避免命中 `ijkhttphook` 里的 `http`）。
     *
     * @return 起点下标；没有则 -1
     */
    static int indexOfRealUrl(String s, int from) {
        if (s == null) return -1;
        int i = Math.max(0, from);
        while (true) {
            int p = s.indexOf("http", i);
            if (p < 0) return -1;
            // 必须是 http:// 或 https://
            boolean ok = s.startsWith("http://", p) || s.startsWith("https://", p);
            if (ok && p > 0) {
                char prev = s.charAt(p - 1);
                // 前一个字符是字母/数字 → 说明是某个单词的一部分（如 ijkhttphook）
                if (Character.isLetterOrDigit(prev)) ok = false;
            }
            if (ok) return p;
            i = p + 4;
        }
    }

    /** 一组 JSON 字符串（或任意文本）里的媒体 URL 全部替换。 */
    public static String rewriteText(String s) {
        return rewriteText(s, null);
    }

    public static String rewriteText(String s, String poolId) {
        if (s == null || s.length() < 16) return s;
        // ★ 2026-12-02：整串是 IJK 协议包装时直接放行（见 proxyUrl 的说明）。
        //   放在这里而不是只放 proxyUrl 里，是因为下面 indexOf("http") 的扫描
        //   会先命中 `ijkhttphook` 里的 `http`，把协议链劈坏（黑屏根因）。
        if (isIjkProtocolChain(s)) return s;

        int p0 = indexOfRealUrl(s, 0);
        if (p0 < 0) return s;

        StringBuilder out = new StringBuilder(s.length() + 128);
        int i = 0;
        int n = s.length();
        boolean changed = false;
        while (i < n) {
            // ★ 用 indexOfRealUrl 而不是 indexOf("http")：
            //   只有真正以 http:// / https:// 开头、且前面不是字母数字的位置才算 URL 起点。
            int p = indexOfRealUrl(s, i);
            if (p < 0) break;
            out.append(s, i, p);
            int j = scanEnd(s, p);
            String raw = s.substring(p, j);
            String plain = unescapeJson(raw);
            String rep = proxyUrl(plain, poolId);
            if (rep != null) {
                out.append(rep);
                changed = true;
                if (Recon.first("REWRITE", Recon.sanitize(plain))) {
                    Recon.record("REWRITE", "orig=" + Recon.sanitize(plain)
                            + " -> 127.0.0.1:" + LocalProxy.port() + " kind=" + kindOf(plain), 6);
                }
            } else {
                out.append(raw);
            }
            i = j;
        }
        out.append(s, i, n);
        return changed ? out.toString() : s;
    }

    /** 就地改写 String[]（返回是否改动过）。 */
    public static boolean rewriteArray(String[] arr) {
        if (arr == null) return false;
        boolean changed = false;
        for (int i = 0; i < arr.length; i++) {
            String v = arr[i];
            if (v == null) continue;
            // 每个元素 = 一路流（一个清晰度），里面可能同时有 url0 / backup_url0 等多个
            // **自带签名的地址** —— 它们正是 CDN 候选池，登记后交给代理竞速。
            String nv = rewriteElement(v);
            if (nv != v) {
                arr[i] = nv;
                changed = true;
            }
        }
        return changed;
    }

    /** 改写单个 JSON 条目：先登记候选池，再把里面所有媒体 URL 指向本地代理。 */
    public static String rewriteElement(String element) {
        if (element == null || element.indexOf("http") < 0) return element;
        java.util.List<String> cands = collectMediaUrls(element);
        String poolId = AltRegistry.register(cands);
        return rewriteText(element, poolId);
    }

    /** 按出现顺序收集文本里的媒体地址（已去重）。 */
    public static java.util.List<String> collectMediaUrls(String s) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (s == null) return out;
        int i = 0;
        int n = s.length();
        while (i < n) {
            int p = s.indexOf("http", i);
            if (p < 0) break;
            int j = scanEnd(s, p);
            String plain = unescapeJson(s.substring(p, j));
            plain = unwrapProxy(plain);        // 同 proxyUrl：候选池里也不能留嵌套地址
            if (Recon.isVideoByteUrl(plain) && !out.contains(plain)) out.add(plain);
            i = j;
        }
        return out;
    }

    /**
     * 从 `http` 起点扫到一个 URL 的结尾。
     *
     * ⚠️ 这里有两个**踩过的坑**：
     *   1. **逗号不是终止符**：B站 媒体 URL 自带逗号（`k=audio,mid,...`、`orderid=0,2`），
     *      早先把 `,` 当终止符 → 只替换了 URL 前半段 → 上游签名校验失败 → 403；
     *   2. **要吃掉 JSON 转义**：`\/`、`\u0026` 都算 URL 的一部分，否则同样会截断。
     */
    private static int scanEnd(String s, int p) {
        int j = p;
        int n = s.length();
        while (j < n) {
            char c = s.charAt(j);
            if (c == '\\' && j + 1 < n) {
                char nx = s.charAt(j + 1);
                if (nx == 'u' && j + 5 < n) {
                    j += 6;
                    continue;
                }
                j += 2;
                continue;
            }
            if (c == '"' || c == ' ' || c == '\n' || c == '\r' || c == '\t') break;
            j++;
        }
        return j;
    }

    /** B站 音频流 id：30216(64k) / 30232(132k) / 30280(192k) / 30250(杜比)。 */
    public static String kindOf(String url) {
        int slash = url.indexOf("/upgcxcode/");
        String path = slash >= 0 ? url.substring(slash) : url;
        if (path.contains("-30216.") || path.contains("-30232.") || path.contains("-30280.")
                || path.contains("-30250.") || path.contains("-30251.")) {
            return "audio";
        }
        return url.contains(".m4s") ? "video" : "other";
    }

    /** 把 JSON 字符串里的转义还原（只处理 URL 里可能出现的那些）。 */
    public static String unescapeJson(String raw) {
        if (raw.indexOf('\\') < 0) return raw;
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c != '\\' || i + 1 >= raw.length()) {
                sb.append(c);
                continue;
            }
            char n = raw.charAt(i + 1);
            if (n == '/') {
                sb.append('/');
                i++;
            } else if (n == 'u' && i + 5 < raw.length()) {
                try {
                    sb.append((char) Integer.parseInt(raw.substring(i + 2, i + 6), 16));
                    i += 5;
                } catch (Throwable t) {
                    sb.append(c);
                }
            } else if (n == '\\' || n == '"' || n == '\'') {
                sb.append(n);
                i++;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * **解包"自我嵌套"的代理地址**（2026-12-01 的 0 KB/s 故障之一）。
     *
     * B站 会把它拿到的媒体地址的主机名**换回 CDN 域名**再交回给我们
     * （实测日志：`[REWRITE] orig=http://upos-sz-mirrorali.bilivideo.com/media?k=*&u=*`）。
     * 那个地址的 path 是我们的 `/media`、query 里是 `u=<base64 原始地址>`。
     * 如果照普通媒体地址处理，就会**再包一层** → 代理最后拿 `/media?...`
     * 去请求 CDN → CDN 回 959 / Apache 400 → 一样是 0 字节。
     *
     * 所以：只要看到 `path == /media` 且带 `u=`，就把 `u=` 解出来当原始地址。
     * 解不出来就原样返回（宁可不改，也不要把地址改坏）。
     */
    static String unwrapProxy(String url) {
        try {
            if (url == null || url.length() < 16) return url;
            int q = url.indexOf('?');
            if (q < 0) return url;
            int slash = url.lastIndexOf('/', q);
            if (slash < 0 || !"/media".equals(url.substring(slash, q))) return url;
            String b64 = null;
            for (String kv : url.substring(q + 1).split("&")) {
                if (kv.startsWith("u=")) {
                    b64 = kv.substring(2);
                    break;
                }
            }
            if (b64 == null || b64.length() < 16) return url;
            StringBuilder sb = new StringBuilder(b64);
            while (sb.length() % 4 != 0) sb.append('=');
            byte[] raw = Base64.decode(sb.toString(), Base64.URL_SAFE);
            String inner = new String(raw, StandardCharsets.UTF_8);
            if (!inner.startsWith("http://") && !inner.startsWith("https://")) return url;
            if (Recon.first("REWRITE:UNWRAP", Recon.sanitize(inner))) {
                Recon.note("REWRITE:UNWRAP", "地址被换掉了主机名 → 解包回真实地址 "
                        + Recon.sanitize(inner));
            }
            return inner;
        } catch (Throwable t) {
            return url;
        }
    }
}
