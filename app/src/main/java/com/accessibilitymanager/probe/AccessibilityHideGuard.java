package com.accessibilitymanager.probe;

import android.os.Binder;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;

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
 *       各版本重载，并将所有 Hook ID 登记到 {@code mountedHookIds} 以便热重载自动清理旧代残留句柄。</li>
 * </ol>
 */
final class AccessibilityHideGuard {

    static final String HOOK_ID_ADD_CLIENT = "a11y_hide_add_client";
    static final String HOOK_ID_ENABLED_LIST = "a11y_hide_enabled_list";
    static final String HOOK_ID_TRANSPORT_CALL_PREFIX = "a11y_hide_transport_call_";

    static final String AMS_CLASS = "com.android.server.accessibility.AccessibilityManagerService";
    static final String TRANSPORT_CLASS = "android.content.ContentProvider$Transport";
    static final String SETTINGS_PROVIDER_CLASS = "com.android.providers.settings.SettingsProvider";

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
    /**
     * 当前运行代 3 个防检测钩子的原始进入次数（在拦截器首行无条件递增）。
     *
     * <p>1. 解决场景：Android 17 实测发现同进程内 {@code initializeService} 正常触发但 3 个防检测钩子
     *    {@code queries=0}；无条件计数可在不开启调试日志的情况下，一秒区分“ART 压根没进入钩子”与
     *    “已进入钩子但在业务条件/缓存判断中被短路”。
     * <p>2. 性能与边界：单次 {@code AtomicLong.incrementAndGet()} 约 5ns，零锁零分配；热重载清零以反映本代状态。
     */
    private static final AtomicLong sRawAddClientCalls = new AtomicLong();
    private static final AtomicLong sRawEnabledListCalls = new AtomicLong();
    private static final AtomicLong sRawTransportCalls = new AtomicLong();
    private static volatile String sLastHitSummary = "";
    private static volatile String sMountedSummary = "";
    /**
     * 挂载期对 {@code Binder Stub.onTransact} 调用方执行 {@code deoptimize} 的结果摘要。
     *
     * <p>1. 解决场景与 Android 17 / ART 行为：{@code IAccessibilityManager$Stub.onTransact} 与
     *    {@code ContentProviderNative.onTransact} 均位于预编译 {@code boot-framework.oat} 镜像中，
     *    Android 17（SDK 37）下可能因 AOT 内联或分发优化绕过被 Hook 的目标方法。
     *    挂载成功后主动反优化调用方 {@code onTransact}，强制 ART 回到标准解释/可拦截路径。
     * <p>2. 前置边界：仅反优化调用方 {@code onTransact}，绝不反优化已 Hook 的目标方法本身以免干扰 trampoline。
     * <p>3. 兜底策略：若框架不支持或目标类找不到，捕获异常记录原因并继续，绝不影响主链路。
     */
    private static volatile String sDeoptSummary = "";
    /**
     * 挂载期异常与未匹配重载的诊断摘要（仅在开机/热重载挂载期写入一次，热路径零读取）。
     *
     * <p>1. 解决的真实场景：特定 ROM 或未来 Android 版本修改 AMS / {@code Transport.call} 签名导致
     *    Hook 缺失时，仅看成功挂载列表无法知道是找不到类、参数签名变化还是框架 Hook 抛异常。
     * <p>2. 边界与兜底：若目标方法未找到匹配重载，顺带采集该类同名方法的实际签名供远程排障；
     *    若全部挂载成功则保持空字符串。
     */
    private static volatile String sMountIssues = "";
    /** 最近一次运行时后处理或 PackageManager 绑定异常摘要（仅异常分支写入，热路径零开销）。 */
    private static volatile String sLastErrorSummary = "";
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
    private static final ConcurrentHashMap<String, AtomicLong> sSelfTestPointHits =
            new ConcurrentHashMap<>();
    /**
     * 限时自检期间 {@code Transport.call} 的细粒度诊断追踪（仅在 {@code selfTest == true} 时写入）。
     *
     * <p>1. 解决的真实场景：当自检出现 {@code GET_secure=0} 时，需要明确区分“进程内缓存/独立进程
     *    压根没进入 {@code system_server} 的 {@code Transport.call}”还是“已进入但在 authority/method/key/
     *    非 Bundle 返回/重入保护/后处理异常处被过滤”。
     * <p>2. 前置边界：严格限定在自检 PID 窗口内写入，且最多保留 {@link #MAX_SELF_TEST_TRACE_NOTES} 条，
     *    生产热路径完全不触碰；{@code stopSelfTest} 时汇总为字符串并立即清空集合。
     */
    private static final int MAX_SELF_TEST_TRACE_NOTES = 8;
    private static final AtomicLong sSelfTestTransportSeen = new AtomicLong();
    private static final List<String> sSelfTestTraceNotes =
            Collections.synchronizedList(new ArrayList<>());
    private static volatile String sLastSelfTestStopState = "";
    private static volatile String sLastSelfTestTraceSummary = "";
    private static volatile Object sPackageManager;
    private static volatile Method sGetPackagesForUidMethod;
    private static volatile boolean sPackageManagerChecked;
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
    static void startSelfTest(int pid) {
        startSelfTestAt(pid, safeElapsedRealtime());
    }

    static void startSelfTestAt(int pid, long nowElapsedMs) {
        if (pid <= 0) {
            return;
        }
        sSelfTestPointHits.clear();
        sSelfTestTransportSeen.set(0L);
        sSelfTestTraceNotes.clear();
        sLastSelfTestStopState = "";
        sLastSelfTestTraceSummary = "";
        sSelfTestExpireAtMs = nowElapsedMs + SELF_TEST_TTL_MS;
        sSelfTestPid = pid;
        EventLogBuffer.log("[防检测] 已启动临时自检 pid=" + pid);
    }

    /** 结束指定 PID 的限时自检并返回本次服务端各 Hook 点的命中摘要。 */
    static String stopSelfTest(int pid) {
        return stopSelfTestAt(pid, safeElapsedRealtime());
    }

    /**
     * 带显式时钟参数的停检实现（便于单元测试直接验证窗口过期、PID 错配与正常收回状态）。
     *
     * <p>1. 解决场景：若系统卡顿超过 5 秒 TTL 或连续点击并发触发第二次自检，停检时直接返回空计数
     *    容易误判为“Hook 失效”；记录停检瞬间的窗口状态（active / expired / pid_mismatch / already_cleared）
     *    与 {@code Transport.call} 追踪摘要，排障时可一眼区分窗口异常与 Hook 异常。
     * <p>2. 兜底边界：无论窗口是否过期，只要 {@code pid <= 0 || sSelfTestPid == pid} 即刻清零隔离状态，
     *    避免残留 PID 污染后续进程；若 {@code pid} 不匹配当前活跃自检则仅回报状态、不误清正在运行的新自检。
     */
    static String stopSelfTestAt(int pid, long nowElapsedMs) {
        int activePid = sSelfTestPid;
        long expireAt = sSelfTestExpireAtMs;
        final String stopState;
        if (activePid <= 0) {
            stopState = "already_cleared";
        } else if (pid > 0 && activePid != pid) {
            stopState = "pid_mismatch(active=" + activePid + ",req=" + pid + ")";
        } else if (nowElapsedMs >= expireAt) {
            stopState = "expired(over=" + (nowElapsedMs - expireAt) + "ms)";
        } else {
            stopState = "active";
        }
        sLastSelfTestStopState = stopState;

        StringBuilder traceSb = new StringBuilder();
        traceSb.append("transportSeen=").append(sSelfTestTransportSeen.get());
        List<String> notesSnapshot;
        synchronized (sSelfTestTraceNotes) {
            notesSnapshot = sSelfTestTraceNotes.isEmpty()
                    ? Collections.emptyList()
                    : new ArrayList<>(sSelfTestTraceNotes);
        }
        if (!notesSnapshot.isEmpty()) {
            traceSb.append("; notes=[");
            for (int i = 0; i < notesSnapshot.size(); i++) {
                if (i > 0) {
                    traceSb.append(", ");
                }
                traceSb.append(notesSnapshot.get(i));
            }
            traceSb.append(']');
        }
        sLastSelfTestTraceSummary = traceSb.toString();

        StringBuilder sb = new StringBuilder();
        appendSelfTestHit(sb, "addClient");
        appendSelfTestHit(sb, "getEnabledList");
        appendSelfTestHit(sb, "GET_secure(" + KEY_ACCESSIBILITY_ENABLED + ")");
        appendSelfTestHit(sb, "GET_secure(" + KEY_ENABLED_SERVICES + ")");
        if (pid <= 0 || activePid == pid) {
            sSelfTestPid = -1;
            sSelfTestExpireAtMs = 0L;
            sSelfTestPointHits.clear();
            sSelfTestTransportSeen.set(0L);
            sSelfTestTraceNotes.clear();
        }
        String summary = sb.toString();
        EventLogBuffer.log("[防检测] 临时自检结束 pid=" + pid + " state=" + stopState
                + " hits={" + summary + "} trace={" + sLastSelfTestTraceSummary + "}");
        return summary;
    }

    private static void recordSelfTestTrace(String note) {
        if (note == null || note.isEmpty()) {
            return;
        }
        synchronized (sSelfTestTraceNotes) {
            if (sSelfTestTraceNotes.size() < MAX_SELF_TEST_TRACE_NOTES) {
                sSelfTestTraceNotes.add(note);
            }
        }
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

    /** 构造防检测自检状态诊断 Bundle（用于广播 ResultReceiver 毫秒级回传给设置页）。 */
    static Bundle buildSelfTestResultBundle(String pointHitsSummary) {
        Bundle b = new Bundle();
        b.putString("hooks", sMountedSummary.isEmpty() ? "未挂载" : sMountedSummary);
        b.putString("deopt", sDeoptSummary);
        b.putLong("raw_add_client", sRawAddClientCalls.get());
        b.putLong("raw_enabled_list", sRawEnabledListCalls.get());
        b.putLong("raw_transport", sRawTransportCalls.get());
        b.putString("mount_issues", sMountIssues);
        b.putString("last_error", sLastErrorSummary);
        b.putString("self_test_state", sLastSelfTestStopState);
        b.putString("self_test_trace", sLastSelfTestTraceSummary);
        b.putBoolean("pm_bound", sPackageManager != null && sGetPackagesForUidMethod != null);
        String modEnableCached = ModuleConfigStore.getModuleEnabledCache();
        b.putString("module_enabled_cached", modEnableCached == null ? "<null>" : modEnableCached);
        b.putBoolean("hide_enabled", ModuleConfigStore.isHideEnabled());
        Set<String> blocked = ModuleConfigStore.getHidePackagesSet();
        b.putInt("blocked_count", blocked == null ? 0 : blocked.size());
        b.putLong("queries", sQueries.get());
        b.putLong("hits", sHits.get());
        b.putString("last_hit", sLastHitSummary);
        b.putString("self_test_hits", pointHitsSummary == null ? "" : pointHitsSummary);
        return b;
    }

    /**
     * 诊断自检期间 {@code Transport.call} 收到调用但未命中伪装的具体过滤原因（纯方法，仅自检未命中时调用）。
     *
     * <p>1. 解决场景：若某 ROM 改了 {@code SettingsProvider} 的 authority、method 名或参数位置，
     *    直接返回具体卡在哪个判断条件及当时拿到的关键实参，避免黑盒猜原因。
     * <p>2. 前置边界：仅记录非敏感元数据（authority/method/key/类名），绝不记录用户设置值内容。
     */
    static String describeTransportCallMiss(
            TransportCallLayout layout,
            List<?> args,
            Object transportObj) {
        if (layout == null) {
            return "nullLayout";
        }
        if (args == null) {
            return "nullArgs";
        }
        int neededSize = layout.argIndex + 1;
        if (args.size() < neededSize) {
            return "argsShort(" + args.size() + "<" + neededSize + ")";
        }
        if (layout.hasAuthorityArg()) {
            Object authority = args.get(layout.authorityIndex);
            if (!SETTINGS_AUTHORITY.equals(authority)) {
                return "auth=" + String.valueOf(authority);
            }
        } else if (!isSettingsProviderTransport(transportObj)) {
            return "nonSettingsProvider";
        }
        Object method = args.get(layout.methodIndex);
        if (!CALL_METHOD_GET_SECURE.equals(method)) {
            return "method=" + String.valueOf(method);
        }
        Object keyObj = args.get(layout.argIndex);
        if (!(keyObj instanceof String)) {
            return "nonStringKey=" + (keyObj == null ? "null" : keyObj.getClass().getSimpleName());
        }
        String key = (String) keyObj;
        if (replacementValueForSecureKey(key) == null) {
            return "otherKey=" + key;
        }
        return "unmatched";
    }

    /**
     * 格式化目标类上所有同名声明方法的简洁签名（用于 Hook 找不到匹配重载时的排障回传）。
     *
     * <p>边界保证：最多列举 8 个重载，参数与返回类型使用简洁类名，控制诊断文本长度。
     */
    static String describeDeclaredMethods(Class<?> targetClass, String methodName) {
        if (targetClass == null || methodName == null || methodName.isEmpty()) {
            return "<none>";
        }
        Method[] methods;
        try {
            methods = targetClass.getDeclaredMethods();
        } catch (Throwable t) {
            return "<err:" + formatShortThrowable(t) + ">";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Method m : methods) {
            if (!methodName.equals(m.getName())) {
                continue;
            }
            if (count >= 8) {
                sb.append(" | ...");
                break;
            }
            if (count > 0) {
                sb.append(" | ");
            }
            sb.append(methodName).append('(');
            Class<?>[] params = m.getParameterTypes();
            for (int i = 0; i < params.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(params[i].getSimpleName());
            }
            sb.append(")->").append(m.getReturnType().getSimpleName());
            count++;
        }
        return count == 0 ? "<none>" : sb.toString();
    }

    static String formatShortThrowable(Throwable t) {
        if (t == null) {
            return "null";
        }
        String name = t.getClass().getSimpleName();
        String msg = t.getMessage();
        if (msg == null || msg.isEmpty()) {
            return name;
        }
        if (msg.length() > 120) {
            msg = msg.substring(0, 120) + "...";
        }
        return name + ": " + msg;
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
        sMountIssues = "";
        sDeoptSummary = "";
        if (module == null || classLoader == null) {
            sMountIssues = module == null ? "module=null" : "classLoader=null";
            return;
        }
        List<String> mounted = new ArrayList<>();
        List<String> issues = new ArrayList<>();
        List<String> deopts = new ArrayList<>();
        installAmsHideHooks(module, classLoader, mountedHookIds, mounted, issues, deopts);
        installTransportCallHooks(module, classLoader, mountedHookIds, mounted, issues, deopts);
        sMountedSummary = joinNames(mounted, ",");
        sMountIssues = joinNames(issues, "; ");
        sDeoptSummary = joinNames(deopts, ",");
        EventLogBuffer.log("[防检测] 隐藏无障碍钩子挂载完成: "
                + (sMountedSummary.isEmpty() ? "无" : sMountedSummary)
                + (sDeoptSummary.isEmpty() ? "" : " | deopt={" + sDeoptSummary + "}")
                + (sMountIssues.isEmpty() ? "" : " | issues=" + sMountIssues));
    }

    private static void installAmsHideHooks(XposedModule module, ClassLoader classLoader,
            Set<String> mountedHookIds, List<String> mounted, List<String> issues,
            List<String> deopts) {
        final Class<?> amsClass;
        try {
            amsClass = classLoader.loadClass(AMS_CLASS);
        } catch (Throwable t) {
            issues.add("loadAms:" + formatShortThrowable(t));
            EventLogBuffer.log("[防检测] 加载 AccessibilityManagerService 失败: " + t);
            return;
        }

        boolean amsMountedAny = false;
        // 1. addClient(IAccessibilityManagerClient, int userId) -> 返回 0L 表示无障碍关闭/无服务
        Method addClient = findAddClientMethod(amsClass);
        if (addClient != null) {
            try {
                module.hook(addClient)
                        .setId(HOOK_ID_ADD_CLIENT)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            sRawAddClientCalls.incrementAndGet();
                            boolean perf = HookPerfStats.isEnabled();
                            long t0 = perf ? System.nanoTime() : 0L;
                            boolean selfTest = isCurrentCallerInSelfTest();
                            if (selfTest) {
                                recordHit(SELF_TEST_CALLER_TAG, "addClient", true);
                                if (perf) {
                                    HookPerfStats.AMS_ADD_CLIENT.record(System.nanoTime() - t0, true);
                                }
                                return 0L;
                            }
                            Set<String> blocked = getActiveBlockedPackages();
                            if (blocked != null) {
                                try {
                                    String caller = matchBlockedCaller(blocked,
                                            AccessibilityHideGuard::resolveCallingPackages);
                                    if (caller != null) {
                                        recordHit(caller, "addClient", false);
                                        if (perf) {
                                            HookPerfStats.AMS_ADD_CLIENT.record(System.nanoTime() - t0, true);
                                        }
                                        return 0L;
                                    }
                                } catch (Throwable t) {
                                    logHookGuardFailure("addClient", t);
                                }
                            }
                            if (perf) {
                                HookPerfStats.AMS_ADD_CLIENT.record(System.nanoTime() - t0, blocked != null);
                            }
                            return chain.proceed();
                        });
                mountedHookIds.add(HOOK_ID_ADD_CLIENT);
                mounted.add("addClient");
                amsMountedAny = true;
            } catch (Throwable t) {
                issues.add("hookAddClient:" + formatShortThrowable(t));
                EventLogBuffer.log("[防检测] 挂载 addClient 失败: " + t);
            }
        } else {
            issues.add("addClientNotFound(candidates="
                    + describeDeclaredMethods(amsClass, "addClient") + ")");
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
                            sRawEnabledListCalls.incrementAndGet();
                            boolean perf = HookPerfStats.isEnabled();
                            long t0 = perf ? System.nanoTime() : 0L;
                            boolean selfTest = isCurrentCallerInSelfTest();
                            if (selfTest) {
                                recordHit(SELF_TEST_CALLER_TAG, "getEnabledList", true);
                                if (perf) {
                                    HookPerfStats.AMS_GET_ENABLED_LIST.record(System.nanoTime() - t0, true);
                                }
                                return Collections.emptyList();
                            }
                            Set<String> blocked = getActiveBlockedPackages();
                            if (blocked != null) {
                                try {
                                    String caller = matchBlockedCaller(blocked,
                                            AccessibilityHideGuard::resolveCallingPackages);
                                    if (caller != null) {
                                        recordHit(caller, "getEnabledList", false);
                                        if (perf) {
                                            HookPerfStats.AMS_GET_ENABLED_LIST.record(System.nanoTime() - t0, true);
                                        }
                                        return Collections.emptyList();
                                    }
                                } catch (Throwable t) {
                                    logHookGuardFailure("getEnabledList", t);
                                }
                            }
                            if (perf) {
                                HookPerfStats.AMS_GET_ENABLED_LIST.record(System.nanoTime() - t0, blocked != null);
                            }
                            return chain.proceed();
                        });
                mountedHookIds.add(HOOK_ID_ENABLED_LIST);
                mounted.add("getEnabledList");
                amsMountedAny = true;
            } catch (Throwable t) {
                issues.add("hookGetEnabledList:" + formatShortThrowable(t));
                EventLogBuffer.log("[防检测] 挂载 getEnabledAccessibilityServiceList 失败: " + t);
            }
        } else {
            issues.add("getEnabledListNotFound(candidates="
                    + describeDeclaredMethods(amsClass, "getEnabledAccessibilityServiceList") + ")");
            EventLogBuffer.log("[防检测] 未找到 getEnabledAccessibilityServiceList 匹配重载");
        }

        if (amsMountedAny) {
            deoptOnTransactCaller(module::deoptimize, amsClass.getSuperclass(), "amsStub.onTransact", deopts);
        }
    }

    private static void installTransportCallHooks(XposedModule module, ClassLoader classLoader,
            Set<String> mountedHookIds, List<String> mounted, List<String> issues,
            List<String> deopts) {
        final Class<?> transportClass;
        try {
            transportClass = classLoader.loadClass(TRANSPORT_CLASS);
        } catch (Throwable t) {
            issues.add("loadTransport:" + formatShortThrowable(t));
            EventLogBuffer.log("[防检测] 加载 ContentProvider$Transport 失败: " + t);
            return;
        }
        Method[] declared;
        try {
            declared = transportClass.getDeclaredMethods();
        } catch (Throwable t) {
            issues.add("listTransportMethods:" + formatShortThrowable(t));
            EventLogBuffer.log("[防检测] 枚举 Transport 方法失败: " + t);
            return;
        }
        int idx = 0;
        int mountedTransportCount = 0;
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
                            sRawTransportCalls.incrementAndGet();
                            // 关键防御：先执行原方法且不包进 try/catch。
                            // 系统 SettingsProvider.call 因权限不足抛出的 SecurityException 等异常
                            // 必须原样透传给调用方，绝不能误判为 Hook 失败，更严禁二次调用 chain.proceed()。
                            Object result = chain.proceed();
                            boolean perf = HookPerfStats.isEnabled();
                            long t0 = perf ? System.nanoTime() : 0L;
                            // 热路径快判优先于 ThreadLocal.get()：未开启防检测且不在自检窗口时零锁/零查表直接放行
                            boolean selfTest = isCurrentCallerInSelfTest();
                            if (selfTest) {
                                sSelfTestTransportSeen.incrementAndGet();
                            }
                            Set<String> blocked = selfTest ? null : getActiveBlockedPackages();
                            if ((!selfTest && blocked == null) || !(result instanceof Bundle)) {
                                if (selfTest && !(result instanceof Bundle)) {
                                    recordSelfTestTrace("nonBundle:"
                                            + (result == null ? "null" : result.getClass().getSimpleName()));
                                }
                                if (perf) {
                                    HookPerfStats.TRANSPORT_CALL.record(System.nanoTime() - t0, false);
                                }
                                return result;
                            }
                            if (Boolean.TRUE.equals(sTransportReentryGuard.get())) {
                                if (selfTest) {
                                    recordSelfTestTrace("reentry");
                                }
                                if (perf) {
                                    HookPerfStats.TRANSPORT_CALL.record(System.nanoTime() - t0, false);
                                }
                                return result;
                            }
                            boolean matched = false;
                            sTransportReentryGuard.set(Boolean.TRUE);
                            try {
                                matched = maskSettingsCallBundleIfMatched(
                                        layout,
                                        chain.getArgs(),
                                        chain.getThisObject(),
                                        result,
                                        blocked,
                                        selfTest,
                                        AccessibilityHideGuard::resolveCallingPackages);
                                if (selfTest && !matched) {
                                    recordSelfTestTrace(describeTransportCallMiss(
                                            layout, chain.getArgs(), chain.getThisObject()));
                                }
                            } catch (Throwable t) {
                                if (selfTest) {
                                    recordSelfTestTrace("err:" + formatShortThrowable(t));
                                }
                                logHookGuardFailure("Transport.call", t);
                            } finally {
                                sTransportReentryGuard.remove();
                            }
                            if (perf) {
                                HookPerfStats.TRANSPORT_CALL.record(System.nanoTime() - t0, matched);
                            }
                            return result;
                        });
                mountedHookIds.add(hookId);
                mounted.add("Transport.call(" + m.getParameterTypes().length + ")");
                mountedTransportCount++;
            } catch (Throwable t) {
                issues.add("hookTransportCall(" + m.getParameterTypes().length + "):"
                        + formatShortThrowable(t));
                EventLogBuffer.log("[防检测] 挂载 Transport.call 失败: " + t);
            }
        }
        if (mountedTransportCount == 0) {
            issues.add("transportCallNotMounted(candidates="
                    + describeDeclaredMethods(transportClass, "call") + ")");
        } else {
            deoptOnTransactCaller(module::deoptimize, transportClass.getSuperclass(),
                    "cpNative.onTransact", deopts);
        }
    }

    /**
     * 对给定 Binder Stub 基类上的 {@code onTransact(int, Parcel, Parcel, int)} 执行反优化。
     *
     * <p>1. 解决的真实场景：Android 17（SDK 37）上 {@code IAccessibilityManager$Stub.onTransact} 与
     *    {@code ContentProviderNative.onTransact} 位于 {@code boot-framework.oat}，可能因 AOT/内联优化
     *    绕过目标方法 Hook；反优化调用方 {@code onTransact} 可强制走标准派发路径进入 Hook。
     * <p>2. 前置边界：仅向上查找直接实现 {@code onTransact} 且停在 {@code android.os.Binder} 之前
     *    （避免反优化全局 {@code Binder.onTransact} 影响无关 IPC）。
     * <p>3. 兜底策略：未找到方法或框架抛出异常时仅写入诊断摘要，绝不阻断挂载流程。
     */
    static boolean deoptOnTransactCaller(
            java.util.function.Predicate<Method> deoptimizer,
            Class<?> startClass,
            String label,
            List<String> deopts) {
        if (deoptimizer == null || startClass == null) {
            if (deopts != null) {
                deopts.add(label + "=skip(null)");
            }
            return false;
        }
        Method onTransact = findStubOnTransactMethod(startClass);
        if (onTransact == null) {
            if (deopts != null) {
                deopts.add(label + "=notFound");
            }
            return false;
        }
        try {
            boolean ok = deoptimizer.test(onTransact);
            if (deopts != null) {
                deopts.add(label + "=" + ok);
            }
            return ok;
        } catch (Throwable t) {
            if (deopts != null) {
                deopts.add(label + "=err(" + formatShortThrowable(t) + ")");
            }
            EventLogBuffer.log("[防检测] 反优化 " + label + " 失败: " + t);
            return false;
        }
    }

    static Method findStubOnTransactMethod(Class<?> startClass) {
        Class<?> cur = startClass;
        while (cur != null && cur != Object.class && !"android.os.Binder".equals(cur.getName())) {
            for (Method m : cur.getDeclaredMethods()) {
                if ("onTransact".equals(m.getName()) && m.getParameterTypes().length == 4) {
                    return m;
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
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

    private static boolean isIntType(Class<?> c) {
        return c == int.class || c == Integer.class;
    }

    private static boolean isLongType(Class<?> c) {
        return c == long.class || c == Long.class;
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
                    sLastErrorSummary = "bindPM: " + formatShortThrowable(t);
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
        sLastErrorSummary = point + ": " + formatShortThrowable(t);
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

    private static String joinNames(List<String> list, String sep) {
        if (list == null || list.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(sep);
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
                .append(" blockedCount=").append(count)
                .append(" queries=").append(sQueries.get())
                .append(" hits=").append(sHits.get())
                .append(" raw=(").append(sRawAddClientCalls.get())
                .append(',').append(sRawEnabledListCalls.get())
                .append(',').append(sRawTransportCalls.get()).append(')')
                .append(" hooks=").append(sMountedSummary.isEmpty() ? "未挂载" : sMountedSummary);
        if (!sDeoptSummary.isEmpty()) {
            sb.append(" deopt={").append(sDeoptSummary).append('}');
        }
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
        sSelfTestPointHits.clear();
        sSelfTestTransportSeen.set(0L);
        sSelfTestTraceNotes.clear();
        sLastSelfTestStopState = "";
        sLastSelfTestTraceSummary = "";
        sMountedSummary = "";
        sMountIssues = "";
        sDeoptSummary = "";
        sLastErrorSummary = "";
        sRawAddClientCalls.set(0L);
        sRawEnabledListCalls.set(0L);
        sRawTransportCalls.set(0L);
        sPackageManager = null;
        sGetPackagesForUidMethod = null;
        sPackageManagerChecked = false;
        sTransportOuterField = null;
        sTransportOuterFieldChecked = false;
    }

    static String getLastSelfTestStopStateForTesting() {
        return sLastSelfTestStopState;
    }

    static String getLastSelfTestTraceSummaryForTesting() {
        return sLastSelfTestTraceSummary;
    }

    static void recordSelfTestTransportEventForTesting(String missNote) {
        sSelfTestTransportSeen.incrementAndGet();
        if (missNote != null) {
            recordSelfTestTrace(missNote);
        }
    }

    static void resetForTesting() {
        clearForHotReload();
        sQueries.set(0L);
        sHits.set(0L);
        sLastHitSummary = "";
    }
}
