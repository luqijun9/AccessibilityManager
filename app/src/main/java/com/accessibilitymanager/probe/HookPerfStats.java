package com.accessibilitymanager.probe;

import android.os.SystemClock;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 轻量级、零分配的 LSPosed Hook 性能与开销观测器（纯内存原子计数，受 {@code a11y_module_debug} 调试开关门控）。
 *
 * <p>1. 解决的真实场景：高频系统 Hook（如 {@code ContentProvider$Transport.call}、
 *    {@code ActivityStarter.execute}、{@code AccessibilityManagerService} 方法等）运行在
 *    {@code system_server} 的 Binder/主线程中，无法从外部线程 CPU 统计中拆出模块自身开销。
 *    仅在开启调试开关时记录各 Hook 排除 {@code chain.proceed()} 原方法后的纯拦截逻辑耗时与频次，
 *    输出到 {@code dump_info} 供排障与性能评估。
 * <p>2. 前置假设与判断边界：
 *    - 默认关闭调试开关时，{@link #isEnabled()} 只读纯内存 volatile 缓存返回 {@code false}，
 *      热路径不调用 {@link System#nanoTime()}、不写 {@link AtomicLong}，零采样开销；
 *    - 负耗时（时钟异常回拨）按 0 钳位，不污染平均与最大值统计。
 * <p>3. 兜底补偿策略：纯观测类，不抛异常、不持锁、不影响任何业务与系统调用放行。
 */
final class HookPerfStats {

    static final class Metric {
        final String name;
        private final AtomicLong calls = new AtomicLong();
        private final AtomicLong workCalls = new AtomicLong();
        private final AtomicLong totalNs = new AtomicLong();
        private final AtomicLong maxNs = new AtomicLong();

        Metric(String name) {
            this.name = name;
        }

        void record(long durationNs, boolean didWork) {
            long ns = Math.max(0L, durationNs);
            calls.incrementAndGet();
            if (didWork) {
                workCalls.incrementAndGet();
            }
            if (ns > 0L) {
                totalNs.addAndGet(ns);
                updateMax(ns);
            }
        }

        private void updateMax(long candidate) {
            long prev = maxNs.get();
            while (candidate > prev) {
                if (maxNs.compareAndSet(prev, candidate)) {
                    break;
                }
                prev = maxNs.get();
            }
        }

        long getCalls() {
            return calls.get();
        }

        long getWorkCalls() {
            return workCalls.get();
        }

        long getTotalNs() {
            return totalNs.get();
        }

        long getMaxNs() {
            return maxNs.get();
        }

        void reset() {
            calls.set(0L);
            workCalls.set(0L);
            totalNs.set(0L);
            maxNs.set(0L);
        }
    }

    static final Metric TRANSPORT_CALL = new Metric("Transport.call");
    static final Metric ACTIVITY_STARTER_EXECUTE = new Metric("ActivityStarter.execute");
    static final Metric AMS_ADD_CLIENT = new Metric("AMS.addClient");
    static final Metric AMS_GET_ENABLED_LIST = new Metric("AMS.getEnabledList");
    static final Metric CONN_BIND_LOCKED = new Metric("Conn.bindLocked");
    static final Metric CONN_UNBIND_LOCKED = new Metric("Conn.unbindLocked");
    static final Metric CONN_BINDER_DIED = new Metric("Conn.binderDied");
    static final Metric CONN_INIT_SERVICE = new Metric("Conn.initializeService");
    static final Metric KEY_ON_KEY_EVENT = new Metric("Key.onKeyEvent");
    static final Metric KEY_SET_RESULT = new Metric("Key.setResult");
    static final Metric KEY_TIMEOUT = new Metric("Key.handleMessage");
    static final Metric EVENT_FLUSH_SECURE = new Metric("EventLog.flushSecure");

    private static final Metric[] ALL_METRICS = new Metric[] {
            TRANSPORT_CALL,
            ACTIVITY_STARTER_EXECUTE,
            AMS_ADD_CLIENT,
            AMS_GET_ENABLED_LIST,
            CONN_BIND_LOCKED,
            CONN_UNBIND_LOCKED,
            CONN_BINDER_DIED,
            CONN_INIT_SERVICE,
            KEY_ON_KEY_EVENT,
            KEY_SET_RESULT,
            KEY_TIMEOUT,
            EVENT_FLUSH_SECURE
    };

    private static final AtomicLong sWindowStartElapsedMs = new AtomicLong(safeElapsedRealtimeMs());
    private static final AtomicLong sHandlerThreadBaseCpuMs = new AtomicLong(-1L);

    private HookPerfStats() {
    }

    /** 仅在开启调试日志开关时启用采样；热路径纯 volatile 读，零 IPC。 */
    static boolean isEnabled() {
        return ModuleConfigStore.isDebugCacheEnabled();
    }

    static void resetAll() {
        for (Metric m : ALL_METRICS) {
            m.reset();
        }
        sWindowStartElapsedMs.set(safeElapsedRealtimeMs());
        long threadCpu = safeCurrentThreadCpuMs();
        sHandlerThreadBaseCpuMs.set(threadCpu);
    }

    /** 构造用于 {@code dump_info} 展示的多行开销汇总报告（纯只读格式化）。 */
    static String formatReport() {
        boolean enabled = isEnabled();
        long sumCalls = 0L;
        for (Metric m : ALL_METRICS) {
            sumCalls += m.getCalls();
        }
        if (!enabled && sumCalls == 0L) {
            return "  状态=已关闭（开启「调试日志」开关后自动采集）\n";
        }
        long nowElapsed = safeElapsedRealtimeMs();
        long windowMs = Math.max(1L, nowElapsed - sWindowStartElapsedMs.get());
        String statusLine = enabled
                ? "  状态=采集中 (debug=1)\n"
                : "  状态=已暂停 (debug=0，以下为上次调试期残留样本)\n";
        return statusLine + formatReportForWindow(windowMs, safeCurrentThreadCpuMs());
    }

    static String formatReportForWindow(long windowMs, long handlerThreadCpuMs) {
        long safeWindowMs = Math.max(1L, windowMs);
        double windowSec = safeWindowMs / 1000.0;
        StringBuilder sb = new StringBuilder();
        long sumCalls = 0L;
        long sumNs = 0L;
        for (Metric m : ALL_METRICS) {
            sumCalls += m.getCalls();
            sumNs += m.getTotalNs();
        }
        double totalMs = sumNs / 1_000_000.0;
        double totalCpuPct = (sumNs / (safeWindowMs * 1_000_000.0)) * 100.0;
        long baseCpu = sHandlerThreadBaseCpuMs.get();
        long deltaHandlerCpuMs = (handlerThreadCpuMs >= 0L && baseCpu >= 0L)
                ? Math.max(0L, handlerThreadCpuMs - baseCpu)
                : handlerThreadCpuMs;

        sb.append(String.format(Locale.US,
                "  窗口=%.1fs  总Hook调用=%d  纯Hook总耗时=%.3fms (单核占比=%.4f%%)",
                windowSec, sumCalls, totalMs, totalCpuPct));
        if (deltaHandlerCpuMs >= 0L) {
            sb.append(String.format(Locale.US,
                    "  A11yAutoRepair线程CPU=%dms", deltaHandlerCpuMs));
        }
        sb.append('\n');

        for (Metric m : ALL_METRICS) {
            long c = m.getCalls();
            long w = m.getWorkCalls();
            long ns = m.getTotalNs();
            long max = m.getMaxNs();
            double avgUs = c > 0L ? (ns / 1000.0) / c : 0.0;
            double maxUs = max / 1000.0;
            double mTotalMs = ns / 1_000_000.0;
            double qps = c / windowSec;
            sb.append(String.format(Locale.US,
                    "  - %-24s calls=%-7d (%.1f/s) work=%-6d avg=%.2fus max=%.1fus total=%.3fms\n",
                    m.name, c, qps, w, avgUs, maxUs, mTotalMs));
        }
        return sb.toString();
    }

    private static long safeElapsedRealtimeMs() {
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    private static long safeCurrentThreadCpuMs() {
        try {
            return SystemClock.currentThreadTimeMillis();
        } catch (Throwable ignored) {
            return -1L;
        }
    }
}
