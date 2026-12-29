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

import java.lang.reflect.Executable;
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

    /** 调用方匹配到的防检测策略：放行 / 隐藏全部服务 / 仅显示指定服务。 */
    static final int MODE_NONE = 0;
    static final int MODE_HIDE = 1;
    static final int MODE_SPOOF_READER = 2;

    /** 仅显示指定服务模式下的服务选择来源：自动推荐 / 手动多选。 */
    static final String VISIBLE_MODE_AUTO = "auto";
    static final String VISIBLE_MODE_MANUAL = "manual";

    /** 临时自检模式：未激活 / 验证隐藏全部服务 / 验证仅显示指定服务。 */
    static final int SELF_TEST_MODE_NONE = 0;
    static final int SELF_TEST_MODE_HIDE = 1;
    static final int SELF_TEST_MODE_VISIBLE = 2;

    /** AccessibilityManager.STATE_FLAG_ACCESSIBILITY_ENABLED (AOSP IntPair.first 高 32 位 bit 0)。 */
    static final long STATE_FLAG_ACCESSIBILITY_ENABLED = 1L;
    /** AccessibilityManager.STATE_FLAG_TOUCH_EXPLORATION_ENABLED (AOSP IntPair.first 高 32 位 bit 1，严禁凭空置位)。 */
    static final long STATE_FLAG_TOUCH_EXPLORATION_ENABLED = 2L;
    /** AccessibilityEvent.TYPES_ALL_MASK (AOSP IntPair.second 低 32 位全 1)。 */
    static final long TYPES_ALL_MASK_UINT = 0xFFFFFFFFL;
    /** AccessibilityServiceInfo.FEEDBACK_SPOKEN。 */
    static final int FEEDBACK_SPOKEN_BIT = 1;
    /** AccessibilityServiceInfo.FEEDBACK_ALL_MASK。 */
    static final int FEEDBACK_ALL_MASK = -1;
    /** 推荐系统服务分级阈值（>=500 纳入推荐列表）。 */
    static final int RECOMMENDED_SCORE_THRESHOLD = 500;
    /** 不可变可见服务快照缓存有效期（60s）：兼顾套件装卸更新与热路径零 IPC。 */
    static final long SPOOF_TARGET_CACHE_TTL_MS = 60_000L;
    /** 副标题推荐服务展示上限。 */
    static final int MAX_RECOMMENDED_LABELS = 3;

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
    private static volatile int sSelfTestMode = SELF_TEST_MODE_NONE;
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
     * 按用户隔离的不可变“仅显示指定服务”快照缓存（主空间快照同步发布至 volatile 字段供热路径零锁读取）。
     *
     * <p>1. 解决的真实场景与 OEM 行为：
     *    - 微信等应用不仅认可 Google 随选朗读 / TalkBack，还可能放行 ColorOS 小布助手、AI 助手、系统拖拽等
     *      厂商系统无障碍服务；用户可通过“自动选择”或“手动多选”控制对目标应用可见的服务集合；
     *    - 国产系统双开（userId=999）与主空间（userId=0）已安装服务可能不同，按 userId 分桶缓存并支持
     *      回退主空间补全，避免双开冲空主空间快照。
     * <p>2. 前置假设与判断边界：
     *    {@code Transport.call} 热路径严禁同步调用 AMS/PM（避免与 {@code AMS.mLock} 交叉死锁），
     *    只读本不可变快照；刷新由后台 {@code sHandler} 线程预热或在 {@code getEnabledAccessibilityServiceList}
     *    锁外拦截期按 60s TTL 懒刷新。
     * <p>3. 兜底补偿策略（P0 安全防泄露）：
     *    若受保护应用命中“仅显示指定服务”，但当前快照为空或有效服务集合为空（如手动勾选服务全部卸载/冻结），
     *    三条路径（{@code addClient} / {@code getEnabledAccessibilityServiceList} / {@code Settings.Secure}）
     *    <b>统一降级为隐藏全部服务</b>，绝不放行真实列表把第三方无障碍暴露给目标应用。
     */
    private static final ConcurrentHashMap<Integer, VisibleServiceSnapshot> sVisibleSnapshotsByUser =
            new ConcurrentHashMap<>();
    private static volatile VisibleServiceSnapshot sPrimaryVisibleSnapshot;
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

    /** 单个已解析生效的可见服务条目（不可变）。 */
    static final class SpoofReaderTarget {
        final Object serviceInfo;
        final String componentName;
        final String label;
        final int feedbackType;
        final int score;
        final boolean isSystemApp;
        final long cachedAtElapsedMs;

        SpoofReaderTarget(Object serviceInfo, String componentName, String label,
                int feedbackType, int score, long cachedAtElapsedMs) {
            this(serviceInfo, componentName, label, feedbackType, score, score >= 0, cachedAtElapsedMs);
        }

        SpoofReaderTarget(Object serviceInfo, String componentName, String label,
                int feedbackType, int score, boolean isSystemApp, long cachedAtElapsedMs) {
            this.serviceInfo = serviceInfo;
            this.componentName = componentName;
            this.label = label;
            this.feedbackType = feedbackType;
            this.score = score;
            this.isSystemApp = isSystemApp;
            this.cachedAtElapsedMs = cachedAtElapsedMs;
        }
    }

    /** 按用户构建并整体原子发布的“向应用显示的服务”不可变快照。 */
    static final class VisibleServiceSnapshot {
        final String mode;
        final List<SpoofReaderTarget> resolvedServices;
        final String secureServicesValue;
        final List<String> resolvedLabels;
        final List<String> recommendedLabels;
        final int configuredManualCount;
        final int missingManualCount;
        final int combinedFeedbackMask;
        final long cachedAtElapsedMs;

        VisibleServiceSnapshot(
                String mode,
                List<SpoofReaderTarget> resolvedServices,
                List<String> recommendedLabels,
                int configuredManualCount,
                int missingManualCount,
                long cachedAtElapsedMs) {
            this.mode = VISIBLE_MODE_MANUAL.equals(mode) ? VISIBLE_MODE_MANUAL : VISIBLE_MODE_AUTO;
            List<SpoofReaderTarget> safeServices = resolvedServices == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(resolvedServices));
            this.resolvedServices = safeServices;
            StringBuilder compSb = new StringBuilder();
            List<String> labels = new ArrayList<>(safeServices.size());
            int mask = 0;
            for (SpoofReaderTarget item : safeServices) {
                if (item == null || item.componentName == null || item.componentName.isEmpty()) {
                    continue;
                }
                if (compSb.length() > 0) {
                    compSb.append(':');
                }
                compSb.append(item.componentName);
                labels.add(item.label != null && !item.label.isEmpty() ? item.label : item.componentName);
                mask |= item.feedbackType;
            }
            this.secureServicesValue = compSb.toString();
            this.resolvedLabels = Collections.unmodifiableList(labels);
            this.recommendedLabels = recommendedLabels == null
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(recommendedLabels));
            this.configuredManualCount = Math.max(0, configuredManualCount);
            this.missingManualCount = Math.max(0, missingManualCount);
            this.combinedFeedbackMask = mask;
            this.cachedAtElapsedMs = cachedAtElapsedMs;
        }

        boolean hasEffectiveServices() {
            return !resolvedServices.isEmpty() && !secureServicesValue.isEmpty();
        }
    }

    /** {@code sync_hide} / {@code sync_hide_v2} 广播载荷解析结果。 */
    static final class SyncHidePayload {
        final String enable;
        final String hidePackages;
        final String spoofPackages;
        final String visibleMode;
        final String visibleServices;

        SyncHidePayload(String enable, String hidePackages, String spoofPackages) {
            this(enable, hidePackages, spoofPackages, VISIBLE_MODE_AUTO, "");
        }

        SyncHidePayload(String enable, String hidePackages, String spoofPackages,
                String visibleMode, String visibleServices) {
            this.enable = enable;
            this.hidePackages = hidePackages;
            this.spoofPackages = spoofPackages;
            this.visibleMode = normalizeVisibleMode(visibleMode);
            this.visibleServices = visibleServices == null ? "" : visibleServices;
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

    /** 规范化可见服务模式：仅明确为 {@code "manual"} 时启用手动多选，其余一律归为 {@code "auto"}。 */
    static String normalizeVisibleMode(String raw) {
        return VISIBLE_MODE_MANUAL.equals(raw) ? VISIBLE_MODE_MANUAL : VISIBLE_MODE_AUTO;
    }

    /**
     * 解析冒号分隔的可见服务组件集合（兼容短类名 {@code pkg/.Cls} 与完整类名 {@code pkg/pkg.Cls}），
     * 统一展开为规范完整组件名，去重保序。
     */
    static Set<String> parseServiceComponentSet(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return Collections.emptySet();
        }
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String token : raw.split("[:;,\\s]+")) {
            ComponentKey key = ComponentKey.parse(token);
            if (key != null) {
                set.add(key.flatten());
            }
        }
        return set.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(set);
    }

    /** 将可见服务组件集合规范化为完整组件名排序去重后的冒号分隔字符串。 */
    static String normalizeServiceComponentList(java.util.Collection<String> rawComponents) {
        if (rawComponents == null || rawComponents.isEmpty()) {
            return "";
        }
        TreeSet<String> sorted = new TreeSet<>();
        for (String raw : rawComponents) {
            ComponentKey key = ComponentKey.parse(raw);
            if (key != null) {
                sorted.add(key.flatten());
            }
        }
        if (sorted.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String item : sorted) {
            if (sb.length() > 0) {
                sb.append(':');
            }
            sb.append(item);
        }
        return sb.toString();
    }

    /**
     * 按防检测策略计算 {@code Settings.Secure} 键的伪装值。
     *
     * <p>1. 解决场景：
     *    - 隐藏全部服务（{@link #MODE_HIDE}）：返回“未开启（0 / 空串）”；
     *    - 仅显示指定服务（{@link #MODE_SPOOF_READER}）：有有效服务时返回“已开启（1 / 冒号分隔完整组件名）”。
     * <p>2. 兜底策略（P0 安全防泄露）：
     *    命中 {@link #MODE_SPOOF_READER} 但有效服务为空（如手动勾选服务全部卸载/冻结）时，
     *    <b>严禁</b>返回 {@code null} 放行原始真实列表，而是统一降级为隐藏全部服务（{@code "0"} / {@code ""}），
     *    防止受保护应用借失效瞬间窥探真实第三方无障碍服务。
     */
    static String replacementValueForSecureKey(String key, int mode, String spoofComponent) {
        if (!KEY_ENABLED_SERVICES.equals(key) && !KEY_ACCESSIBILITY_ENABLED.equals(key)) {
            return null;
        }
        if (mode == MODE_HIDE) {
            return KEY_ENABLED_SERVICES.equals(key) ? "" : "0";
        }
        if (mode == MODE_SPOOF_READER) {
            if (spoofComponent == null || spoofComponent.isEmpty()) {
                return KEY_ENABLED_SERVICES.equals(key) ? "" : "0";
            }
            return KEY_ENABLED_SERVICES.equals(key) ? spoofComponent : "1";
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

    /** 热路径统一快判：任一名单（隐藏全部服务或仅显示指定服务）非空时激活。 */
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
     * 解析旧版 {@code sync_hide} 广播载荷（兼容 2 段 {@code enable|hide} 与 3 段
     * {@code enable|hide|spoof}），保留既有可见服务选择不变，并对两应用名单执行“隐藏全部服务优先”互斥去重。
     */
    static SyncHidePayload parseSyncHidePayload(String payload, String fallbackSpoofPackages) {
        return parseSyncHidePayload(payload, fallbackSpoofPackages, VISIBLE_MODE_AUTO, "");
    }

    static SyncHidePayload parseSyncHidePayload(String payload, String fallbackSpoofPackages,
            String fallbackVisibleMode, String fallbackVisibleServices) {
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
        spoofSet.removeAll(hideSet);
        return new SyncHidePayload(
                normEnable,
                normalizePackageList(hideSet),
                normalizePackageList(spoofSet),
                normalizeVisibleMode(fallbackVisibleMode),
                normalizeServiceComponentList(parseServiceComponentSet(fallbackVisibleServices)));
    }

    /**
     * 解析新版 {@code sync_hide_v2} 广播载荷：
     * {@code <enable>|<hidePackages>|<spoofPackages>|<visibleMode>|<visibleServices>}。
     *
     * <p>边界保证：独立协议命令避免老版本探针误吞第 4/5 段；两份应用名单自动按“隐藏全部服务优先”互斥，
     * 可见服务列表统一规范化为完整组件名并排序去重。
     */
    static SyncHidePayload parseSyncHideV2Payload(String payload) {
        String raw = payload == null ? "" : payload;
        String[] parts = raw.split("\\|", -1);
        String normEnable = parts.length > 0 && "1".equals(parts[0]) ? "1" : "0";
        String hideRaw = parts.length > 1 ? parts[1] : "";
        String spoofRaw = parts.length > 2 ? parts[2] : "";
        String modeRaw = parts.length > 3 ? parts[3] : VISIBLE_MODE_AUTO;
        String servicesRaw = parts.length > 4 ? parts[4] : "";

        Set<String> hideSet = parsePackageSet(hideRaw);
        Set<String> spoofSet = new LinkedHashSet<>(parsePackageSet(spoofRaw));
        spoofSet.removeAll(hideSet);
        return new SyncHidePayload(
                normEnable,
                normalizePackageList(hideSet),
                normalizePackageList(spoofSet),
                normalizeVisibleMode(modeRaw),
                normalizeServiceComponentList(parseServiceComponentSet(servicesRaw)));
    }

    /** 判断包名是否为广泛被应用层白名单信任的官方系统无障碍读屏套件。 */
    static boolean isKnownSystemReaderPackage(String pkg) {
        return PKG_GOOGLE_TALKBACK.equals(pkg) || PKG_SAMSUNG_TALKBACK.equals(pkg);
    }

    /** 判断是否为常见的厂商系统智能助手/识屏/拖拽等常用系统服务（纳入推荐分组）。 */
    static boolean isKnownOemSystemAssistService(String pkg, String className) {
        String p = pkg == null ? "" : pkg.toLowerCase(Locale.ROOT);
        String c = className == null ? "" : className.toLowerCase(Locale.ROOT);
        return p.contains("breeno")
                || p.contains("heytap.speechassist")
                || p.contains("coloros.ocr")
                || p.contains("coloros.directservice")
                || p.contains("oplus.ai")
                || p.contains("oplus.directservice")
                || p.contains("oplus.smartsidebar")
                || p.contains("miui.voiceassist")
                || p.contains("xiaomi.aiasst")
                || p.contains("vivo.agent")
                || p.contains("huawei.vassistant")
                || p.contains("hihonor.vassistant")
                || c.contains("breeno")
                || c.contains("speechassist")
                || c.contains("voiceassist")
                || c.contains("directservice")
                || c.contains("drag");
    }

    /**
     * 对候选无障碍服务进行“推荐系统服务”选优打分（纯逻辑，供 JVM 单元测试全覆盖）。
     *
     * <p>1. 解决的真实场景与 OEM 行为：
     *    微信等应用既认可系统读屏套件（Google 随选朗读 / TalkBack / 厂商语音读屏），
     *    部分 ROM 上也会放行 ColorOS 小布助手、AI 助手、系统拖拽等厂商系统辅助服务。
     *    注意：部分国产 ROM 默认未预装 Google 无障碍套件，用户手动安装后可能不带 {@code FLAG_SYSTEM}，
     *    因此对已知官方套件包名同样放行。
     * <p>2. 前置假设与判断边界：
     *    - 非系统且非已知官方套件包名一律返回 {@code -1}（绝不参与自动推荐，仅允许用户在手动选择折叠区自选）；
     *    - 管理器自身包名一律返回 {@code -1}；
     *    - 分值分层：随选朗读(1000) &gt; Google TalkBack(900) &gt; 厂商随选朗读(880)
     *      &gt; 三星读屏(850) &gt; 厂商语音读屏(800) &gt; 带语音反馈系统服务(600+)
     *      &gt; 厂商常用系统助手/拖拽(520) &gt; 其他系统辅助工具(400) &gt; 系统兜底(200)。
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
        if (isSystemApp && isKnownOemSystemAssistService(pkg, className)) {
            return 520;
        }
        if (isAccessibilityTool) {
            return 400;
        }
        return isSystemApp ? 200 : -1;
    }

    /**
     * 判断候选服务的 {@code feedbackType} 是否匹配调用方传入的 {@code feedbackType} 查询掩码。
     *
     * <p>边界保证（遵循 Android 原生位掩码语义）：
     * <ul>
     *   <li>{@code requestedFeedbackType == 0} 恒返回 {@code false}；</li>
     *   <li>{@code requestedFeedbackType == FEEDBACK_ALL_MASK (-1)} 或服务自身声明
     *       {@code FEEDBACK_ALL_MASK (-1)} 时匹配任意非零查询；</li>
     *   <li>其余情况按位与 {@code (serviceFeedbackType & requestedFeedbackType) != 0} 精确过滤，
     *       绝不把非读屏服务或未声明类型强行伪造成 {@code FEEDBACK_SPOKEN}。</li>
     * </ul>
     */
    static boolean matchesFeedbackType(int serviceFeedbackType, int requestedFeedbackType) {
        if (requestedFeedbackType == 0) {
            return false;
        }
        if (requestedFeedbackType == FEEDBACK_ALL_MASK || serviceFeedbackType == FEEDBACK_ALL_MASK) {
            return true;
        }
        return (serviceFeedbackType & requestedFeedbackType) != 0;
    }

    /**
     * 仅显示指定服务模式下修正 {@code AMS.addClient()} 的返回值（修复 AOSP {@code IntPair} 高低 32 位）。
     *
     * <p>1. 解决的真实场景与 AOSP 协议（P0 回归修复）：
     *    AOSP {@code AccessibilityManagerService.addClient()} 使用 {@code IntPair.of(stateFlags, relevantEventTypes)}
     *    打包 64 位返回值：<b>高 32 位为 {@code stateFlags}</b>，<b>低 32 位为 {@code relevantEventTypes}</b>。
     *    此前将高低位写反会导致原始返回 {@code 0L} 时高 32 位全 1（误开 {@code TOUCH_EXPLORATION} 等所有状态位）
     *    且低 32 位事件掩码缩为 {@code 1}。
     * <p>2. 前置假设与判断边界：
     *    必须在 {@code chain.proceed()} 正常注册客户端之后调用，保留高 32 位原有其他标志与低 32 位真实事件掩码；
     *    仅确保高 32 位 {@code STATE_FLAG_ACCESSIBILITY_ENABLED (0x1)} 置位，<b>严禁</b>凭空置位
     *    {@code STATE_FLAG_TOUCH_EXPLORATION_ENABLED (0x2)}。
     * <p>3. 兜底补偿策略：
     *    仅当低 32 位事件掩码为 0 时补齐 {@link #TYPES_ALL_MASK_UINT}，确保目标应用初始化页面无障碍信息。
     */
    static long ensureAccessibilityEnabledState(long rawAddClientResult) {
        long stateFlags = ((rawAddClientResult >>> 32) & 0xFFFFFFFFL) | STATE_FLAG_ACCESSIBILITY_ENABLED;
        long eventTypes = rawAddClientResult & 0xFFFFFFFFL;
        if (eventTypes == 0L) {
            eventTypes = TYPES_ALL_MASK_UINT;
        }
        return (stateFlags << 32) | eventTypes;
    }

    /** 开启针对指定自检子进程 PID 的限时防检测模式（默认验证“隐藏全部服务”）。 */
    static void startSelfTest(int pid) {
        startSelfTest(pid, SELF_TEST_MODE_HIDE);
    }

    static void startSelfTest(int pid, int mode) {
        startSelfTestAt(pid, mode, safeElapsedRealtime());
    }

    static void startSelfTestAt(int pid, long nowElapsedMs) {
        startSelfTestAt(pid, SELF_TEST_MODE_HIDE, nowElapsedMs);
    }

    static void startSelfTestAt(int pid, int mode, long nowElapsedMs) {
        if (pid <= 0) {
            return;
        }
        int normMode = mode == SELF_TEST_MODE_VISIBLE ? SELF_TEST_MODE_VISIBLE : SELF_TEST_MODE_HIDE;
        sSelfTestPointHits.clear();
        sSelfTestTransportSeen.set(0L);
        sSelfTestTraceNotes.clear();
        sLastSelfTestStopState = "";
        sLastSelfTestTraceSummary = "";
        sSelfTestExpireAtMs = nowElapsedMs + SELF_TEST_TTL_MS;
        sSelfTestMode = normMode;
        sSelfTestPid = pid;
        EventLogBuffer.log("[防检测] 已启动临时自检 pid=" + pid
                + " mode=" + (normMode == SELF_TEST_MODE_VISIBLE ? "visible" : "hide"));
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
            sSelfTestMode = SELF_TEST_MODE_NONE;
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
        return getSelfTestModeForPid(callingPid, nowElapsedMs) != SELF_TEST_MODE_NONE;
    }

    /** 返回给定 callingPid 的限时自检模式（未命中或已过期返回 {@link #SELF_TEST_MODE_NONE}）。 */
    static int getSelfTestModeForPid(int callingPid, long nowElapsedMs) {
        int targetPid = sSelfTestPid;
        if (targetPid <= 0 || callingPid != targetPid) {
            return SELF_TEST_MODE_NONE;
        }
        if (nowElapsedMs >= sSelfTestExpireAtMs) {
            sSelfTestPid = -1;
            sSelfTestMode = SELF_TEST_MODE_NONE;
            sSelfTestExpireAtMs = 0L;
            return SELF_TEST_MODE_NONE;
        }
        int mode = sSelfTestMode;
        return mode == SELF_TEST_MODE_NONE ? SELF_TEST_MODE_HIDE : mode;
    }

    private static int getCurrentCallerSelfTestMode() {
        int targetPid = sSelfTestPid;
        if (targetPid <= 0) {
            return SELF_TEST_MODE_NONE;
        }
        try {
            return getSelfTestModeForPid(Binder.getCallingPid(), safeElapsedRealtime());
        } catch (Throwable ignored) {
            return SELF_TEST_MODE_NONE;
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

        VisibleServiceSnapshot snapshot = sPrimaryVisibleSnapshot;
        String visibleMode = ModuleConfigStore.getHideVisibleMode();
        b.putString("visible_mode", visibleMode);
        String effectiveServices = snapshot == null ? "" : snapshot.secureServicesValue;
        String effectiveLabels = snapshot == null ? "" : joinNames(snapshot.resolvedLabels, "、");
        String recommendedLabels = snapshot == null ? "" : joinNames(snapshot.recommendedLabels, "、");
        int configuredCount = snapshot != null
                ? snapshot.configuredManualCount
                : ModuleConfigStore.getHideVisibleServicesSet().size();
        int missingCount = snapshot != null ? snapshot.missingManualCount : 0;
        int feedbackMask = snapshot != null ? snapshot.combinedFeedbackMask : 0;

        b.putString("spoof_target", effectiveServices);
        b.putString("spoof_target_label", effectiveLabels);
        b.putString("visible_effective_services", effectiveServices);
        b.putString("visible_effective_labels", effectiveLabels);
        b.putString("visible_recommended_labels", recommendedLabels);
        b.putInt("visible_configured_count", configuredCount);
        b.putInt("visible_missing_count", missingCount);
        b.putInt("visible_effective_feedback_mask", feedbackMask);
        b.putBoolean("visible_snapshot_ready", snapshot != null);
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
        return maskSettingsCallBundleIfMatched(
                layout, args, transportObj, proceedResult,
                blockedPackages, spoofPackages, spoofComponent,
                forceSelfTestMatch ? SELF_TEST_MODE_HIDE : SELF_TEST_MODE_NONE,
                callerPackagesSupplier);
    }

    static boolean maskSettingsCallBundleIfMatched(
            TransportCallLayout layout,
            List<?> args,
            Object transportObj,
            Object proceedResult,
            Set<String> blockedPackages,
            Set<String> spoofPackages,
            String spoofComponent,
            int selfTestMode,
            java.util.function.Supplier<String[]> callerPackagesSupplier) {
        boolean isSelfTest = selfTestMode != SELF_TEST_MODE_NONE;
        if (layout == null || args == null || !(proceedResult instanceof Bundle)) {
            return false;
        }
        boolean hasBlocked = blockedPackages != null && !blockedPackages.isEmpty();
        boolean hasSpoof = spoofPackages != null && !spoofPackages.isEmpty();
        if (!isSelfTest && !hasBlocked && !hasSpoof) {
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
        if (isSelfTest) {
            mode = selfTestMode == SELF_TEST_MODE_VISIBLE ? MODE_SPOOF_READER : MODE_HIDE;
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
        String hookTag;
        if (isSelfTest) {
            hookTag = "GET_secure(" + key + ")";
        } else if (mode == MODE_SPOOF_READER) {
            hookTag = (spoofComponent == null || spoofComponent.isEmpty())
                    ? "GET_secure(" + key + ",fallback_hide)"
                    : "GET_secure(" + key + ",visible)";
        } else {
            hookTag = "GET_secure(" + key + ")";
        }
        recordHit(callerPkg, hookTag, isSelfTest);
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
        Map<String, Executable> sink = new java.util.LinkedHashMap<>();
        installHooks(module, classLoader, sink);
        if (mountedHookIds != null) {
            mountedHookIds.addAll(sink.keySet());
        }
    }

    /**
     * 挂载防无障碍检测全部钩子，并精确登记 {@code hookId -> Executable} 映射，
     * 供热重载按 {@code (id, Executable)} 二元组校验并卸载旧代残留句柄。
     */
    static void installHooks(XposedModule module, ClassLoader classLoader,
            Map<String, Executable> mountedHooksById) {
        sMountedSummary = "";
        sMountIssues = "";
        if (module == null || classLoader == null) {
            sMountIssues = module == null ? "module=null" : "classLoader=null";
            return;
        }
        List<String> mounted = new ArrayList<>();
        List<String> issues = new ArrayList<>();
        installAmsHideHooks(module, classLoader, mountedHooksById, mounted, issues);
        installTransportCallHooks(module, classLoader, mountedHooksById, mounted, issues);
        sMountedSummary = joinNames(mounted, ",");
        sMountIssues = joinNames(issues, "; ");
        EventLogBuffer.log("[防检测] 隐藏无障碍钩子挂载完成: "
                + (sMountedSummary.isEmpty() ? "无" : sMountedSummary)
                + (sMountIssues.isEmpty() ? "" : " | issues=" + sMountIssues));
    }

    /**
     * 为 {@code ContentProvider$Transport.call} 重载生成与 {@code getDeclaredMethods()} 顺序无关的稳定 Hook ID。
     *
     * <p>1. 解决的真实场景与 ART 行为：{@link Class#getDeclaredMethods()} 不保证跨进程或热重载后的返回顺序；
     *    若以枚举下标 {@code _0/_1} 命名，热重载前后同一 ID 可能指向不同重载，导致旧句柄比对失准。
     * <p>2. 前置边界：结合参数个数与全限定参数类名生成确定性 ID，确保相同重载跨代始终同名。
     */
    static String buildTransportCallHookId(Method method) {
        if (method == null) {
            return HOOK_ID_TRANSPORT_CALL_PREFIX + "unknown";
        }
        Class<?>[] params = method.getParameterTypes();
        StringBuilder sb = new StringBuilder(HOOK_ID_TRANSPORT_CALL_PREFIX);
        sb.append(params.length);
        for (Class<?> param : params) {
            sb.append('_').append(param == null ? "null" : param.getName());
        }
        return sb.toString();
    }

    private static void installAmsHideHooks(XposedModule module, ClassLoader classLoader,
            Map<String, Executable> mountedHooksById, List<String> mounted, List<String> issues) {
        final Class<?> amsClass;
        try {
            amsClass = classLoader.loadClass(AMS_CLASS);
        } catch (Throwable t) {
            issues.add("loadAms:" + formatShortThrowable(t));
            EventLogBuffer.log("[防检测] 加载 AccessibilityManagerService 失败: " + t);
            return;
        }

        // 1. addClient(IAccessibilityManagerClient, int userId)
        //    - 隐藏全部服务：直接返回 0L（阻断无障碍通道）；
        //    - 仅显示指定服务：若当前快照存在有效服务，放行原方法注册后置位高 32 位 ACCESSIBILITY_ENABLED
        //      且不凭空置位 TOUCH_EXPLORATION；若有效服务为空（全部失效），统一降级为返回 0L 防止泄露。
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
                            int selfTestMode = getCurrentCallerSelfTestMode();
                            if (selfTestMode == SELF_TEST_MODE_HIDE) {
                                recordHit(SELF_TEST_CALLER_TAG, "addClient", true);
                                if (perf) {
                                    HookPerfStats.AMS_ADD_CLIENT.record(System.nanoTime() - t0, true);
                                }
                                return 0L;
                            }
                            if (selfTestMode == SELF_TEST_MODE_VISIBLE) {
                                int userId = extractIntArg(chain.getArgs(), 1, resolveCallingUserId());
                                VisibleServiceSnapshot snapshot = resolveVisibleSnapshot(thisObj, userId);
                                recordHit(SELF_TEST_CALLER_TAG, "addClient", true);
                                if (snapshot == null || !snapshot.hasEffectiveServices()) {
                                    if (perf) {
                                        HookPerfStats.AMS_ADD_CLIENT.record(System.nanoTime() - t0, true);
                                    }
                                    return 0L;
                                }
                                Object proceedResult = chain.proceed();
                                if (perf) {
                                    HookPerfStats.AMS_ADD_CLIENT.record(System.nanoTime() - t0, true);
                                }
                                if (proceedResult instanceof Long) {
                                    return ensureAccessibilityEnabledState((Long) proceedResult);
                                }
                                return proceedResult;
                            }
                            Set<String> hideSet = getActiveBlockedPackages();
                            Set<String> spoofSet = getActiveSpoofPackages();
                            boolean guardActive = hideSet != null || spoofSet != null;
                            CallerMatch match = null;
                            VisibleServiceSnapshot spoofSnapshot = null;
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
                                    if (match != null && match.mode == MODE_SPOOF_READER) {
                                        int userId = extractIntArg(chain.getArgs(), 1, resolveCallingUserId());
                                        spoofSnapshot = resolveVisibleSnapshot(thisObj, userId);
                                        if (spoofSnapshot == null || !spoofSnapshot.hasEffectiveServices()) {
                                            // P0 兜底：所选可见服务全部失效时降级为隐藏全部服务，绝不暴露真实状态
                                            logSpoofTargetUnavailable(match.pkg);
                                            recordHit(match.pkg, "addClient(fallback_hide)", false);
                                            if (perf) {
                                                HookPerfStats.AMS_ADD_CLIENT.record(System.nanoTime() - t0, true);
                                            }
                                            return 0L;
                                        }
                                    }
                                } catch (Throwable t) {
                                    logHookGuardFailure("addClient", t);
                                }
                            }
                            Object proceedResult = chain.proceed();
                            if (match != null && match.mode == MODE_SPOOF_READER
                                    && spoofSnapshot != null && spoofSnapshot.hasEffectiveServices()
                                    && proceedResult instanceof Long) {
                                long adjusted = ensureAccessibilityEnabledState((Long) proceedResult);
                                recordHit(match.pkg, "addClient(visible)", false);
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
                if (mountedHooksById != null) {
                    mountedHooksById.put(HOOK_ID_ADD_CLIENT, addClient);
                }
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
        //    - 隐藏全部服务：返回空列表；
        //    - 仅显示指定服务：按原生 feedbackType 掩码过滤不可变快照中的有效服务；快照无有效服务时统一返回空列表。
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
                            int selfTestMode = getCurrentCallerSelfTestMode();
                            if (selfTestMode == SELF_TEST_MODE_HIDE) {
                                recordHit(SELF_TEST_CALLER_TAG, "getEnabledList", true);
                                if (perf) {
                                    HookPerfStats.AMS_GET_ENABLED_LIST.record(System.nanoTime() - t0, true);
                                }
                                return Collections.emptyList();
                            }
                            if (selfTestMode == SELF_TEST_MODE_VISIBLE) {
                                List<?> args = chain.getArgs();
                                int feedbackType = extractIntArg(args, 0, FEEDBACK_ALL_MASK);
                                int userId = extractIntArg(args, 1, resolveCallingUserId());
                                VisibleServiceSnapshot snapshot = resolveVisibleSnapshot(thisObj, userId);
                                recordHit(SELF_TEST_CALLER_TAG, "getEnabledList", true);
                                if (perf) {
                                    HookPerfStats.AMS_GET_ENABLED_LIST.record(System.nanoTime() - t0, true);
                                }
                                return filterSnapshotServicesForFeedback(snapshot, feedbackType);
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
                                            int userId = extractIntArg(args, 1, resolveCallingUserId());
                                            VisibleServiceSnapshot snapshot = resolveVisibleSnapshot(thisObj, userId);
                                            if (snapshot != null && snapshot.hasEffectiveServices()) {
                                                recordHit(match.pkg, "getEnabledList(visible)", false);
                                                if (perf) {
                                                    HookPerfStats.AMS_GET_ENABLED_LIST.record(
                                                            System.nanoTime() - t0, true);
                                                }
                                                return filterSnapshotServicesForFeedback(snapshot, feedbackType);
                                            }
                                            // P0 兜底：有效服务为空时直接返回空列表（降级隐藏），绝不回退执行真实查询
                                            logSpoofTargetUnavailable(match.pkg);
                                            recordHit(match.pkg, "getEnabledList(fallback_hide)", false);
                                            if (perf) {
                                                HookPerfStats.AMS_GET_ENABLED_LIST.record(
                                                        System.nanoTime() - t0, true);
                                            }
                                            return Collections.emptyList();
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
                if (mountedHooksById != null) {
                    mountedHooksById.put(HOOK_ID_ENABLED_LIST, getEnabledList);
                }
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
            Map<String, Executable> mountedHooksById, List<String> mounted, List<String> issues) {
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
        int mountedTransportCount = 0;
        for (Method m : declared) {
            if (!"call".equals(m.getName()) || !Bundle.class.equals(m.getReturnType())) {
                continue;
            }
            final TransportCallLayout layout = resolveTransportCallIndices(m.getParameterTypes());
            if (layout == null) {
                continue;
            }
            final String hookId = buildTransportCallHookId(m);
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
                            int selfTestMode = getCurrentCallerSelfTestMode();
                            boolean selfTest = selfTestMode != SELF_TEST_MODE_NONE;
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
                                // Transport.call 热路径只读纯内存不可变快照，严禁跨服务调用 AMS/PM
                                String visibleServicesVal = null;
                                if (selfTestMode == SELF_TEST_MODE_VISIBLE || spoofed != null) {
                                    VisibleServiceSnapshot snap = getCachedVisibleSnapshotForCurrentCaller();
                                    visibleServicesVal = snap == null ? "" : snap.secureServicesValue;
                                }
                                matched = maskSettingsCallBundleIfMatched(
                                        layout,
                                        chain.getArgs(),
                                        chain.getThisObject(),
                                        result,
                                        blocked,
                                        spoofed,
                                        visibleServicesVal,
                                        selfTestMode,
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
                if (mountedHooksById != null) {
                    mountedHooksById.put(hookId, m);
                }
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
     * 后台线程预热/刷新“向应用显示的服务”不可变快照（供 {@code sHandler} 在开机预热、配置同步、
     * {@code hide_stats} 查询与自检启动前调用，不阻塞 Binder 热路径）。
     */
    static void refreshSpoofTargetIfNeeded(boolean forceRefresh) {
        if (forceRefresh) {
            sVisibleSnapshotsByUser.clear();
        }
        VisibleServiceSnapshot cached = sPrimaryVisibleSnapshot;
        long now = safeElapsedRealtime();
        if (!forceRefresh && cached != null && now - cached.cachedAtElapsedMs < SPOOF_TARGET_CACHE_TTL_MS) {
            return;
        }
        resolveVisibleSnapshot(sAmsInstance, 0, forceRefresh);
    }

    /** 配置变更后作废所有用户分桶快照并立刻在后台重建主空间快照。 */
    static void invalidateAndRebuildVisibleSnapshots() {
        sVisibleSnapshotsByUser.clear();
        resolveVisibleSnapshot(sAmsInstance, 0, true);
    }

    static String getCachedSpoofTargetComponent() {
        VisibleServiceSnapshot snap = sPrimaryVisibleSnapshot;
        return snap == null ? "" : snap.secureServicesValue;
    }

    static String getCachedSpoofTargetLabel() {
        VisibleServiceSnapshot snap = sPrimaryVisibleSnapshot;
        return snap == null ? "" : joinNames(snap.resolvedLabels, "、");
    }

    /** Transport.call 热路径纯内存读取快照（按调用方 userId 查表，未命中回退主空间快照，零锁零 IPC）。 */
    private static VisibleServiceSnapshot getCachedVisibleSnapshotForCurrentCaller() {
        int userId = resolveCallingUserId();
        VisibleServiceSnapshot byUser = sVisibleSnapshotsByUser.get(userId);
        return byUser != null ? byUser : sPrimaryVisibleSnapshot;
    }

    private static int resolveCallingUserId() {
        try {
            int uid = Binder.getCallingUid();
            return uid >= 0 ? uid / DEFAULT_PER_USER_RANGE : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** 按原生 feedbackType 掩码过滤快照中的有效服务列表，始终返回独立的新 ArrayList。 */
    static List<Object> filterSnapshotServicesForFeedback(VisibleServiceSnapshot snapshot,
            int requestedFeedbackType) {
        if (snapshot == null || !snapshot.hasEffectiveServices() || requestedFeedbackType == 0) {
            return Collections.emptyList();
        }
        ArrayList<Object> out = new ArrayList<>(snapshot.resolvedServices.size());
        for (SpoofReaderTarget item : snapshot.resolvedServices) {
            if (item != null && item.serviceInfo != null
                    && matchesFeedbackType(item.feedbackType, requestedFeedbackType)) {
                out.add(item.serviceInfo);
            }
        }
        return out;
    }

    private static VisibleServiceSnapshot resolveVisibleSnapshot(Object amsObj, int userId) {
        return resolveVisibleSnapshot(amsObj, userId, false);
    }

    /**
     * 按 {@code userId} 解析并原子发布不可变 {@link VisibleServiceSnapshot}（60s TTL + 重入保护 + 主用户回退）。
     *
     * <p>1. 解决的真实场景与 OEM 行为：
     *    - 自动模式：在当前空间查不到高优系统服务（score &lt; 900）时自动回退查询主空间（userId=0）择优；
     *    - 手动多选模式：先在当前空间匹配全部已选组件，若有未命中项（例如仅安装在主空间的随选朗读或系统助手），
     *      自动从主空间（userId=0）补全解析；仍缺失的组件计入 {@code missingManualCount} 供设置页提示，
     *      且绝不擅自替换为未选服务；
     *    - Android 14+ {@code AMS.getInstalledAccessibilityServiceList(userId)} 可能返回 {@code ParceledListSlice}，
     *      此处统一解包兼容。
     * <p>2. 前置边界：严禁在 {@code Transport.call} 钩子线程中调用；仅在 {@code sHandler} 或 AMS 锁外钩子调用。
     * <p>3. 兜底策略：若本机或当前配置无任何有效服务，发布空有效集合快照，三条路径自动降级为隐藏全部服务。
     */
    private static VisibleServiceSnapshot resolveVisibleSnapshot(Object amsObj, int userId,
            boolean forceRefresh) {
        long now = safeElapsedRealtime();
        VisibleServiceSnapshot cached = sVisibleSnapshotsByUser.get(userId);
        if (!forceRefresh && cached != null && now - cached.cachedAtElapsedMs < SPOOF_TARGET_CACHE_TTL_MS) {
            return cached;
        }
        if (Boolean.TRUE.equals(sSpoofResolveReentryGuard.get())) {
            return cached != null ? cached : sPrimaryVisibleSnapshot;
        }
        sSpoofResolveReentryGuard.set(Boolean.TRUE);
        try {
            String visibleMode = ModuleConfigStore.getHideVisibleMode();
            Set<String> manualComponents = ModuleConfigStore.getHideVisibleServicesSet();

            List<SpoofReaderTarget> userCandidates = extractCandidateEntries(
                    queryInstalledAccessibilityServices(amsObj, userId), now);
            List<SpoofReaderTarget> userZeroCandidates = null;
            if (userId != 0) {
                boolean needFallback;
                if (VISIBLE_MODE_MANUAL.equals(visibleMode)) {
                    needFallback = hasMissingManualComponent(userCandidates, manualComponents);
                } else {
                    SpoofReaderTarget top = pickTopAutoCandidate(userCandidates);
                    needFallback = (top == null || top.score < 900);
                }
                if (needFallback) {
                    userZeroCandidates = extractCandidateEntries(
                            queryInstalledAccessibilityServices(amsObj, 0), now);
                }
            }
            VisibleServiceSnapshot snapshot = buildVisibleServiceSnapshot(
                    visibleMode, manualComponents, userCandidates, userZeroCandidates, now);
            if (sVisibleSnapshotsByUser.size() > 16) {
                sVisibleSnapshotsByUser.clear();
            }
            sVisibleSnapshotsByUser.put(userId, snapshot);
            if (userId == 0 || sPrimaryVisibleSnapshot == null) {
                sPrimaryVisibleSnapshot = snapshot;
            }
            return snapshot;
        } catch (Throwable t) {
            logHookGuardFailure("resolveVisibleSnapshot", t);
            return cached != null ? cached : sPrimaryVisibleSnapshot;
        } finally {
            sSpoofResolveReentryGuard.remove();
        }
    }

    /**
     * 纯逻辑构建不可变 {@link VisibleServiceSnapshot}（便于 JVM 单元测试完整覆盖自动/手动/部分失效/全部失效/双开回退）。
     */
    static VisibleServiceSnapshot buildVisibleServiceSnapshot(
            String visibleMode,
            Set<String> manualComponents,
            List<SpoofReaderTarget> primaryUserCandidates,
            List<SpoofReaderTarget> fallbackUserZeroCandidates,
            long nowMs) {
        String normMode = normalizeVisibleMode(visibleMode);
        List<SpoofReaderTarget> merged = mergeCandidatesByComponent(
                primaryUserCandidates, fallbackUserZeroCandidates);

        // 收集最多 MAX_RECOMMENDED_LABELS 个推荐系统服务名称（按分值从高到低，名称去重）
        List<SpoofReaderTarget> recommendedSorted = new ArrayList<>();
        for (SpoofReaderTarget item : merged) {
            if (item != null && item.score >= RECOMMENDED_SCORE_THRESHOLD) {
                recommendedSorted.add(item);
            }
        }
        Collections.sort(recommendedSorted, (a, b) -> {
            if (b.score != a.score) {
                return Integer.compare(b.score, a.score);
            }
            return a.componentName.compareTo(b.componentName);
        });
        List<String> recLabels = new ArrayList<>();
        LinkedHashSet<String> seenRecLabel = new LinkedHashSet<>();
        for (SpoofReaderTarget item : recommendedSorted) {
            String lbl = item.label != null && !item.label.isEmpty() ? item.label : item.componentName;
            if (seenRecLabel.add(lbl)) {
                recLabels.add(lbl);
                if (recLabels.size() >= MAX_RECOMMENDED_LABELS) {
                    break;
                }
            }
        }

        if (VISIBLE_MODE_MANUAL.equals(normMode)) {
            if (manualComponents == null || manualComponents.isEmpty()) {
                return new VisibleServiceSnapshot(
                        VISIBLE_MODE_MANUAL, Collections.emptyList(), recLabels, 0, 0, nowMs);
            }
            java.util.Map<String, SpoofReaderTarget> byComp = new java.util.HashMap<>();
            for (SpoofReaderTarget item : merged) {
                if (item != null && item.componentName != null) {
                    byComp.put(item.componentName, item);
                }
            }
            List<SpoofReaderTarget> resolved = new ArrayList<>();
            int missing = 0;
            TreeSet<String> sortedRequested = new TreeSet<>();
            for (String rawComp : manualComponents) {
                ComponentKey key = ComponentKey.parse(rawComp);
                if (key != null) {
                    sortedRequested.add(key.flatten());
                }
            }
            for (String comp : sortedRequested) {
                SpoofReaderTarget hit = byComp.get(comp);
                if (hit != null) {
                    resolved.add(hit);
                } else {
                    missing++;
                }
            }
            return new VisibleServiceSnapshot(
                    VISIBLE_MODE_MANUAL, resolved, recLabels, sortedRequested.size(), missing, nowMs);
        }

        // 自动模式：仅选 1 个最高分系统候选
        SpoofReaderTarget best = pickTopAutoCandidate(merged);
        List<SpoofReaderTarget> autoList = best == null
                ? Collections.emptyList()
                : Collections.singletonList(best);
        return new VisibleServiceSnapshot(
                VISIBLE_MODE_AUTO, autoList, recLabels, 0, 0, nowMs);
    }

    private static List<SpoofReaderTarget> mergeCandidatesByComponent(
            List<SpoofReaderTarget> primary, List<SpoofReaderTarget> fallback) {
        java.util.LinkedHashMap<String, SpoofReaderTarget> map = new java.util.LinkedHashMap<>();
        if (primary != null) {
            for (SpoofReaderTarget item : primary) {
                if (item != null && item.componentName != null) {
                    map.put(item.componentName, item);
                }
            }
        }
        if (fallback != null) {
            for (SpoofReaderTarget item : fallback) {
                if (item != null && item.componentName != null && !map.containsKey(item.componentName)) {
                    map.put(item.componentName, item);
                }
            }
        }
        return new ArrayList<>(map.values());
    }

    private static boolean hasMissingManualComponent(List<SpoofReaderTarget> candidates,
            Set<String> manualComponents) {
        if (manualComponents == null || manualComponents.isEmpty()) {
            return false;
        }
        java.util.HashSet<String> available = new java.util.HashSet<>();
        if (candidates != null) {
            for (SpoofReaderTarget item : candidates) {
                if (item != null && item.componentName != null) {
                    available.add(item.componentName);
                }
            }
        }
        for (String comp : manualComponents) {
            if (!available.contains(comp)) {
                return true;
            }
        }
        return false;
    }

    private static SpoofReaderTarget pickTopAutoCandidate(List<SpoofReaderTarget> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        SpoofReaderTarget best = null;
        for (SpoofReaderTarget item : candidates) {
            if (item == null || item.score < 0) {
                continue;
            }
            if (best == null || item.score > best.score
                    || (item.score == best.score
                            && item.componentName.compareTo(best.componentName) < 0)) {
                best = item;
            }
        }
        return best;
    }

    /**
     * 副用户/双开空间查询系统读屏时的主用户（{@code userId=0}）回退择优纯逻辑（保留供单元测试兼容）。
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
                    List<?> unpacked = unwrapListOrParceledSlice(res);
                    if (unpacked != null) {
                        return unpacked;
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

    /** 兼容 AOSP Android 10~17：同时支持直接返回 {@link List} 与 {@code ParceledListSlice.getList()} 解包。 */
    static List<?> unwrapListOrParceledSlice(Object res) {
        if (res == null) {
            return null;
        }
        if (res instanceof List) {
            return (List<?>) res;
        }
        try {
            Method getList = res.getClass().getMethod("getList");
            Object inner = getList.invoke(res);
            if (inner instanceof List) {
                return (List<?>) inner;
            }
        } catch (Throwable ignored) {
        }
        return null;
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
            Class<?> ret = m.getReturnType();
            boolean validRet = List.class.isAssignableFrom(ret)
                    || ret.getSimpleName().contains("ParceledListSlice");
            if (!validRet) {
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

    private static List<SpoofReaderTarget> extractCandidateEntries(List<?> installed, long nowMs) {
        if (installed == null || installed.isEmpty()) {
            return Collections.emptyList();
        }
        Context ctx = ModuleConfigStore.getContextOrSystem();
        PackageManager pm = ctx != null ? ctx.getPackageManager() : null;
        List<SpoofReaderTarget> out = new ArrayList<>(installed.size());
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
            ComponentKey key = ComponentKey.of(si.packageName, si.name);
            if (key == null) {
                continue;
            }
            boolean isSystemApp = si.applicationInfo != null
                    && ((si.applicationInfo.flags & (ApplicationInfo.FLAG_SYSTEM
                            | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0);
            boolean isTool = safeIsAccessibilityTool(info);
            int score = scoreSpoofReaderCandidate(
                    key.getPackageName(), key.getClassName(), isSystemApp, info.feedbackType, isTool);
            String label = safeLoadServiceLabel(ri, pm, key.getClassName());
            out.add(new SpoofReaderTarget(
                    info, key.flatten(), label, info.feedbackType, score, isSystemApp, nowMs));
        }
        return out;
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
        EventLogBuffer.log("[防检测] " + pkg + " 命中仅显示指定服务名单，但当前无可用服务（已安全降级为隐藏全部服务）");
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
        VisibleServiceSnapshot snap = sPrimaryVisibleSnapshot;
        boolean pmBound = sPackageManager != null && sGetPackagesForUidMethod != null;
        StringBuilder sb = new StringBuilder();
        sb.append("enabled=").append(ModuleConfigStore.isHideEnabled())
                .append(" blockedCount=").append(count)
                .append(" visibleAppsCount=").append(spoofCount)
                .append(" visibleMode=").append(ModuleConfigStore.getHideVisibleMode())
                .append(" visibleServices=").append(snap == null || !snap.hasEffectiveServices()
                        ? "<none>" : snap.secureServicesValue)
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
        sSelfTestMode = SELF_TEST_MODE_NONE;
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
        sVisibleSnapshotsByUser.clear();
        sPrimaryVisibleSnapshot = null;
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
