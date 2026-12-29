package com.accessibilitymanager.probe;

import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.widget.Toast;

import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 模块配置缓存、Settings.Secure 串行读写、包状态三态查询与电源状态诊断摘要。
 */
final class ModuleConfigStore {

    private static volatile Context sContext;
    private static volatile ClassLoader sClassLoader;

    private static volatile String sModuleEnabledCache;
    private static volatile String sManagedServicesCache;
    private static volatile String sFixModeCache;
    private static volatile String sFixDisabledCache;
    private static volatile String sIgnoreSystemCache;
    private static volatile String sDryRunCache;
    private static volatile String sDebugCache;
    private static volatile String sToastCache;
    private static volatile String sDebugPauseUnbindCache;
    private static volatile String sPauseInPowerSaveCache;
    private static volatile String sOneKeySnapshotCache;
    private static volatile String sHideEnableCache;
    private static volatile String sHidePackagesCache;
    private static volatile Set<String> sHidePackagesSet = java.util.Collections.emptySet();
    private static volatile String sHideSpoofPackagesCache;
    private static volatile Set<String> sHideSpoofPackagesSet = java.util.Collections.emptySet();
    private static volatile String sHideVisibleModeCache;
    private static volatile String sHideVisibleServicesCache;
    private static volatile Set<String> sHideVisibleServicesSet = java.util.Collections.emptySet();

    private static volatile boolean sSuperPowerSaveActive;
    private static volatile boolean sNormalPowerSaveActive;
    private static volatile int sPowerPauseReason = RepairPolicy.POWER_PAUSE_NONE;
    private static volatile Boolean sColorOsSuperPowerSupported;

    private static String sLastObservedEnabled;
    private static int sLastAccessibilityEnabled = -1;
    // 启用列表读取为 null 时的原因：非 null 表示读取异常，null 表示设置项不存在
    private static volatile Throwable sLastEnabledReadError;
    private static SettingsWriter sSettingsWriter;

    private ModuleConfigStore() {
    }

    static Context getContext() {
        return sContext;
    }

    static void setContext(Context context) {
        sContext = context;
    }

    static Context getContextOrSystem() {
        if (sContext != null) {
            return sContext;
        }
        return getSystemContext();
    }

    static ClassLoader getClassLoader() {
        return sClassLoader;
    }

    static void setClassLoader(ClassLoader classLoader) {
        sClassLoader = classLoader;
    }

    static Context getSystemContext() {
        if (sContext != null) {
            return sContext;
        }
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Method currentActivityThreadMethod = atClass.getDeclaredMethod("currentActivityThread");
            currentActivityThreadMethod.setAccessible(true);
            Object activityThread = currentActivityThreadMethod.invoke(null);
            if (activityThread != null) {
                Method getSystemContextMethod = atClass.getDeclaredMethod("getSystemContext");
                getSystemContextMethod.setAccessible(true);
                Context ctx = (Context) getSystemContextMethod.invoke(activityThread);
                if (ctx != null) {
                    sContext = ctx;
                    return ctx;
                }
            }
        } catch (Throwable t) {
            EventLogBuffer.log("getSystemContext error: " + t);
        }
        return null;
    }

    static void registerObservers(ContentResolver resolver, ContentObserver observer) {
        resolver.registerContentObserver(Settings.Global.getUriFor(AutoRepairEntry.SETTING_BOOT_COUNT),
                false, observer);
        resolver.registerContentObserver(Settings.Secure.getUriFor(AutoRepairEntry.KEY_ENABLE),
                false, observer);
        resolver.registerContentObserver(Settings.Secure.getUriFor(AutoRepairEntry.KEY_SERVICES),
                false, observer);
        resolver.registerContentObserver(Settings.Secure.getUriFor(AutoRepairEntry.KEY_SCAN),
                false, observer);
        resolver.registerContentObserver(Settings.Secure.getUriFor(AutoRepairEntry.KEY_DRY_RUN),
                false, observer);
        resolver.registerContentObserver(Settings.Secure.getUriFor(AutoRepairEntry.KEY_DEBUG),
                false, observer);
        resolver.registerContentObserver(Settings.Secure.getUriFor(AutoRepairEntry.KEY_TOAST),
                false, observer);
        resolver.registerContentObserver(Settings.Secure.getUriFor(AutoRepairEntry.KEY_DEBUG_KILL),
                false, observer);
        resolver.registerContentObserver(Settings.Secure.getUriFor(AutoRepairEntry.KEY_DEBUG_CMD),
                false, observer);
        resolver.registerContentObserver(Settings.Secure.getUriFor(AutoRepairEntry.KEY_FIX_MODE),
                false, observer);
        resolver.registerContentObserver(Settings.Secure.getUriFor(AutoRepairEntry.KEY_FIX_DISABLED),
                false, observer);
        resolver.registerContentObserver(Settings.Secure.getUriFor(AutoRepairEntry.KEY_IGNORE_SYSTEM),
                false, observer);
        resolver.registerContentObserver(
                Settings.Secure.getUriFor(AutoRepairEntry.KEY_DEBUG_PAUSE_UNBIND),
                false, observer);
        resolver.registerContentObserver(
                Settings.Secure.getUriFor(AutoRepairEntry.KEY_PAUSE_IN_POWER_SAVE),
                false, observer);
        resolver.registerContentObserver(
                Settings.Secure.getUriFor(AutoRepairEntry.KEY_ONE_KEY_SNAPSHOT),
                false, observer);
        resolver.registerContentObserver(
                Settings.Secure.getUriFor(AutoRepairEntry.KEY_HIDE_ENABLE),
                false, observer);
        resolver.registerContentObserver(
                Settings.Secure.getUriFor(AutoRepairEntry.KEY_HIDE_PACKAGES),
                false, observer);
        resolver.registerContentObserver(
                Settings.Secure.getUriFor(AutoRepairEntry.KEY_HIDE_SPOOF_PACKAGES),
                false, observer);
        resolver.registerContentObserver(
                Settings.Secure.getUriFor(AutoRepairEntry.KEY_HIDE_VISIBLE_MODE),
                false, observer);
        resolver.registerContentObserver(
                Settings.Secure.getUriFor(AutoRepairEntry.KEY_HIDE_VISIBLE_SERVICES),
                false, observer);
        resolver.registerContentObserver(Settings.Secure.getUriFor(AutoRepairEntry.SETTING_ENABLED),
                false, observer);
        resolver.registerContentObserver(
                Settings.Secure.getUriFor(AutoRepairEntry.SETTING_ACCESSIBILITY_ENABLED),
                false, observer);
        registerPowerSaveObservers(resolver, observer);
    }

    /**
     * 判断当前设备是否属于支持超级省电识别的 ColorOS 系设备（结果缓存，仅首次初始化采样一次）。
     *
     * <p>1. 解决的真实场景与 OEM 行为：超级省电并非所有 Android 设备都具备，目前仅对
     *    ColorOS 系（OPPO / 一加 / 真我，含 ColorOS / RealmeUI / OxygenOS）做精确适配。
     * <p>2. 前置假设与判断边界：在 {@code system_server} 中可通过 {@code SystemProperties}
     *    直接读取 {@code ro.build.version.oplusrom}/{@code ro.build.version.opporom}，并结合
     *    {@code ro.build.version.release} 判断系统属性是否可读，委托给
     *    {@link RepairPolicy#isColorOsSuperPowerDevice} 计算。
     * <p>3. 兜底补偿策略：反射异常时视为属性不可读并回退到 {@code Build.BRAND/MANUFACTURER}；
     *    非 ColorOS 设备仅跳过超级省电私有键，标准普通省电监听照常生效。
     */
    static boolean isColorOsSuperPowerSupported() {
        Boolean cached = sColorOsSuperPowerSupported;
        if (cached != null) {
            return cached;
        }
        String releaseProp = readSystemProperty("ro.build.version.release");
        boolean propsReadable = !releaseProp.isEmpty();
        String oplusRom = propsReadable ? readSystemProperty("ro.build.version.oplusrom") : "";
        String oppoRom = propsReadable ? readSystemProperty("ro.build.version.opporom") : "";
        boolean supported = RepairPolicy.isColorOsSuperPowerDevice(
                Build.BRAND, Build.MANUFACTURER, oplusRom, oppoRom, propsReadable);
        sColorOsSuperPowerSupported = supported;
        return supported;
    }

    private static String readSystemProperty(String key) {
        if (key == null || key.isEmpty()) {
            return "";
        }
        try {
            Class<?> clazz = Class.forName("android.os.SystemProperties");
            Method get = clazz.getMethod("get", String.class);
            Object val = get.invoke(null, key);
            return val instanceof String ? ((String) val).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * 注册标准普通省电与 ColorOS 系超级省电精确键 URI 监听（零轮询）。
     *
     * <p>1. 解决的真实场景与 OEM 行为：Android 标准普通省电通过 {@code Global.low_power} 与
     *    {@code ACTION_POWER_SAVE_MODE_CHANGED} 全机型通用；超级省电无公开广播，目前仅在
     *    ColorOS 系设备（OPPO / 一加 / 真我）上监听私有键，非 ColorOS 设备不再注册无关 URI。
     * <p>2. 前置假设与判断边界：仅当 {@link #isColorOsSuperPowerSupported()} 为 true 时注册
     *    {@link RepairPolicy#SUPER_POWER_KEY_SPECS}，任一键抛异常时互不影响。
     * <p>3. 兜底补偿策略：普通省电同时绑定标准 {@code PowerManager.ACTION_POWER_SAVE_MODE_CHANGED}
     *    广播与 {@code Global.low_power} URI，任一渠道先到达均可立即响应。
     */
    private static void registerPowerSaveObservers(ContentResolver resolver,
            ContentObserver observer) {
        if (resolver == null || observer == null) {
            return;
        }
        try {
            resolver.registerContentObserver(
                    Settings.Global.getUriFor(AutoRepairEntry.SETTING_LOW_POWER),
                    false, observer);
        } catch (Throwable t) {
            EventLogBuffer.log("register low_power observer failed: " + t);
        }
        if (!isColorOsSuperPowerSupported()) {
            return;
        }
        for (RepairPolicy.SuperPowerKeySpec spec : RepairPolicy.SUPER_POWER_KEY_SPECS) {
            try {
                final android.net.Uri uri;
                switch (spec.table) {
                    case RepairPolicy.SETTINGS_TABLE_GLOBAL:
                        uri = Settings.Global.getUriFor(spec.key);
                        break;
                    case RepairPolicy.SETTINGS_TABLE_SECURE:
                        uri = Settings.Secure.getUriFor(spec.key);
                        break;
                    case RepairPolicy.SETTINGS_TABLE_SYSTEM:
                    default:
                        uri = Settings.System.getUriFor(spec.key);
                        break;
                }
                if (uri != null) {
                    resolver.registerContentObserver(uri, false, observer);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    /** 监听注册成功后预热内存缓存，保证后续热路径和 AMS 持锁钩子无需再做同步 Settings IPC。 */
    static void warmupCaches() {
        if (sDebugCache == null) {
            sDebugCache = readSecure(AutoRepairEntry.KEY_DEBUG);
        }
        if (sManagedServicesCache == null) {
            String services = readSecure(AutoRepairEntry.KEY_SERVICES);
            if (services != null) {
                sManagedServicesCache = services;
            }
        }
        if (sModuleEnabledCache == null) {
            sModuleEnabledCache = readSecure(AutoRepairEntry.KEY_ENABLE);
        }
        if (sDryRunCache == null) {
            sDryRunCache = readSecure(AutoRepairEntry.KEY_DRY_RUN);
        }
        if (sToastCache == null) {
            sToastCache = readSecure(AutoRepairEntry.KEY_TOAST);
        }
        if (sFixModeCache == null) {
            sFixModeCache = readSecure(AutoRepairEntry.KEY_FIX_MODE);
        }
        if (sFixDisabledCache == null) {
            sFixDisabledCache = readSecure(AutoRepairEntry.KEY_FIX_DISABLED);
        }
        if (sIgnoreSystemCache == null) {
            sIgnoreSystemCache = readSecure(AutoRepairEntry.KEY_IGNORE_SYSTEM);
        }
        if (sDebugPauseUnbindCache == null) {
            sDebugPauseUnbindCache = readSecure(AutoRepairEntry.KEY_DEBUG_PAUSE_UNBIND);
        }
        if (sPauseInPowerSaveCache == null) {
            sPauseInPowerSaveCache = readSecure(AutoRepairEntry.KEY_PAUSE_IN_POWER_SAVE);
        }
        if (sOneKeySnapshotCache == null) {
            sOneKeySnapshotCache = readSecure(AutoRepairEntry.KEY_ONE_KEY_SNAPSHOT);
        }
        if (sHideEnableCache == null) {
            sHideEnableCache = readSecure(AutoRepairEntry.KEY_HIDE_ENABLE);
        }
        if (sHidePackagesCache == null) {
            setHidePackagesCache(readSecure(AutoRepairEntry.KEY_HIDE_PACKAGES));
        }
        if (sHideSpoofPackagesCache == null) {
            setHideSpoofPackagesCache(readSecure(AutoRepairEntry.KEY_HIDE_SPOOF_PACKAGES));
        }
        if (sHideVisibleModeCache == null) {
            setHideVisibleModeCache(readSecure(AutoRepairEntry.KEY_HIDE_VISIBLE_MODE));
        }
        if (sHideVisibleServicesCache == null) {
            setHideVisibleServicesCache(readSecure(AutoRepairEntry.KEY_HIDE_VISIBLE_SERVICES));
        }
        if (isHideEnabled() && !sHideSpoofPackagesSet.isEmpty()) {
            AccessibilityHideGuard.refreshSpoofTargetIfNeeded(false);
        }
    }

    /**
     * 纯缓存调试开关读取：禁止触发 Settings IPC。
     *
     * <p>1. 解决场景：bindLocked/unbindLocked 钩子运行在 system_server 主线程且持 AMS 锁，
     *    以及 EventLogBuffer.log 在异常补偿日志期间绝不能再次读 Settings。
     * <p>2. 兜底策略：若尚未预热缓存，保守返回 false。
     */
    static boolean isDebugCacheEnabled() {
        return "1".equals(sDebugCache);
    }

    /**
     * 纯缓存锁定列表判定（供 bindLocked/unbindLocked 等 AMS 持锁钩子线程使用）。
     *
     * <p>绝不在持锁钩子中发起 Settings IPC；缓存未初始化时保守返回 false。
     */
    static boolean isManagedCached(ComponentName target) {
        if (target == null) {
            return false;
        }
        String cached = sManagedServicesCache;
        if (cached == null || cached.isEmpty()) {
            return false;
        }
        ComponentKey targetKey = ComponentKey.of(target.getPackageName(), target.getClassName());
        return targetKey != null && EnabledListDelta.contains(cached, targetKey);
    }

    static boolean isDebugPauseUnbind() {
        if (sDebugPauseUnbindCache != null) {
            return "1".equals(sDebugPauseUnbindCache);
        }
        String value = readSecure(AutoRepairEntry.KEY_DEBUG_PAUSE_UNBIND);
        if (value != null) {
            sDebugPauseUnbindCache = value;
        }
        return "1".equals(value);
    }

    static void refreshDebugPauseUnbindCache() {
        sDebugPauseUnbindCache = readSecure(AutoRepairEntry.KEY_DEBUG_PAUSE_UNBIND);
    }

    static void refreshDebugCache() {
        sDebugCache = readSecure(AutoRepairEntry.KEY_DEBUG);
    }

    static void refreshToastCache() {
        sToastCache = readSecure(AutoRepairEntry.KEY_TOAST);
    }

    static void refreshFixModeCache() {
        sFixModeCache = readSecure(AutoRepairEntry.KEY_FIX_MODE);
    }

    static void refreshFixDisabledCache() {
        sFixDisabledCache = readSecure(AutoRepairEntry.KEY_FIX_DISABLED);
    }

    static void refreshIgnoreSystemCache() {
        sIgnoreSystemCache = readSecure(AutoRepairEntry.KEY_IGNORE_SYSTEM);
    }

    static String getModuleEnabledCache() {
        return sModuleEnabledCache;
    }

    static void setModuleEnabledCache(String value) {
        sModuleEnabledCache = value;
    }

    static String getManagedServicesCache() {
        return sManagedServicesCache;
    }

    static void setManagedServicesCache(String value) {
        sManagedServicesCache = value;
    }

    static String getFixModeCache() {
        return sFixModeCache;
    }

    static void setFixModeCache(String value) {
        sFixModeCache = value;
    }

    static String getFixDisabledCache() {
        return sFixDisabledCache;
    }

    static void setFixDisabledCache(String value) {
        sFixDisabledCache = value;
    }

    static String getIgnoreSystemCache() {
        return sIgnoreSystemCache;
    }

    static void setIgnoreSystemCache(String value) {
        sIgnoreSystemCache = value;
    }

    static String getDryRunCache() {
        return sDryRunCache;
    }

    static void setDryRunCache(String value) {
        sDryRunCache = value;
    }

    static void setDebugCache(String value) {
        sDebugCache = value;
    }

    static void setToastCache(String value) {
        sToastCache = value;
    }

    static String getPauseInPowerSaveCache() {
        return sPauseInPowerSaveCache;
    }

    static void setPauseInPowerSaveCache(String value) {
        sPauseInPowerSaveCache = value;
    }

    static void refreshPauseInPowerSaveCache() {
        sPauseInPowerSaveCache = readSecure(AutoRepairEntry.KEY_PAUSE_IN_POWER_SAVE);
    }

    static String getOneKeySnapshotCache() {
        return sOneKeySnapshotCache;
    }

    static void setOneKeySnapshotCache(String value) {
        sOneKeySnapshotCache = value == null ? "" : value;
    }

    static void refreshOneKeySnapshotCache() {
        sOneKeySnapshotCache = readSecure(AutoRepairEntry.KEY_ONE_KEY_SNAPSHOT);
    }

    /**
     * 纯内存判断模块总开关是否开启：严禁触发 Settings IPC。
     *
     * <p>1. 解决的真实场景：当旧版模块热重载到新版时，旧代尚未保存 {@code cfg_enable}，
     *    新代接管瞬间 {@code sContext != null} 但 {@code sModuleEnabledCache == null}。
     *    此时若 {@code ContentProvider$Transport.call} 钩子调用 {@link #isModuleEnabled()}，
     *    会回退调用 {@code readSecure() -> Settings.Secure.getString()} 再次进入
     *    {@code Transport.call}，在毫秒内触发 512 帧无限递归栈溢出导致 {@code system_server} 崩溃热重启。
     * <p>2. 前置边界：仅读取 volatile 内存字段 {@code sModuleEnabledCache}；缓存未就绪时保守返回 false。
     * <p>3. 兜底策略：热重载后 {@code scheduleReceiverInit -> warmupCaches()} 会立刻把缓存补齐，
     *    后续调用即恢复正常判定。
     */
    static boolean isModuleEnabledCached() {
        return "1".equals(sModuleEnabledCache);
    }

    /** 纯内存判断防无障碍检测总开关是否开启（热路径严禁触发 Settings IPC）。 */
    static boolean isHideEnabled() {
        return "1".equals(sHideEnableCache);
    }

    static String getHideEnableCache() {
        return sHideEnableCache;
    }

    static void setHideEnableCache(String value) {
        sHideEnableCache = value;
    }

    static void refreshHideEnableCache() {
        sHideEnableCache = readSecure(AutoRepairEntry.KEY_HIDE_ENABLE);
    }

    static String getHidePackagesCache() {
        return sHidePackagesCache;
    }

    static Set<String> getHidePackagesSet() {
        return sHidePackagesSet;
    }

    static void setHidePackagesCache(String value) {
        String normalized = value == null ? "" : value;
        sHidePackagesCache = normalized;
        sHidePackagesSet = AccessibilityHideGuard.parsePackageSet(normalized);
    }

    static void refreshHidePackagesCache() {
        setHidePackagesCache(readSecure(AutoRepairEntry.KEY_HIDE_PACKAGES));
    }

    static String getHideSpoofPackagesCache() {
        return sHideSpoofPackagesCache;
    }

    static Set<String> getHideSpoofPackagesSet() {
        return sHideSpoofPackagesSet;
    }

    static void setHideSpoofPackagesCache(String value) {
        String normalized = value == null ? "" : value;
        sHideSpoofPackagesCache = normalized;
        sHideSpoofPackagesSet = AccessibilityHideGuard.parsePackageSet(normalized);
    }

    static void refreshHideSpoofPackagesCache() {
        setHideSpoofPackagesCache(readSecure(AutoRepairEntry.KEY_HIDE_SPOOF_PACKAGES));
    }

    static String getHideVisibleMode() {
        return AccessibilityHideGuard.normalizeVisibleMode(sHideVisibleModeCache);
    }

    static String getHideVisibleModeCache() {
        return sHideVisibleModeCache;
    }

    static void setHideVisibleModeCache(String value) {
        sHideVisibleModeCache = AccessibilityHideGuard.normalizeVisibleMode(value);
    }

    static void refreshHideVisibleModeCache() {
        setHideVisibleModeCache(readSecure(AutoRepairEntry.KEY_HIDE_VISIBLE_MODE));
    }

    static String getHideVisibleServicesCache() {
        return sHideVisibleServicesCache;
    }

    static Set<String> getHideVisibleServicesSet() {
        return sHideVisibleServicesSet;
    }

    static void setHideVisibleServicesCache(String value) {
        String normalized = value == null ? "" : value;
        Set<String> parsed = AccessibilityHideGuard.parseServiceComponentSet(normalized);
        sHideVisibleServicesSet = parsed;
        sHideVisibleServicesCache = AccessibilityHideGuard.normalizeServiceComponentList(parsed);
    }

    static void refreshHideVisibleServicesCache() {
        setHideVisibleServicesCache(readSecure(AutoRepairEntry.KEY_HIDE_VISIBLE_SERVICES));
    }

    static String getLastObservedEnabled() {
        return sLastObservedEnabled;
    }

    static void setLastObservedEnabled(String value) {
        sLastObservedEnabled = value;
    }

    static int getLastAccessibilityEnabled() {
        return sLastAccessibilityEnabled;
    }

    static void setLastAccessibilityEnabled(int value) {
        sLastAccessibilityEnabled = value;
    }

    static Throwable getLastEnabledReadError() {
        return sLastEnabledReadError;
    }

    /** Settings.Secure 启用列表的唯一写入器：短临界区、按 delta 读写。 */
    static SettingsWriter settingsWriter() {
        if (sSettingsWriter == null) {
            sSettingsWriter = new SettingsWriter(new SettingsWriter.Store() {
                @Override
                public String read() {
                    String value = readEnabled();
                    if (value == null) {
                        if (sLastEnabledReadError != null) {
                            throw new IllegalStateException("enabled read failed",
                                    sLastEnabledReadError);
                        }
                        // readEnabled() 在“设置项不存在”时已统一规范化为 ""；
                        // 若此处仍为 null（例如 sContext == null），属于真实不可读，
                        // 必须透传 null 给 SettingsWriter 触发 READ_FAILED，严禁误当作空列表写回。
                        return null;
                    }
                    return value;
                }

                @Override
                public boolean write(String value) {
                    return writeEnabled(value);
                }
            });
        }
        return sSettingsWriter;
    }

    /**
     * 读取 {@code ENABLED_ACCESSIBILITY_SERVICES} 并规范化结果。
     *
     * <p>1. 解决的真实场景与 OEM 行为：
     *    小米 HyperOS 3（Android 15）等 ROM 在最后一个无障碍服务关闭/崩溃后，会直接删除
     *    {@code enabled_accessibility_services} 键（{@code Settings.Secure.getString} 正常返回
     *    {@code null} 且无异常）。若此处原样返回 {@code null}，{@link PackageRepairCoordinator}
     *    会把“列表为空”误判为“读取失败”而跳过自动补回与状态机迁移。
     * <p>2. 前置假设与判断边界：
     *    - {@code sContext == null} 或 {@code getString} 抛异常：真实读取失败，返回 {@code null}
     *      （异常记录于 {@code sLastEnabledReadError}）；
     *    - {@code sContext != null} 且查询正常返回 {@code null}：设置项不存在，由
     *      {@link RepairPolicy#normalizeEnabledServicesRead} 规范化为空串 {@code ""}。
     * <p>3. 兜底补偿策略：
     *    真实失败返回 {@code null} 时，调用方均拒绝清空/覆盖列表，并由补回重试队列或延迟同步在恢复可读后补偿。
     */
    static String readEnabled() {
        Context context = sContext;
        if (context == null) {
            sLastEnabledReadError = null;
            return RepairPolicy.normalizeEnabledServicesRead(false, null, false);
        }
        try {
            sLastEnabledReadError = null;
            String raw = Settings.Secure.getString(context.getContentResolver(),
                    AutoRepairEntry.SETTING_ENABLED);
            return RepairPolicy.normalizeEnabledServicesRead(true, raw, false);
        } catch (Throwable t) {
            sLastEnabledReadError = t;
            EventLogBuffer.log("read enabled failed: " + t);
            return RepairPolicy.normalizeEnabledServicesRead(true, null, true);
        }
    }

    static String enabledReadSkipReason() {
        return RepairPolicy.formatEnabledReadFailureReason(
                sContext != null, sLastEnabledReadError);
    }

    static boolean writeEnabled(String value) {
        Context context = sContext;
        if (context == null) {
            return false;
        }
        try {
            boolean ok = Settings.Secure.putString(
                    context.getContentResolver(), AutoRepairEntry.SETTING_ENABLED, value);
            if (ok) {
                sLastObservedEnabled = value;
            }
            return ok;
        } catch (Throwable t) {
            EventLogBuffer.log("write enabled failed: " + t);
            return false;
        }
    }

    /** 开启单个服务时确保无障碍总开关为开启状态，否则只写启用列表不会真正绑定服务。 */
    static void ensureAccessibilitySwitchOn() {
        Context context = sContext;
        if (context == null) {
            return;
        }
        try {
            int enabled = Settings.Secure.getInt(context.getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED, 0);
            if (enabled == 1) {
                return;
            }
            if (!Settings.Secure.putInt(context.getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED, 1)) {
                EventLogBuffer.log("enable accessibility switch failed");
                return;
            }
            EventLogBuffer.event("保活", "无障碍总开关未开启，已代为开启");
        } catch (Throwable t) {
            EventLogBuffer.log("enable accessibility switch error: " + t);
        }
    }

    static String readConfig(String key) {
        if (AutoRepairEntry.KEY_ENABLE.equals(key)) {
            if (sModuleEnabledCache != null) return sModuleEnabledCache;
            String secureVal = readSecure(AutoRepairEntry.KEY_ENABLE);
            if (secureVal != null) {
                sModuleEnabledCache = secureVal;
                return secureVal;
            }
            return null;
        }
        if (AutoRepairEntry.KEY_SERVICES.equals(key)) {
            if (sManagedServicesCache != null) {
                return sManagedServicesCache;
            }
            String secureVal = readSecure(AutoRepairEntry.KEY_SERVICES);
            if (secureVal != null) {
                sManagedServicesCache = secureVal;
                return secureVal;
            }
            return "";
        }
        if (AutoRepairEntry.KEY_FIX_MODE.equals(key)) {
            if (sFixModeCache != null) return sFixModeCache;
            String secureVal = readSecure(AutoRepairEntry.KEY_FIX_MODE);
            if (secureVal != null) {
                sFixModeCache = secureVal;
                return secureVal;
            }
            return null;
        }
        if (AutoRepairEntry.KEY_FIX_DISABLED.equals(key)) {
            if (sFixDisabledCache != null) return sFixDisabledCache;
            String secureVal = readSecure(AutoRepairEntry.KEY_FIX_DISABLED);
            if (secureVal != null) {
                sFixDisabledCache = secureVal;
                return secureVal;
            }
            return null;
        }
        if (AutoRepairEntry.KEY_IGNORE_SYSTEM.equals(key)) {
            if (sIgnoreSystemCache != null) return sIgnoreSystemCache;
            String secureVal = readSecure(AutoRepairEntry.KEY_IGNORE_SYSTEM);
            if (secureVal != null) {
                sIgnoreSystemCache = secureVal;
                return secureVal;
            }
            return "1";
        }
        if (AutoRepairEntry.KEY_DRY_RUN.equals(key)) {
            if (sDryRunCache != null) return sDryRunCache;
            String secureVal = readSecure(AutoRepairEntry.KEY_DRY_RUN);
            if (secureVal != null) {
                sDryRunCache = secureVal;
                return secureVal;
            }
            return null;
        }
        if (AutoRepairEntry.KEY_DEBUG.equals(key)) {
            if (sDebugCache != null) return sDebugCache;
            String secureVal = readSecure(AutoRepairEntry.KEY_DEBUG);
            if (secureVal != null) {
                sDebugCache = secureVal;
                return secureVal;
            }
            return null;
        }
        if (AutoRepairEntry.KEY_TOAST.equals(key)) {
            if (sToastCache != null) return sToastCache;
            String secureVal = readSecure(AutoRepairEntry.KEY_TOAST);
            if (secureVal != null) {
                sToastCache = secureVal;
                return secureVal;
            }
            return null;
        }
        if (AutoRepairEntry.KEY_DEBUG_PAUSE_UNBIND.equals(key)) {
            if (sDebugPauseUnbindCache != null) return sDebugPauseUnbindCache;
            String secureVal = readSecure(AutoRepairEntry.KEY_DEBUG_PAUSE_UNBIND);
            if (secureVal != null) {
                sDebugPauseUnbindCache = secureVal;
                return secureVal;
            }
            return null;
        }
        if (AutoRepairEntry.KEY_PAUSE_IN_POWER_SAVE.equals(key)) {
            if (sPauseInPowerSaveCache != null) return sPauseInPowerSaveCache;
            String secureVal = readSecure(AutoRepairEntry.KEY_PAUSE_IN_POWER_SAVE);
            if (secureVal != null) {
                sPauseInPowerSaveCache = secureVal;
                return secureVal;
            }
            return "0";
        }
        if (AutoRepairEntry.KEY_ONE_KEY_SNAPSHOT.equals(key)) {
            if (sOneKeySnapshotCache != null) return sOneKeySnapshotCache;
            String secureVal = readSecure(AutoRepairEntry.KEY_ONE_KEY_SNAPSHOT);
            if (secureVal != null) {
                sOneKeySnapshotCache = secureVal;
                return secureVal;
            }
            return "";
        }
        return readSecure(key);
    }

    static boolean writeSecureSetting(String key, String value) {
        Context context = sContext != null ? sContext : getSystemContext();
        if (context == null || key == null || key.isEmpty()) {
            return false;
        }
        try {
            return Settings.Secure.putString(context.getContentResolver(), key,
                    value == null ? "" : value);
        } catch (Throwable t) {
            EventLogBuffer.log("writeSecureSetting " + key + " failed: " + t);
            return false;
        }
    }

    static String readSecure(String key) {
        Context context = sContext;
        if (context == null) {
            return null;
        }
        try {
            return Settings.Secure.getString(context.getContentResolver(), key);
        } catch (Throwable t) {
            EventLogBuffer.log("read " + key + " failed: " + t);
            return null;
        }
    }

    static boolean isIgnoreSystemEnabled() {
        return sIgnoreSystemCache != null
                ? !"0".equals(sIgnoreSystemCache)
                : !"0".equals(readConfig(AutoRepairEntry.KEY_IGNORE_SYSTEM));
    }

    static boolean isSystemPackage(String pkg) {
        if (RepairPolicy.isWellKnownSystemPackage(pkg)) {
            return true;
        }
        if (sContext != null) {
            try {
                ApplicationInfo ai = sContext.getPackageManager().getApplicationInfo(pkg, 0);
                if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    static boolean shouldIgnoreSystemApp(String pkg) {
        return isIgnoreSystemEnabled() && isSystemPackage(pkg);
    }

    static boolean isManaged(ComponentName target) {
        if (target == null) {
            return false;
        }
        String list = readConfig(AutoRepairEntry.KEY_SERVICES);
        if (list == null || list.isEmpty()) {
            return false;
        }
        ComponentKey targetKey = ComponentKey.of(target.getPackageName(), target.getClassName());
        return targetKey != null && EnabledListDelta.contains(list, targetKey);
    }

    static boolean isModuleEnabled() {
        return "1".equals(readConfig(AutoRepairEntry.KEY_ENABLE));
    }

    static boolean isDryRun() {
        return "1".equals(readConfig(AutoRepairEntry.KEY_DRY_RUN));
    }

    static boolean isToastEnabled() {
        String value = readConfig(AutoRepairEntry.KEY_TOAST);
        return value == null || "1".equals(value);
    }

    /** 普通省电模式下是否暂停保活（默认关闭，仅配置为 "1" 时生效）。 */
    static boolean isPauseInPowerSaveEnabled() {
        return "1".equals(readConfig(AutoRepairEntry.KEY_PAUSE_IN_POWER_SAVE));
    }

    static String getOneKeySnapshot() {
        String value = readConfig(AutoRepairEntry.KEY_ONE_KEY_SNAPSHOT);
        return value == null ? "" : value;
    }

    static boolean isOneKeyPaused() {
        return !getOneKeySnapshot().isEmpty();
    }

    /** 判断指定组件当前是否仍处于一键暂停快照中（单服务粒度抑制判定）。 */
    static boolean isComponentOneKeyPaused(ComponentKey key) {
        if (key == null) {
            return false;
        }
        return RepairPolicy.isInOneKeySnapshot(getOneKeySnapshot(), key);
    }

    /**
     * 若指定组件在一键暂停快照中，将其移出并同步写回 {@code KEY_ONE_KEY_SNAPSHOT}。
     *
     * <p>返回 {@code true} 表示快照确实发生了移除，通知管理器更新暂存计数并让该服务立即恢复保活。
     */
    static boolean removeFromOneKeySnapshotIfPresent(ComponentKey key) {
        if (key == null) {
            return false;
        }
        String current = getOneKeySnapshot();
        if (current.isEmpty() || !RepairPolicy.isInOneKeySnapshot(current, key)) {
            return false;
        }
        String next = RepairPolicy.removeFromOneKeySnapshot(current, key);
        setOneKeySnapshotCache(next);
        writeSecureSetting(AutoRepairEntry.KEY_ONE_KEY_SNAPSHOT, next);
        return true;
    }

    /**
     * 判断当前是否允许保活引擎运行：仅受全局暂停条件（模块总开关、省电/超级省电暂停）控制。
     *
     * <p>1. 解决的真实场景：此前把 {@code !isOneKeyPaused()} 放在全局门控里，导致用户在一键关闭期间
     *    若中途单独开启或新加锁某个服务，该服务在一键恢复前完全得不到保活；
     * <p>2. 前置边界：一键暂停改为单服务粒度抑制（通过 {@link #isComponentOneKeyPaused} 注入各服务快照的
     *    {@code userDisabled}），快照内服务保持静默，快照外及中途重开的服务照常保活；
     * <p>3. 兜底策略：省电/超级省电仍保持全局暂停，退出后按未暂停服务自动触发恢复巡检。
     */
    static boolean isKeepAliveEffective() {
        return isModuleEnabled()
                && sPowerPauseReason == RepairPolicy.POWER_PAUSE_NONE;
    }

    static String getKeepAlivePauseReasonLabel() {
        if (!isModuleEnabled()) {
            return "module_disabled";
        }
        if (sPowerPauseReason != RepairPolicy.POWER_PAUSE_NONE) {
            return RepairPolicy.powerPauseLabel(sPowerPauseReason);
        }
        if (isOneKeyPaused()) {
            return "one_key_partial";
        }
        return "active";
    }

    static void updateCachedPowerState(boolean superActive, boolean normalActive, int pauseReason) {
        sSuperPowerSaveActive = superActive;
        sNormalPowerSaveActive = normalActive;
        sPowerPauseReason = pauseReason;
    }

    static int getPowerPauseReason() {
        return sPowerPauseReason;
    }

    static boolean isSuperPowerSaveActive() {
        return sSuperPowerSaveActive;
    }

    static boolean isNormalPowerSaveActive() {
        return sNormalPowerSaveActive;
    }

    /**
     * 采样标准普通省电状态（仅在初始化、系统省电广播或 low_power 变更回调时触发）。
     *
     * <p>优先使用 {@link PowerManager#isPowerSaveMode()}；异常时退回读取 {@code Global.low_power}。
     */
    static boolean sampleNormalPowerSaveActive() {
        Context ctx = sContext != null ? sContext : getSystemContext();
        if (ctx == null) {
            return false;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    return pm.isPowerSaveMode();
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            return Settings.Global.getInt(ctx.getContentResolver(),
                    AutoRepairEntry.SETTING_LOW_POWER, 0) == 1;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 仅在 ColorOS 系设备上检测当前是否处于超级省电模式（仅在初始化或精确 URI 回调时调用，不做周期轮询）。
     *
     * @return 命中的首个 {@code key=value} 描述；非 ColorOS 设备、未开启超级省电或不可读时返回 null
     */
    static String findActiveSuperPowerSaveKey() {
        if (!isColorOsSuperPowerSupported()) {
            return null;
        }
        Context ctx = sContext != null ? sContext : getSystemContext();
        if (ctx == null) {
            return null;
        }
        ContentResolver resolver = ctx.getContentResolver();
        for (RepairPolicy.SuperPowerKeySpec spec : RepairPolicy.SUPER_POWER_KEY_SPECS) {
            String val = readSettingValue(resolver, spec.table, spec.key);
            if (RepairPolicy.isSuperPowerSaveKeyActive(spec.key, val)) {
                return spec.key + "=" + val.trim();
            }
        }
        return null;
    }

    private static String readSettingValue(ContentResolver resolver, int table, String key) {
        if (resolver == null || key == null || key.isEmpty()) {
            return null;
        }
        try {
            switch (table) {
                case RepairPolicy.SETTINGS_TABLE_GLOBAL:
                    return Settings.Global.getString(resolver, key);
                case RepairPolicy.SETTINGS_TABLE_SECURE:
                    return Settings.Secure.getString(resolver, key);
                case RepairPolicy.SETTINGS_TABLE_SYSTEM:
                default:
                    return Settings.System.getString(resolver, key);
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 读取包三态：未安装 / 冻结禁用 / 正常。
     *
     * <p>边界：sContext 在开机早期未就绪或系统偶发异常时按正常处理，避免误判。
     */
    static int getPackageState(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return RepairPolicy.PKG_STATE_UNINSTALLED;
        }
        Context ctx = sContext != null ? sContext : getSystemContext();
        if (ctx == null) {
            return RepairPolicy.PKG_STATE_ENABLED;
        }
        PackageManager pm = ctx.getPackageManager();
        try {
            pm.getApplicationInfo(pkg, 0);
        } catch (PackageManager.NameNotFoundException e) {
            return RepairPolicy.PKG_STATE_UNINSTALLED;
        } catch (Throwable t) {
            return RepairPolicy.PKG_STATE_ENABLED;
        }
        try {
            return RepairPolicy.classifyPackageState(pm.getApplicationEnabledSetting(pkg));
        } catch (Throwable t) {
            return RepairPolicy.PKG_STATE_ENABLED;
        }
    }

    static boolean isPackageUsable(String pkg) {
        return getPackageState(pkg) == RepairPolicy.PKG_STATE_ENABLED;
    }

    static String getAppLabel(ComponentName component) {
        if (component == null) {
            return "";
        }
        String pkg = component.getPackageName();
        Context ctx = sContext;
        if (ctx != null) {
            try {
                PackageManager pm = ctx.getPackageManager();
                ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
                CharSequence label = info.loadLabel(pm);
                if (label != null && label.length() > 0) {
                    return label.toString();
                }
            } catch (Throwable ignored) {
            }
        }
        return pkg;
    }

    static String joinLabels(Set<String> labels) {
        StringBuilder sb = new StringBuilder();
        for (String label : labels) {
            if (label == null || label.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(label);
        }
        return sb.toString();
    }

    static void showModuleToast(String text) {
        showSystemToast(text, false);
    }

    /**
     * 由 system_server 弹系统级 Toast。
     *
     * @param force 为 true 时忽略用户 {@code KEY_TOAST} 开关（用于超级省电自动切换提示及用户主动触发的
     *              一键暂停/恢复结果反馈）；为 false 时遵循“修复提示 Toast”开关。
     */
    static void showSystemToast(String text, boolean force) {
        if (text == null || text.isEmpty() || (!force && !isToastEnabled())) {
            return;
        }
        final Context ctx = sContext != null ? sContext : getSystemContext();
        if (ctx == null) {
            return;
        }
        try {
            new Handler(Looper.getMainLooper()).post(() -> {
                try {
                    Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show();
                } catch (Throwable t) {
                    EventLogBuffer.log("showSystemToast failed: " + t);
                }
            });
        } catch (Throwable t) {
            EventLogBuffer.log("post showSystemToast failed: " + t);
        }
    }

    /**
     * 采集标准省电、Doze、亮屏及内存缓存中的超级省电/暂停摘要（零新增 OEM 轮询 IPC）。
     */
    static String getPowerStateSummary() {
        Context ctx = sContext;
        if (ctx == null) {
            return "powerSave=unknown";
        }
        StringBuilder sb = new StringBuilder();
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    sb.append("powerSave=").append(pm.isPowerSaveMode());
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append("idle=").append(pm.isDeviceIdleMode());
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append("interactive=").append(pm.isInteractive());
                }
            }
        } catch (Throwable ignored) {
        }
        if (sb.length() > 0) {
            sb.append(' ');
        }
        sb.append("superPowerSave=").append(sSuperPowerSaveActive)
                .append(" pause=").append(getKeepAlivePauseReasonLabel());
        return sb.length() == 0 ? "powerSave=unknown" : sb.toString();
    }

    /** 判断屏幕当前是否处于亮屏可交互状态，用于抑制息屏期间的异常 Toast 提示。 */
    static boolean isInteractive() {
        Context ctx = sContext;
        if (ctx == null) {
            return false;
        }
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm == null) {
                return true;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
                return pm.isInteractive();
            }
            return true;
        } catch (Throwable ignored) {
            return true;
        }
    }

    static String getPackageProcessSummary(String pkg) {
        Context ctx = sContext;
        if (ctx == null || pkg == null || pkg.isEmpty()) {
            return "runningPids=[]";
        }
        final int uid;
        try {
            uid = ctx.getPackageManager().getApplicationInfo(pkg, 0).uid;
        } catch (Throwable t) {
            return "runningPids=pkg_not_found";
        }
        StringBuilder sb = new StringBuilder("runningPids=[");
        Set<Integer> seen = new LinkedHashSet<>();
        try {
            ActivityManager am =
                    (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
                if (procs != null) {
                    for (ActivityManager.RunningAppProcessInfo info : procs) {
                        if (info != null && info.uid == uid) {
                            if (!seen.isEmpty()) sb.append(',');
                            seen.add(info.pid);
                            sb.append(info.pid).append(":imp").append(info.importance);
                        }
                    }
                }
                List<ActivityManager.RunningServiceInfo> svcs = am.getRunningServices(Integer.MAX_VALUE);
                if (svcs != null) {
                    for (ActivityManager.RunningServiceInfo info : svcs) {
                        if (info != null && info.uid == uid && info.pid > 0 && !seen.contains(info.pid)) {
                            if (!seen.isEmpty()) sb.append(',');
                            seen.add(info.pid);
                            sb.append(info.pid).append(":svc");
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        sb.append(']');
        return sb.toString();
    }

    static String diffComponents(String baseSetting, String compareSetting) {
        if (compareSetting == null || compareSetting.isEmpty()) {
            return "";
        }
        Set<ComponentKey> baseSet = new LinkedHashSet<>(EnabledListDelta.parse(baseSetting));
        StringBuilder diff = new StringBuilder();
        for (ComponentKey item : EnabledListDelta.parse(compareSetting)) {
            if (!baseSet.contains(item)) {
                if (diff.length() > 0) {
                    diff.append(',');
                }
                diff.append(item.flattenShort());
            }
        }
        return diff.toString();
    }

    static void saveHotReloadState(java.util.Map<String, Object> state) {
        if (sContext != null) {
            state.put(AutoRepairEntry.STATE_CONTEXT, sContext);
        }
        if (sClassLoader != null) {
            state.put(AutoRepairEntry.STATE_CLASS_LOADER, sClassLoader);
        }
        if (sModuleEnabledCache != null) {
            state.put("cfg_enable", sModuleEnabledCache);
        }
        if (sDebugCache != null) {
            state.put("cfg_debug", sDebugCache);
        }
        if (sHideEnableCache != null) {
            state.put("cfg_hide_enable", sHideEnableCache);
        }
        if (sHidePackagesCache != null) {
            state.put("cfg_hide_packages", sHidePackagesCache);
        }
        if (sHideSpoofPackagesCache != null) {
            state.put("cfg_hide_spoof_packages", sHideSpoofPackagesCache);
        }
        if (sHideVisibleModeCache != null) {
            state.put("cfg_hide_visible_mode", sHideVisibleModeCache);
        }
        if (sHideVisibleServicesCache != null) {
            state.put("cfg_hide_visible_services", sHideVisibleServicesCache);
        }
    }

    static void restoreHotReloadState(java.util.Map<?, ?> state) {
        Object ctx = state.get(AutoRepairEntry.STATE_CONTEXT);
        if (ctx instanceof Context) {
            sContext = (Context) ctx;
        }
        Object loader = state.get(AutoRepairEntry.STATE_CLASS_LOADER);
        if (loader instanceof ClassLoader) {
            sClassLoader = (ClassLoader) loader;
        }
        Object enable = state.get("cfg_enable");
        if (enable instanceof String) {
            sModuleEnabledCache = (String) enable;
        }
        Object debug = state.get("cfg_debug");
        if (debug instanceof String) {
            sDebugCache = (String) debug;
        }
        Object hideEnable = state.get("cfg_hide_enable");
        if (hideEnable instanceof String) {
            sHideEnableCache = (String) hideEnable;
        }
        Object hidePackages = state.get("cfg_hide_packages");
        if (hidePackages instanceof String) {
            setHidePackagesCache((String) hidePackages);
        }
        Object hideSpoofPackages = state.get("cfg_hide_spoof_packages");
        if (hideSpoofPackages instanceof String) {
            setHideSpoofPackagesCache((String) hideSpoofPackages);
        }
        Object hideVisibleMode = state.get("cfg_hide_visible_mode");
        if (hideVisibleMode instanceof String) {
            setHideVisibleModeCache((String) hideVisibleMode);
        }
        Object hideVisibleServices = state.get("cfg_hide_visible_services");
        if (hideVisibleServices instanceof String) {
            setHideVisibleServicesCache((String) hideVisibleServices);
        }
    }

    static void clearForHotReload() {
        sLastObservedEnabled = null;
        sLastAccessibilityEnabled = -1;
        sToastCache = null;
        sDebugPauseUnbindCache = null;
        sPauseInPowerSaveCache = null;
        sOneKeySnapshotCache = null;
        sHideEnableCache = null;
        sHidePackagesCache = null;
        sHidePackagesSet = java.util.Collections.emptySet();
        sHideSpoofPackagesCache = null;
        sHideSpoofPackagesSet = java.util.Collections.emptySet();
        sHideVisibleModeCache = null;
        sHideVisibleServicesCache = null;
        sHideVisibleServicesSet = java.util.Collections.emptySet();
        sSuperPowerSaveActive = false;
        sNormalPowerSaveActive = false;
        sPowerPauseReason = RepairPolicy.POWER_PAUSE_NONE;
        sColorOsSuperPowerSupported = null;
        sSettingsWriter = null;
        sLastEnabledReadError = null;
    }

    static void resetForTesting() {
        clearForHotReload();
        sContext = null;
        sClassLoader = null;
        sModuleEnabledCache = null;
        sManagedServicesCache = null;
        sFixModeCache = null;
        sFixDisabledCache = null;
        sIgnoreSystemCache = null;
        sDryRunCache = null;
        sDebugCache = null;
        sPauseInPowerSaveCache = null;
        sOneKeySnapshotCache = null;
        sHideEnableCache = null;
        sHidePackagesCache = null;
        sHidePackagesSet = java.util.Collections.emptySet();
        sHideSpoofPackagesCache = null;
        sHideSpoofPackagesSet = java.util.Collections.emptySet();
        sHideVisibleModeCache = null;
        sHideVisibleServicesCache = null;
        sHideVisibleServicesSet = java.util.Collections.emptySet();
        sLastEnabledReadError = null;
    }
}
