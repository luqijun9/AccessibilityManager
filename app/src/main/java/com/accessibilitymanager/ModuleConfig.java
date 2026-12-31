package com.accessibilitymanager;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.provider.Settings;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** LSPosed 自动恢复模块的配置通道（基于系统广播直达 system_server + Settings.Secure 单一真实数据源） */
public final class ModuleConfig {

    public static final String KEY_ENABLE = "a11y_module_enable";
    public static final String KEY_SERVICES = "a11y_module_services";
    public static final String KEY_DRY_RUN = "a11y_module_dry_run";
    public static final String KEY_SCAN = "a11y_module_scan";
    public static final String KEY_LOADED = "a11y_module_loaded";
    public static final String KEY_EVENTS = "a11y_module_events";
    public static final String KEY_DEBUG = "a11y_module_debug";
    public static final String KEY_DEBUG_KILL = "a11y_module_debug_kill";
    public static final String KEY_CMD_ACK = "a11y_module_cmd_ack";
    public static final String KEY_TOAST = "a11y_module_toast";
    /** 模块在 system_server 内采集的诊断快照（供无 DUMP/Root/Shizuku 权限时导出日志） */
    public static final String KEY_DUMP = "a11y_module_dump";

    // 系统广播通信管道（直达 system_server，零延迟、免 Root/免 Shizuku、永不断联）
    public static final String ACTION_SERVICE_CMD = "com.accessibilitymanager.action.SERVICE_CMD";
    public static final String PERMISSION_SEND_CMD = "com.accessibilitymanager.permission.SEND_MODULE_CMD";
    public static final String EXTRA_PAYLOAD = "payload";
    public static final String EXTRA_TIME = "time";
    public static final String EXTRA_RECEIVER = "receiver";
    public static final String BUNDLE_LINES = "lines";
    public static final String BUNDLE_SESSION = "session";
    public static final String BUNDLE_MAX_SEQ = "max_seq";
    public static final String BUNDLE_HAS_MORE = "has_more";
    public static final String BUNDLE_DUMP = "dump";

    private static final Object sLogLock = new Object();
    private static ContentObserver sLogObserver;
    private static Context sLogContext;
    private static volatile Handler sLogSyncHandler;
    private static volatile long sLastPullRequestAt = 0L;
    private static volatile int sPingAckBootCount = Integer.MIN_VALUE;

    private ModuleConfig() {
    }

    /** 模块会在本次开机加载后写 bootCount|version；若 ping 广播收到实时回执同样认定已加载 */
    public static boolean isModuleLoaded(Context context) {
        if (context == null) {
            return false;
        }
        try {
            int currentBoot = Settings.Global.getInt(
                    context.getContentResolver(), "boot_count", -1);
            if (sPingAckBootCount != Integer.MIN_VALUE && sPingAckBootCount == currentBoot) {
                return true;
            }
            String value = Settings.Secure.getString(
                    context.getContentResolver(), KEY_LOADED);
            return isLoadedValueValid(value, currentBoot);
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean isLoadedValueValid(String value, int currentBoot) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        try {
            int separator = value.indexOf('|');
            String bootValue = separator > 0 ? value.substring(0, separator) : value;
            int moduleBoot = Integer.parseInt(bootValue);
            // 部分 ROM 没有 boot_count，退化为“有心跳即加载”
            return currentBoot < 0 || moduleBoot == currentBoot;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 若当前心跳未对齐（如刚重启），向 system_server 模块发送轻量 ping 触发立即补写心跳与实时回执校验 */
    public static void requestModuleHeartbeat(Context context) {
        requestModuleHeartbeat(context, null);
    }

    public static void requestModuleHeartbeat(Context context, Runnable onVerified) {
        if (context == null || isModuleLoaded(context)) {
            return;
        }
        final Context appCtx = context.getApplicationContext();
        final String beforeAck = get(appCtx, KEY_CMD_ACK);
        sendServiceCommandPayload(appCtx, "ping");
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                String afterAck = get(appCtx, KEY_CMD_ACK);
                if (afterAck != null && !afterAck.isEmpty() && !afterAck.equals(beforeAck)) {
                    int currentBoot = Settings.Global.getInt(
                            appCtx.getContentResolver(), "boot_count", -1);
                    if (sPingAckBootCount != currentBoot) {
                        sPingAckBootCount = currentBoot;
                        LogUtil.log(appCtx, "[模块] 收到系统进程 ping 实时回执, bootCount=" + currentBoot);
                    }
                    if (onVerified != null) {
                        onVerified.run();
                    }
                } else if (isModuleLoaded(appCtx) && onVerified != null) {
                    onVerified.run();
                }
            } catch (Throwable ignored) {
            }
        }, 250L);
    }

    public static boolean setEnabled(Context context, boolean enabled) {
        put(context, KEY_ENABLE, enabled ? "1" : "0");
        return sendServiceCommandPayload(context, "enable_module:" + (enabled ? "1" : "0"));
    }

    public static boolean isRemoteModuleEnabled(Context context) {
        return "1".equals(get(context, KEY_ENABLE));
    }

    public static boolean setDryRun(Context context, boolean dryRun) {
        put(context, KEY_DRY_RUN, dryRun ? "1" : "0");
        return sendServiceCommandPayload(context, "dry_run:" + (dryRun ? "1" : "0"));
    }

    public static boolean isRemoteDryRun(Context context) {
        return "1".equals(get(context, KEY_DRY_RUN));
    }

    public static void syncDryRunIfChanged(Context context, boolean dryRun) {
        if (context == null) {
            return;
        }
        String desired = dryRun ? "1" : "0";
        if (desired.equals(get(context, KEY_DRY_RUN)) && isModuleLoaded(context)) {
            return;
        }
        setDryRun(context, dryRun);
    }

    public static boolean triggerScan(Context context) {
        boolean sent = sendServiceCommandPayload(context, "scan");
        if (!sent || !isModuleLoaded(context)) {
            // 仅在广播未发送或模块心跳未就绪时才写 Settings 兜底，避免双通道触发两次扫描
            put(context, KEY_SCAN, String.valueOf(System.currentTimeMillis()));
        }
        return sent;
    }

    public static boolean setDebugEnabled(Context context, boolean enabled) {
        put(context, KEY_DEBUG, enabled ? "1" : "0");
        return sendServiceCommandPayload(context, "debug:" + (enabled ? "1" : "0"));
    }

    public static boolean setToastEnabled(Context context, boolean enabled) {
        put(context, KEY_TOAST, enabled ? "1" : "0");
        return sendServiceCommandPayload(context, "toast:" + (enabled ? "1" : "0"));
    }

    public static void syncToastIfChanged(Context context, boolean enabled) {
        if (context == null) {
            return;
        }
        String desired = enabled ? "1" : "0";
        if (desired.equals(get(context, KEY_TOAST)) && isModuleLoaded(context)) {
            return;
        }
        setToastEnabled(context, enabled);
    }

    /** 让模块代为开启/关闭无障碍服务（方案 A：广播直达 system_server，无需 WRITE_SECURE_SETTINGS） */
    public static boolean sendServiceCommand(Context context, boolean enable, String component) {
        if (component == null || component.isEmpty()) {
            return false;
        }
        return sendServiceCommandPayload(context, (enable ? "enable:" : "disable:") + component);
    }

    public static boolean sendServiceCommandPayload(Context context, String payload) {
        return sendServiceCommandPayload(context, payload, null);
    }

    public static boolean sendServiceCommandPayload(Context context, String payload,
            ResultReceiver receiver) {
        if (context == null || payload == null || payload.isEmpty()) {
            return false;
        }
        try {
            Intent intent = new Intent(ACTION_SERVICE_CMD);
            intent.putExtra(EXTRA_PAYLOAD, payload);
            intent.putExtra(EXTRA_TIME, System.currentTimeMillis());
            if (receiver != null) {
                intent.putExtra(EXTRA_RECEIVER, receiver);
            }
            context.sendBroadcast(intent);
            return true;
        } catch (Throwable t) {
            LogUtil.log(context, "[模块] 发送广播指令失败: " + t);
            return false;
        }
    }

    /** 让模块杀掉目标组件所属应用的进程，模拟一次真实崩溃 */
    public static boolean triggerDebugKill(Context context, String component) {
        if (component == null || component.isEmpty()) {
            return false;
        }
        boolean sent = sendServiceCommandPayload(context, "debug_kill:" + component);
        if (!sent || !isModuleLoaded(context)) {
            // 仅在广播未发送或模块未加载时才写 KEY_DEBUG_KILL 兜底，避免双通道触发“连环双杀”
            put(context, KEY_DEBUG_KILL,
                    component + "#" + System.currentTimeMillis());
        }
        return sent;
    }

    /** 请求模块采集 system_server 诊断快照；阻塞等待，禁止在主线程调用 */
    public static String requestModuleDump(Context context, long timeoutMs) {
        if (context == null) {
            return null;
        }
        final Context app = context.getApplicationContext();
        String before = get(app, KEY_DUMP);
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] dumpHolder = new String[1];
        ResultReceiver receiver = new ResultReceiver(null) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                if (resultData != null) {
                    dumpHolder[0] = resultData.getString(BUNDLE_DUMP);
                }
                latch.countDown();
            }
        };
        if (!sendServiceCommandPayload(app, "dump_info", receiver)) {
            return null;
        }
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        try {
            if (latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                    && dumpHolder[0] != null && !dumpHolder[0].isEmpty()) {
                return dumpHolder[0];
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        while (SystemClock.elapsedRealtime() < deadline) {
            String value = get(app, KEY_DUMP);
            if (value != null && !value.isEmpty() && !value.equals(before)) {
                return value;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (dumpHolder[0] != null && !dumpHolder[0].isEmpty()) {
            return dumpHolder[0];
        }
        String value = get(app, KEY_DUMP);
        return value == null || value.isEmpty() ? null : value;
    }

    public static final String KEY_FIX_MODE = "a11y_module_fix_mode";
    public static final String KEY_FIX_DISABLED = "a11y_module_fix_disabled";
    public static final String KEY_IGNORE_SYSTEM = "a11y_module_ignore_system";
    public static final String KEY_PAUSE_IN_POWER_SAVE = "a11y_module_pause_power_save";
    public static final String KEY_ONE_KEY_SNAPSHOT = "a11y_module_one_key_snapshot";
    public static final String KEY_HIDE_ENABLE = "a11y_module_hide_enable";
    public static final String KEY_HIDE_PACKAGES = "a11y_module_hide_packages";
    public static final String KEY_HIDE_SPOOF_PACKAGES = "a11y_module_hide_spoof_packages";
    public static final String KEY_HIDE_VISIBLE_MODE = "a11y_module_hide_visible_mode";
    public static final String KEY_HIDE_VISIBLE_SERVICES = "a11y_module_hide_visible_services";

    public static final String VISIBLE_MODE_AUTO = "auto";
    public static final String VISIBLE_MODE_MANUAL = "manual";

    public static final String PREF_HIDE_ENABLE = "lsposed_hide_accessibility_enable";
    public static final String PREF_HIDE_PACKAGES = "lsposed_hide_accessibility_packages";
    public static final String PREF_HIDE_SPOOF_PACKAGES = "lsposed_hide_accessibility_spoof_packages";
    public static final String PREF_HIDE_VISIBLE_MODE = "lsposed_hide_visible_mode";
    public static final String PREF_HIDE_VISIBLE_SERVICES = "lsposed_hide_visible_services";
    /** 最近一次防无障碍检测自检的完整诊断快照，用于「分享日志」自动附带排障信息。 */
    public static final String PREF_LAST_HIDE_SELF_TEST_DIAG = "last_hide_self_test_diag";
    public static final String PREF_LAST_HIDE_SELF_TEST_TIME = "last_hide_self_test_time";
    public static final String PREF_LAST_HIDE_SELF_TEST_STATUS = "last_hide_self_test_status";
    private static final int MAX_SAVED_HIDE_SELF_TEST_DIAG_CHARS = 16 * 1024;

    private static volatile String sLastSyncedServices = null;

    public static boolean setFixMode(Context context, boolean fixMode, String disabledServices) {
        put(context, KEY_FIX_MODE, fixMode ? "1" : "0");
        put(context, KEY_FIX_DISABLED, disabledServices != null ? disabledServices : "");
        return sendServiceCommandPayload(context, "sync_fixmode:" + (fixMode ? "1" : "0") + "#"
                + (disabledServices != null ? disabledServices : ""));
    }

    public static boolean setIgnoreSystem(Context context, boolean ignoreSystem) {
        put(context, KEY_IGNORE_SYSTEM, ignoreSystem ? "1" : "0");
        return sendServiceCommandPayload(context, "sync_ignore_system:" + (ignoreSystem ? "1" : "0"));
    }

    public static boolean isIgnoreSystem(Context context) {
        String val = get(context, KEY_IGNORE_SYSTEM);
        return val == null || !"0".equals(val);
    }

    /** 同步“省电模式下暂停保活”开关到模块（默认关闭，仅明确为 "1" 时生效）。 */
    public static boolean setPauseInPowerSave(Context context, boolean enabled) {
        put(context, KEY_PAUSE_IN_POWER_SAVE, enabled ? "1" : "0");
        return sendServiceCommandPayload(context, "sync_pause_power_save:" + (enabled ? "1" : "0"));
    }

    public static boolean isPauseInPowerSave(Context context) {
        return "1".equals(get(context, KEY_PAUSE_IN_POWER_SAVE));
    }

    /** 原子同步防无障碍检测配置（总开关 + 隐藏全部服务名单，保留旧 3 参签名兼容）。 */
    public static boolean setHideConfig(Context context, boolean enabled, String packages) {
        return setHideConfig(context, enabled, packages,
                getHideSpoofPackages(context),
                getHideVisibleMode(context),
                getHideVisibleServices(context));
    }

    /** 原子同步防无障碍检测配置（保留 4 参签名兼容，保留现有可见服务选择）。 */
    public static boolean setHideConfig(Context context, boolean enabled,
            String hidePackages, String spoofPackages) {
        return setHideConfig(context, enabled, hidePackages, spoofPackages,
                getHideVisibleMode(context),
                getHideVisibleServices(context));
    }

    /**
     * 原子同步防无障碍检测完整配置（{@code sync_hide_v2} 协议）：
     * 总开关 + 隐藏全部服务应用名单 + 仅显示指定服务应用名单 + 可见服务模式（auto/manual）+ 手动可见服务列表。
     */
    public static boolean setHideConfig(Context context, boolean enabled,
            String hidePackages, String spoofPackages,
            String visibleMode, String visibleServices) {
        Set<String> hideSet = new LinkedHashSet<>(parseHidePackages(hidePackages));
        Set<String> spoofSet = new LinkedHashSet<>(parseHidePackages(spoofPackages));
        spoofSet.removeAll(hideSet);
        String normalizedHide = formatHidePackages(hideSet);
        String normalizedSpoof = formatHidePackages(spoofSet);
        String normalizedMode = normalizeVisibleMode(visibleMode);
        String normalizedServices = formatVisibleServices(parseVisibleServices(visibleServices));
        String enableVal = enabled ? "1" : "0";
        put(context, KEY_HIDE_ENABLE, enableVal);
        put(context, KEY_HIDE_PACKAGES, normalizedHide);
        put(context, KEY_HIDE_SPOOF_PACKAGES, normalizedSpoof);
        put(context, KEY_HIDE_VISIBLE_MODE, normalizedMode);
        put(context, KEY_HIDE_VISIBLE_SERVICES, normalizedServices);
        return sendServiceCommandPayload(context,
                "sync_hide_v2:" + enableVal
                        + "|" + normalizedHide
                        + "|" + normalizedSpoof
                        + "|" + normalizedMode
                        + "|" + normalizedServices);
    }

    public static boolean isHideEnabled(Context context) {
        return "1".equals(get(context, KEY_HIDE_ENABLE));
    }

    public static String getHidePackages(Context context) {
        String value = get(context, KEY_HIDE_PACKAGES);
        return value == null ? "" : value;
    }

    public static String getHideSpoofPackages(Context context) {
        String value = get(context, KEY_HIDE_SPOOF_PACKAGES);
        return value == null ? "" : value;
    }

    public static String getHideVisibleMode(Context context) {
        return normalizeVisibleMode(get(context, KEY_HIDE_VISIBLE_MODE));
    }

    public static String getHideVisibleServices(Context context) {
        String value = get(context, KEY_HIDE_VISIBLE_SERVICES);
        return value == null ? "" : value;
    }

    public static String normalizeVisibleMode(String raw) {
        return VISIBLE_MODE_MANUAL.equals(raw) ? VISIBLE_MODE_MANUAL : VISIBLE_MODE_AUTO;
    }

    /** 解析并规范化单个无障碍服务组件名为完整形式 {@code pkg/full.ClassName}（纯 Java，兼容 JVM 单测）。 */
    public static String normalizeServiceComponent(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty()) {
            return null;
        }
        int slash = value.indexOf('/');
        if (slash <= 0 || slash >= value.length() - 1) {
            return null;
        }
        String pkg = value.substring(0, slash).trim();
        String cls = value.substring(slash + 1).trim();
        if (pkg.isEmpty() || cls.isEmpty()) {
            return null;
        }
        if (cls.charAt(0) == '.') {
            cls = pkg + cls;
        }
        return pkg + "/" + cls;
    }

    /** 解析可见服务组件列表（展开短类名、去重保序）。 */
    public static List<String> parseVisibleServices(String raw) {
        List<String> result = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) {
            return result;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String token : raw.split("[:;,\\s]+")) {
            String normalized = normalizeServiceComponent(token);
            if (normalized != null && seen.add(normalized)) {
                result.add(normalized);
            }
        }
        return result;
    }

    /** 将可见服务组件集合规范化为完整组件名排序去重的冒号分隔字符串。 */
    public static String formatVisibleServices(java.util.Collection<String> components) {
        if (components == null || components.isEmpty()) {
            return "";
        }
        java.util.TreeSet<String> sorted = new java.util.TreeSet<>();
        for (String item : components) {
            String normalized = normalizeServiceComponent(item);
            if (normalized != null) {
                sorted.add(normalized);
            }
        }
        if (sorted.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String comp : sorted) {
            if (sb.length() > 0) {
                sb.append(':');
            }
            sb.append(comp);
        }
        return sb.toString();
    }

    /**
     * 客户端服务选择弹窗的推荐分级打分（与 {@code AccessibilityHideGuard.scoreSpoofReaderCandidate} 保持一致）：
     * &gt;= 500 归入“推荐系统服务”，1..499 归入“其他系统服务”，-1 归入“第三方服务”。
     */
    public static int scoreVisibleServiceCandidate(String pkg, String className,
            boolean isSystemApp, int feedbackType, boolean isAccessibilityTool) {
        if (pkg == null || pkg.isEmpty() || className == null || className.isEmpty()) {
            return -1;
        }
        if (BuildConfig.APPLICATION_ID.equals(pkg)) {
            return -1;
        }
        boolean knownGoogle = "com.google.android.marvin.talkback".equals(pkg);
        boolean knownSamsung = "com.samsung.android.accessibility.talkback".equals(pkg);
        if (!isSystemApp && !knownGoogle && !knownSamsung) {
            return -1;
        }
        String lowerPkg = pkg.toLowerCase(java.util.Locale.ROOT);
        String lowerCls = className.toLowerCase(java.util.Locale.ROOT);
        boolean hasSpoken = (feedbackType & 1) != 0;
        if (knownGoogle) {
            if (lowerCls.contains("selecttospeak")) {
                return 1000;
            }
            if (lowerCls.contains("talkback")) {
                return 900;
            }
            return hasSpoken ? 820 : 700;
        }
        if (lowerCls.contains("selecttospeak")) {
            return 880;
        }
        if (knownSamsung) {
            return hasSpoken ? 850 : 750;
        }
        if (hasSpoken && (lowerCls.contains("talkback")
                || lowerCls.contains("screenreader")
                || lowerCls.contains("speak")
                || lowerCls.contains("reader"))) {
            return 800;
        }
        if (hasSpoken) {
            return isAccessibilityTool ? 650 : 600;
        }
        if (isSystemApp && (lowerPkg.contains("breeno")
                || lowerPkg.contains("heytap.speechassist")
                || lowerPkg.contains("coloros.ocr")
                || lowerPkg.contains("coloros.directservice")
                || lowerPkg.contains("oplus.ai")
                || lowerPkg.contains("oplus.directservice")
                || lowerPkg.contains("oplus.smartsidebar")
                || lowerPkg.contains("miui.voiceassist")
                || lowerPkg.contains("xiaomi.aiasst")
                || lowerPkg.contains("vivo.agent")
                || lowerPkg.contains("huawei.vassistant")
                || lowerPkg.contains("hihonor.vassistant")
                || lowerCls.contains("breeno")
                || lowerCls.contains("speechassist")
                || lowerCls.contains("voiceassist")
                || lowerCls.contains("directservice")
                || lowerCls.contains("drag"))) {
            return 520;
        }
        if (isAccessibilityTool) {
            return 400;
        }
        return isSystemApp ? 200 : -1;
    }

    /**
     * 从另一份互斥名单中移除与本次选中集合冲突的包名，返回规范化后的剩余名单字符串。
     * 用于「完全隐藏」与「伪装系统读屏」两份名单的双向自动互斥。
     */
    public static String subtractHidePackages(String existingRaw,
            java.util.Collection<String> toRemove) {
        List<String> existing = parseHidePackages(existingRaw);
        if (existing.isEmpty()) {
            return "";
        }
        Set<String> remaining = new LinkedHashSet<>(existing);
        if (toRemove != null && !toRemove.isEmpty()) {
            for (String pkg : toRemove) {
                if (pkg != null) {
                    remaining.remove(pkg.trim());
                }
            }
        }
        return formatHidePackages(remaining);
    }

    /** 异步查询 system_server 内存中的防检测实时统计（零 Settings 写入），供设置页副标题展示。 */
    public static boolean requestHideStats(Context context, ResultReceiver receiver) {
        if (context == null || receiver == null) {
            return false;
        }
        return sendServiceCommandPayload(context, "hide_stats", receiver);
    }

    /** 解析隐藏无障碍目标包名列表（支持冒号/逗号/空白分隔，去重保序）。 */
    public static List<String> parseHidePackages(String raw) {
        List<String> result = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) {
            return result;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String token : raw.split("[:;,\\s]+")) {
            String trimmed = token == null ? "" : token.trim();
            if (!trimmed.isEmpty() && seen.add(trimmed)) {
                result.add(trimmed);
            }
        }
        return result;
    }

    /** 将隐藏无障碍目标包名集合规范化为排序去重的冒号分隔字符串。 */
    public static String formatHidePackages(java.util.Collection<String> packages) {
        if (packages == null || packages.isEmpty()) {
            return "";
        }
        java.util.TreeSet<String> sorted = new java.util.TreeSet<>();
        for (String pkg : packages) {
            if (pkg == null) {
                continue;
            }
            String trimmed = pkg.trim();
            if (!trimmed.isEmpty()) {
                sorted.add(trimmed);
            }
        }
        if (sorted.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String pkg : sorted) {
            if (sb.length() > 0) {
                sb.append(':');
            }
            sb.append(pkg);
        }
        return sb.toString();
    }

    public static int countHidePackages(String raw) {
        return parseHidePackages(raw).size();
    }

    /**
     * 持久化最近一次防无障碍检测自检的完整诊断文本，供「分享日志」与「上传日志」自动附带。
     *
     * <p>1. 解决的真实场景：用户遇到自检未通过时常直接到日志页点「分享日志」，而未点弹窗里的
     *    「复制诊断」；此前完整自检报告仅存于弹窗内存，导致分享出来的日志缺失客户端 4 项实测值、
     *    主进程对照基线、进程冷启动年龄、IPC 耗时与 Xposed 框架版本。
     * <p>2. 边界与兜底策略：限制最大保存长度（16KB）避免异常文本撑大 SharedPreferences；
     *    所有读写异常静默兜底，绝不影响自检弹窗展示。
     */
    public static void saveLastHideSelfTestDiag(Context context, String status, String diagText) {
        if (context == null || diagText == null || diagText.trim().isEmpty()) {
            return;
        }
        String sanitized = truncateSavedSelfTestDiag(diagText);
        String safeStatus = (status == null || status.trim().isEmpty()) ? "UNKNOWN" : status.trim();
        try {
            SharedPreferences sp = context.getApplicationContext()
                    .getSharedPreferences("data", Context.MODE_PRIVATE);
            sp.edit()
                    .putString(PREF_LAST_HIDE_SELF_TEST_STATUS, safeStatus)
                    .putLong(PREF_LAST_HIDE_SELF_TEST_TIME, System.currentTimeMillis())
                    .putString(PREF_LAST_HIDE_SELF_TEST_DIAG, sanitized)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    /** 读取最近一次防检测自检诊断并格式化为分享日志独立区块。 */
    public static String readLastHideSelfTestSection(Context context) {
        if (context == null) {
            return formatLastHideSelfTestSection(null, 0L, null);
        }
        try {
            SharedPreferences sp = context.getApplicationContext()
                    .getSharedPreferences("data", Context.MODE_PRIVATE);
            String status = sp.getString(PREF_LAST_HIDE_SELF_TEST_STATUS, "");
            long timeMs = sp.getLong(PREF_LAST_HIDE_SELF_TEST_TIME, 0L);
            String diag = sp.getString(PREF_LAST_HIDE_SELF_TEST_DIAG, "");
            return formatLastHideSelfTestSection(status, timeMs, diag);
        } catch (Throwable t) {
            return "读取最近一次自检诊断失败: " + t.getMessage() + "\n";
        }
    }

    static String truncateSavedSelfTestDiag(String diagText) {
        if (diagText == null) {
            return "";
        }
        if (diagText.length() <= MAX_SAVED_HIDE_SELF_TEST_DIAG_CHARS) {
            return diagText;
        }
        return diagText.substring(0, MAX_SAVED_HIDE_SELF_TEST_DIAG_CHARS) + "\n...[已截断]";
    }

    /** 将最近一次自检记录格式化为适合分享日志阅读的纯文本区块（纯逻辑，供 JVM 单测验证）。 */
    static String formatLastHideSelfTestSection(String status, long timeMs, String diagText) {
        if (diagText == null || diagText.trim().isEmpty()) {
            return "尚未执行过防无障碍检测自检\n";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("记录状态: ")
                .append(status == null || status.trim().isEmpty() ? "UNKNOWN" : status.trim());
        if (timeMs > 0L) {
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat(
                    "yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault());
            sb.append("  记录时间: ").append(sdf.format(new java.util.Date(timeMs)))
                    .append(" (").append(timeMs).append(')');
        }
        sb.append("\n\n").append(diagText.trim()).append('\n');
        return sb.toString();
    }

    private static final String LEGACY_OWN_ACCESSIBILITY_CLASS =
            "com.accessibilitymanager.MyAccessibilityService";
    private static final String LEGACY_OWN_ACCESSIBILITY_SHORT =
            ".MyAccessibilityService";
    private static final String[] LEGACY_SERVICE_LIST_PREF_KEYS = {
            "daemon",
            "top",
            "favorites",
            "fixmode_disabled_services",
            "whitelist_services"
    };
    private static final String[] LEGACY_OBSOLETE_PREF_KEYS = {
            "unlock_duplicate_date",
            "unlock_duplicate_count",
            "unlock_duplicate_detected",
            "unlock_duplicate_dialog_dismissed"
    };

    /**
     * 判断单个冒号分隔服务项是否为旧版管理器已移除的自身无障碍服务（纯逻辑，供 JVM 单测直接覆盖）。
     *
     * <p>1. 解决场景：旧版覆盖升级后，SP 与 {@code Settings.Secure} 中可能以短类名（{@code pkg/.MyAccessibilityService}）
     *    或完整类名（{@code pkg/com.accessibilitymanager.MyAccessibilityService}）残留自身服务条目。
     * <p>2. 边界保证：仅匹配 {@code ownPackageName} 包名下的 {@code MyAccessibilityService}，
     *    绝不误伤任何第三方应用或其他合法组件。
     */
    static boolean isRemovedOwnAccessibilityService(String serviceEntry, String ownPackageName) {
        if (serviceEntry == null || ownPackageName == null) {
            return false;
        }
        String entry = serviceEntry.trim();
        String ownPkg = ownPackageName.trim();
        if (entry.isEmpty() || ownPkg.isEmpty()) {
            return false;
        }
        int slash = entry.indexOf('/');
        if (slash <= 0 || slash >= entry.length() - 1) {
            return false;
        }
        String pkg = entry.substring(0, slash).trim();
        if (!ownPkg.equalsIgnoreCase(pkg)) {
            return false;
        }
        String cls = entry.substring(slash + 1).trim();
        if (cls.isEmpty()) {
            return false;
        }
        return LEGACY_OWN_ACCESSIBILITY_SHORT.equalsIgnoreCase(cls)
                || LEGACY_OWN_ACCESSIBILITY_CLASS.equalsIgnoreCase(cls)
                || (ownPkg + LEGACY_OWN_ACCESSIBILITY_SHORT).equalsIgnoreCase(cls);
    }

    /**
     * 从冒号分隔的服务列表中剔除旧版管理器已移除的自身无障碍服务，保留其余成员原有顺序与格式。
     *
     * <p>边界保证：若原串中不包含残留项，原样返回输入字符串，便于调用方通过引用/值比较跳过无意义写回。
     */
    static String stripRemovedOwnAccessibilityService(String colonSeparatedServices,
            String ownPackageName) {
        if (colonSeparatedServices == null || colonSeparatedServices.isEmpty()
                || ownPackageName == null || ownPackageName.trim().isEmpty()) {
            return colonSeparatedServices == null ? "" : colonSeparatedServices;
        }
        String[] parts = colonSeparatedServices.split(":");
        boolean removed = false;
        StringBuilder sb = new StringBuilder(colonSeparatedServices.length());
        for (String part : parts) {
            if (part == null || part.isEmpty()) {
                continue;
            }
            if (isRemovedOwnAccessibilityService(part, ownPackageName)) {
                removed = true;
                continue;
            }
            if (sb.length() > 0) {
                sb.append(':');
            }
            sb.append(part);
        }
        return removed ? sb.toString() : colonSeparatedServices;
    }

    /**
     * 清理旧版本覆盖升级后残留的管理器自身无障碍服务条目及已废弃偏好键。
     *
     * <p>1. 解决的真实场景：此前版本声明过 {@code MyAccessibilityService} 作为传统模式解锁检测兜底；
     *    移除该组件后，老用户的加锁列表（{@code daemon}）、置顶/收藏列表、系统已启用无障碍列表
     *    （{@code ENABLED_ACCESSIBILITY_SERVICES}）及 LSPosed 模块锁定配置中可能仍保留旧条目，
     *    导致守护服务或系统探针反复尝试校验不存在的组件。
     * <p>2. 前置假设与判断边界：
     *    - 仅当检测到确切残留项或废弃键时才执行写入，无残留时零写盘、零系统设置写入、零广播；
     *    - 仅剔除当前应用包名下的 {@code MyAccessibilityService}，不改动任何第三方服务项格式。
     * <p>3. 兜底补偿策略：
     *    - 若当前未授予 {@code WRITE_SECURE_SETTINGS} 权限，清理系统设置列表会静默跳过且不抛异常；
     *    - 若 {@code daemon} 发生变化且当前处于 LSPosed 模式，自动同步更新模块锁定列表，
     *      确保 {@code system_server} 侧同步移除无效目标。
     */
    public static boolean cleanupLegacyOwnAccessibilityService(Context context) {
        if (context == null) {
            return false;
        }
        String ownPkg = context.getPackageName();
        if (ownPkg == null || ownPkg.isEmpty()) {
            return false;
        }
        SharedPreferences sp = context.getSharedPreferences("data", Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = null;
        boolean daemonChanged = false;
        boolean anyChanged = false;

        for (String key : LEGACY_SERVICE_LIST_PREF_KEYS) {
            String raw = sp.getString(key, "");
            if (raw == null || raw.isEmpty()) {
                continue;
            }
            String cleaned = stripRemovedOwnAccessibilityService(raw, ownPkg);
            if (!cleaned.equals(raw)) {
                if (editor == null) {
                    editor = sp.edit();
                }
                editor.putString(key, cleaned);
                anyChanged = true;
                if ("daemon".equals(key)) {
                    daemonChanged = true;
                }
            }
        }
        for (String obsoleteKey : LEGACY_OBSOLETE_PREF_KEYS) {
            if (sp.contains(obsoleteKey)) {
                if (editor == null) {
                    editor = sp.edit();
                }
                editor.remove(obsoleteKey);
                anyChanged = true;
            }
        }
        if (editor != null) {
            editor.apply();
        }

        // 同步清理 Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES 中的旧残留（无权限时静默跳过）
        try {
            String enabledRaw = Settings.Secure.getString(
                    context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabledRaw != null && !enabledRaw.isEmpty()) {
                String enabledCleaned = stripRemovedOwnAccessibilityService(enabledRaw, ownPkg);
                if (!enabledCleaned.equals(enabledRaw)) {
                    boolean wrote = put(context,
                            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                            enabledCleaned);
                    if (wrote) {
                        anyChanged = true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        if (daemonChanged && sp.getBoolean("lsposed_mode", false)) {
            syncManagedServices(context,
                    sp.getString("daemon", ""),
                    sp.getString("whitelist_services", ""),
                    sp.getBoolean("whitelist_global_enable", false),
                    "升级清理已移除的自身无障碍服务");
        }
        return anyChanged;
    }

    /**
     * 统一同步开启 LSPosed 模块模式后的全量配置（供 MainActivity 与 SettingsActivity 共用）。
     *
     * <p>1. 解决的真实场景：此前 MainActivity 与 SettingsActivity 各自维护一套开启逻辑，
     *    MainActivity 路径曾漏同步 toast、pause_in_power_save、triggerScan 与 drainLogs，
     *    导致从首页模式弹窗进入模块模式后行为与从设置页开启不一致。
     * <p>2. 兜底策略：无论是否拥有 WRITE_SECURE_SETTINGS，均经由广播 + Settings 双通道下发，
     *    同时停止普通模式前台保活服务与定时唤醒。
     */
    public static boolean syncAllConfigsForLsposedMode(Context context, SharedPreferences sp,
            String reason) {
        if (context == null || sp == null) {
            return false;
        }
        boolean written = setEnabled(context, true);
        setDryRun(context, false);
        syncManagedServices(context,
                sp.getString("daemon", ""),
                sp.getString("whitelist_services", ""),
                sp.getBoolean("whitelist_global_enable", false),
                reason);
        setFixMode(context, sp.getBoolean("fixmode", false),
                sp.getString("fixmode_disabled_services", ""));
        setToastEnabled(context, sp.getBoolean("toast", true));
        setIgnoreSystem(context, sp.getBoolean("ignore_system_crash_trigger", true));
        setPauseInPowerSave(context, sp.getBoolean("pause_in_power_save", false));
        setHideConfig(context,
                sp.getBoolean(PREF_HIDE_ENABLE, false),
                sp.getString(PREF_HIDE_PACKAGES, ""),
                sp.getString(PREF_HIDE_SPOOF_PACKAGES, ""),
                sp.getString(PREF_HIDE_VISIBLE_MODE, VISIBLE_MODE_AUTO),
                sp.getString(PREF_HIDE_VISIBLE_SERVICES, ""));
        triggerScan(context);
        startLogSync(context);
        drainLogs(context);
        return written;
    }

    public static String getOneKeySnapshot(Context context) {
        String value = get(context, KEY_ONE_KEY_SNAPSHOT);
        return value == null ? "" : value;
    }

    public static boolean isOneKeyPaused(Context context) {
        return countSnapshotServices(getOneKeySnapshot(context)) > 0;
    }

    public static int getOneKeyPausedCount(Context context) {
        return countSnapshotServices(getOneKeySnapshot(context));
    }

    public static List<String> parseSnapshotList(String raw) {
        List<String> result = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) {
            return result;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String token : raw.split(":")) {
            String trimmed = token == null ? "" : token.trim();
            if (!trimmed.isEmpty() && seen.add(trimmed)) {
                result.add(trimmed);
            }
        }
        return result;
    }

    public static int countSnapshotServices(String raw) {
        return parseSnapshotList(raw).size();
    }

    public static boolean triggerOneKeyPause(Context context) {
        return sendServiceCommandPayload(context, "one_key_pause");
    }

    public static boolean triggerOneKeyResume(Context context) {
        return sendServiceCommandPayload(context, "one_key_resume");
    }

    public static void syncManagedServices(Context context, String daemon,
            String whitelist, boolean globalWhitelist) {
        syncManagedServices(context, daemon, whitelist, globalWhitelist, null);
    }

    public static void syncManagedServices(Context context, String daemon,
            String whitelist, boolean globalWhitelist, String reason) {
        String desired = buildManaged(daemon, whitelist, globalWhitelist);
        String existing = getManagedServices(context);
        boolean changed = !desired.equals(sLastSyncedServices) && !desired.equals(existing);
        sLastSyncedServices = desired;
        if (!changed && desired.equals(existing) && isModuleLoaded(context)) {
            return;
        }
        if (changed) {
            String reasonSuffix = (reason != null && !reason.isEmpty()) ? " (" + reason + ")" : "";
            LogUtil.log(context, "[模块] 下发锁定同步指令" + reasonSuffix + (desired.isEmpty() ? "" : ": " + desired));
        }
        // 方案 A：系统广播通道直达模块，确保无论是否拥有 WRITE_SECURE_SETTINGS 都能瞬间生效
        sendServiceCommandPayload(context, "sync_services:" + desired);
        put(context, KEY_SERVICES, desired);
    }

    public static String getManagedServices(Context context) {
        String value = get(context, KEY_SERVICES);
        return value == null ? "" : value;
    }

    public static boolean isServiceManaged(Context context, String component) {
        ComponentName target = ComponentName.unflattenFromString(component);
        if (target == null) {
            return false;
        }
        String list = getManagedServices(context);
        if (list.isEmpty()) {
            return false;
        }
        for (String raw : list.split(":")) {
            ComponentName item = ComponentName.unflattenFromString(raw);
            if (target.equals(item)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 监听模块的事件缓冲，把配置/检测/修复/失败事件写进管理器日志。
     * 只注册一次；模块进程被杀期间的事件会留在缓冲里，下次启动补读。
     */
    public static void startLogSync(Context context) {
        if (context == null) {
            return;
        }
        final Context app = context.getApplicationContext();
        sLogContext = app;
        if (sLogObserver != null) {
            drainLogs(app);
            return;
        }
        try {
            ContentObserver observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    onChange(selfChange, null);
                }

                @Override
                public void onChange(boolean selfChange, Uri uri) {
                    String keySegment = uri == null ? null : uri.getLastPathSegment();
                    if (!shouldDrainForSecureKey(keySegment)) {
                        return;
                    }
                    Context ctx = sLogContext;
                    if (ctx != null) {
                        drainLogsInternal(ctx, false);
                    }
                }
            };
            // 观察父 URI 并接收后代变化：部分 ROM 的 SettingsProvider 只通知父 URI
            app.getContentResolver().registerContentObserver(
                    Settings.Secure.CONTENT_URI, true, observer);
            sLogObserver = observer;
            // 先补读进程离线期间模块积压的历史事件，保证日志时间线严格递增
            drainLogs(app);
            android.util.Log.d("AccMgr", "[模块] 日志同步已启动");
        } catch (Throwable t) {
            drainLogs(app);
            LogUtil.log(app, "[模块] 日志同步注册失败: " + t);
        }
    }

    private static Handler getLogSyncHandler() {
        Handler handler = sLogSyncHandler;
        if (handler != null) {
            return handler;
        }
        synchronized (sLogLock) {
            if (sLogSyncHandler == null) {
                HandlerThread thread = new HandlerThread("AccMgrLogSync");
                thread.start();
                sLogSyncHandler = new Handler(thread.getLooper());
            }
            return sLogSyncHandler;
        }
    }

    static boolean hasUnconsumedGapInSecure(String rawSecure, String lastSession, long lastSeq) {
        if (rawSecure == null || rawSecure.isEmpty()) {
            return false;
        }
        for (String line : rawSecure.split("\n")) {
            String[] parts = line.split("\\|", 4);
            if (parts.length < 4) {
                continue;
            }
            long firstSeq;
            try {
                firstSeq = Long.parseLong(parts[1]);
            } catch (Throwable ignored) {
                continue;
            }
            if (lastSession == null || lastSession.isEmpty()) {
                return false;
            }
            if (!parts[0].equals(lastSession)) {
                return true;
            }
            return firstSeq > lastSeq + 1L;
        }
        return false;
    }

    /**
     * 过滤 Settings.Secure 全树监听回调的 URI 尾段，避免无关系统设置（如 a11y_module_cmd_ack）
     * 反复触发日志拉取。仅当尾段为空、父节点 "secure" 或事件键 {@link #KEY_EVENTS} 时才放行。
     */
    static boolean shouldDrainForSecureKey(String keySegment) {
        if (keySegment == null || keySegment.isEmpty()) {
            return true;
        }
        return "secure".equals(keySegment) || KEY_EVENTS.equals(keySegment);
    }

    /**
     * 判断本次是否需要向 system_server 发送 {@code pull_logs} Binder 拉取广播。
     *
     * <p>真实日志实证：ColorOS 诊断快照中 76%（131/172）、小米日志中 52%（523/1000）的底层轨迹
     * 均为无效 pull_logs/ack_logs。当观察器触发且 {@code KEY_EVENTS} 连续无缺口时，本地已消费完最新事件，
     * 无需再向 system_server 发广播空转。
     */
    static boolean shouldPullLogsViaBinder(boolean allowWhenNoGap, boolean hasGap,
            String rawSecure) {
        return hasGap || rawSecure == null || allowWhenNoGap;
    }

    /** 把模块缓冲中尚未写入管理器日志的事件补上（无缺口直读 + 按需 Binder 分批拉取） */
    public static void drainLogs(Context context) {
        drainLogsInternal(context, true);
    }

    private static void drainLogsInternal(Context context, boolean allowBinderWhenNoGap) {
        if (context == null) {
            return;
        }
        final Context app = context.getApplicationContext();
        String raw = null;
        boolean hasGap = false;
        String clientSession = "";
        long clientLastSeq = 0L;
        synchronized (sLogLock) {
            try {
                SharedPreferences prefs = app.getSharedPreferences("data", 0);
                clientSession = prefs.getString("module_log_session", "");
                clientLastSeq = prefs.getLong("module_log_seq", 0L);
                raw = Settings.Secure.getString(app.getContentResolver(), KEY_EVENTS);
                hasGap = hasUnconsumedGapInSecure(raw, clientSession, clientLastSeq);
                if (!hasGap && raw != null && !raw.isEmpty()) {
                    long[] synced = consumeEventLinesLocked(app, Arrays.asList(raw.split("\n")));
                    if (synced[0] > 0L) {
                        clientSession = prefs.getString("module_log_session", clientSession);
                        clientLastSeq = synced[1];
                        sendAckLogs(app, clientSession, clientLastSeq);
                    }
                }
            } catch (Throwable t) {
                LogUtil.log(app, "[模块] 日志解析失败: " + t);
            }
        }
        if (shouldPullLogsViaBinder(allowBinderWhenNoGap, hasGap, raw)) {
            pullLogsViaBinder(app, clientSession, clientLastSeq, hasGap ? raw : null);
        }
    }

    private static long[] consumeEventLinesLocked(Context app, List<String> lines) {
        if (app == null || lines == null || lines.isEmpty()) {
            return new long[] { 0L, 0L };
        }
        SharedPreferences prefs = app.getSharedPreferences("data", 0);
        String lastSession = prefs.getString("module_log_session", "");
        long lastSeq = prefs.getLong("module_log_seq", 0L);
        String session = lastSession;
        long maxSeq = lastSeq;
        long consumed = 0L;

        for (String line : lines) {
            if (line == null || line.isEmpty()) {
                continue;
            }
            String[] parts = line.split("\\|", 4);
            if (parts.length < 4) {
                continue;
            }
            long seq;
            long time;
            try {
                seq = Long.parseLong(parts[1]);
                time = Long.parseLong(parts[2]);
            } catch (Throwable t) {
                continue;
            }
            if (!parts[0].equals(session)) {
                session = parts[0];
                maxSeq = 0L;
            }
            if (seq <= maxSeq) {
                continue;
            }
            maxSeq = seq;
            consumed++;
            String message = parts[3];
            // 使用事件原始时间，避免“日志时间 + 模块时间”重复
            LogUtil.logAt(app, time, "[模块] " + message);
        }

        if (!session.equals(lastSession) || maxSeq != lastSeq) {
            prefs.edit()
                    .putString("module_log_session", session)
                    .putLong("module_log_seq", maxSeq)
                    .apply();
        }
        return new long[] { consumed, maxSeq };
    }

    private static void pullLogsViaBinder(final Context app, String clientSession,
            long clientLastSeq, final String fallbackRaw) {
        long now = SystemClock.elapsedRealtime();
        boolean forcePull = fallbackRaw != null && !fallbackRaw.isEmpty();
        if (!forcePull && now - sLastPullRequestAt < 150L) {
            return;
        }
        sLastPullRequestAt = now;

        final Handler syncHandler = getLogSyncHandler();
        final boolean[] receivedBinder = { false };
        final Runnable fallbackRunnable = !forcePull ? null : () -> {
            if (receivedBinder[0]) {
                return;
            }
            synchronized (sLogLock) {
                if (receivedBinder[0]) {
                    return;
                }
                long[] synced = consumeEventLinesLocked(app, Arrays.asList(fallbackRaw.split("\n")));
                if (synced[0] > 0L) {
                    SharedPreferences prefs = app.getSharedPreferences("data", 0);
                    sendAckLogs(app, prefs.getString("module_log_session", ""), synced[1]);
                }
            }
        };
        if (fallbackRunnable != null) {
            syncHandler.postDelayed(fallbackRunnable, 500L);
        }

        ResultReceiver receiver = new ResultReceiver(syncHandler) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                receivedBinder[0] = true;
                if (fallbackRunnable != null) {
                    syncHandler.removeCallbacks(fallbackRunnable);
                }
                if (resultData == null) {
                    return;
                }
                ArrayList<String> lines = resultData.getStringArrayList(BUNDLE_LINES);
                boolean hasMore = resultData.getBoolean(BUNDLE_HAS_MORE, false);
                String bundleSession = resultData.getString(BUNDLE_SESSION, "");
                long bundleMaxSeq = resultData.getLong(BUNDLE_MAX_SEQ, 0L);
                long consumedCount = 0L;
                long maxSeqAfter = 0L;
                String sessionAfter = bundleSession;
                synchronized (sLogLock) {
                    if (lines != null && !lines.isEmpty()) {
                        long[] synced = consumeEventLinesLocked(app, lines);
                        consumedCount = synced[0];
                        maxSeqAfter = synced[1];
                        SharedPreferences prefs = app.getSharedPreferences("data", 0);
                        sessionAfter = prefs.getString("module_log_session", bundleSession);
                    }
                }
                if (!hasMore) {
                    long ackSeq = Math.max(maxSeqAfter, bundleMaxSeq);
                    if ((consumedCount > 0L || (lines != null && !lines.isEmpty()))
                            && sessionAfter != null && !sessionAfter.isEmpty() && ackSeq > 0L) {
                        sendAckLogs(app, sessionAfter, ackSeq);
                    }
                }
            }
        };
        sendServiceCommandPayload(app,
                "pull_logs:" + (clientSession == null ? "" : clientSession) + "|" + clientLastSeq,
                receiver);
    }

    private static void sendAckLogs(Context app, String session, long maxSeq) {
        if (app == null || session == null || session.isEmpty() || maxSeq <= 0L) {
            return;
        }
        sendServiceCommandPayload(app, "ack_logs:" + session + "|" + maxSeq);
    }

    private static String buildManaged(String daemon, String whitelist,
            boolean globalWhitelist) {
        // 按应用局部关闭仅在普通模式下基于 Shizuku 运行，LSPosed 模式改由系统层防无障碍检测实现；
        // 因此不再把旧版 whitelist_services 混入模块锁定列表，避免 LSPosed 把白名单服务误当强制保活项。
        Set<String> services = new LinkedHashSet<>();
        addAll(services, daemon);
        StringBuilder result = new StringBuilder();
        for (String service : services) {
            if (result.length() > 0) {
                result.append(':');
            }
            result.append(service);
        }
        return result.toString();
    }

    private static void addAll(Set<String> services, String value) {
        if (value == null || value.isEmpty()) {
            return;
        }
        for (String service : value.split(":")) {
            if (!service.isEmpty()) {
                services.add(service);
            }
        }
    }

    private static String get(Context context, String key) {
        if (context == null) {
            return null;
        }
        try {
            return Settings.Secure.getString(context.getContentResolver(), key);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean put(Context context, String key, String value) {
        if (context == null) {
            return false;
        }
        try {
            return Settings.Secure.putString(context.getContentResolver(), key, value);
        } catch (Throwable ignored) {
            // 未授予 WRITE_SECURE_SETTINGS 时由广播通道通知 system_server 模块代写，无需报错刷屏
            return false;
        }
    }

    /** 弹出 LSPosed 模块未激活提示与引导对话框 */
    public static void showLsposedNotActivatedDialog(Context context, Runnable onFallbackToNormal) {
        if (context == null) return;
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(context)
                .setTitle("LSPosed 模块未激活")
                .setMessage("当前尚未检测到本模块在 LSPosed 中激活或生效。\n\n"
                        + "激活步骤：\n"
                        + "1. 打开【LSPosed 管理器】（如从系统通知栏或拨号盘暗码进入）\n"
                        + "2. 在模块列表中找到并勾选【无障碍管理器】\n"
                        + "3. 勾选作用域：系统框架 (Android 系统)\n"
                        + "4. 重启手机（或执行软重启）使模块生效\n\n"
                        + "激活生效后即可享受系统底层被动实时监听与 0 轮询保活。")
                .setPositiveButton("知道了", null);

        if (onFallbackToNormal != null) {
            builder.setNeutralButton("改用普通模式", (dialog, which) -> onFallbackToNormal.run());
        }
        builder.show();
    }

    /** 已开启 LSPosed 模式但重启后检测到模块未生效时的回退提示弹窗 */
    public static void showLsposedInactiveFallbackDialog(Context context, Runnable onSwitchToNormal) {
        if (context == null) return;
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(context)
                .setTitle("LSPosed 模块未生效")
                .setMessage("检测到当前已开启「LSPosed 模块模式」，但模块在本次开机中未加载生效（可能已在 LSPosed 中取消勾选或尚未重启生效）。\n\n"
                        + "当前所有加锁服务处于暂停守护状态，建议立即切回普通模式，或在 LSPosed 中重新勾选本模块并重启手机。")
                .setNegativeButton("暂不切换", null);
        if (onSwitchToNormal != null) {
            builder.setPositiveButton("切回普通模式", (dialog, which) -> onSwitchToNormal.run());
        }
        builder.show();
    }
}
