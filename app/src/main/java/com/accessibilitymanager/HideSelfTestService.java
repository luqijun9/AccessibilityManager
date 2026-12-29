package com.accessibilitymanager;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 阅后即焚的防无障碍检测自检子进程服务（运行在独立进程 {@code :hide_probe}）。
 *
 * <p>1. 解决的真实场景与 Android 缓存特性：
 *    管理器主进程启动后 {@link AccessibilityManager} 会缓存首次 {@code addClient()} 返回的
 *    {@code mIsEnabled} 状态，且与主界面共享包名；若在主进程内直接自测，既测不到冷启动的
 *    {@code addClient()} 钩子，也会导致主界面短暂看不到无障碍列表。
 *    通过冷启动一个无界面的 {@code :hide_probe} 临时子进程，并按该子进程专属 PID 向
 *    {@code system_server} 申请限时 5 秒自检，即可零缓存、零污染地穿透全部 3 个系统 Hook（覆盖 4 项检测 API）。
 * <p>2. 前置假设与边界：
 *    - {@link App#onCreate()} 会识别 {@code :hide_probe} 并立即返回，确保子进程启动时不提前初始化
 *      {@link AccessibilityManager} 或读取 {@code Settings.Secure}；
 *    - 每次执行完毕后通过 {@link ResultReceiver} 回传全部客户端实测值与服务端命中证明，
 *      随后延迟 150ms 退出自身进程，保证下次自检仍是全新冷进程。
 * <p>3. 兜底策略：若向 {@code system_server} 申请限时自检超时（模块未加载或未响应），
 *    立刻回传 {@code armed=false}，绝不卡死设置页弹窗；同时显式记录 {@code arm/stop} 耗时、
 *    进程年龄与停检回执成功标记，避免 {@code stopReply} 超时静默伪装为“4 项未拦截”。
 */
public class HideSelfTestService extends Service {

    public static final String EXTRA_RECEIVER = "receiver";
    public static final String EXTRA_MODE = "mode";
    public static final String MODE_HIDE = "hide";
    public static final String MODE_VISIBLE = "visible";

    /** 专用于“仅显示指定服务”自检的物理隔离冷进程服务（与 :hide_probe 互不污染 AccessibilityManager 单例缓存）。 */
    public static class VisibleProbeService extends HideSelfTestService {
    }

    public static final String RES_MODE = "probe_mode";
    public static final String RES_ARMED = "armed";
    public static final String RES_PROBE_PID = "probe_pid";
    public static final String RES_PROC_AGE_MS = "proc_age_ms";
    public static final String RES_ARM_MS = "arm_ms";
    public static final String RES_STOP_OK = "stop_ok";
    public static final String RES_STOP_MS = "stop_ms";
    public static final String RES_AM_ENABLED = "am_enabled";
    public static final String RES_AM_TOUCH_EXPLORATION = "am_touch_exploration";
    public static final String RES_ENABLED_LIST_COUNT = "enabled_list_count";
    public static final String RES_ENABLED_LIST_COMPONENTS = "enabled_list_components";
    public static final String RES_SPOKEN_LIST_COUNT = "spoken_list_count";
    public static final String RES_ZERO_FEEDBACK_LIST_COUNT = "zero_feedback_list_count";
    public static final String RES_SECURE_ENABLED_INT = "secure_enabled_int";
    public static final String RES_SECURE_SERVICES_STR = "secure_services_str";
    public static final String RES_HOOKS = "hooks";
    public static final String RES_MOUNT_ISSUES = "mount_issues";
    public static final String RES_LAST_ERROR = "last_error";
    public static final String RES_SELF_TEST_STATE = "self_test_state";
    public static final String RES_SELF_TEST_TRACE = "self_test_trace";
    public static final String RES_PM_BOUND = "pm_bound";
    public static final String RES_MODULE_ENABLED_CACHED = "module_enabled_cached";
    public static final String RES_SERVER_FP = "server_fp";
    public static final String RES_SERVER_VER = "server_ver";
    public static final String RES_HOT_RELOAD_COUNT = "hot_reload_count";
    public static final String RES_FRAMEWORK = "framework";
    public static final String RES_HIDE_ENABLED = "hide_enabled";
    public static final String RES_BLOCKED_COUNT = "blocked_count";
    public static final String RES_SPOOF_COUNT = "spoof_count";
    public static final String RES_SPOOF_TARGET = "spoof_target";
    public static final String RES_SPOOF_TARGET_LABEL = "spoof_target_label";
    public static final String RES_VISIBLE_MODE = "visible_mode";
    public static final String RES_VISIBLE_EFFECTIVE_SERVICES = "visible_effective_services";
    public static final String RES_VISIBLE_EFFECTIVE_LABELS = "visible_effective_labels";
    public static final String RES_VISIBLE_RECOMMENDED_LABELS = "visible_recommended_labels";
    public static final String RES_VISIBLE_CONFIGURED_COUNT = "visible_configured_count";
    public static final String RES_VISIBLE_MISSING_COUNT = "visible_missing_count";
    public static final String RES_VISIBLE_FEEDBACK_MASK = "visible_effective_feedback_mask";
    public static final String RES_VISIBLE_SNAPSHOT_READY = "visible_snapshot_ready";
    public static final String RES_QUERIES = "queries";
    public static final String RES_HITS = "hits";
    public static final String RES_LAST_HIT = "last_hit";
    public static final String RES_SELF_TEST_HITS = "self_test_hits";
    public static final String RES_ERROR = "error";

    private static final long IPC_TIMEOUT_MS = 1800L;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        final ResultReceiver clientReceiver = intent == null ? null : extractReceiver(intent);
        final String rawMode = intent == null ? null : intent.getStringExtra(EXTRA_MODE);
        final String mode = MODE_VISIBLE.equals(rawMode) ? MODE_VISIBLE : MODE_HIDE;

        new Thread(() -> {
            Bundle report = runColdProbe(mode);
            if (clientReceiver != null) {
                try {
                    clientReceiver.send(0, report);
                } catch (Throwable ignored) {
                }
            }
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                stopSelf(startId);
                Process.killProcess(Process.myPid());
            }, 150L);
        }, "HideSelfTestProbe").start();

        return START_NOT_STICKY;
    }

    private Bundle runColdProbe(String mode) {
        Bundle report = new Bundle();
        report.putString(RES_MODE, mode);
        int myPid = Process.myPid();
        report.putInt(RES_PROBE_PID, myPid);
        long procAgeMs = readProcessAgeMs();
        report.putLong(RES_PROC_AGE_MS, procAgeMs);

        // 1. 先向 system_server 登记本子进程 PID 的限时自检窗口，收到回执后再触碰任何无障碍/Settings API
        long armStart = SystemClock.elapsedRealtime();
        Bundle armReply = sendSyncCommand("hide_self_test_start:" + myPid + "|" + mode);
        long armMs = Math.max(0L, SystemClock.elapsedRealtime() - armStart);
        report.putLong(RES_ARM_MS, armMs);
        boolean armed = armReply != null && armReply.getBoolean("armed", false);
        report.putBoolean(RES_ARMED, armed);
        if (!armed) {
            if (armReply != null) {
                copyServerDiagFields(armReply, report);
            }
            report.putString(RES_ERROR, armReply == null
                    ? "未收到 system_server 模块回执（arm 等待 " + armMs + "ms 超时），请确认模块已激活且在本次开机加载"
                    : "system_server 拒绝启动自检（armed=false, pid=" + myPid + "）");
            return report;
        }

        // 2. 冷进程依次执行全部核心检测 API（穿透 AMS 与 ContentProvider$Transport.call）
        boolean amEnabled = false;
        boolean amTouchExploration = false;
        int enabledListCount = -1;
        String enabledListComponents = "";
        int spokenListCount = -1;
        int zeroFeedbackListCount = -1;
        int secureEnabledInt = -1;
        String secureServicesStr = "";
        try {
            AccessibilityManager am =
                    (AccessibilityManager) getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am != null) {
                amEnabled = am.isEnabled();
                amTouchExploration = am.isTouchExplorationEnabled();
                List<AccessibilityServiceInfo> enabledList = am.getEnabledAccessibilityServiceList(
                        AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
                enabledListCount = enabledList == null ? 0 : enabledList.size();
                enabledListComponents = formatServiceInfoComponents(enabledList);
                if (MODE_VISIBLE.equals(mode)) {
                    List<AccessibilityServiceInfo> spokenList = am.getEnabledAccessibilityServiceList(
                            AccessibilityServiceInfo.FEEDBACK_SPOKEN);
                    spokenListCount = spokenList == null ? 0 : spokenList.size();
                    List<AccessibilityServiceInfo> zeroList = am.getEnabledAccessibilityServiceList(0);
                    zeroFeedbackListCount = zeroList == null ? 0 : zeroList.size();
                }
            } else {
                appendReportError(report, "AccessibilityManager 为 null");
            }
        } catch (Throwable t) {
            appendReportError(report, "AccessibilityManager 查询异常: " + t);
        }

        try {
            secureEnabledInt = Settings.Secure.getInt(
                    getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, -1);
            String val = Settings.Secure.getString(
                    getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            secureServicesStr = val == null ? "" : val;
        } catch (Throwable t) {
            appendReportError(report, "Settings.Secure 查询异常: " + t);
        }

        report.putBoolean(RES_AM_ENABLED, amEnabled);
        report.putBoolean(RES_AM_TOUCH_EXPLORATION, amTouchExploration);
        report.putInt(RES_ENABLED_LIST_COUNT, enabledListCount);
        report.putString(RES_ENABLED_LIST_COMPONENTS, enabledListComponents);
        report.putInt(RES_SPOKEN_LIST_COUNT, spokenListCount);
        report.putInt(RES_ZERO_FEEDBACK_LIST_COUNT, zeroFeedbackListCount);
        report.putInt(RES_SECURE_ENABLED_INT, secureEnabledInt);
        report.putString(RES_SECURE_SERVICES_STR, secureServicesStr);

        // 3. 通知 system_server 立刻结束本 PID 自检，并收回服务端各 Hook 点的真实命中证明与全局统计
        long stopStart = SystemClock.elapsedRealtime();
        Bundle stopReply = sendSyncCommand("hide_self_test_stop:" + myPid);
        long stopMs = Math.max(0L, SystemClock.elapsedRealtime() - stopStart);
        boolean stopOk = stopReply != null;
        report.putBoolean(RES_STOP_OK, stopOk);
        report.putLong(RES_STOP_MS, stopMs);
        if (!stopOk) {
            appendReportError(report, "hide_self_test_stop 回执超时(" + stopMs
                    + "ms)，服务端命中计数未收回（已回退 arm 快照）");
        }
        Bundle diag = stopOk ? stopReply : armReply;
        if (diag != null) {
            copyServerDiagFields(diag, report);
        }
        android.util.Log.i("A11yHideProbe", "pid=" + myPid
                + " procAgeMs=" + procAgeMs
                + " armMs=" + armMs
                + " stopOk=" + stopOk
                + " stopMs=" + stopMs
                + " amEnabled=" + amEnabled
                + " enabledCount=" + enabledListCount
                + " secureInt=" + secureEnabledInt
                + " secureStrLen=" + (secureServicesStr == null ? 0 : secureServicesStr.length())
                + " pointHits={" + report.getString(RES_SELF_TEST_HITS, "") + "}");
        return report;
    }

    private static void copyServerDiagFields(Bundle src, Bundle dst) {
        dst.putString(RES_HOOKS, src.getString("hooks", ""));
        dst.putString(RES_MOUNT_ISSUES, src.getString("mount_issues", ""));
        dst.putString(RES_LAST_ERROR, src.getString("last_error", ""));
        dst.putString(RES_SELF_TEST_STATE, src.getString("self_test_state", ""));
        dst.putString(RES_SELF_TEST_TRACE, src.getString("self_test_trace", ""));
        dst.putBoolean(RES_PM_BOUND, src.getBoolean("pm_bound", false));
        dst.putString(RES_MODULE_ENABLED_CACHED, src.getString("module_enabled_cached", ""));
        dst.putString(RES_SERVER_FP, src.getString("server_fp", ""));
        dst.putString(RES_SERVER_VER, src.getString("server_ver", ""));
        dst.putInt(RES_HOT_RELOAD_COUNT, src.getInt("hot_reload_count", -1));
        dst.putString(RES_FRAMEWORK, src.getString("framework", ""));
        dst.putBoolean(RES_HIDE_ENABLED, src.getBoolean("hide_enabled", false));
        dst.putInt(RES_BLOCKED_COUNT, src.getInt("blocked_count", 0));
        dst.putInt(RES_SPOOF_COUNT, src.getInt("spoof_count", 0));
        dst.putString(RES_SPOOF_TARGET, src.getString("spoof_target", ""));
        dst.putString(RES_SPOOF_TARGET_LABEL, src.getString("spoof_target_label", ""));
        dst.putString(RES_VISIBLE_MODE, src.getString("visible_mode", ModuleConfig.VISIBLE_MODE_AUTO));
        dst.putString(RES_VISIBLE_EFFECTIVE_SERVICES, src.getString("visible_effective_services", ""));
        dst.putString(RES_VISIBLE_EFFECTIVE_LABELS, src.getString("visible_effective_labels", ""));
        dst.putString(RES_VISIBLE_RECOMMENDED_LABELS, src.getString("visible_recommended_labels", ""));
        dst.putInt(RES_VISIBLE_CONFIGURED_COUNT, src.getInt("visible_configured_count", 0));
        dst.putInt(RES_VISIBLE_MISSING_COUNT, src.getInt("visible_missing_count", 0));
        dst.putInt(RES_VISIBLE_FEEDBACK_MASK, src.getInt("visible_effective_feedback_mask", 0));
        dst.putBoolean(RES_VISIBLE_SNAPSHOT_READY, src.getBoolean("visible_snapshot_ready", false));
        dst.putLong(RES_QUERIES, src.getLong("queries", 0L));
        dst.putLong(RES_HITS, src.getLong("hits", 0L));
        dst.putString(RES_LAST_HIT, src.getString("last_hit", ""));
        dst.putString(RES_SELF_TEST_HITS, src.getString("self_test_hits", ""));
    }

    private static String formatServiceInfoComponents(List<AccessibilityServiceInfo> list) {
        if (list == null || list.isEmpty()) {
            return "";
        }
        java.util.List<String> comps = new java.util.ArrayList<>(list.size());
        for (AccessibilityServiceInfo info : list) {
            if (info == null) {
                continue;
            }
            ResolveInfo ri = info.getResolveInfo();
            ServiceInfo si = ri != null ? ri.serviceInfo : null;
            if (si != null && si.packageName != null && si.name != null) {
                String comp = ModuleConfig.normalizeServiceComponent(si.packageName + "/" + si.name);
                if (comp != null) {
                    comps.add(comp);
                }
            } else if (info.getId() != null) {
                String comp = ModuleConfig.normalizeServiceComponent(info.getId());
                if (comp != null) {
                    comps.add(comp);
                }
            }
        }
        return ModuleConfig.formatVisibleServices(comps);
    }

    private static void appendReportError(Bundle report, String msg) {
        if (report == null || msg == null || msg.isEmpty()) {
            return;
        }
        String prev = report.getString(RES_ERROR, "");
        report.putString(RES_ERROR, prev.isEmpty() ? msg : prev + " | " + msg);
    }

    private static long readProcessAgeMs() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                return Math.max(0L, SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime());
            } catch (Throwable ignored) {
            }
        }
        return -1L;
    }

    private Bundle sendSyncCommand(String payload) {
        final CountDownLatch latch = new CountDownLatch(1);
        final Bundle[] holder = new Bundle[1];
        ResultReceiver rr = new ResultReceiver(null) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                holder[0] = resultData;
                latch.countDown();
            }
        };
        if (!ModuleConfig.sendServiceCommandPayload(this, payload, rr)) {
            return null;
        }
        try {
            latch.await(IPC_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return holder[0];
    }

    @SuppressWarnings("deprecation")
    private static ResultReceiver extractReceiver(Intent intent) {
        try {
            return intent.getParcelableExtra(EXTRA_RECEIVER);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
