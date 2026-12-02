package io.github.lwjlw.bilibtr.proxy;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.lwjlw.bilibtr.recon.Recon;
import io.github.lwjlw.bilibtr.recon.SpeedSession;

/**
 * 把实时测速数据推给界面（测速面板）。
 *
 * 每 2 秒一次，**在后台线程**做（跨进程调用绝不能放在播放线程上）。
 * 只有在"确实有流量"时才推，避免界面长时间空转、耗电。
 *
 * 数据格式见 {@link #buildJson(long)}。
 */
public final class StatsPusher {

    private static final long INTERVAL_MS = 2000L;
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);

    private StatsPusher() {
    }

    public static void start() {
        if (!STARTED.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            long lastBytes = LocalProxy.totalBytes();
            long lastAt = System.currentTimeMillis();
            while (true) {
                try {
                    Thread.sleep(INTERVAL_MS);
                    long now = System.currentTimeMillis();
                    long bytes = LocalProxy.totalBytes();
                    long dt = Math.max(1, now - lastAt);
                    long bps = (bytes - lastBytes) * 1000L / dt;
                    lastBytes = bytes;
                    lastAt = now;
                    // ★ 闭环输入：把实际吞吐喂给并发控制器
                    ConnSpeed.observeAggregate(bps);
                    // ★ 卡顿哨兵：卡了就触发"重新测速 + 换最优节点"（Toast 可选）
                    StallWatcher.tick(bps);
                    // ★ 缓冲上限：当前视频的码率可能和初始化时不同 → 变了就重新下发
                    //   （"秒数 × 码率"和"储存大小"取较大者，见 BufferTuneProbe.reassertForCurrentStream）
                    io.github.lwjlw.bilibtr.recon.probes.BufferTuneProbe.reassertForCurrentStream();
                    // ★ 2026-12-02 修：原先这里是 `if (bytes > 0)`。
                    //   `LocalProxy.totalBytes()` 是**进程内**静态计数器，
                    //   而 ConfigServer 现在每个进程都能绑上端口，
                    //   于是没在播放的进程（:pushservice / :download / :web）
                    //   它的 bytes 永远是 0 → 一次都不推 → 界面连上"对的端口"
                    //   也可能因为连到空闲进程而永远看不到数据。
                    //   改成**无条件推**：数据本身会带上 bytes/requests，
                    //   界面侧用 /pid 挑选真正在播放的进程，见 ConfigClient.pickPort()。
                    String json = buildJson(bps);
                    ConfigServer.setStats(json);
                } catch (InterruptedException ie) {
                    return;
                } catch (Throwable err) {
                    // 推送失败不能影响任何东西
                }
            }
        }, "btr-stats");
        t.setDaemon(true);
        t.start();
        Recon.note("PROBE", "StatsPusher 已启动（每 2 秒推一次测速数据给界面）");
    }

    /** 拼 JSON（手拼，注入侧不引 JSON 库）。 */
    private static String buildJson(long bps) {
        StringBuilder sb = new StringBuilder(512);
        sb.append('{');
        sb.append("\"throughputBps\":").append(bps);
        sb.append(",\"requests\":").append(LocalProxy.totalRequests());
        sb.append(",\"bytes\":").append(LocalProxy.totalBytes());
        sb.append(",\"concurrency\":").append(ConnSpeed.lastDesired());
        sb.append(",\"perConnBps\":").append((long) ConnSpeed.perConnBps());
        // ---- 并发闭环的"判据快照"（2026-10-13 加，专为诊断"并发涨得慢"）----
        sb.append(",\"concTargetBps\":").append((long) ConnSpeed.targetBps());
        sb.append(",\"concAggBps\":").append((long) ConnSpeed.aggregateBps());
        sb.append(",\"concWindowBps\":").append((long) ConnSpeed.aggWindowBps());
        sb.append(",\"concSamples\":").append(ConnSpeed.aggSamples());
        sb.append(",\"concSatMsLeft\":").append(ConnSpeed.satMsLeft());
        // ---- 播放器侧：缓冲与倍速（诊断用）----
        sb.append(",\"bufferMs\":").append(SpeedSession.lastBufferMs());
        sb.append(",\"videoCachedMs\":").append(SpeedSession.lastVideoCachedMs());   // "往前缓冲了几秒"
        sb.append(",\"playSpeed\":").append(PlaySpeed.override());
        sb.append(",\"appSpeed\":").append(PlaySpeed.appSpeed());
        sb.append(",\"stallsPerMin\":").append(SpeedSession.lastStallsPerMin());
        sb.append(",\"ttfbP50Ms\":").append(SpeedSession.lastTtfbP50());
        String active = CdnRacer.activeHost();
        sb.append(",\"activeHost\":\"").append(esc(active)).append('"');
        sb.append(",\"hosts\":[");
        boolean first = true;
        for (CdnRacer.HostStat h : CdnRacer.hostStats()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"h\":\"").append(esc(h.host)).append("\",\"b\":").append(h.bytes)
                    .append(",\"n\":").append(h.reqs).append('}');
        }
        sb.append("],\"ema\":\"").append(esc(CdnRacer.emaSummary())).append('"');
        sb.append('}');
        return sb.toString();
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    static {
        // 让 Locale 被引用，避免某些 lint 报未使用（无实际作用）
        Locale.getDefault();
    }
}
