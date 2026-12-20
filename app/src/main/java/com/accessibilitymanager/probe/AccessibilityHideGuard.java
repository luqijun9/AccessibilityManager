package com.accessibilitymanager.probe;

import android.os.Binder;
import android.os.Bundle;
import android.os.Parcelable;
import android.os.SystemClock;
import android.provider.Settings;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * 系统层“防无障碍检测（隐藏无障碍）”引擎，运行在 {@code system_server} 内。
 *
 * <p>核心设计原则（针对原版 DoNotTryAccessibility 及其 API 102 适配版实测暴露的问题专项优化）：
 * <ol>
 *   <li><b>严禁捕获并二次执行 {@code chain.proceed()}</b>：系统 {@code SettingsProvider.call}
 *       会因调用方权限不足正常抛出 {@code SecurityException} 或 {@code IllegalArgumentException}。
 *       原版 API 102 适配将 {@code chain.proceed()} 包进 {@code try/catch} 并在异常分支再次调用
 *       {@code chain.proceed()}，导致异常日志刷屏且每次权限拒绝都被重复执行两遍。本类把
 *       {@code chain.proceed()} 严格放在 {@code try/catch} 之外，原方法异常直接原样透传，
 *       仅在后处理篡改 {@code Bundle} 时做保护性捕获。</li>
 *   <li><b>热路径零分配短路</b>：{@code ContentProvider$Transport.call} 在全系统每天调用数十万次。
 *       本类在挂载期一次性预计算各重载的参数索引，运行期先判断“模块启用 + 隐藏总开关 + 非空黑名单”
 *       三条件，未启用或黑名单为空时零分配直通 {@code chain.proceed()}；启用后也只按固定下标比较
 *       String，绝不 {@code new ArrayList()}，同时杜绝 {@code null} 参数导致的下标左移 Bug。</li>
 *   <li><b>多用户/双开 UID 精确缓存</b>：以完整 {@code callingUid} 为键缓存 {@code String[]}，
 *       保留 userId（适配双开 user 999 / 工作资料），并限制 TTL 与最大条目数防止内存增长。</li>
 *   <li><b>跨 Android 9~17 与热重载兼容</b>：动态匹配 AMS 与 {@code ContentProvider$Transport}
 *       各版本重载，兼容 {@code List} / {@code ParceledListSlice} 返回值，并将所有 Hook ID 登记到
 *       {@code mountedHookIds} 以便热重载自动清理旧代残留句柄。</li>
 * </ol>
 */
final class AccessibilityHideGuard {

    static final String HOOK_ID_ADD_CLIENT = "a11y_hide_add_client";
    static final String HOOK_ID_ENABLED_LIST = "a11y_hide_enabled_list";
    static final String HOOK_ID_INSTALLED_LIST = "a11y_hide_installed_list";
    static final String HOOK_ID_TRANSPORT_CALL_PREFIX = "a11y_hide_transport_call_";

    static final String AMS_CLASS = "com.android.server.accessibility.AccessibilityManagerService";
    static final String TRANSPORT_CLASS = "android.content.ContentProvider$Transport";
    static final String SETTINGS_PROVIDER_CLASS = "com.android.providers.settings.SettingsProvider";
    static final String PARCELED_LIST_SLICE_CLASS = "android.content.pm.ParceledListSlice";

    static final String SETTINGS_AUTHORITY = "settings";
    static final String CALL_METHOD_GET_SECURE = "GET_secure";
    static final String KEY_ENABLED_SERVICES = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES;
    static final String KEY_ACCESSIBILITY_ENABLED = Settings.Secure.ACCESSIBILITY_ENABLED;
    static final String BUNDLE_VALUE_KEY = "value";
    static final String BUNDLE_GENERATION_INDEX_KEY = "_generation_index";

    /** UID -> 包名缓存有效期（30s）：在包卸载/复用 UID 时效性与减少系统反射调用之间取得平衡。 */
    static final long UID_CACHE_TTL_MS = 30_000L;
    /** UID 缓存条目上限：防止长时间运行或多用户频繁创建销毁导致缓存无界膨胀。 */
    static final int UID_CACHE_MAX_SIZE = 512;
    /** 同包命中日志的限频窗口（30s）：避免高频探测应用把事件缓冲与 logcat 刷满。 */
    static final long HIT_LOG_THROTTLE_MS = 30_000L;
    /** 限时自检最大有效期（5s）：即使客户端异常退出未发 stop，到时也会自动失效不留残留状态。 */
    static final long SELF_TEST_TTL_MS = 5_000L;
    /** Android 标准单用户 UID 段跨度（UserHandle.PER_USER_RANGE）。 */
    private static final int DEFAULT_PER_USER_RANGE = 100_000;

    static final String SELF_TEST_CALLER_TAG = "<self-test>";

    private static final String STATE_HIDE_QUERIES = "hide_queries";
    private static final String STATE_HIDE_HITS = "hide_hits";
    private static final String STATE_HIDE_LAST_HIT = "hide_last_hit";

    private static final ConcurrentHashMap<Integer, UidCacheEntry> sUidCache =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> sLastHitLogAt =
            new ConcurrentHashMap<>();
    /**
     * Transport.call 同线程重入保护哨兵。
     *
     * <p>1. 解决场景：防止钩子后处理或未来新增逻辑间接触发 Settings/ContentProvider 查询时再次进入
     *    {@code Transport.call} 形成无限递归打爆 {@code system_server} 栈。
     * <p>2. 兜底策略：重入时直接放行原返回值，绝不阻塞、绝不递归。
     */
    private static final ThreadLocal<Boolean> sTransportReentryGuard = new ThreadLocal<>();
    private static final AtomicLong sQueries = new AtomicLong();
    private static final AtomicLong sHits = new AtomicLong();
    private static volatile String sLastHitSummary = "";
    private static volatile String sMountedSummary = "";
    /**
     * 临时自检隔离状态（仅按 callingPid 精准匹配，绝不影响管理器主进程或其他任何应用）。
     *
     * <p>1. 解决的真实场景：管理器主进程与 {@code :hide_probe} 子进程共享同一 UID/包名，
     *    若按包名临时拉黑会导致主进程短暂看不到无障碍列表；改为仅匹配自检子进程的 PID，
     *    既能冷启动真实穿透 {@code addClient} 等全部 4 个系统 Hook，又完全隔离主进程。
     * <p>2. 兜底边界：强制 5 秒 TTL，且在 {@code stopSelfTest} 或热重载时立即清零。
     */
    private static volatile int sSelfTestPid = -1;
    private static volatile long sSelfTestExpireAtMs = 0L;
    private static volatile boolean sSelfTestHideInstalled = false;
    private static final ConcurrentHashMap<String, AtomicLong> sSelfTestPointHits =
            new ConcurrentHashMap<>();
    private static volatile Object sPackageManager;
    private static volatile Method sGetPackagesForUidMethod;
    private static volatile boolean sPackageManagerChecked;
    private static volatile Constructor<?> sEmptyParceledListSliceCtor;
    private static volatile Method sEmptyParceledListSliceFactory;
    private static volatile boolean sParceledListSliceChecked;
    private static volatile java.lang.reflect.Field sTransportOuterField;
    private static volatile boolean sTransportOuterFieldChecked;

    private AccessibilityHideGuard() {
    }

    /** 预计算的 ContentProvider$Transport.call(...) 参数下标。 */
    static final class TransportCallLayout {
        final int authorityIndex;
        final int methodIndex;
        final int argIndex;

        TransportCallLayout(int authorityIndex, int methodIndex, int argIndex) {
            this.authorityIndex = authorityIndex;
            this.methodIndex = methodIndex;
            this.argIndex = argIndex;
        }

        boolean hasAuthorityArg() {
            return authorityIndex >= 0;
        }
    }

    private static final class UidCacheEntry {
        final String[] packages;
        final long cachedAtElapsedMs;

        UidCacheEntry(String[] packages, long cachedAtElapsedMs) {
            this.packages = packages;
            this.cachedAtElapsedMs = cachedAtElapsedMs;
        }
    }

    /**
     * 解析隐藏目标应用包名列表（支持冒号/逗号/空白/换行分隔，自动去重与保序）。
     *
     * <p>边界保证：空值或仅空白返回不可变空集，供热路径 O(1) 判空短路。
     */
    static Set<String> parsePackageSet(String raw) {
        if (raw == null || raw.isEmpty()) {
            return Collections.emptySet();
        }
        LinkedHashSet<String> set = new LinkedHashSet<>();
        int start = 0;
        int len = raw.length();
        for (int i = 0; i <= len; i++) {
            char c = i < len ? raw.charAt(i) : ':';
            if (c == ':' || c == ',' || c == ';' || c == '\n' || c == '\r' || c == ' ' || c == '\t') {
                if (i > start) {
                    String pkg = raw.substring(start, i).trim();
                    if (!pkg.isEmpty()) {
                        set.add(pkg);
                    }
                }
                start = i + 1;
            }
        }
        return set.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(set);
    }

    /** 将隐藏包名集合规范化为排序去重的冒号分隔字符串，消除配置顺序抖动导致的重复同步。 */
    static String normalizePackageList(java.util.Collection<String> packages) {
        if (packages == null || packages.isEmpty()) {
            return "";
        }
        TreeSet<String> sorted = new TreeSet<>();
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

    /**
     * 根据 {@code ContentProvider$Transport.call} 的方法参数类型数组，在挂载期静态解析
     * {@code authority / method / arg} 参数下标。
     *
     * <p>兼容的 AOSP 签名演进：
     * <ul>
     *   <li>Android 12~17 (API 31+): {@code call(AttributionSource, String authority, String method, String arg, Bundle)} -> (1, 2, 3)</li>
     *   <li>Android 11 (API 30): {@code call(String callingPkg, String attributionTag, String authority, String method, String arg, Bundle)} -> (2, 3, 4)</li>
     *   <li>Android 10 (API 29): {@code call(String callingPkg, String authority, String method, String arg, Bundle)} -> (1, 2, 3)</li>
     *   <li>Android 9 及更早 (API &lt;=28): {@code call(String callingPkg, String method, String arg, Bundle)} -> (-1, 1, 2)</li>
     * </ul>
     *
     * @return 无法识别为合法 {@code Transport.call} 重载时返回 {@code null}，调用方应跳过挂载。
     */
    static TransportCallLayout resolveTransportCallIndices(Class<?>[] paramTypes) {
        if (paramTypes == null || paramTypes.length < 4) {
            return null;
        }
        int lastIdx = paramTypes.length - 1;
        if (!Bundle.class.equals(paramTypes[lastIdx])) {
            return null;
        }
        int argIdx = lastIdx - 1;
        int methodIdx = lastIdx - 2;
        if (!String.class.equals(paramTypes[methodIdx]) || !String.class.equals(paramTypes[argIdx])) {
            return null;
        }
        if (paramTypes.length >= 5) {
            int authorityIdx = lastIdx - 3;
            if (!String.class.equals(paramTypes[authorityIdx])) {
                return null;
            }
            return new TransportCallLayout(authorityIdx, methodIdx, argIdx);
        }
        // 4 参签名：Android 9 及更早没有 authority 参数，仅含 (callingPkg, method, arg, extras)
        if (!String.class.equals(paramTypes[0])) {
            return null;
        }
        return new TransportCallLayout(-1, methodIdx, argIdx);
    }

    /**
     * 判断给定的 {@code Settings.Secure} 键名是否需要伪装为“无障碍未开启”。
     *
     * @return 命中时返回伪装后的值（{@code ""} 或 {@code "0"}），否则返回 {@code null} 表示放行。
     */
    static String replacementValueForSecureKey(String key) {
        if (KEY_ENABLED_SERVICES.equals(key)) {
            return "";
        }
        if (KEY_ACCESSIBILITY_ENABLED.equals(key)) {
            return "0";
        }
        return null;
    }

    /**
     * 热路径三条件快路径判定：模块已启用、防检测总开关已开启、且黑名单非空。
     *
     * <p>1. 解决场景：绝大多数用户或未配置名单时，避免在 140 万次/2.5 天的
     *    {@code ContentProvider$Transport.call} 热路径上产生额外判断与 UID 解析开销。
     * <p>2. 前置边界：三条件均只读纯内存 volatile 字段，零锁、零 IPC、零对象分配。
     */
    static boolean isHideGuardActive(boolean moduleEnabled, boolean hideEnabled,
            Set<String> blockedPackages) {
        return moduleEnabled && hideEnabled && blockedPackages != null && !blockedPackages.isEmpty();
    }

    /** 开启针对指定自检子进程 PID 的限时防检测模式（有效期 {@link #SELF_TEST_TTL_MS}）。 */
    static void startSelfTest(int pid, boolean hideInstalled) {
        startSelfTestAt(pid, hideInstalled, safeElapsedRealtime());
    }

    static void startSelfTestAt(int pid, boolean hideInstalled, long nowElapsedMs) {
        if (pid <= 0) {
            return;
        }
        sSelfTestPointHits.clear();
        sSelfTestHideInstalled = hideInstalled;
        sSelfTestExpireAtMs = nowElapsedMs + SELF_TEST_TTL_MS;
        sSelfTestPid = pid;
        EventLogBuffer.log("[防检测] 已启动临时自检 pid=" + pid + " hideInstalled=" + hideInstalled);
    }

    /** 结束指定 PID 的限时自检并返回本次服务端各 Hook 点的命中摘要。 */
    static String stopSelfTest(int pid) {
        StringBuilder sb = new StringBuilder();
        appendSelfTestHit(sb, "addClient");
        appendSelfTestHit(sb, "getEnabledList");
        appendSelfTestHit(sb, "getInstalledList");
        appendSelfTestHit(sb, "GET_secure(" + KEY_ACCESSIBILITY_ENABLED + ")");
        appendSelfTestHit(sb, "GET_secure(" + KEY_ENABLED_SERVICES + ")");
        if (pid <= 0 || sSelfTestPid == pid) {
            sSelfTestPid = -1;
            sSelfTestExpireAtMs = 0L;
            sSelfTestHideInstalled = false;
        }
        sSelfTestPointHits.clear();
        String summary = sb.toString();
        EventLogBuffer.log("[防检测] 临时自检结束 pid=" + pid + " hits={" + summary + "}");
        return summary;
    }

    private static void appendSelfTestHit(StringBuilder sb, String point) {
        AtomicLong counter = sSelfTestPointHits.get(point);
        long count = counter == null ? 0L : counter.get();
        if (sb.length() > 0) {
            sb.append(',');
        }
        sb.append(point).append('=').append(count);
    }

    /** 判断给定 callingPid 当前是否命中限时自检窗口（纯内存零分配，超时自动失效）。 */
    static boolean isSelfTestPidActive(int callingPid, long nowElapsedMs) {
        int targetPid = sSelfTestPid;
        if (targetPid <= 0 || callingPid != targetPid) {
            return false;
        }
        if (nowElapsedMs >= sSelfTestExpireAtMs) {
            sSelfTestPid = -1;
            sSelfTestExpireAtMs = 0L;
            sSelfTestHideInstalled = false;
            return false;
        }
        return true;
    }

    private static boolean isCurrentCallerInSelfTest() {
        int targetPid = sSelfTestPid;
        if (targetPid <= 0) {
            return false;
        }
        try {
            return isSelfTestPidActive(Binder.getCallingPid(), safeElapsedRealtime());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean shouldHideInstalledForCurrentCaller(boolean selfTestActive) {
        return selfTestActive ? sSelfTestHideInstalled : ModuleConfigStore.isHideInstalledEnabled();
    }

    /** 构造防检测自检状态诊断 Bundle（用于广播 ResultReceiver 毫秒级回传给设置页）。 */
    static Bundle buildSelfTestResultBundle(String pointHitsSummary) {
        Bundle b = new Bundle();
        b.putString("hooks", sMountedSummary.isEmpty() ? "未挂载" : sMountedSummary);
        b.putBoolean("hide_enabled", ModuleConfigStore.isHideEnabled());
        b.putBoolean("hide_installed", ModuleConfigStore.isHideInstalledEnabled());
        Set<String> blocked = ModuleConfigStore.getHidePackagesSet();
        b.putInt("blocked_count", blocked == null ? 0 : blocked.size());
        b.putLong("queries", sQueries.get());
        b.putLong("hits", sHits.get());
        b.putString("last_hit", sLastHitSummary);
        b.putString("self_test_hits", pointHitsSummary == null ? "" : pointHitsSummary);
        return b;
    }

    /**
     * 判断是否命中隐藏拦截并执行 {@code Bundle} 伪装（提取为纯方法便于单元测试直接校验）。
     *
     * <p>注意：本方法只在 {@code chain.proceed()} <b>正常返回后</b>调用，永不吞掉原方法异常。
     */
    static boolean maskSettingsCallBundleIfMatched(
            TransportCallLayout layout,
            List<?> args,
            Object transportObj,
            Object proceedResult,
            Set<String> blockedPackages,
            java.util.function.Supplier<String[]> callerPackagesSupplier) {
        return maskSettingsCallBundleIfMatched(
                layout, args, transportObj, proceedResult,
                blockedPackages, false, callerPackagesSupplier);
    }

    static boolean maskSettingsCallBundleIfMatched(
            TransportCallLayout layout,
            List<?> args,
            Object transportObj,
            Object proceedResult,
            Set<String> blockedPackages,
            boolean forceSelfTestMatch,
            java.util.function.Supplier<String[]> callerPackagesSupplier) {
        if (layout == null || args == null || !(proceedResult instanceof Bundle)) {
            return false;
        }
        if (!forceSelfTestMatch && (blockedPackages == null || blockedPackages.isEmpty())) {
            return false;
        }
        int neededSize = layout.argIndex + 1;
        if (args.size() < neededSize) {
            return false;
        }
        if (layout.hasAuthorityArg()) {
            Object authority = args.get(layout.authorityIndex);
            if (!SETTINGS_AUTHORITY.equals(authority)) {
                return false;
            }
        } else if (!isSettingsProviderTransport(transportObj)) {
            return false;
        }
        Object method = args.get(layout.methodIndex);
        if (!CALL_METHOD_GET_SECURE.equals(method)) {
            return false;
        }
        Object keyObj = args.get(layout.argIndex);
        if (!(keyObj instanceof String)) {
            return false;
        }
        String key = (String) keyObj;
        String replacement = replacementValueForSecureKey(key);
        if (replacement == null) {
            return false;
        }
        String blockedCaller = forceSelfTestMatch
                ? SELF_TEST_CALLER_TAG
                : matchBlockedCaller(blockedPackages, callerPackagesSupplier);
        if (blockedCaller == null) {
            return false;
        }
        Bundle bundle = (Bundle) proceedResult;
        bundle.putString(BUNDLE_VALUE_KEY, replacement);
        // 将 Settings 缓存代号置为 -1，阻止客户端进程内的 PropertyInvalidatedCache 复用旧值
        bundle.putInt(BUNDLE_GENERATION_INDEX_KEY, -1);
        recordHit(blockedCaller, "GET_secure(" + key + ")", forceSelfTestMatch);
        return true;
    }

    /** 匹配当前调用方是否属于隐藏名单；用于 AMS 钩子与 Settings.Secure 钩子复用。 */
    static String matchBlockedCaller(Set<String> blockedPackages,
            java.util.function.Supplier<String[]> callerPackagesSupplier) {
        if (blockedPackages == null || blockedPackages.isEmpty() || callerPackagesSupplier == null) {
            return null;
        }
        sQueries.incrementAndGet();
        String[] callerPackages = callerPackagesSupplier.get();
        if (callerPackages == null || callerPackages.length == 0) {
            return null;
        }
        for (String pkg : callerPackages) {
            if (pkg != null && blockedPackages.contains(pkg)) {
                return pkg;
            }
        }
        return null;
    }

    /**
     * 挂载防无障碍检测全部钩子，并将成功挂载的 Hook ID 登记进 {@code mountedHookIds}。
     *
     * <p>兜底策略：任一目标类或方法在特定 ROM / 未来 Android 版本改名导致找不到时，仅降级跳过该
     * 单点并记录日志，绝不抛出异常、绝不影响主保活链路及其他已挂载钩子。
     */
    static void installHooks(XposedModule module, ClassLoader classLoader,
            Set<String> mountedHookIds) {
        sMountedSummary = "";
        if (module == null || classLoader == null) {
            return;
        }
        List<String> mounted = new ArrayList<>();
        installAmsHideHooks(module, classLoader, mountedHookIds, mounted);
        installTransportCallHooks(module, classLoader, mountedHookIds, mounted);
        sMountedSummary = joinNames(mounted);
        EventLogBuffer.log("[防检测] 隐藏无障碍钩子挂载完成: "
                + (sMountedSummary.isEmpty() ? "无" : sMountedSummary));
    }

    private static void installAmsHideHooks(XposedModule module, ClassLoader classLoader,
            Set<String> mountedHookIds, List<String> mounted) {
        final Class<?> amsClass;
        try {
            amsClass = classLoader.loadClass(AMS_CLASS);
        } catch (Throwable t) {
            EventLogBuffer.log("[防检测] 加载 AccessibilityManagerService 失败: " + t);
            return;
        }

        // 1. addClient(IAccessibilityManagerClient, int userId) -> 返回 0L 表示无障碍关闭/无服务
        Method addClient = findAddClientMethod(amsClass);
        if (addClient != null) {
            try {
                module.hook(addClient)
                        .setId(HOOK_ID_ADD_CLIENT)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            boolean selfTest = isCurrentCallerInSelfTest();
                            if (selfTest) {
                                recordHit(SELF_TEST_CALLER_TAG, "addClient", true);
                                return 0L;
                            }
                            Set<String> blocked = getActiveBlockedPackages();
                            if (blocked != null) {
                                try {
                                    String caller = matchBlockedCaller(blocked,
                                            AccessibilityHideGuard::resolveCallingPackages);
                                    if (caller != null) {
                                        recordHit(caller, "addClient", false);
                                        return 0L;
                                    }
                                } catch (Throwable t) {
                                    logHookGuardFailure("addClient", t);
                                }
                            }
                            return chain.proceed();
                        });
                mountedHookIds.add(HOOK_ID_ADD_CLIENT);
                mounted.add("addClient");
            } catch (Throwable t) {
                EventLogBuffer.log("[防检测] 挂载 addClient 失败: " + t);
            }
        } else {
            EventLogBuffer.log("[防检测] 未找到 addClient 匹配重载");
        }

        // 2. getEnabledAccessibilityServiceList(int feedbackType, int userId) -> 返回空列表
        Method getEnabledList = findGetEnabledListMethod(amsClass);
        if (getEnabledList != null) {
            try {
                module.hook(getEnabledList)
                        .setId(HOOK_ID_ENABLED_LIST)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            boolean selfTest = isCurrentCallerInSelfTest();
                            if (selfTest) {
                                recordHit(SELF_TEST_CALLER_TAG, "getEnabledList", true);
                                return Collections.emptyList();
                            }
                            Set<String> blocked = getActiveBlockedPackages();
                            if (blocked != null) {
                                try {
                                    String caller = matchBlockedCaller(blocked,
                                            AccessibilityHideGuard::resolveCallingPackages);
                                    if (caller != null) {
                                        recordHit(caller, "getEnabledList", false);
                                        return Collections.emptyList();
                                    }
                                } catch (Throwable t) {
                                    logHookGuardFailure("getEnabledList", t);
                                }
                            }
                            return chain.proceed();
                        });
                mountedHookIds.add(HOOK_ID_ENABLED_LIST);
                mounted.add("getEnabledList");
            } catch (Throwable t) {
                EventLogBuffer.log("[防检测] 挂载 getEnabledAccessibilityServiceList 失败: " + t);
            }
        } else {
            EventLogBuffer.log("[防检测] 未找到 getEnabledAccessibilityServiceList 匹配重载");
        }

        // 3. getInstalledAccessibilityServiceList(int userId) -> 可选深度隐藏，兼容 List / ParceledListSlice
        Method getInstalledList = findGetInstalledListMethod(amsClass);
        if (getInstalledList != null) {
            final boolean returnsSlice = isParceledListSliceType(getInstalledList.getReturnType());
            try {
                module.hook(getInstalledList)
                        .setId(HOOK_ID_INSTALLED_LIST)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            boolean selfTest = isCurrentCallerInSelfTest();
                            if (shouldHideInstalledForCurrentCaller(selfTest)) {
                                if (selfTest) {
                                    Object emptyVal = returnsSlice
                                            ? createEmptyParceledListSlice(classLoader)
                                            : Collections.emptyList();
                                    if (emptyVal != null) {
                                        recordHit(SELF_TEST_CALLER_TAG, "getInstalledList", true);
                                        return emptyVal;
                                    }
                                } else {
                                    Set<String> blocked = getActiveBlockedPackages();
                                    if (blocked != null) {
                                        try {
                                            String caller = matchBlockedCaller(blocked,
                                                    AccessibilityHideGuard::resolveCallingPackages);
                                            if (caller != null) {
                                                Object emptyVal = returnsSlice
                                                        ? createEmptyParceledListSlice(classLoader)
                                                        : Collections.emptyList();
                                                if (emptyVal != null) {
                                                    recordHit(caller, "getInstalledList", false);
                                                    return emptyVal;
                                                }
                                            }
                                        } catch (Throwable t) {
                                            logHookGuardFailure("getInstalledList", t);
                                        }
                                    }
                                }
                            }
                            return chain.proceed();
                        });
                mountedHookIds.add(HOOK_ID_INSTALLED_LIST);
                mounted.add("getInstalledList");
            } catch (Throwable t) {
                EventLogBuffer.log("[防检测] 挂载 getInstalledAccessibilityServiceList 失败: " + t);
            }
        }
    }

    private static void installTransportCallHooks(XposedModule module, ClassLoader classLoader,
            Set<String> mountedHookIds, List<String> mounted) {
        final Class<?> transportClass;
        try {
            transportClass = classLoader.loadClass(TRANSPORT_CLASS);
        } catch (Throwable t) {
            EventLogBuffer.log("[防检测] 加载 ContentProvider$Transport 失败: " + t);
            return;
        }
        Method[] declared;
        try {
            declared = transportClass.getDeclaredMethods();
        } catch (Throwable t) {
            EventLogBuffer.log("[防检测] 枚举 Transport 方法失败: " + t);
            return;
        }
        int idx = 0;
        for (Method m : declared) {
            if (!"call".equals(m.getName()) || !Bundle.class.equals(m.getReturnType())) {
                continue;
            }
            final TransportCallLayout layout = resolveTransportCallIndices(m.getParameterTypes());
            if (layout == null) {
                continue;
            }
            final String hookId = HOOK_ID_TRANSPORT_CALL_PREFIX + idx;
            idx++;
            try {
                module.hook(m)
                        .setId(hookId)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            // 关键防御：先执行原方法且不包进 try/catch。
                            // 系统 SettingsProvider.call 因权限不足抛出的 SecurityException 等异常
                            // 必须原样透传给调用方，绝不能误判为 Hook 失败，更严禁二次调用 chain.proceed()。
                            Object result = chain.proceed();
                            if (Boolean.TRUE.equals(sTransportReentryGuard.get())) {
                                return result;
                            }
                            boolean selfTest = isCurrentCallerInSelfTest();
                            Set<String> blocked = selfTest ? null : getActiveBlockedPackages();
                            if ((!selfTest && blocked == null) || !(result instanceof Bundle)) {
                                return result;
                            }
                            sTransportReentryGuard.set(Boolean.TRUE);
                            try {
                                maskSettingsCallBundleIfMatched(
                                        layout,
                                        chain.getArgs(),
                                        chain.getThisObject(),
                                        result,
                                        blocked,
                                        selfTest,
                                        AccessibilityHideGuard::resolveCallingPackages);
                            } catch (Throwable t) {
                                logHookGuardFailure("Transport.call", t);
                            } finally {
                                sTransportReentryGuard.remove();
                            }
                            return result;
                        });
                mountedHookIds.add(hookId);
                mounted.add("Transport.call(" + m.getParameterTypes().length + ")");
            } catch (Throwable t) {
                EventLogBuffer.log("[防检测] 挂载 Transport.call 失败: " + t);
            }
        }
    }

    /**
     * 读取当前生效的隐藏黑名单集合；未启用、缓存未预热或名单为空时返回 null 供调用方 O(1) 短路。
     *
     * <p>严禁在此调用任何会回退读取 {@code Settings.Secure} 的方法（如 {@code isModuleEnabled()}），
     * 必须只读纯内存缓存，彻底杜绝 {@code Transport.call -> Settings.Secure -> Transport.call} 无限递归。
     */
    static Set<String> getActiveBlockedPackages() {
        if (!ModuleConfigStore.isHideEnabled() || !ModuleConfigStore.isModuleEnabledCached()) {
            return null;
        }
        Set<String> blocked = ModuleConfigStore.getHidePackagesSet();
        return (blocked == null || blocked.isEmpty()) ? null : blocked;
    }

    private static Method findAddClientMethod(Class<?> amsClass) {
        Method fallback = null;
        for (Method m : amsClass.getDeclaredMethods()) {
            if (!"addClient".equals(m.getName())) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 2
                    && "android.view.accessibility.IAccessibilityManagerClient".equals(params[0].getName())
                    && isIntType(params[1])
                    && isLongType(m.getReturnType())) {
                return m;
            }
            if (fallback == null && params.length >= 2
                    && params[0].getName().endsWith("IAccessibilityManagerClient")
                    && isLongType(m.getReturnType())) {
                fallback = m;
            }
        }
        return fallback;
    }

    private static Method findGetEnabledListMethod(Class<?> amsClass) {
        Method fallback = null;
        for (Method m : amsClass.getDeclaredMethods()) {
            if (!"getEnabledAccessibilityServiceList".equals(m.getName())) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 2 && isIntType(params[0]) && isIntType(params[1])
                    && List.class.isAssignableFrom(m.getReturnType())) {
                return m;
            }
            if (fallback == null && List.class.isAssignableFrom(m.getReturnType())) {
                fallback = m;
            }
        }
        return fallback;
    }

    private static Method findGetInstalledListMethod(Class<?> amsClass) {
        for (Method m : amsClass.getDeclaredMethods()) {
            if (!"getInstalledAccessibilityServiceList".equals(m.getName())) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 1 && isIntType(params[0])) {
                Class<?> ret = m.getReturnType();
                if (List.class.isAssignableFrom(ret) || isParceledListSliceType(ret)) {
                    return m;
                }
            }
        }
        return null;
    }

    private static boolean isIntType(Class<?> c) {
        return c == int.class || c == Integer.class;
    }

    private static boolean isLongType(Class<?> c) {
        return c == long.class || c == Long.class;
    }

    private static boolean isParceledListSliceType(Class<?> c) {
        return c != null && PARCELED_LIST_SLICE_CLASS.equals(c.getName());
    }

    /** 构造空的 ParceledListSlice，兼容 Android 9~17（优先 emptyList() 工厂，回退 List 构造器）。 */
    private static Object createEmptyParceledListSlice(ClassLoader classLoader) {
        if (!sParceledListSliceChecked) {
            synchronized (AccessibilityHideGuard.class) {
                if (!sParceledListSliceChecked) {
                    try {
                        Class<?> sliceClass = classLoader.loadClass(PARCELED_LIST_SLICE_CLASS);
                        try {
                            Method emptyFactory = sliceClass.getMethod("emptyList");
                            emptyFactory.setAccessible(true);
                            sEmptyParceledListSliceFactory = emptyFactory;
                        } catch (Throwable ignored) {
                        }
                        if (sEmptyParceledListSliceFactory == null) {
                            Constructor<?> ctor = sliceClass.getConstructor(List.class);
                            ctor.setAccessible(true);
                            sEmptyParceledListSliceCtor = ctor;
                        }
                    } catch (Throwable t) {
                        EventLogBuffer.log("[防检测] 解析 ParceledListSlice 失败: " + t);
                    } finally {
                        sParceledListSliceChecked = true;
                    }
                }
            }
        }
        try {
            if (sEmptyParceledListSliceFactory != null) {
                return sEmptyParceledListSliceFactory.invoke(null);
            }
            if (sEmptyParceledListSliceCtor != null) {
                return sEmptyParceledListSliceCtor.newInstance(Collections.<Parcelable>emptyList());
            }
        } catch (Throwable t) {
            logHookGuardFailure("createEmptyParceledListSlice", t);
        }
        return null;
    }

    /** 仅 Android 9 及更早（4 参 Transport.call 无 authority）时检查外部 ContentProvider 是否为 SettingsProvider。 */
    private static boolean isSettingsProviderTransport(Object transportObj) {
        if (transportObj == null) {
            return false;
        }
        try {
            if (!sTransportOuterFieldChecked) {
                synchronized (AccessibilityHideGuard.class) {
                    if (!sTransportOuterFieldChecked) {
                        for (java.lang.reflect.Field f : transportObj.getClass().getDeclaredFields()) {
                            if ("this$0".equals(f.getName())) {
                                f.setAccessible(true);
                                sTransportOuterField = f;
                                break;
                            }
                        }
                        sTransportOuterFieldChecked = true;
                    }
                }
            }
            java.lang.reflect.Field outerField = sTransportOuterField;
            if (outerField == null) {
                return false;
            }
            Object outer = outerField.get(transportObj);
            return outer != null && SETTINGS_PROVIDER_CLASS.equals(outer.getClass().getName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 解析当前 Binder 调用方 UID 对应的包名列表（带 30s TTL + 512 上限的线程安全缓存）。
     *
     * <p>1. 解决场景与边界：高并发 Binder 线程下调用 {@code getPackagesForUid} 频繁反射会产生额外开销；
     *    同时 ColorOS/MIUI 等支持应用双开（user 999），不能直接 {@code uid % 100000} 抹掉 userId。
     * <p>2. 兜底策略：先用完整 {@code uid} 查 {@code IPackageManager.getPackagesForUid(uid)}；
     *    若某些 ROM 对副用户返回 null/空数组且 {@code uid >= 100000}，再回退查询 {@code uid % 100000}。
     */
    static String[] resolveCallingPackages() {
        final int uid;
        try {
            uid = Binder.getCallingUid();
        } catch (Throwable ignored) {
            return null;
        }
        // 系统 UID（0=root, 1000=system, 1001=phone, 2000=shell）绝不在隐藏黑名单中，直接跳过查询
        int appId = uid % DEFAULT_PER_USER_RANGE;
        if (appId < 10_000) {
            return null;
        }

        long now = SystemClock.elapsedRealtime();
        UidCacheEntry cached = sUidCache.get(uid);
        if (cached != null && now - cached.cachedAtElapsedMs < UID_CACHE_TTL_MS) {
            return cached.packages;
        }

        String[] resolved = queryPackagesForUid(uid, appId);
        if (resolved == null) {
            return cached != null ? cached.packages : null;
        }
        if (sUidCache.size() >= UID_CACHE_MAX_SIZE) {
            evictExpiredUidCache(now);
            if (sUidCache.size() >= UID_CACHE_MAX_SIZE) {
                sUidCache.clear();
            }
        }
        sUidCache.put(uid, new UidCacheEntry(resolved, now));
        return resolved;
    }

    private static void evictExpiredUidCache(long now) {
        for (Map.Entry<Integer, UidCacheEntry> entry : sUidCache.entrySet()) {
            UidCacheEntry val = entry.getValue();
            if (val == null || now - val.cachedAtElapsedMs >= UID_CACHE_TTL_MS) {
                sUidCache.remove(entry.getKey(), val);
            }
        }
    }

    private static String[] queryPackagesForUid(int uid, int appId) {
        ensurePackageManagerBound();
        Object pm = sPackageManager;
        Method method = sGetPackagesForUidMethod;
        if (pm == null || method == null) {
            return null;
        }
        long token = Binder.clearCallingIdentity();
        try {
            Object raw = method.invoke(pm, uid);
            String[] pkgs = raw instanceof String[] ? (String[]) raw : null;
            if ((pkgs == null || pkgs.length == 0) && uid != appId) {
                Object fallback = method.invoke(pm, appId);
                pkgs = fallback instanceof String[] ? (String[]) fallback : null;
            }
            return pkgs != null ? pkgs : new String[0];
        } catch (Throwable ignored) {
            return null;
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private static void ensurePackageManagerBound() {
        if (sPackageManagerChecked && sPackageManager != null && sGetPackagesForUidMethod != null) {
            return;
        }
        synchronized (AccessibilityHideGuard.class) {
            if (sPackageManager != null && sGetPackagesForUidMethod != null) {
                return;
            }
            Object pm = invokeStaticGetPackageManager("android.app.AppGlobals");
            if (pm == null) {
                pm = invokeStaticGetPackageManager("android.app.ActivityThread");
            }
            if (pm != null) {
                try {
                    Method m = pm.getClass().getMethod("getPackagesForUid", int.class);
                    m.setAccessible(true);
                    sPackageManager = pm;
                    sGetPackagesForUidMethod = m;
                    sPackageManagerChecked = true;
                } catch (Throwable t) {
                    EventLogBuffer.log("[防检测] 绑定 getPackagesForUid 失败: " + t);
                }
            }
        }
    }

    private static Object invokeStaticGetPackageManager(String className) {
        try {
            Class<?> cls = Class.forName(className);
            Method m = cls.getMethod("getPackageManager");
            return m.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void recordHit(String pkg, String hookPoint, boolean isSelfTest) {
        if (isSelfTest) {
            AtomicLong counter = sSelfTestPointHits.get(hookPoint);
            if (counter == null) {
                AtomicLong created = new AtomicLong();
                AtomicLong existing = sSelfTestPointHits.putIfAbsent(hookPoint, created);
                counter = existing != null ? existing : created;
            }
            counter.incrementAndGet();
            return;
        }
        long totalHits = sHits.incrementAndGet();
        sLastHitSummary = pkg + "@" + hookPoint;
        long now = safeElapsedRealtime();
        Long last = sLastHitLogAt.get(pkg);
        if (last != null && now - last < HIT_LOG_THROTTLE_MS) {
            return;
        }
        if (sLastHitLogAt.size() > 128) {
            sLastHitLogAt.clear();
        }
        sLastHitLogAt.put(pkg, now);
        EventLogBuffer.log("[防检测] 已拦截 " + pkg + " 的 " + hookPoint
                + " (queries=" + sQueries.get() + ", hits=" + totalHits + ")");
    }

    private static void logHookGuardFailure(String point, Throwable t) {
        long now = safeElapsedRealtime();
        String key = "err:" + point;
        Long last = sLastHitLogAt.get(key);
        if (last != null && now - last < HIT_LOG_THROTTLE_MS) {
            return;
        }
        sLastHitLogAt.put(key, now);
        EventLogBuffer.log("[防检测] " + point + " 后处理异常（已按原值放行）: " + t);
    }

    private static long safeElapsedRealtime() {
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    private static String joinNames(List<String> list) {
        if (list == null || list.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    static String getDiagnosticSummary() {
        Set<String> blocked = ModuleConfigStore.getHidePackagesSet();
        int count = blocked == null ? 0 : blocked.size();
        StringBuilder sb = new StringBuilder();
        sb.append("enabled=").append(ModuleConfigStore.isHideEnabled())
                .append(" hideInstalled=").append(ModuleConfigStore.isHideInstalledEnabled())
                .append(" blockedCount=").append(count)
                .append(" queries=").append(sQueries.get())
                .append(" hits=").append(sHits.get())
                .append(" hooks=").append(sMountedSummary.isEmpty() ? "未挂载" : sMountedSummary);
        if (!sLastHitSummary.isEmpty()) {
            sb.append(" lastHit=").append(sLastHitSummary);
        }
        return sb.toString();
    }

    static long getHitsForTesting() {
        return sHits.get();
    }

    static long getQueriesForTesting() {
        return sQueries.get();
    }

    static void saveHotReloadState(Map<String, Object> state) {
        state.put(STATE_HIDE_QUERIES, sQueries.get());
        state.put(STATE_HIDE_HITS, sHits.get());
        if (!sLastHitSummary.isEmpty()) {
            state.put(STATE_HIDE_LAST_HIT, sLastHitSummary);
        }
    }

    static void restoreHotReloadState(Map<?, ?> state) {
        if (state == null) {
            return;
        }
        Object queries = state.get(STATE_HIDE_QUERIES);
        if (queries instanceof Long) {
            sQueries.set((Long) queries);
        }
        Object hits = state.get(STATE_HIDE_HITS);
        if (hits instanceof Long) {
            sHits.set((Long) hits);
        }
        Object lastHit = state.get(STATE_HIDE_LAST_HIT);
        if (lastHit instanceof String) {
            sLastHitSummary = (String) lastHit;
        }
    }

    static void clearForHotReload() {
        sUidCache.clear();
        sLastHitLogAt.clear();
        sSelfTestPid = -1;
        sSelfTestExpireAtMs = 0L;
        sSelfTestHideInstalled = false;
        sSelfTestPointHits.clear();
        sMountedSummary = "";
        sPackageManager = null;
        sGetPackagesForUidMethod = null;
        sPackageManagerChecked = false;
        sEmptyParceledListSliceCtor = null;
        sEmptyParceledListSliceFactory = null;
        sParceledListSliceChecked = false;
        sTransportOuterField = null;
        sTransportOuterFieldChecked = false;
    }

    static void resetForTesting() {
        clearForHotReload();
        sQueries.set(0L);
        sHits.set(0L);
        sLastHitSummary = "";
    }
}
