package com.accessibilitymanager.probe;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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

    /** 调用方匹配到的防检测策略：放行 / 完全隐藏 / 伪装系统读屏。 */
    static final int MODE_NONE = 0;
    static final int MODE_HIDE = 1;
    static final int MODE_SPOOF_READER = 2;

    /** AccessibilityManager.STATE_FLAG_ACCESSIBILITY_ENABLED (低 32 位 bit 0)。 */
    static final long STATE_FLAG_ACCESSIBILITY_ENABLED = 1L;
    /** AccessibilityManager.STATE_FLAG_TOUCH_EXPLORATION_ENABLED (低 32 位 bit 1，伪装时严禁置位)。 */
    static final long STATE_FLAG_TOUCH_EXPLORATION_ENABLED = 2L;
    /** AccessibilityEvent.TYPES_ALL_MASK (无符号 32 位全 1)。 */
    static final long TYPES_ALL_MASK_UINT = 0xFFFFFFFFL;
    /** AccessibilityServiceInfo.FEEDBACK_SPOKEN。 */
    static final int FEEDBACK_SPOKEN_BIT = 1;
    /** AccessibilityServiceInfo.FEEDBACK_ALL_MASK。 */
    static final int FEEDBACK_ALL_MASK = -1;
    /** 自动选优后的系统读屏目标缓存有效期（60s）：兼顾套件安装/卸载更新与热路径零 IPC。 */
    static final long SPOOF_TARGET_CACHE_TTL_MS = 60_000L;

    /** Google Android 无障碍套件（含随选朗读 SelectToSpeak 与 TalkBack）。 */
    static final String PKG_GOOGLE_TALKBACK = "com.google.android.marvin.talkback";
    /** 三星官方无障碍读屏套件。 */
    static final String PKG_SAMSUNG_TALKBACK = "com.samsung.android.accessibility.talkback";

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
    /**
     * 伪装系统读屏目标缓存（纯 volatile 读，供 {@code Transport.call} 与 AMS 钩子无锁复用）。
     *
     * <p>1. 解决的真实场景与 OEM 行为：部分应用（如 Flutter/WebView/风控白名单应用）仅在检测到
     *    系统无障碍套件（如 Google 随选朗读、TalkBack 或厂商读屏，带 {@code FEEDBACK_SPOKEN}）时
     *    才构建并暴露完整控件树；本缓存保存从本机真实已安装服务中自动选优得到的
     *    {@link AccessibilityServiceInfo} 与规范组件名，避免硬编码不存在的服务导致应用侧校验异常。
     * <p>2. 前置假设与判断边界：{@code Transport.call} 热路径严禁同步调用 AMS/PM 以免与
     *    {@code AMS.mLock} 交叉死锁，只读本 volatile 缓存；刷新由后台线程预热或在
     *    {@code getEnabledAccessibilityServiceList} 锁外拦截期按 60s TTL 懒刷新。
     * <p>3. 兜底补偿策略：若本机未安装任何可用系统无障碍套件，缓存为 {@code null}，
     *    命中伪装名单时安全降级放行原值，绝不伪造空壳对象引发目标应用崩溃。
     */
    private static volatile SpoofReaderTarget sCachedSpoofTarget;
    private static volatile Object sAmsInstance;
    private static volatile Method sGetInstalledListMethod;
    private static volatile boolean sGetInstalledListChecked;
    /** 防止在解析本机已安装无障碍服务列表时发生同线程重入。 */
    private static final ThreadLocal<Boolean> sSpoofResolveReentryGuard = new ThreadLocal<>();

    private AccessibilityHideGuard() {
    }

    /** 命中名单后的调用方策略结果。 */
    static final class CallerMatch {
        final int mode;
        final String pkg;

        CallerMatch(int mode, String pkg) {
            this.mode = mode;
            this.pkg = pkg;
        }
    }

    /** 伪装系统读屏模式的本机已安装目标快照。 */
    static final class SpoofReaderTarget {
        final Object serviceInfo;
        final String componentName;
        final String label;
        final int feedbackType;
        final int score;
        final long cachedAtElapsedMs;

        SpoofReaderTarget(Object serviceInfo, String componentName, String label,
                int feedbackType, int score, long cachedAtElapsedMs) {
            this.serviceInfo = serviceInfo;
            this.componentName = componentName;
            this.label = label;
            this.feedbackType = feedbackType;
            this.score = score;
            this.cachedAtElapsedMs = cachedAtElapsedMs;
        }
    }

    /** {@code sync_hide} 广播载荷解析结果（兼容 2 段旧协议与 3 段新协议）。 */
    static final class SyncHidePayload {
        final String enable;
        final String hidePackages;
        final String spoofPackages;

        SyncHidePayload(String enable, String hidePackages, String spoofPackages) {
            this.enable = enable;
            this.hidePackages = hidePackages;
            this.spoofPackages = spoofPackages;
        }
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
     * 判断给定的 {@code Settings.Secure} 键名在完全隐藏模式下是否需要伪装。
     *
     * @return 命中时返回伪装后的值（{@code ""} 或 {@code "0"}），否则返回 {@code null} 表示放行。
     */
    static String replacementValueForSecureKey(String key) {
        return replacementValueForSecureKey(key, MODE_HIDE, null);
    }

    /**
     * 按防检测策略计算 {@code Settings.Secure} 键的伪装值。
     *
     * <p>1. 解决场景：完全隐藏模式需返回“未开启（0 / 空串）”；伪装系统读屏模式需返回
     *    “已开启（1 / 单个系统读屏组件名）”，使目标应用暴露控件树的同时看不到第三方无障碍。
     * <p>2. 兜底策略：伪装模式下若 {@code spoofComponent} 为空（本机无可用系统无障碍套件），
     *    返回 {@code null} 安全放行原值，绝不写坏原始返回值。
     */
    static String replacementValueForSecureKey(String key, int mode, String spoofComponent) {
        if (mode == MODE_HIDE) {
            if (KEY_ENABLED_SERVICES.equals(key)) {
                return "";
            }
            if (KEY_ACCESSIBILITY_ENABLED.equals(key)) {
                return "0";
            }
            return null;
        }
        if (mode == MODE_SPOOF_READER) {
            if (spoofComponent == null || spoofComponent.isEmpty()) {
                return null;
            }
            if (KEY_ENABLED_SERVICES.equals(key)) {
                return spoofComponent;
            }
            if (KEY_ACCESSIBILITY_ENABLED.equals(key)) {
                return "1";
            }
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
        return isAnyGuardActive(moduleEnabled, hideEnabled, blockedPackages, Collections.emptySet());
    }

    /** 热路径统一快判：任一名单（完全隐藏或伪装系统读屏）非空时激活。 */
    static boolean isAnyGuardActive(boolean moduleEnabled, boolean hideEnabled,
            Set<String> hidePackages, Set<String> spoofPackages) {
        if (!moduleEnabled || !hideEnabled) {
            return false;
        }
        boolean hasHide = hidePackages != null && !hidePackages.isEmpty();
        boolean hasSpoof = spoofPackages != null && !spoofPackages.isEmpty();
        return hasHide || hasSpoof;
    }

    /**
     * 解析 {@code sync_hide} 广播载荷（兼容旧版 2 段 {@code enable|hide} 与新版 3 段
     * {@code enable|hide|spoof}），并对两名单执行“完全隐藏优先”的互斥去重。
     */
    static SyncHidePayload parseSyncHidePayload(String payload, String fallbackSpoofPackages) {
        String raw = payload == null ? "" : payload;
        int firstSep = raw.indexOf('|');
        String enableStr = firstSep >= 0 ? raw.substring(0, firstSep) : raw;
        String normEnable = "1".equals(enableStr) ? "1" : "0";
        String hideRaw = "";
        String spoofRaw = fallbackSpoofPackages == null ? "" : fallbackSpoofPackages;
        if (firstSep >= 0) {
            int secondSep = raw.indexOf('|', firstSep + 1);
            if (secondSep >= 0) {
                hideRaw = raw.substring(firstSep + 1, secondSep);
                spoofRaw = raw.substring(secondSep + 1);
            } else {
                hideRaw = raw.substring(firstSep + 1);
            }
        }
        Set<String> hideSet = parsePackageSet(hideRaw);
        Set<String> spoofSet = new LinkedHashSet<>(parsePackageSet(spoofRaw));
        // 若同一应用同时出现在两份名单中，保守以“完全隐藏”优先，避免强风控应用误露无障碍
        spoofSet.removeAll(hideSet);
        return new SyncHidePayload(
                normEnable,
                normalizePackageList(hideSet),
                normalizePackageList(spoofSet));
    }

    /** 判断包名是否为广泛被应用层白名单信任的官方系统无障碍读屏套件。 */
    static boolean isKnownSystemReaderPackage(String pkg) {
        return PKG_GOOGLE_TALKBACK.equals(pkg) || PKG_SAMSUNG_TALKBACK.equals(pkg);
    }

    /**
     * 对候选无障碍服务进行“伪装系统读屏”选优打分（纯逻辑，供 JVM 单元测试全覆盖）。
     *
     * <p>1. 解决的真实场景与 OEM 行为：
     *    部分应用/跨端框架（如 Flutter、WebView、风控白名单应用）只有在检测到系统无障碍套件
     *    （尤其是 Google 随选朗读 {@code SelectToSpeakService} / {@code TalkBackService} 或厂商自带
     *    带 {@code FEEDBACK_SPOKEN} 的系统读屏）时，才构建并暴露完整控件树。
     *    注意：部分国产 ROM（ColorOS / HyperOS / OriginOS）默认未预装 Google 无障碍套件，
     *    用户手动安装后可能不带 {@code FLAG_SYSTEM}，因此对已知官方套件包名同样放行。
     * <p>2. 前置假设与判断边界：
     *    - 非系统且非已知官方套件包名一律返回 {@code -1}（严禁把第三方自动化服务伪装出去）；
     *    - 管理器自身包名一律返回 {@code -1}；
     *    - 分值越高越优先：随选朗读(1000) &gt; Google TalkBack(900) &gt; 厂商随选朗读(880)
     *      &gt; 厂商语音读屏(800) &gt; 其他带语音反馈的系统服务(600+) &gt; 其他系统辅助工具(400) &gt; 系统兜底(200)。
     */
    static int scoreSpoofReaderCandidate(String pkg, String className, boolean isSystemApp,
            int feedbackType, boolean isAccessibilityTool) {
        if (pkg == null || pkg.isEmpty() || className == null || className.isEmpty()) {
            return -1;
        }
        if (AutoRepairEntry.MANAGER_PACKAGE.equals(pkg)) {
            return -1;
        }
        boolean knownOfficial = isKnownSystemReaderPackage(pkg);
        if (!isSystemApp && !knownOfficial) {
            return -1;
        }
        String lowerCls = className.toLowerCase(Locale.ROOT);
        boolean hasSpoken = (feedbackType & FEEDBACK_SPOKEN_BIT) != 0;
        if (PKG_GOOGLE_TALKBACK.equals(pkg)) {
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
        if (PKG_SAMSUNG_TALKBACK.equals(pkg)) {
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
        if (isAccessibilityTool) {
            return 400;
        }
        return isSystemApp ? 200 : -1;
    }

    /**
     * 判断伪装服务的 {@code feedbackType} 是否匹配调用方传入的 {@code feedbackType} 查询掩码。
     *
     * <p>边界保证：{@code FEEDBACK_ALL_MASK (-1)} 恒匹配；{@code 0} 恒不匹配；
     * 若目标服务未显式声明位掩码（0），按 {@link #FEEDBACK_SPOKEN_BIT} 兜底。
     */
    static boolean matchesFeedbackType(int serviceFeedbackType, int requestedFeedbackType) {
        if (requestedFeedbackType == 0) {
            return false;
        }
        if (requestedFeedbackType == FEEDBACK_ALL_MASK) {
            return true;
        }
        int effective = serviceFeedbackType != 0 ? serviceFeedbackType : FEEDBACK_SPOKEN_BIT;
        return (effective & requestedFeedbackType) != 0;
    }

    /**
     * 伪装系统读屏模式下修正 {@code AMS.addClient()} 的返回值。
     *
     * <p>1. 解决的真实场景与系统协议：{@code addClient()} 返回的 {@code long} 低 32 位为
     *    {@code stateFlags}，高 32 位为 {@code relevantEventTypes}。目标应用需要看到
     *    {@code STATE_FLAG_ACCESSIBILITY_ENABLED (0x1)} 且 {@code relevantEventTypes != 0} 才会
     *    激活无障碍事件与完整节点树；同时<b>严禁</b>开启 {@code STATE_FLAG_TOUCH_EXPLORATION_ENABLED (0x2)}，
     *    否则部分应用会切换为读屏双击/双指手势模式导致正常操作失效。
     * <p>2. 前置假设与判断边界：必须在 {@code chain.proceed()} 正常注册客户端之后调用，保留原
     *    {@code stateFlags} 与高 32 位掩码。
     * <p>3. 兜底补偿策略：若高 32 位事件掩码为 0，补齐 {@link #TYPES_ALL_MASK_UINT}，防止应用因
     *    无感兴趣事件而跳过无障碍树初始化。
     */
    static long ensureAccessibilityEnabledState(long rawAddClientResult) {
        long stateFlags = (rawAddClientResult & 0xFFFFFFFFL) | STATE_FLAG_ACCESSIBILITY_ENABLED;
        long eventTypes = (rawAddClientResult >>> 32) & 0xFFFFFFFFL;
        if (eventTypes == 0L) {
            eventTypes = TYPES_ALL_MASK_UINT;
        }
        return (eventTypes << 32) | stateFlags;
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
        Set<String> spoofed = ModuleConfigStore.getHideSpoofPackagesSet();
        b.putInt("spoof_count", spoofed == null ? 0 : spoofed.size());
        SpoofReaderTarget target = sCachedSpoofTarget;
        b.putString("spoof_target", target == null ? "" : target.componentName);
        b.putString("spoof_target_label", target == null ? "" : target.label);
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
     * 判断是否命中隐藏或伪装系统读屏拦截并执行 {@code Bundle} 改写（纯方法，便于单元测试直接校验）。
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
                blockedPackages, Collections.emptySet(), null,
                false, callerPackagesSupplier);
    }

    static boolean maskSettingsCallBundleIfMatched(
            TransportCallLayout layout,
            List<?> args,
            Object transportObj,
            Object proceedResult,
            Set<String> blockedPackages,
            boolean forceSelfTestMatch,
            java.util.function.Supplier<String[]> callerPackagesSupplier) {
        return maskSettingsCallBundleIfMatched(
                layout, args, transportObj, proceedResult,
                blockedPackages, Collections.emptySet(), null,
                forceSelfTestMatch, callerPackagesSupplier);
    }

    static boolean maskSettingsCallBundleIfMatched(
            TransportCallLayout layout,
            List<?> args,
            Object transportObj,
            Object proceedResult,
            Set<String> blockedPackages,
            Set<String> spoofPackages,
            String spoofComponent,
            boolean forceSelfTestMatch,
            java.util.function.Supplier<String[]> callerPackagesSupplier) {
        if (layout == null || args == null || !(proceedResult instanceof Bundle)) {
            return false;
        }
        boolean hasBlocked = blockedPackages != null && !blockedPackages.isEmpty();
        boolean hasSpoof = spoofPackages != null && !spoofPackages.isEmpty();
        if (!forceSelfTestMatch && !hasBlocked && !hasSpoof) {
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
        // 先用 O(1) 字符串比较过滤无关 Settings 键，避免对非无障碍键做任何 UID 查询
        if (!KEY_ENABLED_SERVICES.equals(key) && !KEY_ACCESSIBILITY_ENABLED.equals(key)) {
            return false;
        }
        final int mode;
        final String callerPkg;
        if (forceSelfTestMatch) {
            mode = MODE_HIDE;
            callerPkg = SELF_TEST_CALLER_TAG;
        } else {
            CallerMatch match = matchCallerAction(blockedPackages, spoofPackages, callerPackagesSupplier);
            if (match == null) {
                return false;
            }
            mode = match.mode;
            callerPkg = match.pkg;
        }
        String replacement = replacementValueForSecureKey(key, mode, spoofComponent);
        if (replacement == null) {
            return false;
        }
        Bundle bundle = (Bundle) proceedResult;
        bundle.putString(BUNDLE_VALUE_KEY, replacement);
        // 将 Settings 缓存代号置为 -1，阻止客户端进程内的 PropertyInvalidatedCache 复用旧值
        bundle.putInt(BUNDLE_GENERATION_INDEX_KEY, -1);
        String hookTag = mode == MODE_SPOOF_READER
                ? "GET_secure(" + key + ",spoof)"
                : "GET_secure(" + key + ")";
        recordHit(callerPkg, hookTag, forceSelfTestMatch);
        return true;
    }

    /** 匹配当前调用方是否属于完全隐藏名单（保留旧签名供单测兼容）。 */
    static String matchBlockedCaller(Set<String> blockedPackages,
            java.util.function.Supplier<String[]> callerPackagesSupplier) {
        CallerMatch match = matchCallerAction(blockedPackages, Collections.emptySet(),
                callerPackagesSupplier);
        return match != null && match.mode == MODE_HIDE ? match.pkg : null;
    }

    /**
     * 一次 UID 查询同时判定调用方命中“完全隐藏”还是“伪装系统读屏”。
     *
     * <p>边界策略：若同一应用同时出现在两份名单中，“完全隐藏”优先于“伪装系统读屏”。
     */
    static CallerMatch matchCallerAction(Set<String> hidePackages, Set<String> spoofPackages,
            java.util.function.Supplier<String[]> callerPackagesSupplier) {
        boolean hasHide = hidePackages != null && !hidePackages.isEmpty();
        boolean hasSpoof = spoofPackages != null && !spoofPackages.isEmpty();
        if ((!hasHide && !hasSpoof) || callerPackagesSupplier == null) {
            return null;
        }
        sQueries.incrementAndGet();
        String[] callerPackages = callerPackagesSupplier.get();
        if (callerPackages == null || callerPackages.length == 0) {
            return null;
        }
        if (hasHide) {
            for (String pkg : callerPackages) {
                if (pkg != null && hidePackages.contains(pkg)) {
                    return new CallerMatch(MODE_HIDE, pkg);
                }
            }
        }
        if (hasSpoof) {
            for (String pkg : callerPackages) {
                if (pkg != null && spoofPackages.contains(pkg)) {
                    return new CallerMatch(MODE_SPOOF_READER, pkg);
                }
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
        if (module == null || classLoader == null) {
            sMountIssues = module == null ? "module=null" : "classLoader=null";
            return;
        }
        List<String> mounted = new ArrayList<>();
        List<String> issues = new ArrayList<>();
        installAmsHideHooks(module, classLoader, mountedHookIds, mounted, issues);
        installTransportCallHooks(module, classLoader, mountedHookIds, mounted, issues);
        sMountedSummary = joinNames(mounted, ",");
        sMountIssues = joinNames(issues, "; ");
        EventLogBuffer.log("[防检测] 隐藏无障碍钩子挂载完成: "
                + (sMountedSummary.isEmpty() ? "无" : sMountedSummary)
                + (sMountIssues.isEmpty() ? "" : " | issues=" + sMountIssues));
    }

    private static void installAmsHideHooks(XposedModule module, ClassLoader classLoader,
            Set<String> mountedHookIds, List<String> mounted, List<String> issues) {
        final Class<?> amsClass;
        try {
            amsClass = classLoader.loadClass(AMS_CLASS);
        } catch (Throwable t) {
            issues.add("loadAms:" + formatShortThrowable(t));
            EventLogBuffer.log("[防检测] 加载 AccessibilityManagerService 失败: " + t);
            return;
        }

        // 1. addClient(IAccessibilityManagerClient, int userId)
        //    - 完全隐藏：直接返回 0L（阻断无障碍通道）；
        //    - 伪装系统读屏：放行原方法完成客户端注册，确保 STATE_FLAG_ACCESSIBILITY_ENABLED 置位且不开启触摸浏览。
        Method addClient = findAddClientMethod(amsClass);
        if (addClient != null) {
            try {
                module.hook(addClient)
                        .setId(HOOK_ID_ADD_CLIENT)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object thisObj = chain.getThisObject();
                            if (thisObj != null && sAmsInstance == null) {
                                sAmsInstance = thisObj;
                            }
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
                            Set<String> hideSet = getActiveBlockedPackages();
                            Set<String> spoofSet = getActiveSpoofPackages();
                            boolean guardActive = hideSet != null || spoofSet != null;
                            CallerMatch match = null;
                            if (guardActive) {
                                try {
                                    match = matchCallerAction(hideSet, spoofSet,
                                            AccessibilityHideGuard::resolveCallingPackages);
                                    if (match != null && match.mode == MODE_HIDE) {
                                        recordHit(match.pkg, "addClient", false);
                                        if (perf) {
                                            HookPerfStats.AMS_ADD_CLIENT.record(System.nanoTime() - t0, true);
                                        }
                                        return 0L;
                                    }
                                } catch (Throwable t) {
                                    logHookGuardFailure("addClient", t);
                                }
                            }
                            Object proceedResult = chain.proceed();
                            if (match != null && match.mode == MODE_SPOOF_READER
                                    && proceedResult instanceof Long) {
                                long adjusted = ensureAccessibilityEnabledState((Long) proceedResult);
                                recordHit(match.pkg, "addClient(spoof)", false);
                                if (perf) {
                                    HookPerfStats.AMS_ADD_CLIENT.record(System.nanoTime() - t0, true);
                                }
                                return adjusted;
                            }
                            if (perf) {
                                HookPerfStats.AMS_ADD_CLIENT.record(System.nanoTime() - t0, guardActive);
                            }
                            return proceedResult;
                        });
                mountedHookIds.add(HOOK_ID_ADD_CLIENT);
                mounted.add("addClient");
            } catch (Throwable t) {
                issues.add("hookAddClient:" + formatShortThrowable(t));
                EventLogBuffer.log("[防检测] 挂载 addClient 失败: " + t);
            }
        } else {
            issues.add("addClientNotFound(candidates="
                    + describeDeclaredMethods(amsClass, "addClient") + ")");
            EventLogBuffer.log("[防检测] 未找到 addClient 匹配重载");
        }

        // 2. getEnabledAccessibilityServiceList(int feedbackType, int userId)
        //    - 完全隐藏：返回空列表；
        //    - 伪装系统读屏：按 feedbackType 掩码返回本机真实已安装的系统读屏服务单元素列表。
        Method getEnabledList = findGetEnabledListMethod(amsClass);
        if (getEnabledList != null) {
            try {
                module.hook(getEnabledList)
                        .setId(HOOK_ID_ENABLED_LIST)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object thisObj = chain.getThisObject();
                            if (thisObj != null && sAmsInstance == null) {
                                sAmsInstance = thisObj;
                            }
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
                            Set<String> hideSet = getActiveBlockedPackages();
                            Set<String> spoofSet = getActiveSpoofPackages();
                            boolean guardActive = hideSet != null || spoofSet != null;
                            if (guardActive) {
                                try {
                                    CallerMatch match = matchCallerAction(hideSet, spoofSet,
                                            AccessibilityHideGuard::resolveCallingPackages);
                                    if (match != null) {
                                        if (match.mode == MODE_HIDE) {
                                            recordHit(match.pkg, "getEnabledList", false);
                                            if (perf) {
                                                HookPerfStats.AMS_GET_ENABLED_LIST.record(System.nanoTime() - t0, true);
                                            }
                                            return Collections.emptyList();
                                        }
                                        if (match.mode == MODE_SPOOF_READER) {
                                            List<?> args = chain.getArgs();
                                            int feedbackType = extractIntArg(args, 0, FEEDBACK_ALL_MASK);
                                            int userId = extractIntArg(args, 1, 0);
                                            SpoofReaderTarget target = resolveSpoofTarget(thisObj, userId);
                                            if (target != null && target.serviceInfo != null) {
                                                recordHit(match.pkg, "getEnabledList(spoof)", false);
                                                if (perf) {
                                                    HookPerfStats.AMS_GET_ENABLED_LIST.record(
                                                            System.nanoTime() - t0, true);
                                                }
                                                if (matchesFeedbackType(target.feedbackType, feedbackType)) {
                                                    ArrayList<Object> single = new ArrayList<>(1);
                                                    single.add(target.serviceInfo);
                                                    return single;
                                                }
                                                return new ArrayList<>(0);
                                            }
                                            logSpoofTargetUnavailable(match.pkg);
                                        }
                                    }
                                } catch (Throwable t) {
                                    logHookGuardFailure("getEnabledList", t);
                                }
                            }
                            if (perf) {
                                HookPerfStats.AMS_GET_ENABLED_LIST.record(System.nanoTime() - t0, guardActive);
                            }
                            return chain.proceed();
                        });
                mountedHookIds.add(HOOK_ID_ENABLED_LIST);
                mounted.add("getEnabledList");
            } catch (Throwable t) {
                issues.add("hookGetEnabledList:" + formatShortThrowable(t));
                EventLogBuffer.log("[防检测] 挂载 getEnabledAccessibilityServiceList 失败: " + t);
            }
        } else {
            issues.add("getEnabledListNotFound(candidates="
                    + describeDeclaredMethods(amsClass, "getEnabledAccessibilityServiceList") + ")");
            EventLogBuffer.log("[防检测] 未找到 getEnabledAccessibilityServiceList 匹配重载");
        }
    }

    private static void installTransportCallHooks(XposedModule module, ClassLoader classLoader,
            Set<String> mountedHookIds, List<String> mounted, List<String> issues) {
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
                            Set<String> spoofed = selfTest ? null : getActiveSpoofPackages();
                            if ((!selfTest && blocked == null && spoofed == null) || !(result instanceof Bundle)) {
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
                                // Transport.call 热路径只读纯内存 volatile 伪装缓存，严禁跨服务调用 AMS/PM
                                SpoofReaderTarget cachedSpoof = spoofed == null ? null : sCachedSpoofTarget;
                                String spoofComponent = cachedSpoof == null ? null : cachedSpoof.componentName;
                                matched = maskSettingsCallBundleIfMatched(
                                        layout,
                                        chain.getArgs(),
                                        chain.getThisObject(),
                                        result,
                                        blocked,
                                        spoofed,
                                        spoofComponent,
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

    /** 读取当前生效的“伪装系统读屏”目标集合；未启用、缓存未预热或名单为空时返回 null 供热路径 O(1) 短路。 */
    static Set<String> getActiveSpoofPackages() {
        if (!ModuleConfigStore.isHideEnabled() || !ModuleConfigStore.isModuleEnabledCached()) {
            return null;
        }
        Set<String> spoofed = ModuleConfigStore.getHideSpoofPackagesSet();
        return (spoofed == null || spoofed.isEmpty()) ? null : spoofed;
    }

    /**
     * 后台线程预热/刷新“伪装系统读屏”目标缓存（供 {@code sHandler} 在开机预热、配置同步、
     * {@code hide_stats} 查询时调用，不阻塞 Binder 热路径）。
     */
    static void refreshSpoofTargetIfNeeded(boolean forceRefresh) {
        SpoofReaderTarget cached = sCachedSpoofTarget;
        long now = safeElapsedRealtime();
        if (!forceRefresh && cached != null && now - cached.cachedAtElapsedMs < SPOOF_TARGET_CACHE_TTL_MS) {
            return;
        }
        resolveSpoofTarget(sAmsInstance, 0);
    }

    static String getCachedSpoofTargetComponent() {
        SpoofReaderTarget target = sCachedSpoofTarget;
        return target == null ? "" : target.componentName;
    }

    static String getCachedSpoofTargetLabel() {
        SpoofReaderTarget target = sCachedSpoofTarget;
        return target == null ? "" : target.label;
    }

    /**
     * 解析并缓存本机已安装的最佳系统读屏目标（60s TTL + 重入哨兵 + 副用户回退主用户）。
     *
     * <p>1. 解决的真实场景与 OEM 行为：
     *    国产系统应用双开（userId=999）或工作资料（userId=10）中的应用调用
     *    {@code getEnabledAccessibilityServiceList(feedbackType, userId)} 时，Google 无障碍套件
     *    （随选朗读 / TalkBack）通常仅安装在主空间（userId=0）。若直接用分身 {@code userId} 刷新
     *    全局缓存，可能查到空列表冲空缓存，或仅命中低分系统杂项覆盖主空间随选朗读。
     * <p>2. 前置假设与判断边界：
     *    严禁在 {@code Transport.call} 钩子线程中调用本方法；仅允许在 {@code sHandler} 或
     *    {@code getEnabledAccessibilityServiceList} 锁外拦截器中调用。
     * <p>3. 兜底补偿策略：
     *    当 {@code userId != 0} 且当前空间查不到结果或未命中高优读屏套件（score &lt; 900）时，
     *    由 {@link #selectSpoofTargetWithPrimaryUserFallback} 自动回退查询主用户 {@code userId=0}
     *    并取更高分候选，确保双开微信等分身应用稳定复用主空间已安装的随选朗读。
     */
    private static SpoofReaderTarget resolveSpoofTarget(Object amsObj, int userId) {
        long now = safeElapsedRealtime();
        SpoofReaderTarget cached = sCachedSpoofTarget;
        if (cached != null && now - cached.cachedAtElapsedMs < SPOOF_TARGET_CACHE_TTL_MS) {
            return cached;
        }
        if (Boolean.TRUE.equals(sSpoofResolveReentryGuard.get())) {
            return cached;
        }
        sSpoofResolveReentryGuard.set(Boolean.TRUE);
        try {
            SpoofReaderTarget picked = selectSpoofTargetWithPrimaryUserFallback(
                    userId,
                    uid -> selectBestSpoofReaderTarget(
                            queryInstalledAccessibilityServices(amsObj, uid), now));
            if (picked != null) {
                sCachedSpoofTarget = picked;
                return picked;
            }
            // 本机主/副空间均未安装任何可用系统无障碍服务时清空过期缓存，避免继续返回已卸载服务
            sCachedSpoofTarget = null;
            return null;
        } catch (Throwable t) {
            logHookGuardFailure("resolveSpoofTarget", t);
            return cached;
        } finally {
            sSpoofResolveReentryGuard.remove();
        }
    }

    /**
     * 副用户/双开空间查询系统读屏时的主用户（{@code userId=0}）回退择优纯逻辑。
     *
     * <p>规则：
     * <ul>
     *   <li>{@code userId == 0}：仅查主用户一次；</li>
     *   <li>{@code userId != 0} 且当前用户已命中高优读屏（score &gt;= 900，即随选朗读/TalkBack）：直接返回；</li>
     *   <li>否则回退查询 {@code userId = 0}，返回分值更高的候选（防止分身空列表或低分杂项冲掉主空间随选朗读）。</li>
     * </ul>
     */
    static SpoofReaderTarget selectSpoofTargetWithPrimaryUserFallback(
            int userId, java.util.function.IntFunction<SpoofReaderTarget> resolver) {
        if (resolver == null) {
            return null;
        }
        SpoofReaderTarget primary = resolver.apply(userId);
        if (userId == 0 || (primary != null && primary.score >= 900)) {
            return primary;
        }
        SpoofReaderTarget userZero = resolver.apply(0);
        if (userZero != null && (primary == null || userZero.score > primary.score)) {
            return userZero;
        }
        return primary;
    }

    private static List<?> queryInstalledAccessibilityServices(Object amsObj, int userId) {
        if (amsObj != null) {
            Method method = findGetInstalledListMethod(amsObj.getClass());
            if (method != null) {
                long token = Binder.clearCallingIdentity();
                try {
                    Object res = method.getParameterTypes().length == 1
                            ? method.invoke(amsObj, userId)
                            : method.invoke(amsObj);
                    if (res instanceof List) {
                        return (List<?>) res;
                    }
                } catch (Throwable t) {
                    logHookGuardFailure("getInstalledList(AMS)", t);
                } finally {
                    Binder.restoreCallingIdentity(token);
                }
            }
        }
        Context ctx = ModuleConfigStore.getContextOrSystem();
        if (ctx != null) {
            long token = Binder.clearCallingIdentity();
            try {
                AccessibilityManager am =
                        (AccessibilityManager) ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
                if (am != null) {
                    return am.getInstalledAccessibilityServiceList();
                }
            } catch (Throwable t) {
                logHookGuardFailure("getInstalledList(AM)", t);
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }
        return Collections.emptyList();
    }

    private static Method findGetInstalledListMethod(Class<?> amsClass) {
        if (sGetInstalledListChecked && sGetInstalledListMethod != null) {
            return sGetInstalledListMethod;
        }
        Method fallback = null;
        for (Method m : amsClass.getDeclaredMethods()) {
            if (!"getInstalledAccessibilityServiceList".equals(m.getName())) {
                continue;
            }
            if (!List.class.isAssignableFrom(m.getReturnType())) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 1 && isIntType(params[0])) {
                m.setAccessible(true);
                sGetInstalledListMethod = m;
                sGetInstalledListChecked = true;
                return m;
            }
            if (fallback == null && params.length == 0) {
                m.setAccessible(true);
                fallback = m;
            }
        }
        sGetInstalledListMethod = fallback;
        sGetInstalledListChecked = true;
        return fallback;
    }

    private static SpoofReaderTarget selectBestSpoofReaderTarget(List<?> installed, long nowMs) {
        if (installed == null || installed.isEmpty()) {
            return null;
        }
        Context ctx = ModuleConfigStore.getContextOrSystem();
        PackageManager pm = ctx != null ? ctx.getPackageManager() : null;
        AccessibilityServiceInfo bestInfo = null;
        String bestComponent = null;
        String bestLabel = "";
        int bestScore = -1;
        int bestFeedback = FEEDBACK_SPOKEN_BIT;

        for (Object item : installed) {
            if (!(item instanceof AccessibilityServiceInfo)) {
                continue;
            }
            AccessibilityServiceInfo info = (AccessibilityServiceInfo) item;
            ResolveInfo ri = info.getResolveInfo();
            ServiceInfo si = ri != null ? ri.serviceInfo : null;
            if (si == null || si.packageName == null || si.name == null) {
                continue;
            }
            boolean isSystemApp = si.applicationInfo != null
                    && ((si.applicationInfo.flags & (ApplicationInfo.FLAG_SYSTEM
                            | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0);
            boolean isTool = safeIsAccessibilityTool(info);
            int score = scoreSpoofReaderCandidate(
                    si.packageName, si.name, isSystemApp, info.feedbackType, isTool);
            if (score > bestScore) {
                bestScore = score;
                bestInfo = info;
                bestComponent = new ComponentName(si.packageName, si.name).flattenToString();
                bestFeedback = info.feedbackType != 0 ? info.feedbackType : FEEDBACK_SPOKEN_BIT;
                bestLabel = safeLoadServiceLabel(ri, pm, si.name);
            }
        }
        if (bestInfo == null || bestComponent == null) {
            return null;
        }
        return new SpoofReaderTarget(bestInfo, bestComponent, bestLabel, bestFeedback, bestScore, nowMs);
    }

    private static boolean safeIsAccessibilityTool(AccessibilityServiceInfo info) {
        if (info == null) {
            return false;
        }
        try {
            Method m = info.getClass().getMethod("isAccessibilityTool");
            Object val = m.invoke(info);
            return Boolean.TRUE.equals(val);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String safeLoadServiceLabel(ResolveInfo ri, PackageManager pm, String className) {
        if (ri != null && pm != null) {
            try {
                CharSequence cs = ri.loadLabel(pm);
                if (cs != null && cs.length() > 0) {
                    return cs.toString().trim();
                }
            } catch (Throwable ignored) {
            }
        }
        if (className == null) {
            return "";
        }
        int dot = className.lastIndexOf('.');
        return dot >= 0 && dot + 1 < className.length() ? className.substring(dot + 1) : className;
    }

    private static int extractIntArg(List<?> args, int index, int defaultValue) {
        if (args == null || index < 0 || index >= args.size()) {
            return defaultValue;
        }
        Object val = args.get(index);
        return val instanceof Integer ? (Integer) val : defaultValue;
    }

    private static void logSpoofTargetUnavailable(String pkg) {
        long now = safeElapsedRealtime();
        String key = "spoof_missing:" + pkg;
        Long last = sLastHitLogAt.get(key);
        if (last != null && now - last < HIT_LOG_THROTTLE_MS) {
            return;
        }
        if (sLastHitLogAt.size() > 128) {
            sLastHitLogAt.clear();
        }
        sLastHitLogAt.put(key, now);
        EventLogBuffer.log("[防检测] " + pkg + " 命中伪装系统读屏名单，但本机未找到可用系统无障碍套件（已按原值放行）");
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
        Set<String> spoofed = ModuleConfigStore.getHideSpoofPackagesSet();
        int spoofCount = spoofed == null ? 0 : spoofed.size();
        SpoofReaderTarget target = sCachedSpoofTarget;
        boolean pmBound = sPackageManager != null && sGetPackagesForUidMethod != null;
        StringBuilder sb = new StringBuilder();
        sb.append("enabled=").append(ModuleConfigStore.isHideEnabled())
                .append(" blockedCount=").append(count)
                .append(" spoofCount=").append(spoofCount)
                .append(" spoofTarget=").append(target == null ? "<none>" : target.componentName)
                .append(" queries=").append(sQueries.get())
                .append(" hits=").append(sHits.get())
                .append(" pmBound=").append(pmBound)
                .append(" hooks=").append(sMountedSummary.isEmpty() ? "未挂载" : sMountedSummary);
        if (!sMountIssues.isEmpty()) {
            sb.append(" mountIssues={").append(sMountIssues).append('}');
        }
        if (!sLastErrorSummary.isEmpty()) {
            sb.append(" lastError={").append(sLastErrorSummary).append('}');
        }
        if (!sLastSelfTestStopState.isEmpty()) {
            sb.append(" lastSelfTest=").append(sLastSelfTestStopState);
            if (!sLastSelfTestTraceSummary.isEmpty()) {
                sb.append('(').append(sLastSelfTestTraceSummary).append(')');
            }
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
        sLastErrorSummary = "";
        sPackageManager = null;
        sGetPackagesForUidMethod = null;
        sPackageManagerChecked = false;
        sTransportOuterField = null;
        sTransportOuterFieldChecked = false;
        sCachedSpoofTarget = null;
        sAmsInstance = null;
        sGetInstalledListMethod = null;
        sGetInstalledListChecked = false;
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

    static void setDiagnosticErrorsForTesting(String mountIssues, String lastError) {
        sMountIssues = mountIssues == null ? "" : mountIssues;
        sLastErrorSummary = lastError == null ? "" : lastError;
    }

    static void resetForTesting() {
        clearForHotReload();
        sQueries.set(0L);
        sHits.set(0L);
        sLastHitSummary = "";
    }
}
