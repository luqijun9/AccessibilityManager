package com.accessibilitymanager;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 按应用局部关闭无障碍服务的纯逻辑策略与状态计算器（零 Android 运行时依赖，供单测完整覆盖）。
 *
 * <p>核心设计原则：
 * <ol>
 *   <li><b>以应用为中心（默认关闭全部无障碍）</b>：每个纳入规则的应用默认采用 {@link Mode#ALL}，
 *       进入时将当前全部已启用的无障碍服务拍快照后清空（并置 {@code ACCESSIBILITY_ENABLED=0}），
 *       避免新装服务漏关或残留自身无障碍导致检测失效；单个应用亦可按需切换为 {@link Mode#SPECIFIC}
 *       仅关闭指定服务。</li>
 *   <li><b>显式快照与保活互斥</b>：以 {@link PauseSnapshot} 明确记录“因哪个前台应用暂停了哪些服务”，
 *       取代旧版脆弱的 {@code mIsWhitelistAppSwitch} 布尔标志，杜绝快速切应用或 ContentObserver
 *       异步乱序导致的误保活/误崩溃修复。</li>
 *   <li><b>非对称切换防抖</b>：进入目标应用 0ms 立即关闭（抢在目标 App 检测前生效）；
 *       离开目标应用时延迟 {@link #EXIT_RESTORE_DEBOUNCE_MS} 再恢复，吸收 OEM 冷启动/弹窗动画期间
 *       {@code onTaskStackChanged} 闪报桌面的瞬态噪音（参考 GKD Issue #1487 / #1569）。</li>
 * </ol>
 */
public final class AppDisablePolicy {

    /**
     * 离开目标应用后的恢复防抖窗口（毫秒）。
     *
     * <p>1. 场景：ColorOS / HyperOS / OriginOS 在冷启动目标应用、拉起权限弹窗或应用内跳页过渡期间，
     *    {@code ITaskStackListener.onTaskStackChanged()} 常在 50~200ms 内短暂“闪报”桌面或过渡窗口；
     * 2. 边界：若立刻恢复无障碍，会导致刚进入银行/风控应用就被瞬间重开并触发检测；
     *    350ms 足以过滤绝大多数瞬态闪报，同时对用户切出应用后的恢复体感几乎无感；
     * 3. 兜底：若防抖期间再次回到目标应用则取消待恢复任务；切入本管理器界面时走 0ms 立即恢复。
     */
    public static final long EXIT_RESTORE_DEBOUNCE_MS = 350L;

    /**
     * 需要忽略的瞬态系统覆盖层包名集合。
     *
     * <p>场景：下拉通知栏、调节音量、系统权限确认窗等系统覆盖层切到前台时，底层仍在原应用内；
     * 若把它们当成“离开目标应用”，会导致下拉一次通知栏就把银行 App 里的无障碍全部重开。
     */
    private static final Set<String> IGNORED_TRANSIENT_PACKAGES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "android",
                    "com.android.systemui",
                    "com.miui.systemui",
                    "com.oplus.systemui",
                    "com.coloros.systemui",
                    "com.android.permissioncontroller",
                    "com.google.android.permissioncontroller",
                    "com.lbe.security.miui",
                    "com.oplus.securitypermission",
                    "com.coloros.securitypermission",
                    "com.vivo.permissionmanager",
                    "com.huawei.systemmanager"
            )));

    private AppDisablePolicy() {
    }

    /** 单个应用的局部关闭策略类型。 */
    public enum Mode {
        /** 默认：进入该应用时关闭当前全部已启用的无障碍服务（真正归零）。 */
        ALL,
        /** 自定义：进入该应用时仅关闭勾选的指定无障碍服务，其余服务保持运行。 */
        SPECIFIC
    }

    /** 单条按应用局部关闭规则（不可变）。 */
    public static final class Rule {
        public final String packageName;
        public final Mode mode;
        public final Set<String> specificServices;

        private Rule(String packageName, Mode mode, Set<String> specificServices) {
            this.packageName = packageName;
            this.mode = mode;
            this.specificServices = specificServices;
        }

        public static Rule disableAll(String packageName) {
            String pkg = trimOrEmpty(packageName);
            if (pkg.isEmpty()) {
                throw new IllegalArgumentException("packageName is empty");
            }
            return new Rule(pkg, Mode.ALL, Collections.emptySet());
        }

        public static Rule disableSpecific(String packageName, Collection<String> services) {
            String pkg = trimOrEmpty(packageName);
            if (pkg.isEmpty()) {
                throw new IllegalArgumentException("packageName is empty");
            }
            LinkedHashSet<String> normalized = new LinkedHashSet<>();
            if (services != null) {
                for (String raw : services) {
                    String norm = normalizeComponent(raw);
                    if (!norm.isEmpty()) {
                        normalized.add(norm);
                    }
                }
            }
            return new Rule(pkg, Mode.SPECIFIC, Collections.unmodifiableSet(normalized));
        }

        /** 判断某项无障碍服务是否落在本规则的关闭范围内。 */
        public boolean coversService(String serviceId) {
            String norm = normalizeComponent(serviceId);
            if (norm.isEmpty()) {
                return false;
            }
            if (mode == Mode.ALL) {
                return true;
            }
            return specificServices.contains(norm);
        }
    }

    /** 当前因某个前台应用而被局部暂停的服务快照（不可变，可持久化用于进程被杀后补偿恢复）。 */
    public static final class PauseSnapshot {
        public final String pausedPackage;
        public final Set<String> pausedServices;

        public PauseSnapshot(String pausedPackage, Collection<String> pausedServices) {
            this.pausedPackage = trimOrEmpty(pausedPackage);
            LinkedHashSet<String> set = new LinkedHashSet<>();
            if (pausedServices != null) {
                for (String s : pausedServices) {
                    String norm = normalizeComponent(s);
                    if (!norm.isEmpty()) {
                        set.add(norm);
                    }
                }
            }
            this.pausedServices = Collections.unmodifiableSet(set);
        }
    }

    /** 前台切换评估动作类型。 */
    public enum Action {
        /** 瞬态系统覆盖层（通知栏/权限窗等），完全忽略，既不改状态也不打断已有防抖。 */
        IGNORE_TRANSIENT,
        /** 状态无需变更（已在空闲态切普通应用，或同目标应用内无变化）。 */
        NOOP,
        /** 进入或切换到目标应用：立即应用暂停/差量调整。 */
        APPLY_PAUSE,
        /** 离开目标应用：恢复被暂停的服务并回到空闲态（上层可按需套用离开防抖）。 */
        RESTORE_ON_EXIT
    }

    /** 一次状态转移计算结果。 */
    public static final class Transition {
        public final Action action;
        public final Set<String> nextEnabled;
        public final Set<String> disabledNow;
        public final Set<String> restoredNow;
        public final PauseSnapshot nextPause;
        /** 期望写入的 ACCESSIBILITY_ENABLED 值：0=置关，1=置开，-1=不改动。 */
        public final int targetAccessibilityEnabled;

        private Transition(Action action,
                Set<String> nextEnabled,
                Set<String> disabledNow,
                Set<String> restoredNow,
                PauseSnapshot nextPause,
                int targetAccessibilityEnabled) {
            this.action = action;
            this.nextEnabled = nextEnabled;
            this.disabledNow = disabledNow;
            this.restoredNow = restoredNow;
            this.nextPause = nextPause;
            this.targetAccessibilityEnabled = targetAccessibilityEnabled;
        }

        public boolean hasSettingChange(Set<String> previousEnabled, int currentA11yEnabled) {
            if (action == Action.IGNORE_TRANSIENT || action == Action.NOOP) {
                return false;
            }
            if (!previousEnabled.equals(nextEnabled)) {
                return true;
            }
            return targetAccessibilityEnabled >= 0
                    && currentA11yEnabled >= 0
                    && targetAccessibilityEnabled != currentA11yEnabled;
        }
    }

    /**
     * 将组件 ID 规范化为 {@code pkg/full.ClassName}（纯 Java，兼容 JVM 单测）。
     * 例如 {@code com.foo/.MySvc} -> {@code com.foo/com.foo.MySvc}。
     */
    public static String normalizeComponent(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        int slash = trimmed.indexOf('/');
        if (slash <= 0 || slash >= trimmed.length() - 1) {
            return "";
        }
        String pkg = trimmed.substring(0, slash).trim();
        String cls = trimmed.substring(slash + 1).trim();
        if (pkg.isEmpty() || cls.isEmpty()) {
            return "";
        }
        if (cls.startsWith(".")) {
            cls = pkg + cls;
        }
        return pkg + "/" + cls;
    }

    /** 解析系统冒号分隔的无障碍服务串为规范化有序集合。 */
    public static LinkedHashSet<String> parseEnabledServices(String raw) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        if (raw == null || raw.isEmpty()) {
            return result;
        }
        for (String token : raw.split(":")) {
            String norm = normalizeComponent(token);
            if (!norm.isEmpty()) {
                result.add(norm);
            }
        }
        return result;
    }

    /** 将服务集合格式化为系统 Settings 要求的冒号分隔字符串。 */
    public static String formatEnabledServices(Collection<String> services) {
        if (services == null || services.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String s : services) {
            String norm = normalizeComponent(s);
            if (norm.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(':');
            }
            sb.append(norm);
        }
        return sb.toString();
    }

    /** 提取组件所属包名。 */
    public static String packageOfComponent(String component) {
        String norm = normalizeComponent(component);
        int slash = norm.indexOf('/');
        return slash > 0 ? norm.substring(0, slash) : "";
    }

    /** 是否为瞬态系统覆盖层包名（下拉通知栏/权限窗等）。 */
    public static boolean isIgnoredTransientPackage(String pkg) {
        if (pkg == null) {
            return true;
        }
        String trimmed = pkg.trim();
        return trimmed.isEmpty() || IGNORED_TRANSIENT_PACKAGES.contains(trimmed);
    }

    /**
     * 判断离开目标应用时是否需要走 0ms 立即恢复（跳过 350ms 防抖）。
     *
     * <p>当用户主动切回本管理器自身界面（且非 {@code onTaskStackChanged} 兜底查询）时立即恢复，
     * 让首页无障碍开关状态即时准确显示；其他离开事件一律经由 350ms 防抖过滤闪报桌面。
     */
    public static boolean shouldRestoreImmediatelyOnExit(String foregroundPkg,
            String managerPkg, boolean fromTaskStackChanged) {
        if (fromTaskStackChanged || foregroundPkg == null || managerPkg == null) {
            return false;
        }
        return managerPkg.equals(foregroundPkg.trim());
    }

    /**
     * 评估一次前台包名变化对应的局部关闭/恢复转移结果。
     *
     * @param foregroundPkg  新前台包名
     * @param managerPkg     本管理器自身包名（自身界面永远视为非关闭目标）
     * @param currentEnabled 当前系统已启用的规范化无障碍集合
     * @param currentPause   当前活跃暂停快照（空闲时为 null）
     * @param rules          当前生效的按应用规则表（pkg -> Rule）
     */
    public static Transition evaluateForeground(String foregroundPkg,
            String managerPkg,
            Set<String> currentEnabled,
            PauseSnapshot currentPause,
            Map<String, Rule> rules) {
        Set<String> safeCurrent = normalizeSet(currentEnabled);
        if (isIgnoredTransientPackage(foregroundPkg)) {
            return new Transition(Action.IGNORE_TRANSIENT, safeCurrent,
                    Collections.emptySet(), Collections.emptySet(), currentPause, -1);
        }
        String pkg = foregroundPkg.trim();
        Rule rule = (rules == null || pkg.equals(managerPkg)) ? null : rules.get(pkg);

        if (rule != null) {
            // 逻辑基线 = 当前开启 ∪ 上一个暂停快照中记录的服务：
            // 1) 从目标应用 A(全关) 直切目标应用 B(全关) 时，基线不变、nextEnabled 持续为空，零闪烁；
            // 2) 从目标应用 A(全关) 直切目标应用 B(仅关 S1) 时，自动把非 S1 的服务恢复、仅继续暂停 S1；
            // 3) 从目标应用 A(仅关 S1) 直切目标应用 B(全关) 时，把其余服务一并关掉并并入快照。
            LinkedHashSet<String> baseline = new LinkedHashSet<>(safeCurrent);
            if (currentPause != null) {
                baseline.addAll(currentPause.pausedServices);
            }

            LinkedHashSet<String> toDisable = new LinkedHashSet<>();
            LinkedHashSet<String> nextEnabled = new LinkedHashSet<>();
            for (String svc : baseline) {
                if (rule.coversService(svc)) {
                    toDisable.add(svc);
                } else {
                    nextEnabled.add(svc);
                }
            }

            LinkedHashSet<String> disabledNow = new LinkedHashSet<>();
            for (String svc : safeCurrent) {
                if (!nextEnabled.contains(svc)) {
                    disabledNow.add(svc);
                }
            }
            LinkedHashSet<String> restoredNow = new LinkedHashSet<>();
            for (String svc : nextEnabled) {
                if (!safeCurrent.contains(svc)) {
                    restoredNow.add(svc);
                }
            }

            PauseSnapshot nextPause = new PauseSnapshot(pkg, toDisable);
            // 当目标状态为空时显式要求将 ACCESSIBILITY_ENABLED 置 0，确保 isEnabled() 与 Settings 双归零；
            // 若仍有其他服务保持启用（SPECIFIC 模式），保持 ACCESSIBILITY_ENABLED=1。
            int targetA11y = nextEnabled.isEmpty() ? 0 : 1;
            return new Transition(
                    Action.APPLY_PAUSE,
                    Collections.unmodifiableSet(nextEnabled),
                    Collections.unmodifiableSet(disabledNow),
                    Collections.unmodifiableSet(restoredNow),
                    nextPause,
                    targetA11y);
        }

        // 前台已离开目标应用
        if (currentPause == null) {
            return new Transition(Action.NOOP, safeCurrent,
                    Collections.emptySet(), Collections.emptySet(), null, -1);
        }

        LinkedHashSet<String> nextEnabled = new LinkedHashSet<>(safeCurrent);
        LinkedHashSet<String> restoredNow = new LinkedHashSet<>();
        for (String svc : currentPause.pausedServices) {
            if (nextEnabled.add(svc)) {
                restoredNow.add(svc);
            }
        }
        int targetA11y = nextEnabled.isEmpty() ? -1 : 1;
        return new Transition(
                Action.RESTORE_ON_EXIT,
                Collections.unmodifiableSet(nextEnabled),
                Collections.emptySet(),
                Collections.unmodifiableSet(restoredNow),
                null,
                targetA11y);
    }

    /**
     * 计算异常兜底恢复结果（Shizuku 断开、用户关闭总开关、服务停止或进程重启补救时使用）。
     *
     * @param currentEnabled 当前系统已启用的服务集合
     * @param currentPause   待恢复的暂停快照
     * @param eligibleFilter 可恢复过滤集（仅保留仍已安装且未冻结的服务；传 null 表示不过滤）
     */
    public static Transition evaluateForceRestore(Set<String> currentEnabled,
            PauseSnapshot currentPause,
            Set<String> eligibleFilter) {
        Set<String> safeCurrent = normalizeSet(currentEnabled);
        if (currentPause == null) {
            return new Transition(Action.NOOP, safeCurrent,
                    Collections.emptySet(), Collections.emptySet(), null, -1);
        }
        LinkedHashSet<String> nextEnabled = new LinkedHashSet<>(safeCurrent);
        LinkedHashSet<String> restoredNow = new LinkedHashSet<>();
        for (String svc : currentPause.pausedServices) {
            if (eligibleFilter != null && !eligibleFilter.contains(svc)) {
                continue;
            }
            if (nextEnabled.add(svc)) {
                restoredNow.add(svc);
            }
        }
        int targetA11y = nextEnabled.isEmpty() ? -1 : 1;
        return new Transition(
                Action.RESTORE_ON_EXIT,
                Collections.unmodifiableSet(nextEnabled),
                Collections.emptySet(),
                Collections.unmodifiableSet(restoredNow),
                null,
                targetA11y);
    }

    /**
     * 判断某项服务当前是否应被局部关闭状态抑制（阻止普通模式保活与崩溃修复把它强行重新拉起）。
     *
     * <p>1. 场景：处于银行/游戏应用内时，{@code ContentObserver} 或解锁/定时检测触发 {@code doDaemon}
     *    与 {@code checkCrashedServices}；
     * 2. 边界：只要该服务在当前暂停快照中，或者命中当前暂停应用所对应规则的覆盖范围（如 {@code ALL}
     *    模式覆盖所有服务，{@code SPECIFIC} 仅覆盖指定服务），即返回 {@code true} 予以抑制；
     * 3. 兜底：离开目标应用并清除 {@code activePause} 后立即恢复正常保活与崩溃修复。
     */
    public static boolean shouldSuppressKeepalive(String serviceId,
            PauseSnapshot activePause,
            Map<String, Rule> rules) {
        if (activePause == null) {
            return false;
        }
        String norm = normalizeComponent(serviceId);
        if (norm.isEmpty()) {
            return false;
        }
        if (activePause.pausedServices.contains(norm)) {
            return true;
        }
        if (rules != null) {
            Rule rule = rules.get(activePause.pausedPackage);
            if (rule != null && rule.coversService(norm)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Shizuku 管理器候选包名列表（按优先级排序）。
     *
     * <p>1. 场景：官方 Shizuku（含 Play/GitHub/v13+，对应 {@code ShizukuProvider.MANAGER_APPLICATION_ID}）
     *    的实际包名为 {@code moe.shizuku.privileged.api}；此前误写成 {@code moe.shizuku.manager}，
     *    导致用户已安装 Shizuku 但未启动服务时，误报“当前设备未安装 Shizuku”且无法跳转打开 Shizuku；
     * 2. 边界：优先匹配官方包名，其次兜底极少数第三方改包版本；
     * 3. 兜底：当设备运行 Sui（Magisk/KernelSU 模块，无独立管理器 App）时，上层会先判断
     *    {@code shizukuRunning}，在线即直接放行，不会误判为未安装。
     */
    public static final java.util.List<String> SHIZUKU_MANAGER_PACKAGES = Collections.unmodifiableList(
            Arrays.asList(
                    "moe.shizuku.privileged.api",
                    "moe.shizuku.manager"
            ));

    /**
     * 从已安装候选包名集合中按优先级挑出 Shizuku 管理器包名（纯逻辑，供单测直接覆盖）。
     */
    public static String selectInstalledShizukuPackage(Collection<String> installedPackages) {
        if (installedPackages == null || installedPackages.isEmpty()) {
            return null;
        }
        for (String candidate : SHIZUKU_MANAGER_PACKAGES) {
            if (installedPackages.contains(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /** 非 LSPosed 模式下「按应用关闭」缺少前置条件时的告警类型。 */
    public enum ShizukuAlertType {
        /** 前置条件满足，或当前无需监测（LSPosed 模式 / 开关关闭 / 未配置应用）。 */
        NONE,
        /** 系统低于 Android 10，不支持 IActivityTaskManager。 */
        UNSUPPORTED_API,
        /** 设备未安装 Shizuku。 */
        NOT_INSTALLED,
        /** 已安装 Shizuku 但服务未运行。 */
        NOT_RUNNING,
        /** Shizuku 运行中但尚未对本应用授权。 */
        NOT_GRANTED,
        /** Shizuku 已就绪但缺少 WRITE_SECURE_SETTINGS 写权限。 */
        NO_WRITE_SECURE
    }

    /**
     * 解析「按应用关闭」当前的 Shizuku / 权限告警状态（供首页顶栏红字与修复弹窗复用）。
     *
     * <p>1. 场景：用户已开启按应用关闭并配置了目标应用，但手机重启后未启动 Shizuku、Shizuku 被杀、
     *    或授权被撤销；
     * 2. 边界：仅在普通模式且开关开启且规则非空时触发告警（绝不自动关掉用户开关，保留配置意图）；
     * 3. 兜底：按“系统版本 → 是否安装 → 是否运行 → 是否授权 → 写权限”依次精确分流，方便 UI 给出一步修复按钮。
     */
    public static ShizukuAlertType resolveShizukuAlert(boolean lsposedMode,
            boolean appDisableEnabled,
            int ruleCount,
            boolean apiSupported,
            boolean shizukuInstalled,
            boolean shizukuRunning,
            boolean shizukuGranted,
            boolean hasWriteSecure) {
        if (lsposedMode || !appDisableEnabled || ruleCount <= 0) {
            return ShizukuAlertType.NONE;
        }
        if (!apiSupported) {
            return ShizukuAlertType.UNSUPPORTED_API;
        }
        if (!shizukuRunning) {
            return shizukuInstalled ? ShizukuAlertType.NOT_RUNNING : ShizukuAlertType.NOT_INSTALLED;
        }
        if (!shizukuGranted) {
            return ShizukuAlertType.NOT_GRANTED;
        }
        if (!hasWriteSecure) {
            return ShizukuAlertType.NO_WRITE_SECURE;
        }
        return ShizukuAlertType.NONE;
    }

    /**
     * 判断后台 Shizuku 断开时是否需要发送低打扰异常通知。
     *
     * <p>1. 场景：运行中途 Shizuku 进程被系统杀掉或无线调试失效；
     * 2. 边界：仅当此前监听器已处于活跃状态（{@code wasMonitorRunning == true}）才发通知——
     *    刚开机 Shizuku 尚未启动时 {@code wasMonitorRunning} 为 false，天然避免开机误报骚扰；
     * 3. 兜底：同一断线周期最多发 1 次（{@code !alreadyNotifiedForCurrentDrop}），重连恢复后自动撤销通知并复位。
     */
    public static boolean shouldNotifyBackgroundShizukuLost(boolean wasMonitorRunning,
            boolean appDisableEnabled,
            int ruleCount,
            boolean alreadyNotifiedForCurrentDrop) {
        return wasMonitorRunning
                && appDisableEnabled
                && ruleCount > 0
                && !alreadyNotifiedForCurrentDrop;
    }

    /**
     * 判断普通模式前台守护服务（{@code daemonService}）是否需要保持运行。
     *
     * <p>修复旧版缺陷：当用户未锁定任何保活服务、仅开启按应用局部关闭（且已配置规则或存在待恢复快照）时，
     * 守护服务也必须保持运行以承载 Shizuku 前台监听与快照恢复，不能因为 {@code daemon} 为空直接退出。
     */
    public static boolean shouldDaemonStayAlive(boolean lsposedMode,
            String daemonServicesRaw,
            boolean appDisableEnabled,
            int ruleCount,
            boolean hasPausedSnapshot) {
        if (lsposedMode) {
            return false;
        }
        if (!parseEnabledServices(daemonServicesRaw).isEmpty()) {
            return true;
        }
        return (appDisableEnabled && ruleCount > 0) || hasPausedSnapshot;
    }

    // ── 规则与快照序列化（纯文本格式，零外部库依赖，天然适配单测） ─────────

    /** 序列化规则表为多行文本：{@code pkg|ALL} 或 {@code pkg|SPECIFIC|c1:c2}。 */
    public static String serializeRules(Map<String, Rule> rules) {
        if (rules == null || rules.isEmpty()) {
            return "";
        }
        TreeMap<String, Rule> sorted = new TreeMap<>(rules);
        StringBuilder sb = new StringBuilder();
        for (Rule rule : sorted.values()) {
            if (rule == null || rule.packageName.isEmpty()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(rule.packageName).append('|');
            if (rule.mode == Mode.SPECIFIC) {
                sb.append("SPECIFIC|");
                TreeSet<String> sortedServices = new TreeSet<>(rule.specificServices);
                sb.append(formatEnabledServices(sortedServices));
            } else {
                sb.append("ALL");
            }
        }
        return sb.toString();
    }

    /** 解析多行规则文本为有序规则映射（忽略空行与畸形行）。 */
    public static Map<String, Rule> parseRules(String raw) {
        LinkedHashMap<String, Rule> result = new LinkedHashMap<>();
        if (raw == null || raw.trim().isEmpty()) {
            return result;
        }
        for (String line : raw.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] parts = trimmed.split("\\|", 3);
            String pkg = parts[0].trim();
            if (pkg.isEmpty()) {
                continue;
            }
            if (parts.length >= 2 && "SPECIFIC".equalsIgnoreCase(parts[1].trim())) {
                String servicesRaw = parts.length >= 3 ? parts[2] : "";
                result.put(pkg, Rule.disableSpecific(pkg, parseEnabledServices(servicesRaw)));
            } else {
                result.put(pkg, Rule.disableAll(pkg));
            }
        }
        return result;
    }

    /** 序列化当前暂停快照：{@code pkg|c1:c2}（允许服务列表为空，表示正在目标应用内但原本无开启服务）。 */
    public static String serializeSnapshot(PauseSnapshot snapshot) {
        if (snapshot == null || snapshot.pausedPackage.isEmpty()) {
            return "";
        }
        return snapshot.pausedPackage + "|" + formatEnabledServices(snapshot.pausedServices);
    }

    /** 解析持久化暂停快照；为空或格式非法时返回 {@code null}。 */
    public static PauseSnapshot parseSnapshot(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        int sep = raw.indexOf('|');
        if (sep <= 0) {
            return null;
        }
        String pkg = raw.substring(0, sep).trim();
        if (pkg.isEmpty()) {
            return null;
        }
        String servicesRaw = sep + 1 < raw.length() ? raw.substring(sep + 1) : "";
        return new PauseSnapshot(pkg, parseEnabledServices(servicesRaw));
    }

    /**
     * 将旧版“按服务配置白名单应用”迁移为新版按应用规则（仅首次迁移使用）。
     * 保留每条旧配置中精确绑定的服务范围（{@link Mode#SPECIFIC}），避免老用户升级后配置丢失。
     */
    public static Map<String, Rule> migrateLegacyWhitelistRules(String legacyWhitelistServices,
            Map<String, String> perServiceApps) {
        LinkedHashMap<String, LinkedHashSet<String>> pkgToServices = new LinkedHashMap<>();
        if (legacyWhitelistServices == null || legacyWhitelistServices.isEmpty() || perServiceApps == null) {
            return Collections.emptyMap();
        }
        LinkedHashSet<String> enabledServices = parseEnabledServices(legacyWhitelistServices);
        for (String svc : enabledServices) {
            String appsRaw = perServiceApps.get(svc);
            if (appsRaw == null || appsRaw.trim().isEmpty()) {
                continue;
            }
            for (String token : appsRaw.split(",")) {
                String pkg = token.trim();
                if (pkg.isEmpty()) {
                    continue;
                }
                LinkedHashSet<String> set = pkgToServices.get(pkg);
                if (set == null) {
                    set = new LinkedHashSet<>();
                    pkgToServices.put(pkg, set);
                }
                set.add(svc);
            }
        }
        LinkedHashMap<String, Rule> migrated = new LinkedHashMap<>();
        for (Map.Entry<String, LinkedHashSet<String>> entry : pkgToServices.entrySet()) {
            migrated.put(entry.getKey(), Rule.disableSpecific(entry.getKey(), entry.getValue()));
        }
        return migrated;
    }

    private static Set<String> normalizeSet(Set<String> input) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (input != null) {
            for (String s : input) {
                String norm = normalizeComponent(s);
                if (!norm.isEmpty()) {
                    out.add(norm);
                }
            }
        }
        return Collections.unmodifiableSet(out);
    }

    private static String trimOrEmpty(String s) {
        return s == null ? "" : s.trim();
    }
}
