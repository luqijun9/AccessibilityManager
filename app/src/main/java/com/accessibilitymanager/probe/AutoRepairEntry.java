package com.accessibilitymanager.probe;

import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.os.PowerManager;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.KeyEvent;

import com.accessibilitymanager.BuildConfig;

import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * 无障碍服务崩溃自动恢复模块（基于 Modern Xposed API 102，运行在 system_server 内）。
 *
 * <p>职责边界：本类仅保留 Xposed 生命周期入口、Hook 挂载、热重载跨代接管、
 * 系统广播/ContentObserver 胶水与命令路由；状态机调度、AMS 探测、配置缓存、事件缓冲分别
 * 由 {@link PackageRepairCoordinator}、{@link AmsInspector}、{@link ModuleConfigStore}
 * 与 {@link EventLogBuffer} 承担。
 */
public class AutoRepairEntry extends XposedModule {

    static final String TAG = "A11yRepair";
    private static final String CONNECTION_CLASS =
            "com.android.server.accessibility.AccessibilityServiceConnection";
    static final String HOOK_ID_BINDER_DIED = "a11y_repair_binder_died";
    static final String HOOK_ID_INIT_SERVICE = "a11y_repair_init_service";
    static final String HOOK_ID_BIND_LOCKED = "a11y_repair_bind_locked";
    static final String HOOK_ID_UNBIND_LOCKED = "a11y_repair_unbind_locked";
    static final String HOOK_ID_REDIRECT_SETTINGS = "a11y_repair_settings_redirect";
    static final String HOOK_ID_ON_KEY_EVENT = "a11y_repair_on_key_event";
    static final String HOOK_ID_KEY_RESULT = "a11y_repair_key_result";
    static final String HOOK_ID_KEY_TIMEOUT = "a11y_repair_key_timeout";
    private static final String KEY_EVENT_DISPATCHER_CLASS =
            "com.android.server.accessibility.KeyEventDispatcher";

    // ── 系统无障碍设置跳转拦截 ────────────────────────────────────────
    /**
     * 主挂载点：ActivityStarter.execute() 是所有启动请求真正的执行入口。
     *
     * <p>为什么不用 ActivityStartController.obtainStarter(Intent, reason)：
     * 该方法体极小（仅 new ActivityStarter + setIntent），在 system_server 的 AOT 编译中
     * 极易被内联进调用方；真机验证（ColorOS 15 / Android 15）里 obtainStarter 钩子
     * 挂载成功但从不触发。execute() 方法体大且历史上被其它 Xposed 模块稳定 Hook，更可靠。
     */
    private static final String ACTIVITY_STARTER_CLASS = "com.android.server.wm.ActivityStarter";
    private static final String ACTIVITY_START_CONTROLLER_CLASS =
            "com.android.server.wm.ActivityStartController";
    /** 兜底挂载点：部分 OEM 改写 ActivityStartController 时，退回 ATMS 的 startActivityAsUser 重载。 */
    private static final String ACTIVITY_TASK_MANAGER_CLASS =
            "com.android.server.wm.ActivityTaskManagerService";
    static final String MANAGER_PACKAGE = BuildConfig.APPLICATION_ID;
    static final String MANAGER_MAIN_ACTIVITY = "com.accessibilitymanager.MainActivity";
    /** 当前运行代编译期的 system_server 探针指纹（由 app/build.gradle 对 probe/ 与 META-INF/xposed/ 哈希生成）。 */
    static final String PROBE_FINGERPRINT = BuildConfig.PROBE_FINGERPRINT;
    /** AndroidManifest.xml 中写入的新版探针指纹 meta-data 键名，用于 onHotReloading 比对。 */
    static final String META_PROBE_FINGERPRINT = "com.accessibilitymanager.probe_fingerprint";
    /** 管理器可用性缓存的刷新间隔：拦截热路径只读内存，避免在 ATMS Binder 线程同步查询包状态。 */
    private static final long MANAGER_CHECK_TTL_MS = 60_000L;
    /** ActivityStarter.execute() 的 START_SUCCESS 返回值（ActivityManager.START_SUCCESS 未暴露在公开 SDK）。 */
    private static final int ACTIVITY_START_SUCCESS = 0;

    // 热重载跨代状态键（仅使用 JDK/Android 标准类型，跨 ClassLoader 安全传递）
    static final String STATE_CONTEXT = "context";
    static final String STATE_CLASS_LOADER = "class_loader";
    private static final String STATE_HOT_RELOAD_COUNT = "hot_reload_count";

    // 配置项（Settings.Secure，由管理器写入）
    static final String KEY_ENABLE = "a11y_module_enable";
    static final String KEY_SERVICES = "a11y_module_services";
    static final String KEY_DRY_RUN = "a11y_module_dry_run";
    static final String KEY_SCAN = "a11y_module_scan";
    static final String KEY_DEBUG = "a11y_module_debug";
    static final String KEY_DEBUG_KILL = "a11y_module_debug_kill";
    /** ADB 调试命令通道（受 a11y_module_debug=1 与命令白名单双重约束）。 */
    static final String KEY_DEBUG_CMD = "a11y_module_debug_cmd";
    /**
     * 实验开关：暂停“主动解绑重复连接”，只保留只读诊断。
     */
    static final String KEY_DEBUG_PAUSE_UNBIND = "a11y_module_debug_pause_unbind";
    static final String KEY_FIX_MODE = "a11y_module_fix_mode";
    static final String KEY_FIX_DISABLED = "a11y_module_fix_disabled";
    static final String KEY_IGNORE_SYSTEM = "a11y_module_ignore_system";
    static final String KEY_PAUSE_IN_POWER_SAVE = "a11y_module_pause_power_save";
    static final String KEY_ONE_KEY_SNAPSHOT = "a11y_module_one_key_snapshot";
    static final String KEY_HIDE_ENABLE = "a11y_module_hide_enable";
    static final String KEY_HIDE_PACKAGES = "a11y_module_hide_packages";
    static final String KEY_HIDE_SPOOF_PACKAGES = "a11y_module_hide_spoof_packages";
    static final String KEY_HIDE_VISIBLE_MODE = "a11y_module_hide_visible_mode";
    static final String KEY_HIDE_VISIBLE_SERVICES = "a11y_module_hide_visible_services";
    static final String KEY_CMD_ACK = "a11y_module_cmd_ack";
    static final String KEY_TOAST = "a11y_module_toast";
    static final String KEY_LOADED = "a11y_module_loaded";
    static final String KEY_EVENTS = "a11y_module_events";
    static final String KEY_DUMP = "a11y_module_dump";

    static final int EVENT_LIMIT = EventLogBuffer.EVENT_LIMIT;
    static final int SECURE_MAX_CHARS = EventLogBuffer.SECURE_MAX_CHARS;
    static final int PULL_BATCH_LINES = EventLogBuffer.PULL_BATCH_LINES;
    static final int PULL_BATCH_MAX_CHARS = EventLogBuffer.PULL_BATCH_MAX_CHARS;

    static final String SETTING_ENABLED = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES;
    static final String SETTING_ACCESSIBILITY_ENABLED = Settings.Secure.ACCESSIBILITY_ENABLED;
    static final String SETTING_BOOT_COUNT = "boot_count";
    static final String SETTING_LOW_POWER = "low_power";

    // 方案 A：系统广播通信管道（直达 system_server，免 Root/免 Shizuku、零延迟）
    public static final String ACTION_SERVICE_CMD =
            "com.accessibilitymanager.action.SERVICE_CMD";
    public static final String PERMISSION_SEND_CMD =
            "com.accessibilitymanager.permission.SEND_MODULE_CMD";
    public static final String EXTRA_PAYLOAD = "payload";
    public static final String EXTRA_RECEIVER = "receiver";
    public static final String BUNDLE_LINES = "lines";
    public static final String BUNDLE_SESSION = "session";
    public static final String BUNDLE_MAX_SEQ = "max_seq";
    public static final String BUNDLE_HAS_MORE = "has_more";
    public static final String BUNDLE_DUMP = "dump";

    /** 同一崩溃/初始化事件去重窗口（1.5s）。 */
    private static final long DEDUPE_MS = 1500L;
    /** 关开修复时“移除启用项 → 重新加入”之间的等待（500ms）。 */
    static final long TOGGLE_OFF_MS = 500L;
    /** 热重载后状态机重新对账延迟（1.5s）。 */
    private static final long SCAN_CONFIG_DELAY_MS = 1500L;
    /** 补回写入的最小合并间隔（250ms）。 */
    static final long CLOSE_MIN_INTERVAL_MS = 250L;

    static final long BOOT_GRACE_MS = RepairPolicy.BOOT_GRACE_MS;
    static final long BOOT_FIRST_CONNECT_WINDOW_MS = RepairPolicy.BOOT_FIRST_CONNECT_WINDOW_MS;
    static final long BOOT_WAVE_GRACE_MS = RepairPolicy.BOOT_WAVE_GRACE_MS;
    static final long PACKAGE_KILL_COOLDOWN_MS = RepairPolicy.PACKAGE_KILL_COOLDOWN_MS;

    static final int MAX_INIT_RETRY = 15;
    private static final long INIT_RETRY_DELAY_MS = 5000L;
    static final int MAX_HEARTBEAT_ATTEMPTS = 8;
    private static final long HEARTBEAT_RETRY_DELAY_MS = 5000L;
    private static final long HOT_RELOAD_JOIN_TIMEOUT_MS = 500L;

    private static volatile AutoRepairEntry sModuleInstance;
    private static volatile HandlerThread sHandlerThread;
    private static volatile Handler sHandler;
    private static boolean sInstalled;
    /** 核心保活钩子（binderDied + initializeService）是否已完整挂载。 */
    private static volatile boolean sCoreHooksMounted;
    /**
     * 当前运行代是否已进入热重载退休态。
     *
     * <p>1. 解决的真实场景与并发边界：在 {@code onHotReloading()} 停止旧代 {@code HandlerThread}
     *    与清空状态后、到新代调用旧句柄 {@code unhook()} 之前的微秒级窗口内，或极端框架未能及时卸载旧句柄时，
     *    系统线程仍可能回调旧代钩子。
     * <p>2. 兜底策略：一旦置为 {@code true}，旧代所有系统热路径回调立刻纯透传放行，绝不再消费状态
     *    或同步触发 {@code startActivity}。
     */
    private static volatile boolean sRetired;
    private static volatile String sProcessName;
    private static volatile boolean sIsSystemServer;
    private static volatile int sHotReloadCount;
    private static volatile long sLastHotReloadAt;
    private static volatile ContentObserver sObserver;
    private static int sObserverAttempts;
    private static boolean sScanPending;
    private static boolean sHeartbeatRetryPending;
    private static volatile BroadcastReceiver sCommandReceiver;
    private static volatile BroadcastReceiver sPowerSaveReceiver;
    private static boolean sPowerSaveInitialized;
    private static int sContextRetryCount;
    private static final HeartbeatTracker sHeartbeatTracker =
            new HeartbeatTracker(MAX_HEARTBEAT_ATTEMPTS);

    /**
     * 管理器是否可启动（未被卸载/冻结）的最近一次检查结果。
     *
     * <p>默认乐观：模块能在 system_server 内运行，说明管理器 APK 至少安装过；
     * 只有异步检查明确返回“未安装/已冻结”后才放行原始系统页面，
     * 避免把用户导向不存在的界面。
     */
    private static volatile boolean sManagerLaunchable = true;
    private static volatile long sManagerCheckedAt;
    private static final Set<String> sMountedHookIds = new LinkedHashSet<>();
    private static final Map<String, Executable> sMountedHooksById = new LinkedHashMap<>();
    private static volatile String sMountedRedirectHooks = "";
    private static volatile Field sStarterRequestField;
    private static volatile Field sRequestIntentField;
    private static volatile Field sRequestUserIdField;

    // 仅在 sHandler 线程读写的轻量事件去重与调试强杀状态
    private static final AtomicLong sConnEventSeq = new AtomicLong();
    private static final Map<String, Long> sLastDied = new HashMap<>();
    private static final Map<String, InitEventRecord> sLastInit = new HashMap<>();
    private static String sLastDebugKillPkg;
    private static long sLastDebugKillAt;
    private static String sLastDebugCmdValue;

    /** 记录最近一次 initializeService 的连接对象与成败结果，供成败/换连接区分去重。 */
    private static final class InitEventRecord {
        final long at;
        final boolean success;
        final Object connection;

        InitEventRecord(long at, boolean success, Object connection) {
            this.at = at;
            this.success = success;
            this.connection = connection;
        }
    }

    public AutoRepairEntry() {
        sModuleInstance = this;
    }

    static XposedModule getModuleInstance() {
        return sModuleInstance;
    }

    static int getHotReloadCount() {
        return sHotReloadCount;
    }

    static long getLastHotReloadAt() {
        return sLastHotReloadAt;
    }

    static String getMountedRedirectHooks() {
        return sMountedRedirectHooks;
    }

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        sModuleInstance = this;
        sRetired = false;
        sProcessName = param.getProcessName();
        sIsSystemServer = param.isSystemServer();
        EventLogBuffer.log("Modern API " + safeApiVersion() + " loaded in " + sProcessName
                + " (isSystemServer=" + sIsSystemServer + ")");
    }

    private int safeApiVersion() {
        try {
            return getApiVersion();
        } catch (Throwable ignored) {
            return 102;
        }
    }

    /**
     * 向防无障碍检测自检回执附加 {@code system_server} 运行代身份信息。
     *
     * <p>1. 解决场景：用户升级 APK 后若未重启且未触发热重载，设置页与 {@code system_server}
     *    实际运行着不同版本的探针代码；附带服务端指纹、版本、框架信息与热重载代数后，
     *    复制一次诊断即可立即发现版本错配。
     * <p>2. 兜底策略：所有框架属性查询独立捕获异常，绝不因 ROM/框架差异阻塞自检回执发送。
     */
    private static void appendServerIdentityToSelfTestBundle(Bundle b) {
        if (b == null) {
            return;
        }
        b.putString("server_fp", PROBE_FINGERPRINT);
        b.putString("server_ver", BuildConfig.VERSION_NAME + "(" + BuildConfig.VERSION_CODE + ")");
        b.putInt("hot_reload_count", sHotReloadCount);
        b.putString("framework", safeFrameworkSummary());
    }

    static String safeFrameworkSummary() {
        AutoRepairEntry mod = sModuleInstance;
        if (mod == null) {
            return "<unknown>";
        }
        String name = "";
        String ver = "";
        int api = 102;
        try {
            name = mod.getFrameworkName();
        } catch (Throwable ignored) {
        }
        try {
            ver = mod.getFrameworkVersion();
        } catch (Throwable ignored) {
        }
        try {
            api = mod.getApiVersion();
        } catch (Throwable ignored) {
        }
        StringBuilder sb = new StringBuilder();
        if (name != null && !name.isEmpty()) {
            sb.append(name);
        } else {
            sb.append("Xposed");
        }
        if (ver != null && !ver.isEmpty()) {
            sb.append(' ').append(ver);
        }
        sb.append(" (API ").append(api).append(')');
        return sb.toString();
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        sIsSystemServer = true;
        initAndInstall(param.getClassLoader(), false);
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if ("android".equals(param.getPackageName()) || "system".equals(param.getPackageName())) {
            sIsSystemServer = true;
            initAndInstall(param.getClassLoader(), false);
        }
    }

    /**
     * 热重载准备阶段（运行在旧代实例中）：
     * 1. 等待旧代 HandlerThread 安全退出后再序列化跨代状态，消除快照期间的并发竞态；
     * 2. 注销旧代 ContentObserver 与 BroadcastReceiver；
     * 3. 封装纯 JDK/Android 框架类型 Map 传递给新代实例。
     */
    @Override
    public synchronized boolean onHotReloading(XposedModuleInterface.HotReloadingParam param) {
        if (!sIsSystemServer
                && sProcessName != null
                && !"system".equals(sProcessName)
                && !"android".equals(sProcessName)
                && !"system_server".equals(sProcessName)) {
            EventLogBuffer.log("skipping hot reload in non-system process: " + sProcessName);
            return false;
        }
        // 1. 解决的真实场景与 LSPosed/ART 行为：开启 autoHotReload=true 时，每次覆盖安装 APK 都会
        //    把整包 Dex（Debug 包约 10.5MB）以 InMemoryDexClassLoader 映射进 system_server 的
        //    [anon:dalvik-DEX data]，旧代匿名 Dex 难以卸载导致内存随热重载次数持续累加。
        // 2. 前置假设与判断边界：通过 PackageManager 读取刚安装完成的新 APK meta-data 指纹，
        //    仅当指纹完全一致且当前运行代核心保活 Hook 完整挂载（sCoreHooksMounted && mounted > 0）时，
        //    才跳过热重载；若当前代处于 0 挂载或核心 Hook 缺失的降级态，必须放行同指纹热重载以便自愈。
        // 3. 兜底补偿策略：若指纹读取失败/为空、指纹不一致或当前代不健康，一律放行热重载。
        String installedFingerprint = readInstalledProbeFingerprint();
        if (!RepairPolicy.shouldAllowHotReload(
                PROBE_FINGERPRINT, installedFingerprint, sCoreHooksMounted, sMountedHookIds.size())) {
            EventLogBuffer.log("[配置] 跳过热重载：system_server 探针指纹未变更且运行态健康 (fp="
                    + PROBE_FINGERPRINT + ", hooks=" + sMountedHookIds.size() + ")");
            return false;
        }
        EventLogBuffer.log("onHotReloading in "
                + (sProcessName != null ? sProcessName : "system_server")
                + " (connections=" + AmsInspector.connectionCount()
                + ", hotReloadCount=" + sHotReloadCount
                + ", coreMounted=" + sCoreHooksMounted
                + ", hooks=" + sMountedHookIds.size()
                + ", fp=" + PROBE_FINGERPRINT + " -> " + installedFingerprint + ")");

        // 0. 先标记退休态，确保停止旧代 HandlerThread 期间系统线程命中的任何旧钩子一律纯透传
        sRetired = true;

        // 1. 先刷新事件缓冲并停止旧代线程与系统监听器，确保快照时不存在并发写入
        EventLogBuffer.flushEventsNow();
        stopActiveResourcesForHotReload();

        // 2. 保存跨 ClassLoader 安全的状态快照
        try {
            Map<String, Object> state = new HashMap<>();
            state.put(STATE_HOT_RELOAD_COUNT, sHotReloadCount);
            ModuleConfigStore.saveHotReloadState(state);
            AmsInspector.saveHotReloadState(state);
            PackageRepairCoordinator.saveHotReloadState(state);
            EventLogBuffer.saveHotReloadState(state);
            AccessibilityHideGuard.saveHotReloadState(state);
            param.setSavedInstanceState(state);
        } catch (Throwable t) {
            EventLogBuffer.log("onHotReloading state save failed: " + t);
        }

        // 3. 清理旧代内存引用
        clearInMemoryStateForHotReload();
        return true;
    }

    /**
     * 热重载完成阶段（运行在新代实例中）：
     * 恢复上一代连接、状态与事件缓冲，原子替换 Hook 并清理全部未由新代接管的退休旧代句柄。
     */
    @Override
    public synchronized void onHotReloaded(XposedModuleInterface.HotReloadedParam param) {
        sModuleInstance = this;
        sRetired = false;
        sProcessName = param.getProcessName();
        sIsSystemServer = param.isSystemServer();
        int oldHookCount = param.getOldHookHandles() != null
                ? param.getOldHookHandles().size() : 0;

        restoreStateFromHotReload(param.getSavedInstanceState());
        sHotReloadCount++;
        sLastHotReloadAt = System.currentTimeMillis();

        StringBuilder loaderDiag = new StringBuilder();
        ClassLoader targetLoader = resolveHotReloadClassLoader(param, loaderDiag);
        sInstalled = false;
        InstallResult installResult = initAndInstall(targetLoader, true);

        int newHookCount = installResult.mountedCount;
        // 无论新代挂载了多少 Hook（哪怕是 0），都必须清理未由新代以相同 (id, Executable) 接管的退休旧代句柄：
        // 旧代在 onHotReloading() 中已停止 HandlerThread 并清空内存态，保留退休旧句柄非但无法恢复保活/防检测，
        // 还会留下僵尸回调继续拦截系统线程。
        List<String> unhooked = unhookStaleHandles(
                param != null ? param.getOldHookHandles() : null, sMountedHooksById);
        String unhookedSummary = joinStrings(unhooked);
        if (!unhooked.isEmpty()) {
            EventLogBuffer.log("hot reload unhooked stale handles: " + unhookedSummary);
        }

        if (newHookCount == 0 || !installResult.coreMounted) {
            EventLogBuffer.event("警告",
                    "热重载未能完整挂载核心 Hook (新挂载=" + newHookCount
                            + "/旧代" + oldHookCount
                            + ", coreMounted=" + installResult.coreMounted
                            + ", 已清理退休旧句柄=" + unhooked.size()
                            + ", reason=" + installResult.failureReason
                            + ")，允许再次覆盖安装尝试自愈或重启恢复",
                    "action=hot_reload_mount_failed count=" + sHotReloadCount
                            + " inheritedConns=" + AmsInspector.connectionCount()
                            + " oldHooks=" + oldHookCount
                            + " newHooks=" + newHookCount
                            + " coreMounted=" + installResult.coreMounted
                            + " unhooked=" + unhooked.size()
                            + " loader=" + targetLoader
                            + (loaderDiag.length() > 0 ? " loaderDiag=[" + loaderDiag + "]" : "")
                            + (installResult.failureReason.isEmpty()
                                    ? "" : " reason=" + installResult.failureReason));
            return;
        }

        EventLogBuffer.event("配置",
                "模块已热重载生效 (第" + sHotReloadCount + "次, 继承连接="
                        + AmsInspector.connectionCount() + ", 新挂载Hook=" + newHookCount
                        + "/旧代" + oldHookCount
                        + (unhooked.isEmpty() ? "" : ", 卸载残留Hook=" + unhooked.size()) + ")",
                "action=hot_reloaded count=" + sHotReloadCount
                        + " inheritedConns=" + AmsInspector.connectionCount()
                        + " newHooks=" + newHookCount
                        + " oldHooks=" + oldHookCount
                        + " coreMounted=true"
                        + " unhooked=" + unhooked.size()
                        + (unhookedSummary.isEmpty() ? "" : " unhookedIds=" + unhookedSummary));
    }

    /**
     * 清理热重载后新代未接管的全部旧代 Hook 句柄，杜绝退休僵尸钩子继续在 system_server 热路径执行。
     *
     * <p>1. 解决的真实场景与 OEM/LSPosed 行为：
     *    - 正常版本演进下线旧 Hook 或变更重载签名时，需卸载未在新代重新注册的旧代句柄；
     *    - 若因异常导致新代挂载失败（{@code activeHooksById} 为空），旧代此前已在 {@code onHotReloading()}
     *      中停止 {@code HandlerThread}、置空 {@code sHandler} 并清空内存状态，绝不能跳过卸载企图“保底”——
     *      保留退休旧句柄既无法继续保活/防检测，还可能在系统线程触发脏回调。
     * <p>2. 前置假设与判断边界：
     *    - 仅当旧句柄的 {@code id} 存在于 {@code activeHooksById} 且对应的 {@link Executable} 一致
     *      （当两边 {@code Executable} 均非空时按 {@code equals} 比对）时，认为已被新代原地接管而保留；
     *    - 若 {@code activeHooksById} 为空或任一条件不匹配，一律卸载旧句柄。
     * <p>3. 兜底补偿策略：
     *    每个旧句柄的 {@code getId()}、{@code getExecutable()}、{@code unhook()} 全部独立捕获异常，
     *    单个损坏句柄绝不阻断其余旧句柄的清理。
     */
    static List<String> unhookStaleHandles(
            List<XposedInterface.HookHandle> oldHandles,
            Map<String, Executable> activeHooksById) {
        List<String> unhooked = new ArrayList<>();
        if (oldHandles == null || oldHandles.isEmpty()) {
            return unhooked;
        }
        for (XposedInterface.HookHandle handle : oldHandles) {
            if (handle == null) {
                continue;
            }
            String id = null;
            Executable oldExec = null;
            try {
                id = handle.getId();
            } catch (Throwable ignored) {
            }
            try {
                oldExec = handle.getExecutable();
            } catch (Throwable ignored) {
            }
            if (id != null && activeHooksById != null && activeHooksById.containsKey(id)) {
                Executable activeExec = activeHooksById.get(id);
                if (activeExec == null || oldExec == null || activeExec.equals(oldExec)) {
                    continue;
                }
            }
            String label = id != null && !id.isEmpty() ? id : String.valueOf(oldExec);
            try {
                handle.unhook();
                unhooked.add(label);
            } catch (Throwable t) {
                EventLogBuffer.log("unhook stale handle failed (" + label + "): " + t);
            }
        }
        return unhooked;
    }

    /** 兼容仅传入 ID 集合的旧调用签名：转为 null Executable 映射复用同一清理逻辑。 */
    static List<String> unhookStaleHandles(
            List<XposedInterface.HookHandle> oldHandles, Set<String> activeHookIds) {
        if (activeHookIds == null || activeHookIds.isEmpty()) {
            return unhookStaleHandles(oldHandles, Collections.<String, Executable>emptyMap());
        }
        Map<String, Executable> map = new LinkedHashMap<>(activeHookIds.size());
        for (String id : activeHookIds) {
            map.put(id, null);
        }
        return unhookStaleHandles(oldHandles, map);
    }

    private static String readInstalledProbeFingerprint() {
        Context ctx = ModuleConfigStore.getContextOrSystem();
        if (ctx == null) {
            return null;
        }
        try {
            ApplicationInfo appInfo = ctx.getPackageManager()
                    .getApplicationInfo(MANAGER_PACKAGE, PackageManager.GET_META_DATA);
            if (appInfo == null || appInfo.metaData == null) {
                return null;
            }
            Object raw = appInfo.metaData.get(META_PROBE_FINGERPRINT);
            return raw == null ? null : String.valueOf(raw).trim();
        } catch (Throwable t) {
            EventLogBuffer.log("readInstalledProbeFingerprint failed: " + t);
            return null;
        }
    }

    private static String joinStrings(List<String> items) {
        if (items == null || items.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            String item = items.get(i);
            if (item == null || item.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(item);
        }
        return sb.toString();
    }

    private static void stopActiveResourcesForHotReload() {
        Handler handler = sHandler;
        sHandler = null;
        if (handler != null) {
            try {
                handler.removeCallbacksAndMessages(null);
            } catch (Throwable ignored) {
            }
        }
        EventLogBuffer.attachHandler(null);
        AmsInspector.attachHandler(null);
        PackageRepairCoordinator.attachHandler(null);

        HandlerThread thread = sHandlerThread;
        sHandlerThread = null;
        if (thread != null) {
            try {
                thread.quitSafely();
                if (Thread.currentThread() != thread && thread.isAlive()) {
                    try {
                        thread.join(HOT_RELOAD_JOIN_TIMEOUT_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    if (thread.isAlive()) {
                        EventLogBuffer.log("hot reload warning: old HandlerThread still alive after "
                                + HOT_RELOAD_JOIN_TIMEOUT_MS + "ms join");
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        Context ctx = ModuleConfigStore.getContext();
        ContentObserver observer = sObserver;
        sObserver = null;
        if (observer != null && ctx != null) {
            try {
                ctx.getContentResolver().unregisterContentObserver(observer);
            } catch (Throwable t) {
                EventLogBuffer.log("unregister observer on hot reload failed: " + t);
            }
        }
        BroadcastReceiver receiver = sCommandReceiver;
        sCommandReceiver = null;
        if (receiver != null && ctx != null) {
            try {
                ctx.unregisterReceiver(receiver);
            } catch (Throwable t) {
                EventLogBuffer.log("unregister receiver on hot reload failed: " + t);
            }
        }
        BroadcastReceiver powerReceiver = sPowerSaveReceiver;
        sPowerSaveReceiver = null;
        if (powerReceiver != null && ctx != null) {
            try {
                ctx.unregisterReceiver(powerReceiver);
            } catch (Throwable t) {
                EventLogBuffer.log("unregister power receiver on hot reload failed: " + t);
            }
        }
    }

    private static void clearInMemoryStateForHotReload() {
        sInstalled = false;
        sCoreHooksMounted = false;
        sScanPending = false;
        sHeartbeatRetryPending = false;
        sPowerSaveInitialized = false;
        sLastDebugKillPkg = null;
        sLastDebugKillAt = 0L;
        sLastDebugCmdValue = null;
        sMountedHookIds.clear();
        sMountedHooksById.clear();
        sMountedRedirectHooks = "";
        sStarterRequestField = null;
        sRequestIntentField = null;
        sRequestUserIdField = null;
        sLastDied.clear();
        sLastInit.clear();
        AmsInspector.clearForHotReload();
        PackageRepairCoordinator.clearForHotReload();
        ModuleConfigStore.clearForHotReload();
        AccessibilityHideGuard.clearForHotReload();
    }

    private static void restoreStateFromHotReload(Object savedObj) {
        if (!(savedObj instanceof Map)) {
            return;
        }
        Map<?, ?> state = (Map<?, ?>) savedObj;
        try {
            Object reloadCount = state.get(STATE_HOT_RELOAD_COUNT);
            if (reloadCount instanceof Integer) {
                sHotReloadCount = (Integer) reloadCount;
            }
            ModuleConfigStore.restoreHotReloadState(state);
            AmsInspector.restoreHotReloadState(state);
            PackageRepairCoordinator.restoreHotReloadState(state);
            EventLogBuffer.restoreHotReloadState(state);
            AccessibilityHideGuard.restoreHotReloadState(state);
        } catch (Throwable t) {
            EventLogBuffer.log("restoreStateFromHotReload error: " + t);
        }
    }

    /**
     * 为热重载挑选真正属于 {@code services.jar}（可加载 {@link #CONNECTION_CLASS}）的 {@link ClassLoader}。
     *
     * <p>1. 解决的真实场景与 OEM/ART 行为（真我 RMX8899 / Android 17 真机实证回归修复）：
     *    {@code param.getOldHookHandles()} 包含挂在 {@code framework.jar} 类
     *    （{@code android.content.ContentProvider$Transport}，其加载器为 {@code BootClassLoader}）的防检测句柄，
     *    以及挂在 {@code services.jar} 类（{@code com.android.server.*}，其加载器为 {@code PathClassLoader}）的保活句柄。
     *    此前直接取 {@code oldHookHandles} 的第一个非空 ClassLoader，一旦迭代顺序把
     *    {@code Transport.call} 排在首位，就会拿到 {@code BootClassLoader}，随后
     *    {@code loadClass(AccessibilityServiceConnection)} 必然抛出 {@code ClassNotFoundException}，
     *    导致热重载全部钩子挂载失败。
     * <p>2. 前置假设与判断边界：
     *    - 按可信度依次收集候选加载器（旧代保存的 {@code sClassLoader} → 全部已知连接与已观测
     *      {@code UserState} 采样类的 ClassLoader → {@code com.android.server.*} 旧句柄 ClassLoader
     *      → 其他旧句柄 ClassLoader → 线程/系统 ClassLoader）；
     *    - 逐个句柄独立捕获反射异常，并实际调用 {@code Class.forName(CONNECTION_CLASS, false, cl)} 验明正身；
     *    - 若已继承连接实例，优先选中 {@code loadedClass.isInstance(sampleConn)} 成立的加载器。
     * <p>3. 兜底补偿策略：
     *    若全部候选均无法加载 {@link #CONNECTION_CLASS}，返回 {@code null} 并把候选失败原因写入诊断缓冲，
     *    绝不返回已知无效的 {@code BootClassLoader} 污染 {@link ModuleConfigStore} 缓存。
     */
    private static ClassLoader resolveHotReloadClassLoader(
            XposedModuleInterface.HotReloadedParam param, StringBuilder diagOut) {
        List<ClassLoader> candidates = new ArrayList<>();
        addUniqueClassLoader(candidates, ModuleConfigStore.getClassLoader());
        for (ClassLoader connLoader : AmsInspector.findConnectionClassLoaders()) {
            addUniqueClassLoader(candidates, connLoader);
        }
        if (param != null && param.getOldHookHandles() != null) {
            List<ClassLoader> otherHandleLoaders = new ArrayList<>();
            for (XposedInterface.HookHandle handle : param.getOldHookHandles()) {
                if (handle == null) {
                    continue;
                }
                try {
                    Executable exec = handle.getExecutable();
                    if (exec == null) {
                        continue;
                    }
                    Class<?> decl = exec.getDeclaringClass();
                    if (decl == null) {
                        continue;
                    }
                    ClassLoader cl = decl.getClassLoader();
                    if (decl.getName().startsWith("com.android.server.")) {
                        addUniqueClassLoader(candidates, cl);
                    } else {
                        addUniqueClassLoader(otherHandleLoaders, cl);
                    }
                } catch (Throwable t) {
                    EventLogBuffer.log("inspect oldHookHandle ClassLoader failed: " + t);
                }
            }
            for (ClassLoader cl : otherHandleLoaders) {
                addUniqueClassLoader(candidates, cl);
            }
        }
        addUniqueClassLoader(candidates, Thread.currentThread().getContextClassLoader());
        addUniqueClassLoader(candidates, ClassLoader.getSystemClassLoader());
        return pickServicesClassLoader(
                candidates,
                CONNECTION_CLASS,
                AmsInspector.snapshotConnectionsForHotReload(),
                diagOut);
    }

    private static void addUniqueClassLoader(List<ClassLoader> list, ClassLoader cl) {
        if (cl != null && !list.contains(cl)) {
            list.add(cl);
        }
    }

    /**
     * 从候选 ClassLoader 列表中选出能实际加载 {@code requiredClassName} 的加载器（纯逻辑，供单测回归）。
     *
     * <p>1. 解决场景：过滤掉 {@code BootClassLoader} 等无法加载 {@code services.jar} 目标类的加载器；
     * <p>2. 前置边界：当全部候选均无法加载目标类时返回 {@code null}，绝不回退到已知无效的候选加载器，
     *    避免把 {@code BootClassLoader} 当成有效加载器写进持久化缓存。
     */
    static ClassLoader pickServicesClassLoader(List<ClassLoader> candidates,
            String requiredClassName) {
        return pickServicesClassLoader(candidates, requiredClassName, null, null);
    }

    static ClassLoader pickServicesClassLoader(
            List<ClassLoader> candidates,
            String requiredClassName,
            Collection<?> sampleInstances,
            StringBuilder diagOut) {
        if (candidates == null || candidates.isEmpty()
                || requiredClassName == null || requiredClassName.isEmpty()) {
            return null;
        }
        ClassLoader fallbackLoadable = null;
        boolean hasSamples = sampleInstances != null && !sampleInstances.isEmpty();
        for (ClassLoader cl : candidates) {
            if (cl == null) {
                continue;
            }
            try {
                Class<?> resolved = Class.forName(requiredClassName, false, cl);
                if (!hasSamples) {
                    return cl;
                }
                for (Object sample : sampleInstances) {
                    if (sample != null && resolved.isInstance(sample)) {
                        return cl;
                    }
                }
                if (fallbackLoadable == null) {
                    fallbackLoadable = cl;
                }
            } catch (Throwable t) {
                if (diagOut != null) {
                    if (diagOut.length() > 0) {
                        diagOut.append("; ");
                    }
                    diagOut.append(cl.getClass().getSimpleName())
                            .append("->")
                            .append(t.getClass().getSimpleName());
                }
            }
        }
        return fallbackLoadable;
    }

    private static boolean canLoadClass(ClassLoader cl, String className) {
        if (cl == null || className == null || className.isEmpty()) {
            return false;
        }
        try {
            Class.forName(className, false, cl);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 单次 Hook 挂载执行结果，供 {@code initAndInstall} 与 {@code onHotReloaded} 精确判定成功或降级。 */
    private static final class InstallResult {
        final int mountedCount;
        final boolean coreMounted;
        final String failureReason;

        InstallResult(int mountedCount, boolean coreMounted, String failureReason) {
            this.mountedCount = mountedCount;
            this.coreMounted = coreMounted;
            this.failureReason = failureReason == null ? "" : failureReason;
        }
    }

    private synchronized InstallResult initAndInstall(ClassLoader classLoader, boolean isHotReload) {
        if (sInstalled && sCoreHooksMounted) {
            return new InstallResult(sMountedHookIds.size(), true, "");
        }
        sModuleInstance = this;
        sRetired = false;

        // 1. 先幂等启动运行期资源（HandlerThread / Receiver / Observer 调度），避免失败重试时重复建线程
        ensureRuntimeResourcesStarted(isHotReload);

        // 2. 仅当 classLoader 通过 CONNECTION_CLASS 加载校验后才写入缓存，防止 BootClassLoader 污染 sClassLoader
        boolean validLoader = canLoadClass(classLoader, CONNECTION_CLASS);
        if (validLoader) {
            ModuleConfigStore.setClassLoader(classLoader);
        }

        // 3. 执行 Hook 挂载，只有核心保活钩子完整挂齐才置 sInstalled=true；失败时允许后续回调或同指纹热重载自愈
        InstallResult result = installAllHooks(validLoader ? classLoader : null, isHotReload);
        sCoreHooksMounted = result.coreMounted;
        sInstalled = result.coreMounted;
        return result;
    }

    private void ensureRuntimeResourcesStarted(boolean isHotReload) {
        HandlerThread existingThread = sHandlerThread;
        Handler existingHandler = sHandler;
        if (existingThread != null && existingThread.isAlive() && existingHandler != null) {
            return;
        }
        try {
            HandlerThread thread = new HandlerThread("A11yAutoRepair");
            // system_server 的默认未捕获异常处理器会直接杀死整机系统进程。
            // 模块线程捕获异常后只降级保活，绝不连坐 system_server；异常处理内不得访问 Settings。
            thread.setUncaughtExceptionHandler((t, e) -> {
                try {
                    Log.e(TAG, "A11yAutoRepair 线程未捕获异常，已拦截以避免 system_server 崩溃", e);
                } catch (Throwable ignored) {
                }
            });
            thread.start();
            sHandlerThread = thread;
            if (thread.getLooper() != null) {
                Handler handler = new Handler(thread.getLooper());
                sHandler = handler;
                EventLogBuffer.attachHandler(handler);
                AmsInspector.attachHandler(handler);
                PackageRepairCoordinator.attachHandler(handler);
                if (isHotReload) {
                    handler.post(AutoRepairEntry::scheduleReceiverInit);
                } else {
                    // onSystemServerStarting 时 AMS/ContentService 尚未就绪，延迟启动监听初始化
                    handler.postDelayed(AutoRepairEntry::scheduleReceiverInit, 10000L);
                }
            }
        } catch (Throwable t) {
            EventLogBuffer.log("handler thread init skipped or failed: " + t);
        }
    }

    private InstallResult installAllHooks(ClassLoader classLoader, boolean isHotReload) {
        // 先清空旧记录，确保无论 classLoader == null 还是中途失败，都不会残留脏的挂载状态
        sMountedHookIds.clear();
        sMountedHooksById.clear();
        sMountedRedirectHooks = "";
        sCoreHooksMounted = false;

        if (classLoader == null) {
            String reason = "invalid_or_null_services_classloader";
            if (!isHotReload) {
                EventLogBuffer.event("失败", "Hook 挂载跳过: 未找到可加载 services.jar 的 ClassLoader");
            } else {
                EventLogBuffer.log("hook re-bind skipped during hot reload: " + reason);
            }
            return new InstallResult(0, false, reason);
        }

        Map<String, Executable> mounted = new LinkedHashMap<>();
        String failureReason = "";

        try {
            Class<?> connClass = classLoader.loadClass(CONNECTION_CLASS);

            Method binderDiedMethod = AmsInspector.findMethod(connClass, "binderDied");
            if (binderDiedMethod != null) {
                hook(binderDiedMethod)
                        .setId(HOOK_ID_BINDER_DIED)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            if (sRetired) {
                                return result;
                            }
                            boolean perf = HookPerfStats.isEnabled();
                            long t0 = perf ? System.nanoTime() : 0L;
                            postEvent(true, chain.getThisObject());
                            if (perf) {
                                HookPerfStats.CONN_BINDER_DIED.record(System.nanoTime() - t0, true);
                            }
                            return result;
                        });
                mounted.put(HOOK_ID_BINDER_DIED, binderDiedMethod);
            } else {
                EventLogBuffer.event("失败", "未找到 binderDied 方法");
            }

            Method initServiceMethod = AmsInspector.findMethod(connClass, "initializeService");
            if (initServiceMethod != null) {
                hook(initServiceMethod)
                        .setId(HOOK_ID_INIT_SERVICE)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            if (sRetired) {
                                return result;
                            }
                            boolean perf = HookPerfStats.isEnabled();
                            long t0 = perf ? System.nanoTime() : 0L;
                            postEvent(false, chain.getThisObject());
                            if (perf) {
                                HookPerfStats.CONN_INIT_SERVICE.record(System.nanoTime() - t0, true);
                            }
                            return result;
                        });
                mounted.put(HOOK_ID_INIT_SERVICE, initServiceMethod);
            } else {
                EventLogBuffer.event("失败", "未找到 initializeService 方法");
            }

            // bindLocked/unbindLocked 运行在 AMS 持锁主线程：严禁读取 Settings，仅读纯内存缓存并被动登记 UserState
            Method bindLockedMethod = AmsInspector.findMethod(connClass, "bindLocked");
            if (bindLockedMethod != null) {
                hook(bindLockedMethod)
                        .setId(HOOK_ID_BIND_LOCKED)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (sRetired) {
                                return chain.proceed();
                            }
                            boolean perf = HookPerfStats.isEnabled();
                            long t0 = perf ? System.nanoTime() : 0L;
                            Object conn = chain.getThisObject();
                            AmsInspector.recordUserStatePassive(conn);
                            AmsInspector.markConnectionBinding(conn);
                            boolean logged = false;
                            if (perf) {
                                ComponentName cn = AmsInspector.getComponentName(conn);
                                if (cn != null && ModuleConfigStore.isManagedCached(cn)) {
                                    logged = true;
                                    EventLogBuffer.event("监听", "AMS发起绑定: "
                                            + cn.flattenToShortString()
                                            + " conn=" + AmsInspector.connId(conn));
                                }
                                HookPerfStats.CONN_BIND_LOCKED.record(System.nanoTime() - t0, logged);
                            }
                            return chain.proceed();
                        });
                mounted.put(HOOK_ID_BIND_LOCKED, bindLockedMethod);
            }

            Method unbindLockedMethod = AmsInspector.findMethod(connClass, "unbindLocked");
            if (unbindLockedMethod != null) {
                hook(unbindLockedMethod)
                        .setId(HOOK_ID_UNBIND_LOCKED)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (sRetired) {
                                return chain.proceed();
                            }
                            boolean perf = HookPerfStats.isEnabled();
                            long t0 = perf ? System.nanoTime() : 0L;
                            Object conn = chain.getThisObject();
                            AmsInspector.recordUserStatePassive(conn);
                            AmsInspector.markConnectionUnbound(conn);
                            boolean logged = false;
                            if (perf) {
                                ComponentName cn = AmsInspector.getComponentName(conn);
                                if (cn != null && ModuleConfigStore.isManagedCached(cn)) {
                                    logged = true;
                                    EventLogBuffer.event("监听", "AMS发起解绑: "
                                            + cn.flattenToShortString()
                                            + " conn=" + AmsInspector.connId(conn));
                                }
                                HookPerfStats.CONN_UNBIND_LOCKED.record(System.nanoTime() - t0, logged);
                            }
                            return chain.proceed();
                        });
                mounted.put(HOOK_ID_UNBIND_LOCKED, unbindLockedMethod);
            }

            // 系统无障碍设置跳转拦截、防无障碍检测与调试级按键派发观测：独立安装，挂载失败不影响服务保活主链路
            installAccessibilitySettingsRedirect(classLoader, mounted);
            AccessibilityHideGuard.installHooks(this, classLoader, mounted);
            installKeyEventTraceHooks(classLoader, connClass, mounted);

            if (!isHotReload) {
                EventLogBuffer.event("配置", "Modern API 102 模块已加载");
            }
        } catch (Throwable t) {
            failureReason = t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : (": " + t.getMessage()));
            if (!isHotReload) {
                EventLogBuffer.event("失败", "Hook 挂载异常: " + t);
            } else {
                EventLogBuffer.log("hook re-bind skipped or failed during hot reload: " + t);
            }
        }

        sMountedHooksById.putAll(mounted);
        sMountedHookIds.addAll(mounted.keySet());
        boolean coreMounted = mounted.containsKey(HOOK_ID_BINDER_DIED)
                && mounted.containsKey(HOOK_ID_INIT_SERVICE);
        if (!coreMounted && failureReason.isEmpty()) {
            failureReason = "missing_core_hooks";
        }
        return new InstallResult(mounted.size(), coreMounted, failureReason);
    }

    /**
     * 安装调试级按键派发观测钩子（仅在 {@code a11y_module_debug == 1} 时记录轨迹）。
     *
     * <p>1. 解决的真实场景与 AOSP 行为：当系统存在多个支持按键拦截的无障碍服务且发生 500ms
     *    音量键延迟时，{@code KeyEventDispatcher} 默认不会打印具体超时的目标连接；本方法通过
     *    观测 {@code onKeyEvent}、{@code setOnKeyEventResult} 与 {@code KeyEventDispatcher.handleMessage}
     *    （{@code what == 1} 超时消息），精确定位未回传按键结果的连接对象、{@code mId} 与 {@code reqKey}。
     * <p>2. 前置假设与判断边界：
     *    - 热路径零开销短路：调试开关关闭时（{@code !ModuleConfigStore.isDebugCacheEnabled()}）
     *      直接 {@code chain.proceed()}，绝不触发反射或日志拼接；
     *    - 严禁在热路径调用任何 Settings IPC，仅读内存缓存并输出到 {@link EventLogBuffer#log}。
     * <p>3. 兜底补偿策略：任何类加载、方法查找或反射异常均捕获并降级跳过，绝不影响输入事件正常派发
     *    及服务保活主链路。
     */
    private void installKeyEventTraceHooks(ClassLoader classLoader, Class<?> connClass,
            Map<String, Executable> mounted) {
        int mountedCount = 0;
        try {
            Method onKeyEventMethod = AmsInspector.findMethod(
                    connClass, "onKeyEvent", KeyEvent.class, int.class);
            if (onKeyEventMethod != null) {
                hook(onKeyEventMethod)
                        .setId(HOOK_ID_ON_KEY_EVENT)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object res = chain.proceed();
                            if (sRetired || !ModuleConfigStore.isDebugCacheEnabled()) {
                                return res;
                            }
                            long t0 = System.nanoTime();
                            boolean worked = false;
                            try {
                                if (Boolean.TRUE.equals(res)) {
                                    worked = true;
                                    Object conn = chain.getThisObject();
                                    List<Object> args = chain.getArgs();
                                    KeyEvent ev = args != null && !args.isEmpty()
                                            && args.get(0) instanceof KeyEvent
                                            ? (KeyEvent) args.get(0) : null;
                                    Object seq = args != null && args.size() > 1 ? args.get(1) : null;
                                    ComponentName cn = AmsInspector.getComponentName(conn);
                                    Object mId = AmsInspector.getFieldValue(conn, "mId");
                                    Object reqKey = AmsInspector.getFieldValue(
                                            conn, "mRequestFilterKeyEvents");
                                    EventLogBuffer.log("[KeyTrace] SEND comp="
                                            + (cn == null ? "null" : cn.flattenToShortString())
                                            + " conn=" + AmsInspector.connId(conn)
                                            + " mId=" + mId
                                            + " reqKey=" + reqKey
                                            + " key=" + (ev == null ? -1 : ev.getKeyCode())
                                            + " act=" + (ev == null ? -1 : ev.getAction())
                                            + " seq=" + seq);
                                }
                            } catch (Throwable ignored) {
                            }
                            HookPerfStats.KEY_ON_KEY_EVENT.record(System.nanoTime() - t0, worked);
                            return res;
                        });
                mounted.put(HOOK_ID_ON_KEY_EVENT, onKeyEventMethod);
                mountedCount++;
            }
        } catch (Throwable t) {
            EventLogBuffer.log("hook onKeyEvent failed: " + t);
        }

        try {
            Method setResultMethod = AmsInspector.findMethod(
                    connClass, "setOnKeyEventResult", boolean.class, int.class);
            if (setResultMethod != null) {
                hook(setResultMethod)
                        .setId(HOOK_ID_KEY_RESULT)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (!sRetired && ModuleConfigStore.isDebugCacheEnabled()) {
                                long t0 = System.nanoTime();
                                try {
                                    Object conn = chain.getThisObject();
                                    List<Object> args = chain.getArgs();
                                    Object handled = args != null && !args.isEmpty()
                                            ? args.get(0) : null;
                                    Object seq = args != null && args.size() > 1 ? args.get(1) : null;
                                    ComponentName cn = AmsInspector.getComponentName(conn);
                                    Object mId = AmsInspector.getFieldValue(conn, "mId");
                                    EventLogBuffer.log("[KeyTrace] RECV comp="
                                            + (cn == null ? "null" : cn.flattenToShortString())
                                            + " conn=" + AmsInspector.connId(conn)
                                            + " mId=" + mId
                                            + " handled=" + handled
                                            + " seq=" + seq);
                                } catch (Throwable ignored) {
                                }
                                HookPerfStats.KEY_SET_RESULT.record(System.nanoTime() - t0, true);
                            }
                            return chain.proceed();
                        });
                mounted.put(HOOK_ID_KEY_RESULT, setResultMethod);
                mountedCount++;
            }
        } catch (Throwable t) {
            EventLogBuffer.log("hook setOnKeyEventResult failed: " + t);
        }

        try {
            Class<?> dispatcherClass = classLoader.loadClass(KEY_EVENT_DISPATCHER_CLASS);
            Method handleMessageMethod = AmsInspector.findMethod(
                    dispatcherClass, "handleMessage", Message.class);
            if (handleMessageMethod != null) {
                hook(handleMessageMethod)
                        .setId(HOOK_ID_KEY_TIMEOUT)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            if (!sRetired && ModuleConfigStore.isDebugCacheEnabled()) {
                                long t0 = System.nanoTime();
                                boolean worked = false;
                                try {
                                    List<Object> args = chain.getArgs();
                                    Object msgObj = args != null && !args.isEmpty()
                                            ? args.get(0) : null;
                                    if (msgObj instanceof Message && ((Message) msgObj).what == 1) {
                                        worked = true;
                                        Object dispatcher = chain.getThisObject();
                                        Object mapObj = AmsInspector.getFieldValue(
                                                dispatcher, "mPendingEventsMap");
                                        StringBuilder pending = new StringBuilder();
                                        if (mapObj instanceof Map) {
                                            for (Map.Entry<?, ?> entry : new ArrayList<>(
                                                    ((Map<?, ?>) mapObj).entrySet())) {
                                                Object conn = entry.getKey();
                                                Object val = entry.getValue();
                                                ComponentName cn = AmsInspector.getComponentName(conn);
                                                Object mId = AmsInspector.getFieldValue(conn, "mId");
                                                int size = val instanceof java.util.Collection
                                                        ? ((java.util.Collection<?>) val).size()
                                                        : (val == null ? 0 : 1);
                                                if (pending.length() > 0) {
                                                    pending.append(',');
                                                }
                                                pending.append(cn == null ? "null" : cn.flattenToShortString())
                                                        .append('@').append(AmsInspector.connId(conn))
                                                        .append("(mId=").append(mId)
                                                        .append(",n=").append(size).append(')');
                                            }
                                        }
                                        EventLogBuffer.log("[KeyTrace] TIMEOUT pending=["
                                                + pending + "]");
                                    }
                                } catch (Throwable ignored) {
                                }
                                HookPerfStats.KEY_TIMEOUT.record(System.nanoTime() - t0, worked);
                            }
                            return chain.proceed();
                        });
                mounted.put(HOOK_ID_KEY_TIMEOUT, handleMessageMethod);
                mountedCount++;
            }
        } catch (Throwable t) {
            EventLogBuffer.log("hook KeyEventDispatcher.handleMessage failed: " + t);
        }

        EventLogBuffer.log("[配置] 按键派发观测钩子已挂载 (" + mountedCount + "/3)");
    }

    /**
     * 安装“系统无障碍设置跳转”重定向钩子。
     *
     * <p>真实场景：第三方应用引导用户开启无障碍服务、系统设置首页的“无障碍”入口、
     * 快捷设置磁贴等都会以 {@link Settings#ACTION_ACCESSIBILITY_SETTINGS} 启动 Activity。
     * 在 system_server 的 ActivityStarter.execute（所有启动请求真正的执行入口）命中后，
     * 吞掉原始跳转并由 system_server（UID 1000）启动管理器，使用户直接进入服务管理界面，
     * 同时避开 ColorOS 对“第三方应用 → 第三方应用”的启动确认弹窗。
     *
     * <p>边界与兜底：
     * <ul>
     *   <li>ActivityStarter.execute 不可用时，退回 ActivityStartController.obtainStarter 原地改写 Intent；</li>
     *   <li>再不可用（OEM 魔改），退回挂载 ATMS.startActivityAsUser 的 Intent 重载；</li>
     *   <li>全部找不到时只记录失败日志，不抛异常、不影响既有保活 Hook；</li>
     *   <li>钩子内部任何异常都按原 Intent 放行，绝不因为一次界面跳转导致 system_server 异常。</li>
     * </ul>
     */
    private void installAccessibilitySettingsRedirect(
            ClassLoader classLoader, Map<String, Executable> mountedHooks) {
        try {
            int mounted = 0;
            List<String> mountedNames = new ArrayList<>();
            boolean executeMounted = false;
            // 主挂载点：ActivityStarter.execute()，真机验证在 ColorOS 15 上稳定触发
            try {
                Class<?> starter = classLoader.loadClass(ACTIVITY_STARTER_CLASS);
                Method execute = AmsInspector.findMethod(starter, "execute");
                if (execute != null) {
                    executeMounted = installActivityStarterExecuteHook(execute);
                    if (executeMounted) {
                        mountedHooks.put(HOOK_ID_REDIRECT_SETTINGS + "_execute", execute);
                        mountedNames.add("execute");
                        mounted++;
                    }
                }
            } catch (Throwable t) {
                EventLogBuffer.log("load ActivityStarter failed: " + t);
            }

            // 兜底路径：execute 不可用时才挂载改写 Intent 的旧方案（可能仍触发 OEM 启动确认）
            if (!executeMounted) {
                List<Method> obtainStarters = new ArrayList<>();
                try {
                    Class<?> controller = classLoader.loadClass(ACTIVITY_START_CONTROLLER_CLASS);
                    obtainStarters.addAll(findMethodsWithIntentArg(controller, "obtainStarter"));
                } catch (Throwable t) {
                    EventLogBuffer.log("load ActivityStartController failed: " + t);
                }
                for (int i = 0; i < obtainStarters.size(); i++) {
                    Method target = obtainStarters.get(i);
                    String hookId = HOOK_ID_REDIRECT_SETTINGS + "_obtain_" + i;
                    String hookSource = "obtain_" + i;
                    if (installIntentRedirectHook(target, hookId, hookSource)) {
                        mountedHooks.put(hookId, target);
                        mountedNames.add(hookSource);
                        mounted++;
                    }
                }

                if (mounted == 0) {
                    List<Method> atmsMethods = new ArrayList<>();
                    try {
                        Class<?> atms = classLoader.loadClass(ACTIVITY_TASK_MANAGER_CLASS);
                        atmsMethods.addAll(findMethodsWithIntentArg(atms, "startActivityAsUser"));
                    } catch (Throwable t) {
                        EventLogBuffer.log("load ActivityTaskManagerService failed: " + t);
                    }
                    for (Method method : atmsMethods) {
                        String hookSource = "atms_" + mounted;
                        String hookId = HOOK_ID_REDIRECT_SETTINGS + "_" + hookSource;
                        if (installIntentRedirectHook(method, hookId, hookSource)) {
                            mountedHooks.put(hookId, method);
                            mountedNames.add(hookSource);
                            mounted++;
                        }
                    }
                }
            }

            sMountedRedirectHooks = joinStrings(mountedNames);
            if (mounted == 0) {
                EventLogBuffer.event("失败", "未找到系统无障碍设置跳转的拦截挂载点");
                return;
            }
            EventLogBuffer.log("[配置] 系统无障碍设置跳转拦截已挂载 (" + mounted + " 处): "
                    + sMountedRedirectHooks);
            refreshManagerLaunchableAsync();
        } catch (Throwable t) {
            EventLogBuffer.log("install accessibility settings redirect failed: " + t);
        }
    }

    /**
     * 挂载 ActivityStarter.execute()：从 mRequest.intent 读取本次启动的 Intent。
     *
     * <p>命中系统无障碍设置入口时，不调用 chain.proceed()，而是返回 START_SUCCESS 吞掉原始跳转，
     * 再由 system_server（UID 1000）直接启动管理器。这样调用方与目标不再构成“第三方应用 →
     * 第三方应用”的跨应用启动，ColorOS 的 AppStartConfirmDialogActivity 不会介入。
     *
     * @return true 表示 Hook 挂载成功
     */
    private boolean installActivityStarterExecuteHook(Method executeMethod) {
        try {
            hook(executeMethod)
                    .setId(HOOK_ID_REDIRECT_SETTINGS + "_execute")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (sRetired) {
                            return chain.proceed();
                        }
                        boolean perf = HookPerfStats.isEnabled();
                        long t0 = perf ? System.nanoTime() : 0L;
                        boolean intercepted = false;
                        try {
                            Object starterObj = chain.getThisObject();
                            Object request = readStarterRequest(starterObj);
                            Object intentObj = readRequestIntent(request);
                            if (intentObj instanceof Intent
                                    && interceptAccessibilitySettingsFromSystem(
                                            (Intent) intentObj, request, "execute")) {
                                intercepted = true;
                            }
                        } catch (Throwable ignored) {
                            // 读取失败时保持原始跳转，绝不影响正常 Activity 启动
                        }
                        if (perf) {
                            HookPerfStats.ACTIVITY_STARTER_EXECUTE.record(
                                    System.nanoTime() - t0, intercepted);
                        }
                        if (intercepted) {
                            // 吞掉原始跳转：返回成功码，由 system_server 异步启动管理器
                            return ACTIVITY_START_SUCCESS;
                        }
                        return chain.proceed();
                    });
            return true;
        } catch (Throwable t) {
            EventLogBuffer.log("hook ActivityStarter.execute failed: " + t);
            return false;
        }
    }

    /**
     * 读取 ActivityStarter.mRequest（使用静态 Field 缓存）。
     *
     * <p>1. 解决场景：ActivityStarter.execute() 在全系统每次启动任意 Activity 时都会触发；
     *    使用静态 Field 缓存替代 AmsInspector.getFieldValue()，消除热路径上的类名拼接与 Map 查找。
     * <p>2. 兜底策略：反射异常或字段不存在时返回 null，外层放行原始 Activity 启动。
     */
    private static Object readStarterRequest(Object starterObj) {
        if (starterObj == null) {
            return null;
        }
        try {
            Field field = sStarterRequestField;
            if (field == null) {
                field = AmsInspector.findField(starterObj.getClass(), "mRequest");
                sStarterRequestField = field;
            }
            return field != null ? field.get(starterObj) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 读取 ActivityStarter.Request.intent（使用静态 Field 缓存，消除热路径哈希查表）。 */
    private static Object readRequestIntent(Object request) {
        if (request == null) {
            return null;
        }
        try {
            Field field = sRequestIntentField;
            if (field == null) {
                field = AmsInspector.findField(request.getClass(), "intent");
                sRequestIntentField = field;
            }
            return field != null ? field.get(request) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean installIntentRedirectHook(Method method, String hookId, String hookSource) {
        try {
            hook(method)
                    .setId(hookId)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (sRetired) {
                            return chain.proceed();
                        }
                        int intentIndex = -1;
                        List<Object> args;
                        try {
                            args = chain.getArgs();
                            for (int i = 0; i < args.size(); i++) {
                                if (args.get(i) instanceof Intent) {
                                    intentIndex = i;
                                    break;
                                }
                            }
                        } catch (Throwable t) {
                            return chain.proceed();
                        }
                        if (intentIndex < 0) {
                            return chain.proceed();
                        }
                        try {
                            Intent source = (Intent) args.get(intentIndex);
                            if (!mutateIntentToManager(source, hookSource)) {
                                return chain.proceed();
                            }
                        } catch (Throwable t) {
                            // 参数改写失败必须放行原始跳转，避免无障碍设置入口被彻底堵死
                            return chain.proceed();
                        }
                        // 直接原地改写 Intent 再 proceed()：
                        // LSPatch 等实现可能不支持 proceed(Object[]) 参数替换，原地改写兼容性最好。
                        return chain.proceed();
                    });
            return true;
        } catch (Throwable t) {
            EventLogBuffer.log("hook intent redirect failed: " + method + " " + t);
            return false;
        }
    }

    /**
     * 判断一次 Activity 启动是否属于“系统无障碍设置入口”，需要重定向到管理器。
     *
     * <p>纯字符串逻辑，便于单元测试；边界：
     * <ul>
     *   <li>只匹配标准 action，避免误伤应用自身组件或其它设置页；</li>
     *   <li>管理器被卸载/冻结时保持原始跳转，绝不把用户导向不存在的界面；</li>
     *   <li>目标已经是管理器自身时直接放行，防止重定向形成循环。</li>
     * </ul>
     */
    static boolean shouldRedirectAccessibilitySettings(String action, String targetPackage,
            String managerPackage, boolean managerLaunchable) {
        if (action == null || !Settings.ACTION_ACCESSIBILITY_SETTINGS.equals(action)) {
            return false;
        }
        if (managerPackage == null || managerPackage.isEmpty() || !managerLaunchable) {
            return false;
        }
        return !managerPackage.equals(targetPackage);
    }

    /**
     * 判断一次 Activity 启动是否属于“系统无障碍设置入口”，并且当前允许重定向。
     *
     * <p>1. 热路径短路优化：先直接比对 {@code action}，99.99% 的普通 Activity 启动在此处
     *    一次字符串判等即返回 false，避免先调用 {@code getComponent()} / {@code getPackage()}
     *    或每 60 秒触发一次无关的 {@code PackageManager} 异步包状态查询。
     * <p>2. 线程边界：仅在 ATMS Binder 线程读取内存缓存；管理器可用性过期时异步刷新，
     *    本次仍按上一次结果决策，不做同步 IPC。
     */
    private static boolean isAccessibilitySettingsEntry(Intent source, String hookSource) {
        if (source == null) {
            return false;
        }
        String action = source.getAction();
        if (!Settings.ACTION_ACCESSIBILITY_SETTINGS.equals(action)) {
            return false;
        }
        ComponentName component = source.getComponent();
        String targetPackage = component != null
                ? component.getPackageName() : source.getPackage();
        if (SystemClock.elapsedRealtime() - sManagerCheckedAt > MANAGER_CHECK_TTL_MS) {
            refreshManagerLaunchableAsync();
        }
        EventLogBuffer.log("[拦截] 命中无障碍设置入口: hook=" + hookSource
                + " target=" + targetPackage
                + " managerLaunchable=" + sManagerLaunchable);
        return shouldRedirectAccessibilitySettings(action, targetPackage,
                MANAGER_PACKAGE, sManagerLaunchable);
    }

    /**
     * 兜底路径：原地把 Intent 改写为管理器入口（仅当 ActivityStarter.execute 挂载失败时使用）。
     *
     * <p>原地改写而不是构造新 Intent 替换参数，是因为部分 Xposed 实现
     * （如 LSPatch 的 Chain 实现）对 proceed(Object[]) 参数替换支持不完整；
     * system_server 收到的跨进程 Intent 本身是 Binder 反序列化副本，原地修改不会影响调用方。
     */
    private static boolean mutateIntentToManager(Intent source, String hookSource) {
        if (!isAccessibilitySettingsEntry(source, hookSource)) {
            return false;
        }
        try {
            source.setAction(null);
            source.setData(null);
            source.setComponent(new ComponentName(MANAGER_PACKAGE, MANAGER_MAIN_ACTIVITY));
            source.setPackage(null);
            source.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            postRedirectLog(hookSource);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 主路径：命中系统无障碍设置入口时，由 system_server（UID 1000）直接启动管理器。
     *
     * <p>解决的真实场景：ColorOS 的
     * {@code com.oplus.securitypermission.AppStartConfirmDialogActivity} 会对
     * “第三方应用 → 第三方应用”的 Activity 启动弹出「始终允许打开/取消/打开」确认框。
     * 原目标系统设置是受信任系统应用，重定向到管理器后立刻变成跨应用启动而被拦截。
     * 改由 system_server 发起启动，调用方变为系统身份，从而跳过该确认。
     *
     * @param request ActivityStarter.Request，用于读取 userId；非主用户时放行原始跳转
     * @return true 表示已接管本次启动，调用方应直接返回 START_SUCCESS 并跳过原方法
     */
    private static boolean interceptAccessibilitySettingsFromSystem(
            Intent source, Object request, String hookSource) {
        if (!isAccessibilitySettingsEntry(source, hookSource)) {
            return false;
        }
        int userId = readRequestUserId(request);
        if (userId != 0) {
            // system Context 固定属于主用户；多用户场景下强行改写会把管理器启动到错误用户，
            // 这里保持原始系统设置跳转（该场景极少，且 ColorOS 启动确认问题主要出现在主用户）。
            EventLogBuffer.log("[拦截] 非主用户无障碍设置跳转放行: userId=" + userId);
            return false;
        }
        if (!postSystemManagerLaunch()) {
            // 退休态或模块 Handler 未就绪时绝不吞掉原跳转，放行系统默认无障碍设置页
            return false;
        }
        postRedirectLog(hookSource);
        return true;
    }

    private static int readRequestUserId(Object request) {
        if (request == null) {
            return 0;
        }
        try {
            Field field = sRequestUserIdField;
            if (field == null) {
                field = AmsInspector.findField(request.getClass(), "userId");
                sRequestUserIdField = field;
            }
            Object value = field != null ? field.get(request) : null;
            return value instanceof Integer ? (Integer) value : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * 通过模块专用 {@code HandlerThread} 异步以 system 身份启动管理器。
     *
     * <p>1. 解决的真实场景与系统死锁/重入风险：
     *    本方法在 {@code ActivityStarter.execute()} 内部调用（持有 ATMS / WM 关键锁链）。
     *    热重载退休阶段或线程未就绪时 {@code sHandler == null}，若同步回退到 {@code task.run()}，
     *    会在当前系统线程内重入 {@code context.startActivity()}，引发锁重入/阻塞甚至吞掉用户的跳转请求。
     * <p>2. 前置假设与判断边界：
     *    仅当当前代未退休（{@code !sRetired}）且 {@code sHandler != null} 时才异步投递；
     *    否则返回 {@code false}，由外层原样放行原始系统设置跳转。
     * <p>3. 兜底补偿策略：投递失败或已退休时绝不静默吞掉跳转，保障用户始终可正常进入无障碍设置。
     */
    static boolean postSystemManagerLaunch() {
        if (sRetired) {
            return false;
        }
        Handler handler = sHandler;
        if (handler == null) {
            EventLogBuffer.log("[拦截] 模块 Handler 未就绪，放行原始无障碍设置跳转以避免同步重入 startActivity");
            return false;
        }
        return handler.post(AutoRepairEntry::startManagerAsSystem);
    }

    /**
     * 使用 system_server 的 system Context 启动管理器。
     *
     * <p>兜底：Context 未就绪时只记录日志，不会回退去启动系统设置页，
     * 避免出现“管理器打不开又跳到系统设置”的双重跳转。
     */
    private static void startManagerAsSystem() {
        Context context = ModuleConfigStore.getContextOrSystem();
        if (context == null) {
            EventLogBuffer.event("失败", "system_server 启动管理器失败: 系统 Context 未就绪");
            return;
        }
        try {
            Intent redirect = new Intent();
            redirect.setComponent(new ComponentName(MANAGER_PACKAGE, MANAGER_MAIN_ACTIVITY));
            redirect.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(redirect);
            EventLogBuffer.log("[拦截] system_server 已启动管理器");
        } catch (Throwable t) {
            EventLogBuffer.event("失败", "system_server 启动管理器失败: " + t);
        }
    }

    /**
     * 管理器可用性检查：只在模块 Handler 线程查询包状态，
     * 避免在 ATMS Binder 线程同步触发 PackageManager IPC 或与系统锁相互等待。
     */
    private static void refreshManagerLaunchableAsync() {
        Handler handler = sHandler;
        if (handler == null) {
            return;
        }
        handler.post(() -> {
            try {
                sManagerLaunchable = ModuleConfigStore.getPackageState(MANAGER_PACKAGE)
                        == RepairPolicy.PKG_STATE_ENABLED;
            } catch (Throwable ignored) {
                // 查询异常时保留上一次结果，避免误判为不可用而永久放行系统设置页
            }
            sManagerCheckedAt = SystemClock.elapsedRealtime();
        });
    }

    private static void postRedirectLog(String hookSource) {
        Handler handler = sHandler;
        String msg = "系统无障碍设置入口已重定向到管理器 (hook=" + hookSource + ")";
        if (handler == null) {
            EventLogBuffer.log("[拦截] " + msg);
            return;
        }
        handler.post(() -> EventLogBuffer.eventSkip("a11y_settings_redirect", "拦截", msg));
    }

    private static List<Method> findMethodsWithIntentArg(Class<?> clazz, String name) {
        List<Method> result = new ArrayList<>();
        try {
            for (Method method : clazz.getDeclaredMethods()) {
                if (!name.equals(method.getName())) {
                    continue;
                }
                for (Class<?> paramType : method.getParameterTypes()) {
                    if (paramType == Intent.class) {
                        result.add(method);
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return result;
    }

    private static void postEvent(boolean died, Object connection) {
        if (sRetired || connection == null) {
            return;
        }
        try {
            ComponentName component = AmsInspector.getComponentName(connection);
            if (component == null) {
                return;
            }
            final long hookSeq = sConnEventSeq.incrementAndGet();
            final long hookAt = SystemClock.elapsedRealtime();
            Object info = AmsInspector.getFieldValue(connection, "mAccessibilityServiceInfo");
            boolean crashed = false;
            if (info != null) {
                Object crashedVal = AmsInspector.getFieldValue(info, "crashed");
                if (crashedVal instanceof Boolean) {
                    crashed = (Boolean) crashedVal;
                }
            }
            AmsInspector.recordUserStatePassive(connection);
            ConnectionBindProbe.Result bindProbe = AmsInspector.probeConnection(connection);
            boolean hasInterface = bindProbe.isBound();
            boolean bindProbeAvailable = bindProbe.isAvailable();
            String probeStrategy = bindProbe.getStrategy();
            String probeStatus = bindProbe.getStatus().name();
            Object ctxObj = AmsInspector.getFieldValue(connection, "mContext");
            Context context = ctxObj instanceof Context ? (Context) ctxObj : null;

            Handler handler = sHandler;
            if (context != null && (ModuleConfigStore.getContext() == null
                    || sObserver == null || sCommandReceiver == null)) {
                final boolean changed = ModuleConfigStore.getContext() != context;
                ModuleConfigStore.setContext(context);
                if (handler != null) {
                    handler.post(() -> {
                        if (changed) {
                            sObserverAttempts = 0;
                        }
                        ensureObserver();
                        ensureCommandReceiver();
                    });
                }
            }
            if (handler == null) {
                return;
            }
            final boolean finalCrashed = crashed;
            handler.post(() -> {
                try {
                    long handleAt = SystemClock.elapsedRealtime();
                    boolean pauseUnbind = ModuleConfigStore.isDebugPauseUnbind();
                    String connKey = component.flattenToString();
                    if (ModuleConfigStore.isDebugCacheEnabled() || pauseUnbind) {
                        AmsInspector.logConnectionEvent(
                                died ? "died" : "init",
                                component,
                                connection,
                                AmsInspector.getKnownConnection(connKey),
                                AmsInspector.findAmsCurrentConnection(component),
                                finalCrashed,
                                hasInterface,
                                probeStrategy,
                                probeStatus,
                                pauseUnbind,
                                hookSeq,
                                hookAt,
                                handleAt);
                    }
                    if (!died) {
                        PackageRepairCoordinator.onFirstServiceConnected(handleAt);
                    }
                    String pkg = component.getPackageName();
                    boolean ignoreSystem = ModuleConfigStore.shouldIgnoreSystemApp(pkg);
                    // 无论 bind 初始化还是 binderDied 断开，均登记连接弱引用用于追踪残留僵尸连接
                    AmsInspector.recordObservedConnection(connKey, connection);
                    // 1. 解决场景：省电暂停或一键暂停/恢复交叠窗口下，AMS 仍可能把滞留旧 ServiceConnection
                    //    一起唤醒造成多连接；清扫仅解绑多余连接而不修改启用列表或拉起服务，
                    //    因此去重门控统一按模块总开关（isModuleEnabled）判定，与 AmsInspector 执行层对齐。
                    // 2. 前置边界：仍严格受 dryRun、ignoreSystem 与 managed 三重门控约束。
                    boolean allowDedupe = RepairPolicy.shouldAttemptConnectionDedupe(
                            ModuleConfigStore.isModuleEnabled(),
                            ModuleConfigStore.isDryRun(),
                            ignoreSystem,
                            ModuleConfigStore.isManaged(component));
                    if (!died) {
                        Object existing = AmsInspector.getKnownConnection(connKey);
                        boolean existingBound = existing != null
                                && AmsInspector.isConnectionBound(existing);
                        if (!hasInterface && existingBound && existing != connection) {
                            // 新连接初始化失败但旧连接仍然持有服务接口：保留旧连接，避免把失败重绑放大成整包关开；
                            // 若允许去重则仍调度一次清扫，清理可能残留在 AMS 中的失败额外连接。
                            if (allowDedupe && !pauseUnbind) {
                                AmsInspector.scheduleDuplicateSweep(component, "failed_init_extra");
                            }
                            if (ModuleConfigStore.isDebugCacheEnabled()) {
                                EventLogBuffer.log("ignore failed initializeService, existing connection still bound: "
                                        + component.flattenToShortString()
                                        + " old=" + AmsInspector.connId(existing)
                                        + " new=" + AmsInspector.connId(connection));
                            }
                            return;
                        }
                        if (allowDedupe && ((existing != null && existing != connection)
                                || AmsInspector.hasMultipleKnownActiveConnections(connKey))) {
                            if (pauseUnbind) {
                                EventLogBuffer.event("调试",
                                        "重复连接解绑已暂停: " + component.flattenToShortString()
                                                + " old=" + AmsInspector.connId(existing)
                                                + " new=" + AmsInspector.connId(connection),
                                        "action=duplicate_unbind_paused");
                            } else {
                                AmsInspector.scheduleDuplicateSweep(component, "init");
                            }
                        } else if (existing != null && existing != connection
                                && !existingBound && ModuleConfigStore.isDebugCacheEnabled()) {
                            EventLogBuffer.log("stale duplicate connection already dead: "
                                    + component.flattenToShortString()
                                    + " old=" + AmsInspector.connId(existing)
                                    + " new=" + AmsInspector.connId(connection));
                        }
                        AmsInspector.putKnownConnection(connKey, connection);
                        onInitializeService(component, finalCrashed, hasInterface,
                                bindProbeAvailable, probeStrategy, connection);
                    } else {
                        Object existing = AmsInspector.getKnownConnection(connKey);
                        if (existing == null || existing == connection
                                || !AmsInspector.isConnectionBound(existing)) {
                            AmsInspector.putKnownConnection(connKey, connection);
                        }
                        onBinderDied(component, finalCrashed, hasInterface, connection);
                    }
                } catch (Throwable t) {
                    EventLogBuffer.event("失败", "事件处理异常: " + t);
                }
            });
        } catch (Throwable t) {
            EventLogBuffer.event("失败", "事件读取失败: " + t);
        }
    }

    private static void onBinderDied(ComponentName component, boolean crashed,
            boolean hasInterface, Object connection) {
        String key = component.flattenToString();
        long now = SystemClock.elapsedRealtime();

        if (ModuleConfigStore.shouldIgnoreSystemApp(component.getPackageName())) {
            EventLogBuffer.log("ignore binderDied for system app: " + key);
            return;
        }
        if (!ModuleConfigStore.isManaged(component)) {
            Long lastNonManaged = sLastDied.get(key);
            if (lastNonManaged != null && now - lastNonManaged < DEDUPE_MS) {
                return;
            }
            sLastDied.put(key, now);
            EventLogBuffer.eventNonManaged(key, "未锁定服务挂掉(忽略) crashed=" + crashed);
            return;
        }
        if (ModuleConfigStore.getContext() == null) {
            EventLogBuffer.event("失败", "缺少系统 Context，忽略: " + key);
            return;
        }
        if (!ModuleConfigStore.isPackageUsable(component.getPackageName())) {
            EventLogBuffer.eventSkip("died:unavailable:" + component.getPackageName(), "检测",
                    "跳过不可用包的断开: " + key);
            return;
        }

        Object currentBound = AmsInspector.findBoundConnection(component);
        boolean newerConnectionBound = currentBound != null;
        if (newerConnectionBound) {
            AmsInspector.clearCrashedMarker(currentBound, component);
            // 1. 解决场景：Android 原生 binderDied 只移出 mBoundServices 而不调用 unbindService，
            //    导致已死亡的旧连接对象作为僵尸 ServiceConnection 长期残留在 AMS 中；若后续应用
            //    重建或切换连接会直接被连带唤醒形成双连接。
            // 2. 前置条件与边界：仅当新连接已绑定（currentBound != connection）且通过全部去重门控时，
            //    调度一次清扫任务清理该僵尸连接；未开启暂停解绑开关时才实际执行。
            // 3. 兜底策略：若新连接也在清扫等待期间死亡，planMultiConnectionSweep 会自动退让为 WAIT/GIVE_UP，
            //    绝不会影响后续正常的崩溃重启流程。
            if (currentBound != connection
                    && RepairPolicy.shouldAttemptConnectionDedupe(
                            ModuleConfigStore.isModuleEnabled(),
                            ModuleConfigStore.isDryRun(),
                            ModuleConfigStore.shouldIgnoreSystemApp(component.getPackageName()),
                            ModuleConfigStore.isManaged(component))
                    && !ModuleConfigStore.isDebugPauseUnbind()) {
                AmsInspector.scheduleDuplicateSweep(component, "stale_binder_died");
            }
        } else {
            Long last = sLastDied.get(key);
            if (last != null && now - last < DEDUPE_MS) {
                return;
            }
            sLastDied.put(key, now);
        }

        ServiceRepairStateMachine machine = PackageRepairCoordinator.getMachine(key);
        int fastFail = machine == null ? 0 : machine.getFastFailCount();
        // 高次快速失败循环期间且未开调试开关时跳过全系统进程/服务枚举，降低反复崩溃下的 Binder IPC 与耗电
        String processSummary = RepairPolicy.shouldCollectProcessSummaryOnDeath(
                fastFail, ModuleConfigStore.isDebugCacheEnabled())
                ? ModuleConfigStore.getPackageProcessSummary(component.getPackageName())
                : ("runningPids=skipped(fastFail=" + fastFail + ")");

        EventLogBuffer.event("检测", "崩溃/断开: " + key,
                "hook=binderDied conn=" + AmsInspector.connId(connection)
                        + " crashed=" + crashed
                        + " iface=" + hasInterface
                        + " enabled=" + ModuleConfigStore.isModuleEnabled()
                        + " pause=" + ModuleConfigStore.getKeepAlivePauseReasonLabel()
                        + " dryRun=" + ModuleConfigStore.isDryRun()
                        + " " + processSummary
                        + " " + ModuleConfigStore.getPowerStateSummary());
        PackageRepairCoordinator.handleServiceEvent(component,
                ServiceRepairStateMachine.Event.binderDied(newerConnectionBound));
    }

    private static void onInitializeService(ComponentName component, boolean crashed,
            boolean hasInterface, boolean bindProbeAvailable, String probeStrategy,
            Object connection) {
        String key = component.flattenToString();
        long now = SystemClock.elapsedRealtime();
        boolean success = !crashed && hasInterface;
        InitEventRecord lastInit = sLastInit.get(key);
        if (lastInit != null && RepairPolicy.shouldDedupeInit(
                lastInit.at, lastInit.success, lastInit.connection == connection,
                now, success, DEDUPE_MS)) {
            return;
        }
        sLastInit.put(key, new InitEventRecord(now, success, connection));

        if (!ModuleConfigStore.isManaged(component)) {
            EventLogBuffer.eventNonManaged(key, success
                    ? "未锁定服务连接(忽略)"
                    : "未锁定服务重绑失败(忽略) crashed=" + crashed + ", iface=" + hasInterface
                            + ", probe=" + probeStrategy);
            return;
        }
        if (!bindProbeAvailable && !crashed) {
            EventLogBuffer.eventSkip("init:probe-unknown:" + key, "警告",
                    "initializeService 绑定状态不可读，跳过重绑失败判定: " + key
                            + " | probe=" + probeStrategy);
            return;
        }

        if (success) {
            EventLogBuffer.log("[服务] initializeService 成功: " + key
                    + " conn=" + AmsInspector.connId(connection) + " probe=" + probeStrategy);
        } else {
            EventLogBuffer.event("检测", "重绑失败: " + key,
                    "hook=initializeService conn=" + AmsInspector.connId(connection)
                            + " crashed=" + crashed + " iface=" + hasInterface
                            + " probe=" + probeStrategy);
        }
        PackageRepairCoordinator.handleServiceEvent(component,
                ServiceRepairStateMachine.Event.initialized(success));
    }

    private static void writeHeartbeatOnce(String reason) {
        Context context = ModuleConfigStore.getContextOrSystem();
        if (context == null) {
            if (sHeartbeatTracker.onWriteFailure()) {
                scheduleHeartbeatRetry();
            } else {
                EventLogBuffer.log("heartbeat write deferred (context null, retry limit reached)");
            }
            return;
        }
        try {
            int bootCount = Settings.Global.getInt(
                    context.getContentResolver(), SETTING_BOOT_COUNT, -1);
            if (!sHeartbeatTracker.shouldWrite(bootCount)) {
                return;
            }
            boolean ok = Settings.Secure.putString(context.getContentResolver(), KEY_LOADED,
                    bootCount + "|1");
            if (ok) {
                sHeartbeatTracker.onWriteSuccess(bootCount);
                EventLogBuffer.log("[配置] 心跳已写入, bootCount=" + bootCount + " (" + reason + ")");
            } else {
                if (sHeartbeatTracker.onWriteFailure()) {
                    scheduleHeartbeatRetry();
                } else {
                    EventLogBuffer.log("heartbeat write returned false, retry limit reached");
                }
            }
        } catch (Throwable t) {
            if (sHeartbeatTracker.onWriteFailure()) {
                EventLogBuffer.log("heartbeat write deferred (system not ready): " + t);
                scheduleHeartbeatRetry();
            } else {
                EventLogBuffer.log("heartbeat auto-retry exhausted, waiting for passive/broadcast trigger: " + t);
            }
        }
    }

    private static void scheduleHeartbeatRetry() {
        Handler handler = sHandler;
        if (sHeartbeatRetryPending || handler == null) {
            return;
        }
        sHeartbeatRetryPending = true;
        handler.postDelayed(() -> {
            sHeartbeatRetryPending = false;
            writeHeartbeatOnce("retry");
        }, HEARTBEAT_RETRY_DELAY_MS);
    }

    private static void ensureObserver() {
        Context ctx = ModuleConfigStore.getContext();
        Handler handler = sHandler;
        if (ctx == null || handler == null) {
            return;
        }
        writeHeartbeatOnce("observer_check");
        EventLogBuffer.flushEventsNow();
        ensureCommandReceiver();
        ensurePowerSaveReceiver();
        if (sObserver != null) {
            return;
        }
        try {
            ContentResolver resolver = ctx.getContentResolver();
            if (ModuleConfigStore.getLastObservedEnabled() == null) {
                ModuleConfigStore.setLastObservedEnabled(ModuleConfigStore.readEnabled());
            }
            sObserver = new ContentObserver(new Handler(handler.getLooper())) {
                @Override
                public void onChange(boolean selfChange, Uri uri) {
                    String key = uri == null ? null : uri.getLastPathSegment();
                    if (SETTING_BOOT_COUNT.equals(key)) {
                        writeHeartbeatOnce("boot_count变更");
                        return;
                    }
                    if (SETTING_ENABLED.equals(key)) {
                        PackageRepairCoordinator.onEnabledListChanged();
                        return;
                    }
                    if (SETTING_ACCESSIBILITY_ENABLED.equals(key)) {
                        PackageRepairCoordinator.onAccessibilitySwitchChanged();
                        return;
                    }
                    if (KEY_DEBUG_KILL.equals(key)) {
                        scheduleDebugKill();
                        return;
                    }
                    if (KEY_DEBUG_CMD.equals(key)) {
                        handleDebugCommandSetting();
                        return;
                    }
                    if (KEY_SCAN.equals(key)) {
                        scheduleScan(0L, "manual scan");
                        return;
                    }
                    if (KEY_DRY_RUN.equals(key)) {
                        String prev = ModuleConfigStore.getDryRunCache();
                        String next = ModuleConfigStore.readSecure(KEY_DRY_RUN);
                        ModuleConfigStore.setDryRunCache(next);
                        if ("1".equals(prev) && !"1".equals(next)
                                && ModuleConfigStore.isModuleEnabled()) {
                            PackageRepairCoordinator.syncMachines("dry_run_off");
                        }
                        return;
                    }
                    if (KEY_DEBUG.equals(key)) {
                        boolean wasDebug = ModuleConfigStore.isDebugCacheEnabled();
                        ModuleConfigStore.refreshDebugCache();
                        if (!wasDebug && ModuleConfigStore.isDebugCacheEnabled()) {
                            HookPerfStats.resetAll();
                        }
                        return;
                    }
                    if (KEY_TOAST.equals(key)) {
                        ModuleConfigStore.refreshToastCache();
                        return;
                    }
                    if (KEY_FIX_MODE.equals(key)) {
                        ModuleConfigStore.refreshFixModeCache();
                        return;
                    }
                    if (KEY_FIX_DISABLED.equals(key)) {
                        ModuleConfigStore.refreshFixDisabledCache();
                        return;
                    }
                    if (KEY_IGNORE_SYSTEM.equals(key)) {
                        ModuleConfigStore.refreshIgnoreSystemCache();
                        return;
                    }
                    if (KEY_PAUSE_IN_POWER_SAVE.equals(key)) {
                        String prev = ModuleConfigStore.getPauseInPowerSaveCache();
                        String next = ModuleConfigStore.readSecure(KEY_PAUSE_IN_POWER_SAVE);
                        ModuleConfigStore.setPauseInPowerSaveCache(next);
                        if (prev == null || !prev.equals(next)) {
                            reevaluatePowerSavePause("setting_pause_power_save");
                        }
                        return;
                    }
                    if (KEY_ONE_KEY_SNAPSHOT.equals(key)) {
                        String prev = ModuleConfigStore.getOneKeySnapshotCache();
                        String next = ModuleConfigStore.readSecure(KEY_ONE_KEY_SNAPSHOT);
                        String normNext = next == null ? "" : next;
                        ModuleConfigStore.setOneKeySnapshotCache(normNext);
                        if (prev != null && !prev.equals(normNext)) {
                            PackageRepairCoordinator.syncMachines("one_key_snapshot_setting");
                        }
                        return;
                    }
                    if (KEY_HIDE_ENABLE.equals(key)) {
                        ModuleConfigStore.refreshHideEnableCache();
                        if (ModuleConfigStore.isHideEnabled()
                                && !ModuleConfigStore.getHideSpoofPackagesSet().isEmpty()) {
                            AccessibilityHideGuard.refreshSpoofTargetIfNeeded(false);
                        }
                        return;
                    }
                    if (KEY_HIDE_PACKAGES.equals(key)) {
                        ModuleConfigStore.refreshHidePackagesCache();
                        return;
                    }
                    if (KEY_HIDE_SPOOF_PACKAGES.equals(key)) {
                        ModuleConfigStore.refreshHideSpoofPackagesCache();
                        if (ModuleConfigStore.isHideEnabled()
                                && !ModuleConfigStore.getHideSpoofPackagesSet().isEmpty()) {
                            AccessibilityHideGuard.refreshSpoofTargetIfNeeded(false);
                        }
                        return;
                    }
                    if (KEY_HIDE_VISIBLE_MODE.equals(key)) {
                        ModuleConfigStore.refreshHideVisibleModeCache();
                        AccessibilityHideGuard.invalidateAndRebuildVisibleSnapshots();
                        return;
                    }
                    if (KEY_HIDE_VISIBLE_SERVICES.equals(key)) {
                        ModuleConfigStore.refreshHideVisibleServicesCache();
                        AccessibilityHideGuard.invalidateAndRebuildVisibleSnapshots();
                        return;
                    }
                    if (SETTING_LOW_POWER.equals(key)
                            || (ModuleConfigStore.isColorOsSuperPowerSupported()
                            && RepairPolicy.isSuperPowerSaveKey(key))) {
                        reevaluatePowerSavePause("setting:" + key);
                        return;
                    }
                    if (KEY_DEBUG_PAUSE_UNBIND.equals(key)) {
                        ModuleConfigStore.refreshDebugPauseUnbindCache();
                        return;
                    }
                    if (KEY_ENABLE.equals(key)) {
                        String prev = ModuleConfigStore.getModuleEnabledCache();
                        String next = ModuleConfigStore.readSecure(KEY_ENABLE);
                        ModuleConfigStore.setModuleEnabledCache(next);
                        if (prev != null && prev.equals(next)) {
                            EventLogBuffer.log("KEY_ENABLE observer unchanged, skip redundant sync: " + next);
                            return;
                        }
                        PackageRepairCoordinator.syncMachines("module_enabled_setting");
                    } else if (KEY_SERVICES.equals(key)) {
                        String prev = ModuleConfigStore.getManagedServicesCache();
                        String next = ModuleConfigStore.readSecure(KEY_SERVICES);
                        ModuleConfigStore.setManagedServicesCache(next);
                        if (prev != null && prev.equals(next)) {
                            EventLogBuffer.log("KEY_SERVICES observer unchanged, skip redundant sync: " + next);
                            return;
                        }
                        PackageRepairCoordinator.syncMachines("managed_setting");
                    }
                }
            };
            ModuleConfigStore.registerObservers(resolver, sObserver);
            sObserverAttempts = 0;
            EventLogBuffer.log("[配置] 配置监听已注册 (含 boot_count 实时同步)");
            ModuleConfigStore.warmupCaches();
            reevaluatePowerSavePause("observer_ready");
            writeHeartbeatOnce("observer_ready");

            long sinceBoot = SystemClock.elapsedRealtime();
            long remainingBoot = PackageRepairCoordinator.getRemainingBootGraceMs(
                    sinceBoot, PackageRepairCoordinator.getFirstServiceConnectAt());
            if (remainingBoot > 0L) {
                PackageRepairCoordinator.syncMachines("observer_ready");
                PackageRepairCoordinator.schedulePostBootCheck(remainingBoot + 1000L);
            } else if (sHotReloadCount > 0) {
                handler.postDelayed(() -> PackageRepairCoordinator.syncMachines("hot_reload_init"),
                        SCAN_CONFIG_DELAY_MS);
            } else {
                PackageRepairCoordinator.syncMachines("observer_ready");
            }
        } catch (Throwable t) {
            sObserver = null;
            sObserverAttempts++;
            EventLogBuffer.log("register observer deferred (" + sObserverAttempts + "): " + t);
            if (sContextRetryCount >= MAX_INIT_RETRY && sObserverAttempts <= 3) {
                handler.postDelayed(AutoRepairEntry::ensureObserver, 5000L);
            } else if (sContextRetryCount >= MAX_INIT_RETRY) {
                EventLogBuffer.event("失败", "配置监听注册失败 (" + sObserverAttempts + "): " + t);
            }
        }
    }

    private static void scheduleReceiverInit() {
        if (ModuleConfigStore.getContext() == null) {
            ModuleConfigStore.getSystemContext();
        }
        if (ModuleConfigStore.getContext() != null) {
            ensureCommandReceiver();
            ensurePowerSaveReceiver();
            ensureObserver();
        }
        if ((sCommandReceiver == null || sObserver == null)
                && sContextRetryCount < MAX_INIT_RETRY) {
            sContextRetryCount++;
            Handler handler = sHandler;
            if (handler != null) {
                handler.postDelayed(AutoRepairEntry::scheduleReceiverInit, INIT_RETRY_DELAY_MS);
            }
        }
    }

    private static synchronized void ensureCommandReceiver() {
        if (sCommandReceiver != null) {
            return;
        }
        Context ctx = ModuleConfigStore.getContextOrSystem();
        if (ctx == null) {
            return;
        }
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    if (!ACTION_SERVICE_CMD.equals(intent.getAction())) return;
                    String payload = intent.getStringExtra(EXTRA_PAYLOAD);
                    if (payload == null || payload.isEmpty()) return;
                    final ResultReceiver resultReceiver = extractResultReceiver(intent);
                    EventLogBuffer.log("received broadcast cmd: " + payload);
                    Handler handler = sHandler;
                    if (handler != null) {
                        handler.post(() -> {
                            try {
                                applyServiceCommand(payload, resultReceiver);
                            } catch (Throwable t) {
                                EventLogBuffer.event("失败", "广播指令执行异常: " + t);
                            }
                        });
                    } else {
                        applyServiceCommand(payload, resultReceiver);
                    }
                }
            };
            IntentFilter filter = new IntentFilter(ACTION_SERVICE_CMD);
            boolean registered = false;
            if (Build.VERSION.SDK_INT >= 33) {
                try {
                    ctx.registerReceiver(receiver, filter, PERMISSION_SEND_CMD, sHandler,
                            Context.RECEIVER_EXPORTED);
                    registered = true;
                } catch (Throwable t) {
                    EventLogBuffer.log("registerReceiver with permission failed: " + t
                            + ", retrying without permission");
                }
                if (!registered) {
                    try {
                        ctx.registerReceiver(receiver, filter, null, sHandler,
                                Context.RECEIVER_EXPORTED);
                        registered = true;
                    } catch (Throwable t2) {
                        EventLogBuffer.log("registerReceiver without permission failed: " + t2);
                    }
                }
            } else {
                try {
                    ctx.registerReceiver(receiver, filter, PERMISSION_SEND_CMD, sHandler);
                    registered = true;
                } catch (Throwable t) {
                    EventLogBuffer.log("registerReceiver with permission failed: " + t
                            + ", retrying without permission");
                }
                if (!registered) {
                    try {
                        ctx.registerReceiver(receiver, filter, null, sHandler);
                        registered = true;
                    } catch (Throwable t2) {
                        EventLogBuffer.log("registerReceiver without permission failed: " + t2);
                    }
                }
            }
            if (registered) {
                sCommandReceiver = receiver;
                EventLogBuffer.log("[配置] 系统广播指令监听已就绪 (方案A)");
            }
        } catch (Throwable t) {
            EventLogBuffer.event("失败", "注册广播接收器异常: " + t);
        }
    }

    /**
     * 动态监听系统普通省电模式广播 {@link PowerManager#ACTION_POWER_SAVE_MODE_CHANGED}（零轮询）。
     *
     * <p>1. 解决场景：各 ROM 普通省电最终都会同步切换 {@code PowerManager.isPowerSaveMode()} 并发送
     *    该标准系统广播，避免在热路径中轮询。
     * <p>2. 前置边界：与 {@code Global.low_power} 的 ContentObserver 共用同一个单线程状态迁移入口
     *    {@link #reevaluatePowerSavePause(String)}，内部做前后态去重，双重触发只生效一次。
     */
    private static synchronized void ensurePowerSaveReceiver() {
        if (sPowerSaveReceiver != null) {
            return;
        }
        Context ctx = ModuleConfigStore.getContextOrSystem();
        if (ctx == null) {
            return;
        }
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null
                            || !PowerManager.ACTION_POWER_SAVE_MODE_CHANGED.equals(intent.getAction())) {
                        return;
                    }
                    Handler handler = sHandler;
                    if (handler != null) {
                        handler.post(() -> reevaluatePowerSavePause("broadcast_power_save"));
                    } else {
                        reevaluatePowerSavePause("broadcast_power_save");
                    }
                }
            };
            IntentFilter filter = new IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, filter, null, sHandler, Context.RECEIVER_EXPORTED);
            } else {
                ctx.registerReceiver(receiver, filter, null, sHandler);
            }
            sPowerSaveReceiver = receiver;
            EventLogBuffer.log("[配置] 系统省电广播监听已就绪");
        } catch (Throwable t) {
            EventLogBuffer.log("register power save receiver failed: " + t);
        }
    }

    /**
     * 评估并同步省电 / 超级省电运行期暂停状态（仅在 A11yAutoRepair 单线程 Handler 上调用）。
     *
     * <p>1. 解决的真实场景与 OEM 行为：
     *    ColorOS/HyperOS/OriginOS/EMUI 等进入超级省电时会自动限制第三方应用与无障碍服务；
     *    若继续按普通崩溃不断强杀或写 {@code ENABLED_ACCESSIBILITY_SERVICES}，不仅会与系统省电策略对抗
     *    造成无效唤醒耗电，还可能把退避计数刷满。进入普通省电且用户开启对应开关时同理需要退让。
     * <p>2. 前置假设与判断边界：
     *    - 首次初始化采样（{@code !sPowerSaveInitialized}）只静默对齐内存暂停态与日志，绝不在开机或热重载时弹 Toast；
     *    - 超级省电优先级高于普通省电：当系统同时置位超级省电与 {@code low_power=1} 时，以超级省电为准；
     *      从超级省电退回普通省电时，若普通省电暂停开关开启则无缝维持暂停，不中途抢跑巡检；
     *    - 模块总开关未开启时，只刷新电源采样缓存，不触发状态机或弹提示。
     * <p>3. 兜底补偿策略：
     *    - 退出省电暂停回到 {@code POWER_PAUSE_NONE} 时，若未处于「一键暂停」状态，自动安排 2s 延迟巡检
     *      {@code scheduleResumeCheck(POWER_SAVE_RESUME_DELAY_MS, "power_save_exit")}，自动补回被系统清空的
     *      锁定服务并重启省电期间崩溃的实例；
     *    - 超级省电切换默认强制弹 Toast 告知用户；普通省电切换遵循「修复提示 Toast」开关。
     */
    private static void reevaluatePowerSavePause(String trigger) {
        String activeSuperKey = ModuleConfigStore.findActiveSuperPowerSaveKey();
        boolean superActive = activeSuperKey != null;
        boolean normalActive = ModuleConfigStore.sampleNormalPowerSaveActive();
        boolean pauseInNormal = ModuleConfigStore.isPauseInPowerSaveEnabled();

        int prevReason = ModuleConfigStore.getPowerPauseReason();
        int nextReason = RepairPolicy.resolvePowerPauseState(
                superActive, normalActive, pauseInNormal);
        ModuleConfigStore.updateCachedPowerState(superActive, normalActive, nextReason);

        if (!sPowerSaveInitialized) {
            sPowerSaveInitialized = true;
            if (nextReason != RepairPolicy.POWER_PAUSE_NONE && ModuleConfigStore.isModuleEnabled()) {
                EventLogBuffer.event("省电",
                        "初始化检测到" + (nextReason == RepairPolicy.POWER_PAUSE_SUPER
                                ? "超级省电模式" : "省电模式") + "开启，保活保持暂停",
                        "action=power_pause_init trigger=" + trigger
                                + " pause=" + RepairPolicy.powerPauseLabel(nextReason)
                                + (activeSuperKey != null ? " key=" + activeSuperKey : "")
                                + " lowPower=" + normalActive);
            }
            return;
        }

        if (prevReason == nextReason) {
            return;
        }

        if (!ModuleConfigStore.isModuleEnabled()) {
            EventLogBuffer.log("power state changed while module disabled: "
                    + RepairPolicy.powerPauseLabel(prevReason)
                    + " -> " + RepairPolicy.powerPauseLabel(nextReason)
                    + " (" + trigger + ")");
            return;
        }

        boolean allowToast = RepairPolicy.shouldShowPowerPauseToast(
                prevReason, nextReason, ModuleConfigStore.isToastEnabled());
        boolean forceToast = prevReason == RepairPolicy.POWER_PAUSE_SUPER
                || nextReason == RepairPolicy.POWER_PAUSE_SUPER;

        if (nextReason != RepairPolicy.POWER_PAUSE_NONE) {
            PackageRepairCoordinator.suspendAllMachines(
                    "power_pause:" + RepairPolicy.powerPauseLabel(nextReason));
            String msg;
            String toastText;
            if (nextReason == RepairPolicy.POWER_PAUSE_SUPER) {
                msg = "已进入超级省电模式，自动暂停无障碍保活";
                toastText = "超级省电已开启，已自动暂停无障碍保活";
            } else if (prevReason == RepairPolicy.POWER_PAUSE_SUPER) {
                msg = "已退出超级省电模式，普通省电中继续暂停保活";
                toastText = "已退出超级省电，普通省电中继续暂停保活";
            } else {
                msg = "已开启省电模式，暂停无障碍保活";
                toastText = "省电模式已开启，已暂停无障碍保活";
            }
            EventLogBuffer.event("省电", msg,
                    "action=power_pause_enter trigger=" + trigger
                            + " from=" + RepairPolicy.powerPauseLabel(prevReason)
                            + " to=" + RepairPolicy.powerPauseLabel(nextReason)
                            + (activeSuperKey != null ? " key=" + activeSuperKey : "")
                            + " lowPower=" + normalActive);
            if (allowToast) {
                ModuleConfigStore.showSystemToast(toastText, forceToast);
            }
            return;
        }

        if (RepairPolicy.shouldResumeCheckAfterPowerPause(prevReason, nextReason)) {
            boolean superExited = prevReason == RepairPolicy.POWER_PAUSE_SUPER;
            if (ModuleConfigStore.isOneKeyPaused()
                    && !PackageRepairCoordinator.hasAnyUnpausedManagedService()) {
                EventLogBuffer.event("省电",
                        (superExited ? "已退出超级省电模式" : "已关闭省电模式")
                                + "（锁定服务均处于一键暂停中，暂不恢复保活）",
                        "action=power_pause_exit_one_key_hold trigger=" + trigger
                                + " from=" + RepairPolicy.powerPauseLabel(prevReason));
                if (allowToast) {
                    ModuleConfigStore.showSystemToast(
                            (superExited ? "已退出超级省电" : "已关闭省电模式")
                                    + "（当前仍处于一键暂停状态）",
                            forceToast);
                }
                return;
            }
            EventLogBuffer.event("省电",
                    (superExited ? "已退出超级省电模式" : "已关闭省电模式")
                            + "，恢复无障碍保活并安排崩溃巡检",
                    "action=power_pause_exit trigger=" + trigger
                            + " from=" + RepairPolicy.powerPauseLabel(prevReason)
                            + " delayMs=" + RepairPolicy.POWER_SAVE_RESUME_DELAY_MS);
            PackageRepairCoordinator.scheduleResumeCheck(
                    RepairPolicy.POWER_SAVE_RESUME_DELAY_MS, "power_save_exit");
            if (allowToast) {
                ModuleConfigStore.showSystemToast(
                        superExited ? "已退出超级省电，无障碍保活已恢复"
                                : "已关闭省电模式，无障碍保活已恢复",
                        forceToast);
            }
        }
    }

    private static void scheduleScan(long delayMs, String reason) {
        Handler handler = sHandler;
        if (sScanPending || handler == null) {
            return;
        }
        sScanPending = true;
        handler.postDelayed(() -> {
            sScanPending = false;
            try {
                PackageRepairCoordinator.runManualScan(reason);
            } catch (Throwable t) {
                EventLogBuffer.event("失败", "扫描异常: " + t);
            }
        }, delayMs);
        EventLogBuffer.log("scan scheduled in " + delayMs + "ms (" + reason + ")");
    }

    private static void notifyCommandAck() {
        Context context = ModuleConfigStore.getContextOrSystem();
        if (context == null) {
            return;
        }
        try {
            Settings.Secure.putString(context.getContentResolver(), KEY_CMD_ACK,
                    String.valueOf(SystemClock.elapsedRealtimeNanos()));
        } catch (Throwable t) {
            EventLogBuffer.log("notifyCommandAck failed: " + t);
        }
    }

    private static void applyServiceCommand(String value, ResultReceiver receiver) {
        if (value == null || value.isEmpty()) {
            return;
        }
        int hash = value.lastIndexOf('#');
        String body = hash > 0 ? value.substring(0, hash) : value;
        writeHeartbeatOnce("ping".equals(body) ? "ping唤醒" : "cmd:" + body);

        if ("ping".equals(body)) {
            notifyCommandAck();
            return;
        }
        if ("dump_info".equals(body)) {
            EventLogBuffer.writeModuleDump(receiver);
            notifyCommandAck();
            return;
        }
        if ("reset_perf".equals(body)) {
            HookPerfStats.resetAll();
            EventLogBuffer.log("[性能] Hook 开销观测计数已清零");
            notifyCommandAck();
            return;
        }
        if ("hide_stats".equals(body)) {
            // 只读查询防检测拦截统计，不写 Settings、不触发扫描；顺带懒预热系统读屏伪装目标供设置页展示
            AccessibilityHideGuard.refreshSpoofTargetIfNeeded(false);
            if (receiver != null) {
                try {
                    receiver.send(0, AccessibilityHideGuard.buildSelfTestResultBundle(""));
                } catch (Throwable ignored) {
                }
            }
            return;
        }
        if ("scan".equals(body)) {
            scheduleScan(0L, "manual scan");
            EventLogBuffer.event("扫描", "收到手动扫描指令");
            notifyCommandAck();
            return;
        }
        if ("one_key_pause".equals(body)) {
            handleOneKeyPauseCommand();
            return;
        }
        if ("one_key_resume".equals(body)) {
            handleOneKeyResumeCommand();
            return;
        }

        int colon = body.indexOf(':');
        if (colon <= 0) {
            return;
        }
        String action = body.substring(0, colon);
        String component = body.substring(colon + 1);

        if ("pull_logs".equals(action)) {
            EventLogBuffer.handlePullLogsCommand(component, receiver);
            return;
        }
        if ("ack_logs".equals(action)) {
            EventLogBuffer.handleAckLogsCommand(component);
            return;
        }

        Context ctx = ModuleConfigStore.getContext();
        if ("enable_module".equals(action)) {
            boolean enable = "1".equals(component);
            String newVal = enable ? "1" : "0";
            String prev = ModuleConfigStore.getModuleEnabledCache() != null
                    ? ModuleConfigStore.getModuleEnabledCache()
                    : ModuleConfigStore.readConfig(KEY_ENABLE);
            boolean changed = !newVal.equals(prev);
            ModuleConfigStore.setModuleEnabledCache(newVal);
            if (ctx != null && (changed || !newVal.equals(ModuleConfigStore.readSecure(KEY_ENABLE)))) {
                try {
                    Settings.Secure.putString(ctx.getContentResolver(), KEY_ENABLE, newVal);
                } catch (Throwable ignored) {
                }
            }
            if (changed) {
                EventLogBuffer.event("配置", enable ? "模块已启用 (广播指令)" : "模块已停用 (广播指令)");
                PackageRepairCoordinator.syncMachines("enable_module cmd");
            }
            notifyCommandAck();
            return;
        }

        if ("dry_run".equals(action)) {
            String newVal = "1".equals(component) ? "1" : "0";
            String prev = ModuleConfigStore.getDryRunCache() != null
                    ? ModuleConfigStore.getDryRunCache()
                    : ModuleConfigStore.readConfig(KEY_DRY_RUN);
            ModuleConfigStore.setDryRunCache(newVal);
            if (ctx != null && !newVal.equals(ModuleConfigStore.readSecure(KEY_DRY_RUN))) {
                try {
                    Settings.Secure.putString(ctx.getContentResolver(), KEY_DRY_RUN, newVal);
                } catch (Throwable ignored) {
                }
            }
            if ("1".equals(prev) && !"1".equals(newVal) && ModuleConfigStore.isModuleEnabled()) {
                PackageRepairCoordinator.syncMachines("dry_run_cmd_off");
            }
            notifyCommandAck();
            return;
        }

        if ("debug".equals(action)) {
            boolean wasDebug = ModuleConfigStore.isDebugCacheEnabled();
            String newVal = "1".equals(component) ? "1" : "0";
            ModuleConfigStore.setDebugCache(newVal);
            if (!wasDebug && "1".equals(newVal)) {
                HookPerfStats.resetAll();
            }
            if (ctx != null && !newVal.equals(ModuleConfigStore.readSecure(KEY_DEBUG))) {
                try {
                    Settings.Secure.putString(ctx.getContentResolver(), KEY_DEBUG, newVal);
                } catch (Throwable ignored) {
                }
            }
            notifyCommandAck();
            return;
        }

        if ("toast".equals(action)) {
            String newVal = "1".equals(component) ? "1" : "0";
            ModuleConfigStore.setToastCache(newVal);
            if (ctx != null && !newVal.equals(ModuleConfigStore.readSecure(KEY_TOAST))) {
                try {
                    Settings.Secure.putString(ctx.getContentResolver(), KEY_TOAST, newVal);
                } catch (Throwable ignored) {
                }
            }
            notifyCommandAck();
            return;
        }

        if ("sync_services".equals(action)) {
            String prev = ModuleConfigStore.getManagedServicesCache() != null
                    ? ModuleConfigStore.getManagedServicesCache()
                    : ModuleConfigStore.readConfig(KEY_SERVICES);
            boolean changed = !component.equals(prev);
            ModuleConfigStore.setManagedServicesCache(component);
            Set<String> managedKeys = new LinkedHashSet<>();
            for (ComponentKey key : EnabledListDelta.parse(component)) {
                managedKeys.add(key.flatten());
            }
            PackageRepairCoordinator.retainUserDisabledForManaged(managedKeys);
            if (ctx != null && (changed || !component.equals(ModuleConfigStore.readSecure(KEY_SERVICES)))) {
                try {
                    Settings.Secure.putString(ctx.getContentResolver(), KEY_SERVICES, component);
                } catch (Throwable ignored) {
                }
            }
            if (changed) {
                PackageRepairCoordinator.syncMachines("sync_services cmd");
                EventLogBuffer.event("配置", "模块已生效最新锁定列表: " + component);
            } else {
                EventLogBuffer.log("sync_services unchanged: " + component);
            }
            notifyCommandAck();
            return;
        }

        if ("sync_fixmode".equals(action)) {
            int sep = component.indexOf('#');
            String modeStr = sep >= 0 ? component.substring(0, sep) : component;
            String disabled = sep >= 0 ? component.substring(sep + 1) : "";
            String prevMode = ModuleConfigStore.getFixModeCache() != null
                    ? ModuleConfigStore.getFixModeCache()
                    : ModuleConfigStore.readConfig(KEY_FIX_MODE);
            String prevDisabled = ModuleConfigStore.getFixDisabledCache() != null
                    ? ModuleConfigStore.getFixDisabledCache()
                    : ModuleConfigStore.readConfig(KEY_FIX_DISABLED);
            boolean changed = !modeStr.equals(prevMode) || !disabled.equals(prevDisabled);
            ModuleConfigStore.setFixModeCache(modeStr);
            ModuleConfigStore.setFixDisabledCache(disabled);
            if (ctx != null) {
                try {
                    Settings.Secure.putString(ctx.getContentResolver(), KEY_FIX_MODE, modeStr);
                    Settings.Secure.putString(ctx.getContentResolver(), KEY_FIX_DISABLED, disabled);
                } catch (Throwable ignored) {
                }
            }
            if (changed) {
                EventLogBuffer.event("配置", "模块已生效强杀配置: fixmode=" + modeStr);
            } else {
                EventLogBuffer.log("sync_fixmode unchanged: fixmode=" + modeStr);
            }
            notifyCommandAck();
            return;
        }

        if ("sync_ignore_system".equals(action)) {
            String prev = ModuleConfigStore.getIgnoreSystemCache() != null
                    ? ModuleConfigStore.getIgnoreSystemCache()
                    : ModuleConfigStore.readConfig(KEY_IGNORE_SYSTEM);
            boolean changed = !component.equals(prev);
            ModuleConfigStore.setIgnoreSystemCache(component);
            if (ctx != null) {
                try {
                    Settings.Secure.putString(ctx.getContentResolver(), KEY_IGNORE_SYSTEM, component);
                } catch (Throwable ignored) {
                }
            }
            if (changed) {
                EventLogBuffer.event("配置", "模块已生效忽略系统应用配置: ignoreSystem=" + component);
            } else {
                EventLogBuffer.log("sync_ignore_system unchanged: ignoreSystem=" + component);
            }
            notifyCommandAck();
            return;
        }

        if ("sync_pause_power_save".equals(action)) {
            String newVal = "1".equals(component) ? "1" : "0";
            String prev = ModuleConfigStore.getPauseInPowerSaveCache() != null
                    ? ModuleConfigStore.getPauseInPowerSaveCache()
                    : ModuleConfigStore.readConfig(KEY_PAUSE_IN_POWER_SAVE);
            boolean changed = !newVal.equals(prev);
            ModuleConfigStore.setPauseInPowerSaveCache(newVal);
            if (ctx != null && !newVal.equals(ModuleConfigStore.readSecure(KEY_PAUSE_IN_POWER_SAVE))) {
                ModuleConfigStore.writeSecureSetting(KEY_PAUSE_IN_POWER_SAVE, newVal);
            }
            if (changed) {
                EventLogBuffer.event("配置",
                        "模块已生效省电暂停配置: pauseInPowerSave=" + ("1".equals(newVal)));
                reevaluatePowerSavePause("sync_pause_power_save_cmd");
            } else {
                EventLogBuffer.log("sync_pause_power_save unchanged: " + newVal);
            }
            notifyCommandAck();
            return;
        }

        if ("sync_hide".equals(action) || "sync_hide_v2".equals(action)) {
            String prevEnable = ModuleConfigStore.getHideEnableCache() != null
                    ? ModuleConfigStore.getHideEnableCache()
                    : ModuleConfigStore.readConfig(KEY_HIDE_ENABLE);
            String prevPkgs = ModuleConfigStore.getHidePackagesCache() != null
                    ? ModuleConfigStore.getHidePackagesCache()
                    : ModuleConfigStore.readConfig(KEY_HIDE_PACKAGES);
            String prevSpoofPkgs = ModuleConfigStore.getHideSpoofPackagesCache() != null
                    ? ModuleConfigStore.getHideSpoofPackagesCache()
                    : ModuleConfigStore.readConfig(KEY_HIDE_SPOOF_PACKAGES);
            String prevVisibleMode = ModuleConfigStore.getHideVisibleModeCache() != null
                    ? ModuleConfigStore.getHideVisibleModeCache()
                    : ModuleConfigStore.readConfig(KEY_HIDE_VISIBLE_MODE);
            String prevVisibleServices = ModuleConfigStore.getHideVisibleServicesCache() != null
                    ? ModuleConfigStore.getHideVisibleServicesCache()
                    : ModuleConfigStore.readConfig(KEY_HIDE_VISIBLE_SERVICES);

            AccessibilityHideGuard.SyncHidePayload parsed = "sync_hide_v2".equals(action)
                    ? AccessibilityHideGuard.parseSyncHideV2Payload(component)
                    : AccessibilityHideGuard.parseSyncHidePayload(
                            component, prevSpoofPkgs, prevVisibleMode, prevVisibleServices);
            String normEnable = parsed.enable;
            String pkgs = parsed.hidePackages;
            String spoofPkgs = parsed.spoofPackages;
            String visibleMode = parsed.visibleMode;
            String visibleServices = parsed.visibleServices;

            boolean visibleCfgChanged = !visibleMode.equals(
                    AccessibilityHideGuard.normalizeVisibleMode(prevVisibleMode))
                    || !visibleServices.equals(prevVisibleServices == null ? "" : prevVisibleServices);
            boolean changed = !normEnable.equals(prevEnable)
                    || !pkgs.equals(prevPkgs == null ? "" : prevPkgs)
                    || !spoofPkgs.equals(prevSpoofPkgs == null ? "" : prevSpoofPkgs)
                    || visibleCfgChanged;

            ModuleConfigStore.setHideEnableCache(normEnable);
            ModuleConfigStore.setHidePackagesCache(pkgs);
            ModuleConfigStore.setHideSpoofPackagesCache(spoofPkgs);
            ModuleConfigStore.setHideVisibleModeCache(visibleMode);
            ModuleConfigStore.setHideVisibleServicesCache(visibleServices);
            if (ctx != null) {
                ModuleConfigStore.writeSecureSetting(KEY_HIDE_ENABLE, normEnable);
                ModuleConfigStore.writeSecureSetting(KEY_HIDE_PACKAGES, pkgs);
                ModuleConfigStore.writeSecureSetting(KEY_HIDE_SPOOF_PACKAGES, spoofPkgs);
                ModuleConfigStore.writeSecureSetting(KEY_HIDE_VISIBLE_MODE, visibleMode);
                ModuleConfigStore.writeSecureSetting(KEY_HIDE_VISIBLE_SERVICES, visibleServices);
            }
            if (visibleCfgChanged || ("1".equals(normEnable)
                    && !ModuleConfigStore.getHideSpoofPackagesSet().isEmpty())) {
                AccessibilityHideGuard.invalidateAndRebuildVisibleSnapshots();
            }
            int pkgCount = ModuleConfigStore.getHidePackagesSet().size();
            int spoofCount = ModuleConfigStore.getHideSpoofPackagesSet().size();
            if (changed) {
                String visibleInfo = ", visibleApps=" + spoofCount
                        + ", visibleMode=" + visibleMode
                        + "(" + AccessibilityHideGuard.getCachedSpoofTargetComponent() + ")";
                EventLogBuffer.event("配置",
                        "模块已生效防无障碍检测配置: enabled=" + ("1".equals(normEnable))
                                + ", hideAll=" + pkgCount + visibleInfo);
            } else {
                EventLogBuffer.log(action + " unchanged: enabled=" + normEnable
                        + " hideAll=" + pkgCount + " visibleApps=" + spoofCount
                        + " visibleMode=" + visibleMode);
            }
            notifyCommandAck();
            return;
        }

        if ("hide_self_test_start".equals(action)) {
            int pid = -1;
            int mode = AccessibilityHideGuard.SELF_TEST_MODE_HIDE;
            int pipe = component.indexOf('|');
            String pidStr = pipe >= 0 ? component.substring(0, pipe) : component;
            String modeStr = pipe >= 0 ? component.substring(pipe + 1) : "";
            try {
                pid = Integer.parseInt(pidStr.trim());
            } catch (Throwable ignored) {
            }
            if ("visible".equalsIgnoreCase(modeStr.trim())) {
                mode = AccessibilityHideGuard.SELF_TEST_MODE_VISIBLE;
                // 在冷进程启动探测前强制刷新一次最新快照，确保可见服务与自检期望严格对齐
                AccessibilityHideGuard.invalidateAndRebuildVisibleSnapshots();
            }
            if (pid > 0) {
                AccessibilityHideGuard.startSelfTest(pid, mode);
            }
            if (receiver != null) {
                Bundle b = AccessibilityHideGuard.buildSelfTestResultBundle("");
                appendServerIdentityToSelfTestBundle(b);
                b.putBoolean("armed", pid > 0);
                try {
                    receiver.send(0, b);
                } catch (Throwable ignored) {
                }
            }
            return;
        }

        if ("hide_self_test_stop".equals(action)) {
            int pid = -1;
            try {
                pid = Integer.parseInt(component);
            } catch (Throwable ignored) {
            }
            String hitsSummary = AccessibilityHideGuard.stopSelfTest(pid);
            if (receiver != null) {
                Bundle b = AccessibilityHideGuard.buildSelfTestResultBundle(hitsSummary);
                appendServerIdentityToSelfTestBundle(b);
                try {
                    receiver.send(0, b);
                } catch (Throwable ignored) {
                }
            }
            return;
        }

        if ("debug_kill".equals(action)) {
            int slash = component.indexOf('/');
            String pkg = slash > 0 ? component.substring(0, slash) : component;
            sLastDebugKillPkg = pkg;
            sLastDebugKillAt = SystemClock.elapsedRealtime();
            String killMeta = PackageRepairCoordinator.killAppProcesses(pkg);
            EventLogBuffer.event("调试", "已触发进程强杀: " + component,
                    "action=debug_kill pkg=" + pkg + " " + killMeta);
            notifyCommandAck();
            return;
        }

        ComponentName target = ComponentName.unflattenFromString(component);
        if (target == null) {
            return;
        }
        boolean enable = "enable".equals(action);
        if (!enable && !"disable".equals(action)) {
            return;
        }
        ComponentKey targetKeyObj = ComponentKey.of(
                target.getPackageName(), target.getClassName());
        if (targetKeyObj == null) {
            return;
        }
        String targetKey = targetKeyObj.flatten();
        if (!enable) {
            PackageRepairCoordinator.markUserDisabled(targetKey, true);
            PackageRepairCoordinator.handleServiceEvent(target,
                    ServiceRepairStateMachine.Event.userDisable());
            PackageRepairCoordinator.removeFromPackageRepair(target);
        } else {
            PackageRepairCoordinator.markUserDisabled(targetKey, false);
            if (ModuleConfigStore.removeFromOneKeySnapshotIfPresent(targetKeyObj)) {
                EventLogBuffer.event("保活",
                        "手动开启暂停服务，已移出一键暂停快照并恢复保活: " + targetKey);
            }
        }

        // 手动开关同样走 SettingsWriter 串行 delta 通道，与模块自动写回共享同一把短锁及自写识别
        SettingsWriter.WriteResult writeResult = ModuleConfigStore.settingsWriter().applyDelta(
                enable ? Collections.singletonList(targetKeyObj)
                        : Collections.<ComponentKey>emptyList(),
                enable ? Collections.<ComponentKey>emptyList()
                        : Collections.singletonList(targetKeyObj));
        if (writeResult.isFailure()) {
            EventLogBuffer.event("失败",
                    "手动" + (enable ? "开启" : "关闭") + "失败："
                            + ModuleConfigStore.enabledReadSkipReason() + ": " + component);
            notifyCommandAck();
            return;
        }
        if (writeResult.isUnchanged()) {
            EventLogBuffer.log("manual command no-op: " + component);
            if (enable) {
                PackageRepairCoordinator.handleServiceEvent(target,
                        ServiceRepairStateMachine.Event.userEnable());
            }
            notifyCommandAck();
            return;
        }
        if (enable) {
            ModuleConfigStore.ensureAccessibilitySwitchOn();
            PackageRepairCoordinator.handleServiceEvent(target,
                    ServiceRepairStateMachine.Event.userEnable());
        }
        EventLogBuffer.event("保活", "手动" + (enable ? "开启" : "关闭") + ": " + component);
        notifyCommandAck();
    }

    /**
     * 处理「一键暂停」广播指令：原子保存当前已开启服务快照、挂起状态机并批量移出启用列表。
     *
     * <p>1. 解决的真实场景与竞争问题：
     *    若先关闭服务再挂起状态机，{@code onEnabledListChanged} 或正在等待 500ms 的
     *    {@code finishPackageRepairReAdd} 会把关闭动作当成崩溃/外力移除立刻补回或重启进程；
     *    另外若只读当前启用列表而忽略进行中的 500ms 修复批次，该批次成员会丢失在快照之外。
     * <p>2. 前置假设与判断边界：
     *    - 仅在 LSPosed 模块启用时执行；遵循“忽略系统应用”设置保护系统核心服务；
     *    - 严格按照「中止进行中修复并并入候选 → 持久化快照缓存与 Settings → 挂起状态机 →
     *      {@link SettingsWriter#applyDelta} 一次性批量移除」的顺序执行。
     * <p>3. 兜底补偿策略：若读取或写入 {@code ENABLED_ACCESSIBILITY_SERVICES} 失败，立即回滚
     *    新建快照（若原本为空），恢复状态机并弹出失败 Toast，绝不留下空跑的假暂停状态。
     */
    private static void handleOneKeyPauseCommand() {
        if (!ModuleConfigStore.isModuleEnabled()) {
            EventLogBuffer.log("one_key_pause skipped: module disabled");
            notifyCommandAck();
            return;
        }
        String enabled = ModuleConfigStore.readEnabled();
        if (enabled == null) {
            EventLogBuffer.event("失败", "一键暂停失败：" + ModuleConfigStore.enabledReadSkipReason());
            ModuleConfigStore.showSystemToast("一键暂停失败，无法读取启用列表", true);
            notifyCommandAck();
            return;
        }

        List<ComponentKey> inFlightBatch = PackageRepairCoordinator.abortActiveRepairAndCollectBatch();
        List<ComponentKey> targets = RepairPolicy.selectOneKeyPauseTargets(
                enabled,
                inFlightBatch,
                ModuleConfigStore.isIgnoreSystemEnabled(),
                ModuleConfigStore::isSystemPackage);
        String prevSnapshot = ModuleConfigStore.getOneKeySnapshot();
        if (targets.isEmpty()) {
            String msg = (prevSnapshot != null && !prevSnapshot.isEmpty())
                    ? "已处于一键暂停状态"
                    : "当前没有可关闭的已开启无障碍服务";
            EventLogBuffer.log("one_key_pause no targets: " + msg);
            ModuleConfigStore.showSystemToast(msg, true);
            notifyCommandAck();
            return;
        }

        String nextSnapshot = RepairPolicy.mergeOneKeySnapshot(prevSnapshot, targets);
        ModuleConfigStore.setOneKeySnapshotCache(nextSnapshot);
        ModuleConfigStore.writeSecureSetting(KEY_ONE_KEY_SNAPSHOT, nextSnapshot);
        PackageRepairCoordinator.suspendAllMachines("one_key_pause");

        SettingsWriter.WriteResult writeResult = ModuleConfigStore.settingsWriter().applyDelta(
                Collections.<ComponentKey>emptyList(), targets);
        if (writeResult.isFailure()) {
            String rollback = prevSnapshot == null ? "" : prevSnapshot;
            ModuleConfigStore.setOneKeySnapshotCache(rollback);
            ModuleConfigStore.writeSecureSetting(KEY_ONE_KEY_SNAPSHOT, rollback);
            PackageRepairCoordinator.syncMachines("one_key_pause_rollback");
            EventLogBuffer.event("失败", "一键暂停写入失败: status=" + writeResult.getStatus());
            ModuleConfigStore.showSystemToast("一键暂停失败，请重试", true);
            notifyCommandAck();
            return;
        }

        // 1. 解决的真实场景：一键暂停把目标服务移出启用列表后，清理其中因历史崩溃残留且尚未注销的
        //    僵尸 ServiceConnection，避免后续一键恢复重新拉起服务时新旧连接撞进同一个应用实例。
        // 2. 前置边界：仅清理当前已断开的旧连接（!isConnectionBound），不干扰正由系统正常移除的绑定连接。
        // 3. 兜底策略：一键恢复后的延迟巡检与 initializeService 清扫仍会做二次清扫并重建主连接握手。
        AmsInspector.unbindStaleConnectionsForBatch(targets, "one_key_pause");

        StringBuilder summary = new StringBuilder();
        for (ComponentKey key : targets) {
            if (summary.length() > 0) {
                summary.append(',');
            }
            summary.append(key.flattenShort());
        }
        EventLogBuffer.event("保活",
                "一键暂停已关闭 " + targets.size() + " 个无障碍服务: " + summary,
                "action=one_key_pause count=" + targets.size()
                        + " inFlight=" + inFlightBatch.size());
        ModuleConfigStore.showSystemToast("已一键暂停 " + targets.size() + " 个无障碍服务", true);
        notifyCommandAck();
    }

    /**
     * 处理「一键恢复」广播指令：以 delta 并集方式还原快照服务，并在 1.5s 后巡检绑定状态。
     *
     * <p>1. 解决的真实场景与竞争问题：
     *    暂停期间用户可能手动开启了其它服务，或卸载/冻结了快照里的某个应用；若整串覆盖会丢掉用户
     *    中途新开的服务，若直接写回已卸载组件会留下无效条目。
     * <p>2. 前置假设与判断边界：
     *    - 过滤掉已卸载或被冻结（{@code !isPackageUsable}）的组件；
     *    - 使用 {@link SettingsWriter#applyDelta} 追加写回，严格保留暂停期间新增的服务；
     *    - 若当前同时处于省电/超级省电暂停态，只写回恢复列表与清空一键快照，不抢先恢复保活守护，
     *      等待退出省电后再自动恢复保活。
     * <p>3. 兜底补偿策略：若 {@code applyDelta} 写入失败，保留原快照不清空并提示用户重试，
     *    防止恢复记录丢失。
     */
    private static void handleOneKeyResumeCommand() {
        String snapshot = ModuleConfigStore.getOneKeySnapshot();
        if (snapshot == null || snapshot.isEmpty()) {
            EventLogBuffer.log("one_key_resume skipped: snapshot empty");
            notifyCommandAck();
            return;
        }

        List<ComponentKey> allSaved = EnabledListDelta.parse(snapshot);
        List<ComponentKey> usableKeys = new ArrayList<>();
        int skippedUnavailable = 0;
        for (ComponentKey key : allSaved) {
            if (key == null) {
                continue;
            }
            if (ModuleConfigStore.isPackageUsable(key.getPackageName())) {
                usableKeys.add(key);
            } else {
                skippedUnavailable++;
            }
        }

        PackageRepairCoordinator.clearUserDisabledKeys(usableKeys);

        if (!usableKeys.isEmpty()) {
            SettingsWriter.WriteResult writeResult = ModuleConfigStore.settingsWriter().applyDelta(
                    usableKeys, Collections.<ComponentKey>emptyList());
            if (writeResult.isFailure()) {
                EventLogBuffer.event("失败", "一键恢复写入失败: status=" + writeResult.getStatus());
                ModuleConfigStore.showSystemToast("一键恢复失败，请重试", true);
                notifyCommandAck();
                return;
            }
            ModuleConfigStore.ensureAccessibilitySwitchOn();
        }

        ModuleConfigStore.setOneKeySnapshotCache("");
        ModuleConfigStore.writeSecureSetting(KEY_ONE_KEY_SNAPSHOT, "");

        boolean keepAliveEffective = ModuleConfigStore.isKeepAliveEffective();
        if (keepAliveEffective) {
            PackageRepairCoordinator.scheduleResumeCheck(
                    RepairPolicy.ONE_KEY_RESUME_SYNC_DELAY_MS, "one_key_resume");
        }

        StringBuilder summary = new StringBuilder();
        for (ComponentKey key : usableKeys) {
            if (summary.length() > 0) {
                summary.append(',');
            }
            summary.append(key.flattenShort());
        }
        EventLogBuffer.event("保活",
                "一键恢复已开启 " + usableKeys.size() + " 个无障碍服务"
                        + (skippedUnavailable > 0 ? "（跳过不可用 " + skippedUnavailable + " 个）" : "")
                        + (summary.length() > 0 ? ": " + summary : ""),
                "action=one_key_resume restored=" + usableKeys.size()
                        + " skipped=" + skippedUnavailable
                        + " keepAliveEffective=" + keepAliveEffective);

        String toastText = "已一键恢复 " + usableKeys.size() + " 个无障碍服务"
                + (skippedUnavailable > 0 ? "（跳过不可用 " + skippedUnavailable + " 个）" : "");
        ModuleConfigStore.showSystemToast(toastText, true);
        notifyCommandAck();
    }

    @SuppressWarnings("deprecation")
    private static ResultReceiver extractResultReceiver(Intent intent) {
        if (intent == null) {
            return null;
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                return intent.getParcelableExtra(EXTRA_RECEIVER, ResultReceiver.class);
            }
            return (ResultReceiver) intent.getParcelableExtra(EXTRA_RECEIVER);
        } catch (Throwable t) {
            EventLogBuffer.log("extractResultReceiver failed: " + t);
            return null;
        }
    }

    /**
     * 处理通过 ADB Settings 通道（{@code a11y_module_debug_cmd}）下发的白名单调试命令。
     *
     * <p>1. 解决的真实场景：命令行联调一键开关、快照采集（{@code dump_info}）与状态扫描时，
     *    提供与管理器广播等效且受控的直接入口，便于自动化复现与日志采证。
     * <p>2. 前置假设与判断边界：必须先校验 {@code a11y_module_debug == 1}，去重相同的原始值
     *    避免 ContentObserver 重入重复触发，并经 {@link RepairPolicy#parseDebugCommand}
     *    白名单校验后才路由至 {@link #applyServiceCommand}。
     * <p>3. 兜底补偿策略：未开调试开关、值未变更或不在白名单内的命令一律静默忽略。
     */
    private static void handleDebugCommandSetting() {
        if (!"1".equals(ModuleConfigStore.readConfig(KEY_DEBUG))) {
            EventLogBuffer.log("debug cmd ignored (debug disabled)");
            return;
        }
        String raw = ModuleConfigStore.readSecure(KEY_DEBUG_CMD);
        if (raw == null || raw.isEmpty() || raw.equals(sLastDebugCmdValue)) {
            return;
        }
        String cmd = RepairPolicy.parseDebugCommand(raw);
        if (cmd == null) {
            EventLogBuffer.log("debug cmd rejected (not in whitelist): " + raw);
            return;
        }
        sLastDebugCmdValue = raw;
        EventLogBuffer.log("[调试] 收到ADB命令: " + cmd);
        applyServiceCommand(cmd, null);
    }

    private static void scheduleDebugKill() {
        Handler handler = sHandler;
        if (handler == null) {
            return;
        }
        handler.postDelayed(() -> {
            try {
                runDebugKill();
            } catch (Throwable t) {
                EventLogBuffer.log("debug kill error: " + t);
            }
        }, 500L);
    }

    private static void runDebugKill() {
        Context ctx = ModuleConfigStore.getContext();
        if (ctx == null) {
            return;
        }
        if (!"1".equals(ModuleConfigStore.readConfig(KEY_DEBUG))) {
            EventLogBuffer.log("debug kill skipped (debug disabled)");
            return;
        }
        String value = ModuleConfigStore.readConfig(KEY_DEBUG_KILL);
        if (value == null || value.isEmpty()) {
            return;
        }
        int hash = value.indexOf('#');
        String target = hash >= 0 ? value.substring(0, hash) : value;
        int slash = target.indexOf('/');
        String pkg = slash > 0 ? target.substring(0, slash) : target;
        if (pkg.isEmpty()) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (pkg.equals(sLastDebugKillPkg)
                && now - sLastDebugKillAt >= 0L && now - sLastDebugKillAt < 2000L) {
            EventLogBuffer.log("debug kill skipped (already executed via broadcast): " + pkg);
            return;
        }

        final int uid;
        try {
            uid = ctx.getPackageManager().getApplicationInfo(pkg, 0).uid;
        } catch (Throwable t) {
            EventLogBuffer.log("debug kill: package not found: " + pkg);
            return;
        }

        Set<Integer> pids = new LinkedHashSet<>();
        try {
            ActivityManager am =
                    (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                List<ActivityManager.RunningAppProcessInfo> processes =
                        am.getRunningAppProcesses();
                if (processes != null) {
                    for (ActivityManager.RunningAppProcessInfo info : processes) {
                        if (info != null && info.uid == uid) {
                            pids.add(info.pid);
                        }
                    }
                }
                List<ActivityManager.RunningServiceInfo> services =
                        am.getRunningServices(Integer.MAX_VALUE);
                if (services != null) {
                    for (ActivityManager.RunningServiceInfo info : services) {
                        if (info != null && info.uid == uid && info.pid > 0) {
                            pids.add(info.pid);
                        }
                    }
                }
            }
        } catch (Throwable t) {
            EventLogBuffer.log("debug kill: enumerate failed: " + t);
        }

        if (pids.isEmpty()) {
            EventLogBuffer.log("debug kill: no pid found for " + pkg);
            return;
        }
        EventLogBuffer.log("debug kill: " + pkg + " uid=" + uid + " pids=" + pids);
        PackageRepairCoordinator.killAppProcesses(pkg);
    }

    // ── 包内转发 / 单元测试辅助接口（保持既有测试与外部签名兼容） ─────────────

    static long getBootGraceDeadlineMs(long firstConnectAt) {
        return PackageRepairCoordinator.getBootGraceDeadlineMs(firstConnectAt);
    }

    static long getRemainingBootGraceMs(long now, long firstConnectAt) {
        return PackageRepairCoordinator.getRemainingBootGraceMs(now, firstConnectAt);
    }

    static ConnectionBindProbe.Result probeWithConnectionLock(Object connection) {
        return AmsInspector.probeWithConnectionLock(connection);
    }

    static boolean isComponentInBindingServices(Object userState, Object lock, Object target) {
        return AmsInspector.isComponentInBindingServices(userState, lock, target);
    }

    static boolean isIgnoreSystemEnabled() {
        return ModuleConfigStore.isIgnoreSystemEnabled();
    }

    static boolean isSystemPackage(String pkg) {
        return ModuleConfigStore.isSystemPackage(pkg);
    }

    static boolean shouldIgnoreSystemApp(String pkg) {
        return ModuleConfigStore.shouldIgnoreSystemApp(pkg);
    }

    static boolean isSelfOrSystemPackage(String pkg, String contextPkg) {
        return RepairPolicy.isSelfOrSystemPackage(pkg, contextPkg);
    }

    static boolean shouldKillPackage(String pkg, String contextPkg, boolean fixMode,
            String disabledList, String componentKey, Long lastPkgKillAt, long now) {
        return RepairPolicy.shouldKillPackage(
                pkg, contextPkg, fixMode, disabledList, componentKey, lastPkgKillAt, now);
    }

    static boolean isDebugEnabled() {
        return ModuleConfigStore.isDebugCacheEnabled();
    }

    static void normalizeEventLinesSessionLocked(Deque<String> lines, String targetSession) {
        EventLogBuffer.normalizeEventLinesSessionLocked(lines, targetSession);
    }

    static String buildTailWithinCharLimit(Iterable<String> lines, int maxChars) {
        return EventLogBuffer.buildTailWithinCharLimit(lines, maxChars);
    }

    static String truncateToCharLimit(String text, int maxChars) {
        return EventLogBuffer.truncateToCharLimit(text, maxChars);
    }

    static int ackEventsUpToLocked(Deque<String> lines, String currentSession,
            String ackSession, long ackSeq) {
        return EventLogBuffer.ackEventsUpToLocked(lines, currentSession, ackSession, ackSeq);
    }

    static List<ArrayList<String>> buildPullBatchesLocked(Iterable<String> lines,
            String currentSession, String clientSession, long clientLastSeq,
            int maxBatchLines, int maxBatchChars) {
        return EventLogBuffer.buildPullBatchesLocked(lines, currentSession, clientSession,
                clientLastSeq, maxBatchLines, maxBatchChars);
    }

    static void resetForTesting() {
        sRetired = false;
        stopActiveResourcesForHotReload();
        clearInMemoryStateForHotReload();
        ModuleConfigStore.resetForTesting();
        AmsInspector.resetForTesting();
        PackageRepairCoordinator.resetForTesting();
        EventLogBuffer.resetForTesting();
        sProcessName = null;
        sIsSystemServer = false;
        sHotReloadCount = 0;
        sLastHotReloadAt = 0L;
        sManagerLaunchable = true;
        sManagerCheckedAt = 0L;
    }

    static void setRetiredForTesting(boolean retired) {
        sRetired = retired;
    }

    static boolean isInstalledForTesting() {
        return sInstalled;
    }

    static boolean isCoreHooksMountedForTesting() {
        return sCoreHooksMounted;
    }

    static void setEventSessionForTesting(String session) {
        EventLogBuffer.setEventSessionForTesting(session);
    }

    static String getEventSessionForTesting() {
        return EventLogBuffer.getEventSessionForTesting();
    }

    static void putEventLineForTesting(String line, long seq) {
        EventLogBuffer.putEventLineForTesting(line, seq);
    }

    static List<String> getEventLinesForTesting() {
        return EventLogBuffer.getEventLinesForTesting();
    }

    static void putConnectionForTesting(String key, Object conn) {
        AmsInspector.putConnectionForTesting(key, conn);
    }

    static Map<String, Object> getConnectionsForTesting() {
        return AmsInspector.getConnectionsForTesting();
    }

    static void setFirstServiceConnectAtForTesting(long firstConnectAt) {
        PackageRepairCoordinator.setFirstServiceConnectAtForTesting(firstConnectAt);
    }

    static long getFirstServiceConnectAtForTesting() {
        return PackageRepairCoordinator.getFirstServiceConnectAtForTesting();
    }

    static void putLastPackageKillAtForTesting(String pkg, long lastPkgKillAt) {
        PackageRepairCoordinator.putLastPackageKillAtForTesting(pkg, lastPkgKillAt);
    }

    static Long getLastPackageKillAtForTesting(String pkg) {
        return PackageRepairCoordinator.getLastPackageKillAtForTesting(pkg);
    }

    static int getHotReloadCountForTesting() {
        return sHotReloadCount;
    }

    static void putUserDisabledKeyForTesting(String key) {
        PackageRepairCoordinator.putUserDisabledKeyForTesting(key);
    }

    static Set<String> getUserDisabledKeysForTesting() {
        return PackageRepairCoordinator.getUserDisabledKeysForTesting();
    }
}
