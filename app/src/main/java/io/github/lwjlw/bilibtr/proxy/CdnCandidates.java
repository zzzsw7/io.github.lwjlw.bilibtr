package io.github.lwjlw.bilibtr.proxy;

import java.util.ArrayList;
import java.util.List;

import io.github.lwjlw.bilibtr.recon.Recon;

/**
 * 候选节点的**生成规则**（地区无关）。
 *
 * 用户明确要求：**不能把候选池特化成"香港/海外节点"**，否则换个地区就没效果了。
 * 所以这里同时纳入三类，**谁实测快就用谁**，不做任何地理偏好：
 *
 *   1. 上游 playurl 自己给的地址（每个地区本来就是最合适的，且自带合法签名）；
 *   2. 上游给的**备用地址**（`backup_url0` 等，也自带合法签名）；
 *   3. **同家族换 host** 得到的变体（搬 path+query、只换主机名、清空端口）——
 *      用的是 BTR 实测整理的节点表，**大陆 8 个 + 海外 4 个都在里面**。
 *
 * 第 3 类里签名不匹配的会**在实测中被淘汰**（返回 403 → 校验失败 → 不采用），
 * 所以"多放候选"是安全的：不会因为猜错节点而把播放搞坏。
 */
public final class CdnCandidates {

    /** BTR 实测整理的大陆节点（`src/cdn-resolver.js`，硬编码冻结数组）。 */
    private static final String[] MAINLAND = {
            "upos-sz-mirrorali.bilivideo.com",
            "upos-sz-mirrorhw.bilivideo.com",
            "upos-sz-mirrorbos.bilivideo.com",
            "upos-sz-mirror08c.bilivideo.com",
            "upos-sz-mirrorbd.bilivideo.com",
            "upos-sz-mirror14b.bilivideo.com",
            "upos-sz-estgoss.bilivideo.com",
            "upos-sz-mirrorcos.bilivideo.com",
    };

    /** BTR 实测整理的海外节点。 */
    private static final String[] OVERSEAS = {
            "upos-sz-mirrorcosov.bilivideo.com",
            "upos-sz-mirroraliov.bilivideo.com",
            "cn-hk-eq-01-01.bilivideo.com",
            "cn-hk-eq-01-03.bilivideo.com",
    };

    /**
     * 候选上限。
     *
     * ⚠️ 曾经是 8，结果**界面上只看得到 7~8 个节点**，用户反馈
     * "不应该同时显示十二个节点挨个测吗"。现在放宽到全表（8 大陆 + 4 海外 = 12）。
     * 竞速是**分窗**跑的（一次 2 条），候选变多只是多几轮，不会一次性打满带宽。
     */
    private static final int MAX_CANDIDATES = 16;

    private CdnCandidates() {
    }

    public static String[] table() {
        String[] all = new String[MAINLAND.length + OVERSEAS.length];
        System.arraycopy(MAINLAND, 0, all, 0, MAINLAND.length);
        System.arraycopy(OVERSEAS, 0, all, MAINLAND.length, OVERSEAS.length);
        return all;
    }

    /**
     * 展开候选列表（去重、保序、限量）。
     *
     * @param primary    本次请求要用的上游地址（playurl 给的）
     * @param alternates 同一路流的其它自带签名地址（可以是 null）
     */
    public static List<String> expand(String primary, List<String> alternates) {
        List<String> out = new ArrayList<>();
        // primary 也可能是不稳定源（playurl 直接把 302ppio 当主地址给过来）。
        // 这种情况下不要把它放第一顺位，否则每次请求都先撞一次 302/416。
        boolean primaryUnstable = primary != null && isUnstableSource(primary);
        if (primary != null && !primaryUnstable) out.add(primary);
        // ★ 2026-12-02：不稳定源**降权排到最后**，而不是直接丢掉。
        //
        // 背景（10:44 日志，一次播放触发 10+ 次回退）：
        //   [PROXY:FALLBACK] 换节点 upos-sz-302ppio 返回 302 → 回退重试
        //   [PROXY:FALLBACK] 换节点 upos-sz-mirror08c 返回 416 → 回退重试
        // 每次回退多一个来回，音频请求间隔被拖到 4~5 秒 → "画面前进但声音断续"。
        //
        // 曾试过"直接排除"，但极端情况下（playurl 只给 IP 型地址）
        // 会只剩 1 个候选，彻底失去多 CDN 竞速。所以改成：
        //   稳定源（域名型）排前面，不稳定源（302ppio / 带端口的 IP 直连）排后面。
        // 正常情况下永远轮不到它们；万一稳定源全挂，还能兜底。
        List<String> stable = new ArrayList<>();
        List<String> unstable = new ArrayList<>();
        if (primaryUnstable && !unstable.contains(primary)) unstable.add(primary);
        if (alternates != null) {
            for (String a : alternates) {
                if (a == null || out.contains(a) || stable.contains(a)
                        || unstable.contains(a)) continue;
                if (isUnstableSource(a)) unstable.add(a);
                else stable.add(a);
            }
        }
        out.addAll(stable);
        if (!unstable.isEmpty()) {
            out.addAll(unstable);
            if (Recon.first("CDN:DEMOTE", String.valueOf(unstable.size()))) {
                Recon.note("CDN:DEMOTE", "不稳定源降权排后：" + unstable.size()
                        + " 个（" + Recon.hostOf(unstable.get(0))
                        + (unstable.size() > 1 ? " 等" : "") + "）");
            }
        }
        // 换 host 用一个"底座地址"：优先 bilivideo 家族的那条
        //（同签名体系，换出来的地址才可能有效；akamai 的 hdnts 是另签的）。
        //
        // ⚠️ 之前**只有** bilivideo 家族才做扩展，于是当主地址是 akamai 时
        //    候选就只剩 2 条，界面上节点列表**一会儿 2 个一会儿 13 个**（用户实测反馈）。
        //    现在无论主地址是什么家族，都把**全表节点**列出来：
        //    签名不匹配的会在测速里显示"不可用"，这本身就是有用的信息。
        String base = null;
        String host = Recon.hostOf(primary);
        if (host != null && host.endsWith(".bilivideo.com")) {
            base = primary;
        } else if (alternates != null) {
            for (String a : alternates) {
                String ah = Recon.hostOf(a);
                if (ah != null && ah.endsWith(".bilivideo.com")) {
                    base = a;
                    break;
                }
            }
        }
        if (base == null) base = primary;   // 兜底：用主地址当底座
        for (String h : table()) {
            String v = swapHost(base, h);
            if (v != null && !containsHost(out, h)) out.add(v);
            if (out.size() >= MAX_CANDIDATES) break;
        }
        if (out.size() > MAX_CANDIDATES) {
            out = new ArrayList<>(out.subList(0, MAX_CANDIDATES));
        }
        return out;
    }

    /**
     * 这个地址是否**不适合当普通 Range 源**。
     *
     * <p>两类：</p>
     * <ul>
     *   <li>`302ppio` 型：靠 302 跳转分发，直接请求拿不到 206；</li>
     *   <li>带显式端口的 IP 直连型：PCDN 边缘节点，连通性与 Range 支持都不稳定。</li>
     * </ul>
     */
    public static boolean isUnstableSource(String url) {
        String host = Recon.hostOf(url);
        if (host == null) return false;
        // ① 302 分发型节点：永远不直接回 206
        if (host.contains("302ppio")) return true;
        // ② 纯 IP 直连（PCDN 边缘节点）——Range 支持与连通性都不稳。
        //
        // ⚠️ 2026-12-02 补：原先只判"authority 里带端口"（如 :4480），
        //   实测还有一批**不带端口**的纯 IP：
        //     [CDN:POOL] id=u 候选 18 个: 116.207.163.6, 116.207.163.6, ...
        //   它们照样排在最前、照样黑屏。所以改成看"host 是不是 IP 字面量"。
        if (isIpLiteral(host)) return true;
        // ③ 带端口的（含域名带端口）
        int sp = url.indexOf("://");
        if (sp >= 0) {
            int hs = sp + 3;
            int pe = hs;
            while (pe < url.length()) {
                char c = url.charAt(pe);
                if (c == '/' || c == '?' || c == '#') break;
                pe++;
            }
            if (url.substring(hs, pe).contains(":")) return true;
        }
        return false;
    }

    /** 是不是 IPv4 字面量（四段 0-255）。 */
    static boolean isIpLiteral(String host) {
        if (host == null || host.isEmpty()) return false;
        int parts = 0;
        int i = 0;
        int n = host.length();
        while (i <= n) {
            int j = host.indexOf('.', i);
            if (j < 0) j = n;
            if (j == i) return false;
            int v = 0;
            for (int k = i; k < j; k++) {
                char c = host.charAt(k);
                if (c < '0' || c > '9') return false;
                v = v * 10 + (c - '0');
                if (v > 255) return false;
            }
            parts++;
            if (j == n) break;
            i = j + 1;
        }
        return parts == 4;
    }

    private static boolean containsHost(List<String> urls, String host) {
        for (String u : urls) {
            if (host.equalsIgnoreCase(Recon.hostOf(u))) return true;
        }
        return false;
    }

    /**
     * 换 host：**原样搬 path + query，只改主机名，并显式清空端口**。
     *
     * 「清空端口」是 BTR 的实测结论：有些 PCDN 地址带 `:4483`，
     * 不清端口换出来的地址全都连不上。
     */
    public static String swapHost(String url, String newHost) {
        try {
            int sp = url.indexOf("://");
            if (sp < 0) return null;
            int hostStart = sp + 3;
            int pathStart = url.indexOf('/', hostStart);
            if (pathStart < 0) pathStart = url.length();
            String pathAndQuery = url.substring(pathStart);
            String scheme = url.substring(0, sp + 3);
            return scheme + newHost + pathAndQuery;
        } catch (Throwable t) {
            return null;
        }
    }
}
