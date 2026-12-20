package com.accessibilitymanager;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.ResultReceiver;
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
 *    {@code system_server} 申请限时 5 秒自检，即可零缓存、零污染地穿透全部 4 个系统 Hook。
 * <p>2. 前置假设与边界：
 *    - {@link App#onCreate()} 会识别 {@code :hide_probe} 并立即返回，确保子进程启动时不提前初始化
 *      {@link AccessibilityManager} 或读取 {@code Settings.Secure}；
 *    - 每次执行完毕后通过 {@link ResultReceiver} 回传全部客户端实测值与服务端命中证明，
 *      随后延迟 150ms 退出自身进程，保证下次自检仍是全新冷进程。
 * <p>3. 兜底策略：若向 {@code system_server} 申请限时自检超时（模块未加载或未响应），
 *    立刻回传 {@code armed=false}，绝不卡死设置页弹窗。
 */
public class HideSelfTestService extends Service {

    public static final String EXTRA_RECEIVER = "receiver";
    public static final String EXTRA_TEST_HIDE_INSTALLED = "test_hide_installed";

    public static final String RES_ARMED = "armed";
    public static final String RES_PROBE_PID = "probe_pid";
    public static final String RES_AM_ENABLED = "am_enabled";
    public static final String RES_ENABLED_LIST_COUNT = "enabled_list_count";
    public static final String RES_INSTALLED_LIST_COUNT = "installed_list_count";
    public static final String RES_TEST_HIDE_INSTALLED = "test_hide_installed";
    public static final String RES_SECURE_ENABLED_INT = "secure_enabled_int";
    public static final String RES_SECURE_SERVICES_STR = "secure_services_str";
    public static final String RES_HOOKS = "hooks";
    public static final String RES_HIDE_ENABLED = "hide_enabled";
    public static final String RES_HIDE_INSTALLED = "hide_installed";
    public static final String RES_BLOCKED_COUNT = "blocked_count";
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
        final boolean testHideInstalled = intent != null
                && intent.getBooleanExtra(EXTRA_TEST_HIDE_INSTALLED, false);

        new Thread(() -> {
            Bundle report = runColdProbe(testHideInstalled);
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

    private Bundle runColdProbe(boolean testHideInstalled) {
        Bundle report = new Bundle();
        int myPid = Process.myPid();
        report.putInt(RES_PROBE_PID, myPid);
        report.putBoolean(RES_TEST_HIDE_INSTALLED, testHideInstalled);

        // 1. 先向 system_server 登记本子进程 PID 的限时自检窗口，收到回执后再触碰任何无障碍/Settings API
        Bundle armReply = sendSyncCommand(
                "hide_self_test_start:" + myPid + "|" + (testHideInstalled ? "1" : "0"));
        boolean armed = armReply != null && armReply.getBoolean("armed", false);
        report.putBoolean(RES_ARMED, armed);
        if (!armed) {
            report.putString(RES_ERROR, "未收到 system_server 模块回执，请确认模块已激活且在本次开机加载");
            return report;
        }

        // 2. 冷进程依次执行 5 项常见风控/检测 API（穿透 AMS 与 ContentProvider$Transport.call）
        boolean amEnabled = false;
        int enabledListCount = -1;
        int installedListCount = -1;
        int secureEnabledInt = -1;
        String secureServicesStr = "";
        try {
            AccessibilityManager am =
                    (AccessibilityManager) getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am != null) {
                amEnabled = am.isEnabled();
                List<AccessibilityServiceInfo> enabledList = am.getEnabledAccessibilityServiceList(
                        AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
                enabledListCount = enabledList == null ? 0 : enabledList.size();
                List<AccessibilityServiceInfo> installedList =
                        am.getInstalledAccessibilityServiceList();
                installedListCount = installedList == null ? 0 : installedList.size();
            }
        } catch (Throwable t) {
            report.putString(RES_ERROR, "AccessibilityManager 查询异常: " + t);
        }

        try {
            secureEnabledInt = Settings.Secure.getInt(
                    getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, -1);
            String val = Settings.Secure.getString(
                    getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            secureServicesStr = val == null ? "" : val;
        } catch (Throwable t) {
            String prev = report.getString(RES_ERROR, "");
            report.putString(RES_ERROR, (prev.isEmpty() ? "" : prev + "\n")
                    + "Settings.Secure 查询异常: " + t);
        }

        report.putBoolean(RES_AM_ENABLED, amEnabled);
        report.putInt(RES_ENABLED_LIST_COUNT, enabledListCount);
        report.putInt(RES_INSTALLED_LIST_COUNT, installedListCount);
        report.putInt(RES_SECURE_ENABLED_INT, secureEnabledInt);
        report.putString(RES_SECURE_SERVICES_STR, secureServicesStr);

        // 3. 通知 system_server 立刻结束本 PID 自检，并收回服务端各 Hook 点的真实命中证明与全局统计
        Bundle stopReply = sendSyncCommand("hide_self_test_stop:" + myPid);
        Bundle diag = stopReply != null ? stopReply : armReply;
        if (diag != null) {
            report.putString(RES_HOOKS, diag.getString("hooks", ""));
            report.putBoolean(RES_HIDE_ENABLED, diag.getBoolean("hide_enabled", false));
            report.putBoolean(RES_HIDE_INSTALLED, diag.getBoolean("hide_installed", false));
            report.putInt(RES_BLOCKED_COUNT, diag.getInt("blocked_count", 0));
            report.putLong(RES_QUERIES, diag.getLong("queries", 0L));
            report.putLong(RES_HITS, diag.getLong("hits", 0L));
            report.putString(RES_LAST_HIT, diag.getString("last_hit", ""));
            report.putString(RES_SELF_TEST_HITS, diag.getString("self_test_hits", ""));
        }
        android.util.Log.i("A11yHideProbe", "pid=" + myPid
                + " amEnabled=" + amEnabled
                + " enabledCount=" + enabledListCount
                + " installedCount=" + installedListCount
                + " secureInt=" + secureEnabledInt
                + " secureStrLen=" + (secureServicesStr == null ? 0 : secureServicesStr.length())
                + " pointHits={" + report.getString(RES_SELF_TEST_HITS, "") + "}");
        return report;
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
