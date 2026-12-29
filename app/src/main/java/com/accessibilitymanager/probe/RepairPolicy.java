package com.accessibilitymanager.probe;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 无障碍自动修复的策略计算辅助类（无 Android / Xposed 框架依赖，便于单元测试验证）：
 * 1. 开机与首次连接启动潮冷却期计算；
 * 2. 强杀进程时的系统/自身包名排除与同包冷却防连环双杀判定；
 * 3. 重构后的状态机时序、连接寿命与快速失败退避策略；
 * 4. 目标包可用性三态（卸载 / 冻结禁用 / 正常）判定，供管理器与模块共用。
 */
public final class RepairPolicy {

    // ── 包可用性三态 ──────────────────────────────────────────────────
    // 与 PackageManager.COMPONENT_ENABLED_STATE_* 的数值解耦，避免纯逻辑测试依赖 Android SDK。
    public static final int PKG_STATE_UNINSTALLED = 0;
    public static final int PKG_STATE_ENABLED = 1;
    public static final int PKG_STATE_DISABLED = 2;

    // PackageManager 的启用状态常量取值（Android 框架固定值）
    private static final int ENABLED_SETTING_DEFAULT = 0;
    private static final int ENABLED_SETTING_ENABLED = 1;
    private static final int ENABLED_SETTING_DISABLED = 2;
    private static final int ENABLED_SETTING_DISABLED_USER = 3;
    private static final int ENABLED_SETTING_DISABLED_UNTIL_USED = 4;

    static final long BOOT_GRACE_MS = 90_000L;
    static final long BOOT_FIRST_CONNECT_WINDOW_MS = 180_000L;
    static final long BOOT_WAVE_GRACE_MS = 30_000L;
    static final long PACKAGE_KILL_COOLDOWN_MS = 10_000L;

    // ── 省电 / 超级省电与一键暂停策略 ─────────────────────────────────
    public static final int POWER_PAUSE_NONE = 0;
    public static final int POWER_PAUSE_NORMAL = 1;
    public static final int POWER_PAUSE_SUPER = 2;

    /**
     * 退出省电/超级省电后延迟巡检时间（2s）：
     * 超级省电退出瞬间系统刚切回主桌面，部分后台服务正在由系统/ROM 重建拉起，
     * 延后 2s 再做全量对账，避免在冷启动半途中误判未绑定并重复关开。
     */
    static final long POWER_SAVE_RESUME_DELAY_MS = 2_000L;

    /**
     * 一键恢复写入 ENABLED_ACCESSIBILITY_SERVICES 后的延迟绑定巡检时间（1.5s）：
     * 让 AMS 完成批处理 bindLocked/initializeService，再由状态机自动补拉仍未绑定成功的服务。
     */
    static final long ONE_KEY_RESUME_SYNC_DELAY_MS = 1_500L;

    static final int SETTINGS_TABLE_SYSTEM = 0;
    static final int SETTINGS_TABLE_SECURE = 1;
    static final int SETTINGS_TABLE_GLOBAL = 2;

    /** 跨 ROM 超级省电 Settings 键规格：包含所在表与键名，用于零轮询精确 URI 监听与按需读取。 */
    static final class SuperPowerKeySpec {
        final int table;
        final String key;

        SuperPowerKeySpec(int table, String key) {
            this.table = table;
            this.key = key;
        }
    }

    /**
     * ColorOS 系（OPPO / 一加 OnePlus / 真我 Realme，含 ColorOS / RealmeUI / OxygenOS）
     * 超级省电模式 Settings 键列表：
     * - System.super_powersave_mode_state：超级省电模式主状态（"1" 为开启）
     * - System.super_powersave_launcher_enter：进入超级省电桌面标记（"1" 为开启）
     *
     * <p>1. 解决的真实场景与 OEM 行为：并非所有 Android 设备都有超级省电模式，且不同厂商的私有
     *    Settings 键名与语义各异；当前仅在 ColorOS 体系设备（OPPO / 一加 / 真我）上实测确认了上述
     *    两个键，故超级省电识别收窄至 ColorOS 系设备，避免在未实测品牌或类原生 ROM 上盲目监听私有键。
     * <p>2. 前置假设与判断边界：注册监听与状态读取前必须先通过 {@link #isColorOsSuperPowerDevice}
     *    校验当前设备/ROM；非 ColorOS 系设备不注册也不读取这些私有键。
     * <p>3. 兜底补偿策略：普通省电暂停仍走 Android 标准 {@code PowerManager.isPowerSaveMode()} 与
     *    {@code Global.low_power} 全机型通用；非 ColorOS 设备开启省电暂停开关后，若系统进入第三方
     *    省电/超级省电时同步置位标准省电，仍会自动暂停并在关闭后恢复巡检。
     */
    static final SuperPowerKeySpec[] SUPER_POWER_KEY_SPECS = {
            new SuperPowerKeySpec(SETTINGS_TABLE_SYSTEM, "super_powersave_mode_state"),
            new SuperPowerKeySpec(SETTINGS_TABLE_SYSTEM, "super_powersave_launcher_enter")
    };

    // ── 普通模式解冻保护 ──────────────────────────────────────────────
    /** 普通模式解冻后保守期：禁止强杀，避免把"刚解冻尚未绑定"误判为崩溃；模块模式不再使用 */
    static final long UNFROZEN_GUARD_MS = 60_000L;

    // ── 服务状态机时序 ────────────────────────────────────────────────
    /** 观察到断开后的 settle 等待：给 AMS 自动重绑/OEM 瞬态恢复留出时间 */
    static final long FSM_SETTLE_MS = 3_000L;
    /** 关开写入完成后的首次绑定校验延迟 */
    static final long FSM_VERIFY_MS = 2_000L;
    /** 修复成功后的稳定性复查延迟，覆盖 OEM 数秒内二次查杀与事件丢失 */
    static final long FSM_STABILITY_MS = 5_000L;
    /** 绑定状态不可读时的重试间隔 */
    static final long FSM_BIND_RETRY_MS = 5_000L;
    /** 绑定状态不可读时最多重试 3 次，之后等服务/配置事件重新触发，避免定时器空转 */
    static final int FSM_MAX_BIND_RETRY_ATTEMPTS = 3;
    /**
     * AMS 正在绑定中（组件仍在 mBindingServices）的有界宽限等待。
     *
     * <p>真实场景（ColorOS 日志实证）：冷启动/重启拉起服务时，AMS 先在 1.5~2s 发起 bindLocked
     * 并将组件加入 mBindingServices，应用冷启动 + onServiceConnected 完成可能需要 2~4s；
     * 若此时 SETTLE(3s) 或 VERIFY(2s) 定时器到点直接发起关开修复，会把健康绑定中途打断并造成“重绑失败”。
     */
    static final long FSM_BINDING_GRACE_MS = 2_000L;
    /** 单轮绑定最多宽限 2 次（合计额外 4s），超时仍未完成绑定再进入退避/关开修复，避免无限等待卡死。 */
    static final int FSM_MAX_BINDING_GRACE_ATTEMPTS = 2;

    // ── 旧连接重复检测 ────────────────────────────────────────────────
    /**
     * 发现“同组件两个 bound 连接”后，不立即解绑，先等 AMS 把
     * mComponentNameToServiceMap 从旧连接切到新连接。
     *
     * <p>真实场景：AMS 的 unbindLocked 会 removeServiceLocked 并重建 map；如果模块在
     * 新连接还没进入 mBoundServices/map 时立即 unbind 旧连接，会和 AMS 的 map 重建赛跑，
     * 甚至反向解绑刚建立的新连接。500ms 覆盖一次 AMS bind/initializeService 的常见延迟。
     */
    static final long CONNECTION_DEDUPE_DELAY_MS = 500L;
    /** 最多再确认 2 次（总计约 1.5s），避免在 AMS 异常时无限重试。 */
    static final int CONNECTION_DEDUPE_MAX_ATTEMPTS = 2;
    /**
     * 清扫旧连接执行 {@code unbindLocked()} 后等待 150ms 再对主连接重调 {@code initializeService()}：
     * 确保应用进程先消费完旧连接释放时发出的 {@code init(null)} / {@code UNBIND_SERVICE}，
     * 主连接的 {@code DO_INIT} 严格成为最后到达的握手消息，从而恢复被清空的客户端 {@code mConnectionId}。
     */
    static final long KEEPER_REINIT_DELAY_MS = 150L;
    /**
     * 同一 {@code (component, keeper)} 主动重握手的冷却时间（3s）：
     * 防止多个清扫路径短时间并发触发重复 {@code initializeService()} 握手引发不必要振荡。
     */
    static final long KEEPER_REINIT_COOLDOWN_MS = 3_000L;

    // ── 连接寿命与快速失败退避 ────────────────────────────────────────
    /** 连接存活超过 30 秒视为健康服务：下一次崩溃按“新故障”处理并清空快速失败计数 */
    static final long HEALTHY_CONNECTION_MS = 30_000L;
    /** 连接存活不足 5 秒视为快速失败：累计计数并逐步拉长下一次修复间隔 */
    static final long SHORT_LIVED_CONNECTION_MS = 5_000L;
    static final int MAX_FAST_FAIL_COUNT = 8;
    /** 快速失败达到 2 次后，后续修复只做关开、不再强杀，避免 OEM 杀循环被强杀放大 */
    static final int FAST_FAIL_KILL_DISABLE_THRESHOLD = 2;
    /**
     * 连续快速失败告警阈值：达到第 5 次（进入 >=30s 长退避区间）时判定为异常循环，
     * 触发单轮一次的用户可见提醒（避开 1~2 次偶发 OEM 瞬态查杀的误报）。
     */
    static final int FAST_FAIL_ALERT_THRESHOLD = 5;
    /** 单服务异常 Toast 最小间隔（30 分钟），防止极端场景下重复打扰用户。 */
    static final long FAST_FAIL_TOAST_COOLDOWN_MS = 30 * 60 * 1000L;
    /**
     * 快速失败退避表（下标为计数）：
     *
     * <p>1. 解决的真实场景与 OEM 行为：目标应用自身启动即崩溃或被 OEM 省电策略持续秒杀时，
     *    若永远停在 30s 封顶无限重试，亮屏/浅睡期间会持续唤醒 SettingsProvider 并反复冷启动进程造成显著耗电。
     * <p>2. 前置假设与判断边界：0/1 次 0s（快速响应偶发崩溃）；2 次 3s；3 次 8s；4 次 15s；
     *    5 次 30s；6 次 60s；7 次 180s；8 次及以上 300s（5 分钟）封顶。
     * <p>3. 兜底补偿策略：不设硬性放弃上限，仍以 5 分钟低频尝试自愈；一旦服务稳定存活满 30s，计数即刻清零。
     */
    private static final long[] REPAIR_BACKOFF_MS = {
            0L, 0L, 3_000L, 8_000L, 15_000L, 30_000L, 60_000L, 180_000L, 300_000L
    };

    private RepairPolicy() {
    }

    /**
     * 把 PackageManager.getApplicationEnabledSetting() 的返回值归一化为三态。
     *
     * <p>场景与边界：
     * <ul>
     *   <li>0(DEFAULT)/1(ENABLED)：包可运行，允许保活与修复；</li>
     *   <li>2(DISABLED)/3(DISABLED_USER)/4(DISABLED_UNTIL_USED)：包不可运行。
     *       冰箱类工具与 `pm disable-user` 冻结使用 3；这几种状态都必须跳过保活与修复，
     *       但**不删除锁定**，等解冻(ACTION_PACKAGE_CHANGED)后自动恢复；</li>
     *   <li>未知取值：按可运行处理，宁可多尝试一次，也不要因为 ROM 私有状态值把正常服务误判为冻结。</li>
     * </ul>
     */
    public static int classifyPackageState(int enabledSetting) {
        switch (enabledSetting) {
            case ENABLED_SETTING_DEFAULT:
            case ENABLED_SETTING_ENABLED:
                return PKG_STATE_ENABLED;
            case ENABLED_SETTING_DISABLED:
            case ENABLED_SETTING_DISABLED_USER:
            case ENABLED_SETTING_DISABLED_UNTIL_USED:
                return PKG_STATE_DISABLED;
            default:
                return PKG_STATE_ENABLED;
        }
    }

    /**
     * 包状态广播到达时是否值得触发一次恢复对账：
     * 只有“已安装且恢复正常启用状态”才代表解冻/重新启用，才需要补回启用列表。
     */
    public static boolean shouldRecoverOnPackageChange(int state) {
        return state == PKG_STATE_ENABLED;
    }

    /** 普通模式解冻后的保守期内禁止强杀；模块模式已删除解冻时间窗。 */
    public static boolean isInUnfrozenGuard(long now, long unfrozenAt) {
        return unfrozenAt > 0L && now >= unfrozenAt && now - unfrozenAt < UNFROZEN_GUARD_MS;
    }

    /**
     * 计算开机冷却期截止时间（elapsedRealtime 毫秒）：
     * 基础冷却 BOOT_GRACE_MS（90s）；若在开机 180s 内首次收到无障碍服务连接（用户解锁后系统开始批量绑定），
     * 则从首个服务连接起至少给予 BOOT_WAVE_GRACE_MS（30s）的缓冲期，等待系统将队列中的慢启动服务自然绑定完毕。
     */
    static long getBootGraceDeadlineMs(long firstConnectAt) {
        if (firstConnectAt > 0L && firstConnectAt <= BOOT_FIRST_CONNECT_WINDOW_MS) {
            return Math.max(BOOT_GRACE_MS, firstConnectAt + BOOT_WAVE_GRACE_MS);
        }
        return BOOT_GRACE_MS;
    }

    static long getRemainingBootGraceMs(long now, long firstConnectAt) {
        long deadline = getBootGraceDeadlineMs(firstConnectAt);
        return now < deadline ? (deadline - now) : 0L;
    }

    /**
     * 基于模块在 system_server 中的启动时刻（moduleStartAt）计算剩余开机/软重启冷却时间，
     * 解决软重启不重置内核 elapsedRealtime 导致开机冷却期失效的问题。
     */
    static long getRemainingBootGraceMs(long now, long moduleStartAt, long firstConnectAt) {
        long relativeNow = moduleStartAt > 0L && now >= moduleStartAt
                ? (now - moduleStartAt)
                : now;
        long relativeFirstConnect = 0L;
        if (firstConnectAt > 0L) {
            relativeFirstConnect = moduleStartAt > 0L && firstConnectAt >= moduleStartAt
                    ? (firstConnectAt - moduleStartAt)
                    : firstConnectAt;
        }
        return getRemainingBootGraceMs(relativeNow, relativeFirstConnect);
    }

    public interface PackageSystemChecker {
        boolean isSystemPackage(String pkg);
    }

    public static boolean isWellKnownSystemPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return true;
        }
        return pkg.equals("android")
                || pkg.startsWith("android.")
                || pkg.startsWith("com.android.")
                || pkg.startsWith("com.coloros.")
                || pkg.startsWith("com.oplus.")
                || pkg.startsWith("com.miui.")
                || pkg.startsWith("com.xiaomi.")
                || pkg.startsWith("com.huawei.")
                || pkg.startsWith("com.honor.")
                || pkg.startsWith("com.samsung.")
                || pkg.startsWith("com.vivo.");
    }

    public static boolean shouldIgnoreApp(boolean ignoreSystem, String pkg,
            PackageSystemChecker checker) {
        if (!ignoreSystem) {
            return false;
        }
        if (isWellKnownSystemPackage(pkg)) {
            return true;
        }
        return checker != null && checker.isSystemPackage(pkg);
    }

    public static String filterOutSystemComponents(String componentsStr,
            boolean ignoreSystem, PackageSystemChecker checker) {
        if (!ignoreSystem || componentsStr == null || componentsStr.isEmpty()) {
            return componentsStr == null ? "" : componentsStr;
        }
        StringBuilder sb = new StringBuilder();
        for (String item : componentsStr.split(",")) {
            String trimmed = item.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int slash = trimmed.indexOf('/');
            String pkg = slash > 0 ? trimmed.substring(0, slash) : trimmed;
            if (isWellKnownSystemPackage(pkg) || (checker != null && checker.isSystemPackage(pkg))) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(',');
            }
            sb.append(trimmed);
        }
        return sb.toString();
    }

    static boolean isSelfOrSystemPackage(String pkg, String contextPkg) {
        if (pkg == null || pkg.isEmpty()) {
            return true;
        }
        if ("android".equals(pkg) || pkg.equals(contextPkg) || isWellKnownSystemPackage(pkg)) {
            return true;
        }
        return pkg.equals("com.accessibilitymanager")
                || pkg.startsWith("com.accessibilitymanager.");
    }

    /**
     * 判断目标组件是否处于“免强杀名单”中，自动兼容 short（pkg/.Cls）与 long（pkg/pkg.Cls）两种写法。
     */
    static boolean isComponentDisabledForKill(String disabledList, String componentKey) {
        if (disabledList == null || disabledList.isEmpty()
                || componentKey == null || componentKey.isEmpty()) {
            return false;
        }
        ComponentKey target = ComponentKey.parse(componentKey);
        if (target == null) {
            return disabledList.contains(componentKey);
        }
        return isAnyComponentDisabledForKill(disabledList, java.util.Collections.singletonList(target));
    }

    /**
     * 判断待修批次成员中是否存在任一位于“免强杀名单”的服务。
     *
     * <p>1. 解决场景：同包多服务中若成员 A 在免强杀名单、成员 B 触发崩溃，仅校验 primaryTrigger
     *    或使用未规范化的 String.contains 会漏检 A 或因 short/long 形式不同而误强杀整包。
     * <p>2. 前置条件与边界：disabledList 支持冒号 `:` 或逗号 `,` 分隔；优先按 {@link ComponentKey}
     *    规范形式比对，无法解析的脏 token 退化为按原始字符串比对。
     * <p>3. 兜底策略：任一成员命中即返回 true，整包修复自动降级为仅关开未绑定成员，不强杀进程。
     */
    static boolean isAnyComponentDisabledForKill(String disabledList,
            Collection<ComponentKey> components) {
        if (disabledList == null || disabledList.isEmpty()
                || components == null || components.isEmpty()) {
            return false;
        }
        Set<ComponentKey> disabledKeys = new LinkedHashSet<>();
        Set<String> rawDisabledTokens = new LinkedHashSet<>();
        for (String raw : disabledList.split("[:,]")) {
            String trimmed = raw == null ? "" : raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            ComponentKey parsed = ComponentKey.parse(trimmed);
            if (parsed != null) {
                disabledKeys.add(parsed);
            } else {
                rawDisabledTokens.add(trimmed);
            }
        }
        for (ComponentKey component : components) {
            if (component == null) {
                continue;
            }
            if (disabledKeys.contains(component)
                    || rawDisabledTokens.contains(component.flatten())
                    || rawDisabledTokens.contains(component.flattenShort())) {
                return true;
            }
        }
        return false;
    }

    static boolean shouldKillPackage(String pkg, String contextPkg, boolean fixMode,
            String disabledList, String componentKey, Long lastPkgKillAt, long now) {
        if (!fixMode) {
            return false;
        }
        if (isComponentDisabledForKill(disabledList, componentKey)) {
            return false;
        }
        if (isSelfOrSystemPackage(pkg, contextPkg)) {
            return false;
        }
        if (lastPkgKillAt != null && now - lastPkgKillAt >= 0
                && now - lastPkgKillAt < PACKAGE_KILL_COOLDOWN_MS) {
            return false;
        }
        return true;
    }

    /**
     * 组合“快速失败 + 整批免强杀校验 + 原有强杀条件”的完整判定，供包级协调器使用。
     */
    static boolean shouldKillPackage(String pkg, String contextPkg, boolean fixMode,
            String disabledList, Collection<ComponentKey> batchCandidates, Long lastPkgKillAt,
            long now, int fastFailCount) {
        if (!shouldUseKillForFastFail(fastFailCount) || !fixMode) {
            return false;
        }
        if (isAnyComponentDisabledForKill(disabledList, batchCandidates)) {
            return false;
        }
        if (isSelfOrSystemPackage(pkg, contextPkg)) {
            return false;
        }
        if (lastPkgKillAt != null && now - lastPkgKillAt >= 0
                && now - lastPkgKillAt < PACKAGE_KILL_COOLDOWN_MS) {
            return false;
        }
        return true;
    }

    /**
     * 计算下一次快速失败计数。
     *
     * <p>场景与边界：
     * <ul>
     *   <li>连接寿命未知（模块热重载/加载前已绑定）：按健康处理，避免一上来就退避；</li>
     *   <li>寿命 >= 30s：健康服务的新故障，清零快速失败计数；</li>
     *   <li>寿命 < 5s：OEM 二次查杀/崩溃循环特征，累计计数；</li>
     *   <li>5s ~ 30s：既不算健康新故障，也不追加快速失败，保持原计数。</li>
     * </ul>
     */
    static int nextFastFailCount(int current, long connectionLifetimeMs) {
        int safeCurrent = Math.max(0, Math.min(current, MAX_FAST_FAIL_COUNT));
        if (connectionLifetimeMs < 0L || connectionLifetimeMs >= HEALTHY_CONNECTION_MS) {
            return 0;
        }
        if (connectionLifetimeMs < SHORT_LIVED_CONNECTION_MS) {
            return Math.min(MAX_FAST_FAIL_COUNT, safeCurrent + 1);
        }
        return safeCurrent;
    }

    /** 连接存活达到健康阈值时，状态机可在 stability/healthy_reset 复查通过后清空快速失败计数。 */
    static boolean shouldResetFastFail(long connectionLifetimeMs) {
        return connectionLifetimeMs >= HEALTHY_CONNECTION_MS;
    }

    /**
     * 计算距离满足 {@link #HEALTHY_CONNECTION_MS}（30s）健康清零的剩余等待毫秒数。
     *
     * <p>1. 解决场景：STABILITY 复查固定在恢复后 5s 触发，而健康清零门槛为 30s；
     *    若不安排二次 HEALTHY_RESET 定时器，fastFailCount 在 5s 复查时永远清不掉。
     * <p>2. 前置条件与边界：当存活已满 30s 返回 0L；否则至少返回 1000ms，防止边界 0ms 定时器忙转。
     */
    static long remainingHealthyResetMs(long connectionLifetimeMs) {
        if (connectionLifetimeMs >= HEALTHY_CONNECTION_MS) {
            return 0L;
        }
        return Math.max(1_000L, HEALTHY_CONNECTION_MS - Math.max(0L, connectionLifetimeMs));
    }

    /** 按快速失败计数返回下一次修复前的额外退避时间；0 表示 settle/verify 后立即修复。 */
    static long repairBackoffMs(int fastFailCount) {
        int index = Math.max(0, Math.min(fastFailCount, REPAIR_BACKOFF_MS.length - 1));
        return REPAIR_BACKOFF_MS[index];
    }

    /**
     * 判断当前快速失败是否应当在本轮故障内触发一次异常告警。
     *
     * <p>1. 解决的真实场景：服务持续崩溃拉不起来时，需要通知用户排查应用自身或系统省电限制，
     *    但每 30s~300s 退避重入一次都要弹提示会造成严重刷屏。
     * <p>2. 前置假设与判断边界：仅当本轮尚未告警（{@code !alreadyAlerted}）且快速失败达到
     *    {@link #FAST_FAIL_ALERT_THRESHOLD}（5 次）时触发；恢复稳定清零计数后可重新获准告警。
     * <p>3. 兜底策略：已告警期间后续退避周期直接静默退避，绝不重复触发。
     */
    static boolean shouldAlertFastFail(int fastFailCount, boolean alreadyAlerted) {
        return !alreadyAlerted && fastFailCount >= FAST_FAIL_ALERT_THRESHOLD;
    }

    /**
     * 判断本次连续快速失败告警是否允许向屏幕弹出 Toast 提示。
     *
     * <p>1. 解决的真实场景：息屏待机期间服务崩溃弹 Toast 用户看不到且会额外唤醒主线程渲染队列；
     *    同一服务短时间反复重启清零又崩溃时也会频繁打扰用户。
     * <p>2. 前置假设与判断边界：必须处于亮屏交互态（{@code interactive}），且距离上次同服务 Toast
     *    已满 {@code cooldownMs}（30 分钟）；时钟回拨（{@code now < lastToastAt}）按冷却过期放行。
     * <p>3. 兜底策略：即使 Toast 被抑制，上层仍会记录持久 {@code 警告} 事件日志供事后排查。
     */
    static boolean shouldShowFastFailToast(boolean interactive, Long lastToastAt,
            long now, long cooldownMs) {
        if (!interactive) {
            return false;
        }
        if (lastToastAt != null && cooldownMs > 0L
                && now >= lastToastAt && now - lastToastAt < cooldownMs) {
            return false;
        }
        return true;
    }

    /**
     * 判断 {@code binderDied} 诊断日志是否需要枚举全系统进程与服务列表。
     *
     * <p>1. 解决的真实场景：{@code getPackageProcessSummary} 会调用 {@code getRunningAppProcesses()}
     *    和 {@code getRunningServices(Integer.MAX_VALUE)}；服务连续快速失败循环期间每次掉线都全量枚举
     *    会带来不必要的 Binder IPC 与 CPU 消耗。
     * <p>2. 前置假设与判断边界：仅在初始崩溃（{@code fastFailCount < 2}）或手动开启调试开关时采集全量进程摘要。
     * <p>3. 兜底策略：高频失败期降级输出 {@code skipped(fastFail=...)} 占位元数据，保留完整状态机流转日志。
     */
    static boolean shouldCollectProcessSummaryOnDeath(int fastFailCount, boolean debugEnabled) {
        return debugEnabled || fastFailCount < FAST_FAIL_KILL_DISABLE_THRESHOLD;
    }

    /**
     * 快速失败达到阈值后禁止强杀：强杀会再次杀死整包进程，
     * 在 OEM 杀循环中容易把同包其他已恢复服务一起带死，形成 A/B 乒乓。
     */
    static boolean shouldUseKillForFastFail(int fastFailCount) {
        return fastFailCount < FAST_FAIL_KILL_DISABLE_THRESHOLD;
    }

    /** 组合“快速失败 + 原有强杀条件”的完整判定，供包级协调器使用。 */
    static boolean shouldKillPackage(String pkg, String contextPkg, boolean fixMode,
            String disabledList, String componentKey, Long lastPkgKillAt, long now,
            int fastFailCount) {
        return shouldUseKillForFastFail(fastFailCount)
                && shouldKillPackage(pkg, contextPkg, fixMode, disabledList,
                componentKey, lastPkgKillAt, now);
    }

    /**
     * 规划同包批处理成员：
     * 只包含“仍在锁定列表且仍在当前启用列表”的同包组件，另加显式触发组件。
     *
     * <p>为什么以当前启用列表为准：
     * 用户可能在崩溃前已经关闭了同包另一个服务，不能因为修复触发组件就把它一起复活；
     * 而 ColorOS force-stop 把整包从启用列表移除时，由 reconcile/restore 路径负责补回，
     * 本方法只负责“崩溃修复”场景的批成员规划。
     */
    static List<ComponentKey> planPackageBatch(String managedList, String enabledList,
            String pkg, ComponentKey trigger) {
        List<ComponentKey> result = new ArrayList<>();
        if (pkg == null || pkg.isEmpty()) {
            return result;
        }
        Set<ComponentKey> managed = new LinkedHashSet<>(EnabledListDelta.parse(managedList));
        Set<ComponentKey> enabled = new LinkedHashSet<>(EnabledListDelta.parse(enabledList));
        Set<ComponentKey> seen = new LinkedHashSet<>();
        for (ComponentKey key : managed) {
            if (pkg.equals(key.getPackageName()) && enabled.contains(key) && seen.add(key)) {
                result.add(key);
            }
        }
        if (trigger != null && pkg.equals(trigger.getPackageName())
                && managed.contains(trigger) && enabled.contains(trigger)
                && seen.add(trigger)) {
            result.add(trigger);
        }
        return result;
    }

    /**
     * 按“本次是否真的会强杀进程”裁剪同包批成员。
     *
     * <p>真实场景与边界：
     * <ul>
     *   <li>allowKill=true：{@code killAppProcesses} 会杀死整包进程，同包所有已启用服务都会断开，
     *       必须整批关开，否则未纳入批次的健康服务会停留在“启用但未绑定”状态；</li>
     *   <li>allowKill=false：只关开当前确认未绑定的成员。MacroDroid 等应用可能同时启用多个
     *       无障碍服务且共享同一进程；健康兄弟服务（尤其按键监听服务）被一起解绑/重绑时，
     *       会重新引入音量键事件延迟，因此不能因为“同包”就无条件整批处理；</li>
     *   <li>unbound 必须由调用方在真正执行修复前按 AMS 当前连接状态计算，不能复用旧快照，
     *       避免把已经自愈的服务再次加入批次。</li>
     * </ul>
     */
    static List<ComponentKey> selectRepairBatch(List<ComponentKey> candidates,
            boolean allowKill, Set<ComponentKey> unbound) {
        List<ComponentKey> result = new ArrayList<>();
        if (candidates == null || candidates.isEmpty()) {
            return result;
        }
        for (ComponentKey key : candidates) {
            if (key == null) {
                continue;
            }
            if (allowKill || (unbound != null && unbound.contains(key))) {
                result.add(key);
            }
        }
        return result;
    }

    /** 重复连接延迟确认的下一步动作。 */
    enum ConnectionDedupeAction {
        /** 等 AMS 的 map 切换/重试 */
        WAIT,
        /** AMS 已指向新连接，可以解绑旧连接 */
        UNBIND_EXISTING,
        /** AMS 仍指向旧连接，新连接是多余绑定，解绑新连接 */
        UNBIND_INCOMING,
        /** 状态不满足/无法判断，放弃本次 dedupe */
        GIVE_UP
    }

    /**
     * 根据 AMS 当前 map、双方 bound 状态和重试次数决定 dedupe 动作。
     *
     * <p>边界与安全原则：
     * <ul>
     *   <li>旧连接已经死了：无需动作；</li>
     *   <li>AMS 已指向 incoming 且 incoming 仍 bound：可以解绑 existing；</li>
     *   <li>AMS 仍指向 existing：说明 AMS 还没切过来，不能解绑 existing；
     *       等重试耗尽后，如果 incoming 也 bound，则解绑 incoming（AMS 不认它是当前连接）；</li>
     *   <li>AMS map 读不到（null/第三方）：先等重试，超时后放弃，绝不在未知状态下动手；</li>
     *   <li>currentIsIncoming=false：模块 map 已被更新的连接替换，放弃，避免操作过期对象。</li>
     * </ul>
     */
    static ConnectionDedupeAction decideConnectionDedupe(boolean existingBound,
            boolean incomingBound, boolean currentIsIncoming, boolean amsPointsIncoming,
            boolean amsPointsExisting, int attempts, int maxAttempts) {
        if (!existingBound) {
            return ConnectionDedupeAction.GIVE_UP;
        }
        if (amsPointsIncoming) {
            if (incomingBound && currentIsIncoming) {
                return ConnectionDedupeAction.UNBIND_EXISTING;
            }
            return ConnectionDedupeAction.GIVE_UP;
        }
        if (amsPointsExisting) {
            if (!incomingBound) {
                return ConnectionDedupeAction.GIVE_UP;
            }
            if (attempts < Math.max(1, maxAttempts)) {
                return ConnectionDedupeAction.WAIT;
            }
            return ConnectionDedupeAction.UNBIND_INCOMING;
        }
        if (attempts < Math.max(1, maxAttempts)) {
            return ConnectionDedupeAction.WAIT;
        }
        return ConnectionDedupeAction.GIVE_UP;
    }

    /**
     * 基于 AMS 真值（mBoundServices + mComponentNameToServiceMap）的全量多连接清扫动作。
     */
    enum MultiConnectionSweepAction {
        /** 当前无多余连接且无待解绑残留连接，无需动作 */
        NONE,
        /** AMS map 尚未稳定指向某个已绑定的主连接，延后重试 */
        WAIT,
        /** 已确认唯一主连接，按 unbindTargets 列表逐一执行 unbindLocked */
        UNBIND_TARGETS,
        /** 重试耗尽仍无法确认唯一主连接，安全放弃本次清扫 */
        GIVE_UP
    }

    /** 一次基于 AMS 真值的多连接清扫决策结果（纯值对象，便于单测）。 */
    static final class MultiConnectionSweepPlan {
        final MultiConnectionSweepAction action;
        final Object keeper;
        final List<Object> unbindTargets;

        MultiConnectionSweepPlan(MultiConnectionSweepAction action, Object keeper,
                List<Object> unbindTargets) {
            this.action = action;
            this.keeper = keeper;
            this.unbindTargets = unbindTargets == null || unbindTargets.isEmpty()
                    ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(unbindTargets));
        }
    }

    /**
     * 基于 AMS 真值（mBoundServices + mComponentNameToServiceMap）规划一次多连接清扫决策。
     *
     * <p>1. 解决的真实场景与 OEM 行为：
     *    <ul>
     *      <li>Android 原生 {@code AccessibilityServiceConnection.binderDied()} 仅将连接移出
     *          {@code mBoundServices} 并置空接口，不会调用 {@code Context.unbindService()}，导致
     *          省电查杀、关开修复或一键暂停/恢复后，同一服务在 AMS 中可能同时累积 2~3 条甚至更多
     *          {@code ConnectionRecord} 与 {@code mBoundServices} 记录（实测 MacroDroid 会同时出现
     *          2 条 Bound + 3 条 ConnectionRecord，导致按键拦截链路重复派发与音量键明显延迟）。</li>
     *      <li>旧实现仅靠单槽位 {@code sConnections} 对比两对象，在 3 连接并发到达、旧连接抢先死亡
     *          或任务合并覆盖时会遗漏第 3 条连接或直接 {@code GIVE_UP}。</li>
     *    </ul>
     * <p>2. 前置假设与判断边界：
     *    <ul>
     *      <li>所有连接均按对象身份（{@code ==}）去重，不依赖 {@code equals()}；</li>
     *      <li>仅当 AMS 的 {@code mComponentNameToServiceMap} 明确指向某条“当前已绑定且位于
     *          {@code mBoundServices} 中”的主连接（keeper）时，才允许对其余多余连接
     *          （{@code mBoundServices} 中 {@code != keeper} 的全部条目 + 尚未解绑的残留死亡候选连接）
     *          执行 {@code unbindLocked()}；这样即使 {@code removeServiceLocked} 重建 map 也能确保主连接存活；</li>
     *      <li>若 map 尚未指向任何已绑定的 {@code mBoundServices} 成员（AMS 正在重建 map 或尚在绑定中），
     *          在存在多余连接或残留候选时返回 {@code WAIT}，最多等待 {@code maxAttempts} 次；
     *          超时仍无法确认唯一主连接时返回 {@code GIVE_UP}，绝不在未知状态下盲目解绑；</li>
     *      <li>若服务已全部崩溃（{@code mBoundServices} 为空且 {@code amsCurrent == null}），绝不盲目解绑
     *          残留连接，等待新主连接建立后再清理或安全放弃。</li>
     *    </ul>
     * <p>3. 兜底补偿策略：
     *    单次 {@code initializeService} 漏网或 {@code GIVE_UP} 后，状态机 {@code STABILITY} 复查、
     *    {@code syncMachines}（含热重载、一键恢复、退出省电、总开关恢复）与手动扫描都会再次触发全量清扫，
     *    确保多连接与僵尸连接不会长期滞留。
     */
    static MultiConnectionSweepPlan planMultiConnectionSweep(
            List<?> boundServicesForComponent,
            Object amsCurrent,
            boolean amsCurrentBound,
            Collection<?> extraStaleCandidates,
            int attempts,
            int maxAttempts) {
        List<Object> uniqueInBound = new ArrayList<>();
        if (boundServicesForComponent != null) {
            for (Object conn : boundServicesForComponent) {
                if (conn != null && !containsIdentity(uniqueInBound, conn)) {
                    uniqueInBound.add(conn);
                }
            }
        }
        List<Object> uniqueExtras = new ArrayList<>();
        if (extraStaleCandidates != null) {
            for (Object conn : extraStaleCandidates) {
                if (conn != null
                        && !containsIdentity(uniqueInBound, conn)
                        && !containsIdentity(uniqueExtras, conn)) {
                    uniqueExtras.add(conn);
                }
            }
        }

        if (amsCurrent != null && amsCurrentBound && containsIdentity(uniqueInBound, amsCurrent)) {
            List<Object> targets = new ArrayList<>();
            for (Object conn : uniqueInBound) {
                if (conn != amsCurrent) {
                    targets.add(conn);
                }
            }
            for (Object conn : uniqueExtras) {
                if (conn != amsCurrent) {
                    targets.add(conn);
                }
            }
            if (targets.isEmpty()) {
                return new MultiConnectionSweepPlan(
                        MultiConnectionSweepAction.NONE, amsCurrent, Collections.emptyList());
            }
            return new MultiConnectionSweepPlan(
                    MultiConnectionSweepAction.UNBIND_TARGETS, amsCurrent, targets);
        }

        if (uniqueInBound.size() <= 1 && uniqueExtras.isEmpty()) {
            return new MultiConnectionSweepPlan(
                    MultiConnectionSweepAction.NONE, null, Collections.emptyList());
        }
        if (attempts < Math.max(1, maxAttempts)) {
            return new MultiConnectionSweepPlan(
                    MultiConnectionSweepAction.WAIT, null, Collections.emptyList());
        }
        return new MultiConnectionSweepPlan(
                MultiConnectionSweepAction.GIVE_UP, null, Collections.emptyList());
    }

    private static boolean containsIdentity(List<?> list, Object target) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == target) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判定是否允许执行“同名服务重复连接去重/主动解绑旧连接”。
     *
     * <p>1. 解决场景：仅检查“忽略系统应用”会让未在锁定列表中的第三方服务、模块停用期间
     * 或演练模式下的服务也被模块主动调用 unbindLocked()，越权干预非托管服务。
     * <p>2. 前置条件与边界：必须同时满足模块已启用、非演练模式、非忽略系统应用且服务在锁定列表中。
     * <p>3. 兜底策略：不满足门控时仅记录普通连接事件，由系统 AMS 自行维护其连接生命周期。
     */
    static boolean shouldAttemptConnectionDedupe(boolean moduleEnabled, boolean dryRun,
            boolean ignoreSystem, boolean managed) {
        return moduleEnabled && !dryRun && !ignoreSystem && managed;
    }

    /**
     * 判定在关开修复或一键暂停移出启用列表时，是否允许提前预清理某个历史僵尸连接。
     *
     * <p>1. 解决的真实场景与 AOSP 行为：Android 在服务 {@code binderDied} 后只把连接从
     *    {@code mBoundServices} 摘除，不会自动 {@code unbindService}；若直接做关开修复并在 500ms
     *    后重新拉起进程，AMS 会创建新连接并把残留的旧连接一起唤醒，导致新旧连接撞进应用内同一个
     *    {@code AccessibilityService} 单例；后续解绑旧连接时又会触发 {@code init(null)} 把客户端
     *    {@code mConnectionId} 置为 {@code NO_ID (-1)}，引起 {@code KeyEventDispatcher} 500ms 音量键超时。
     * <p>2. 前置假设与判断边界：必须满足 {@link #shouldAttemptConnectionDedupe} 全部门控、
     *    未开启调试暂停解绑（{@code !pauseUnbind}）、连接当前已断开（{@code !connectionBound}）
     *    且尚未标记为已解绑（{@code !alreadyMarkedUnbound}）；绝不对当前仍健康绑定的连接预清理。
     * <p>3. 兜底补偿策略：若因开关限制未预清理或由系统自发并发重连产生多连接，后续由
     *    {@link #planMultiConnectionSweep} 清扫旧连接并在 {@link #shouldReinitKeeperAfterSweep}
     *    通过后重建主连接客户端握手。
     */
    static boolean shouldPreUnbindStaleConnection(boolean moduleEnabled, boolean dryRun,
            boolean pauseUnbind, boolean ignoreSystem, boolean managed,
            boolean connectionBound, boolean alreadyMarkedUnbound) {
        return shouldAttemptConnectionDedupe(moduleEnabled, dryRun, ignoreSystem, managed)
                && !pauseUnbind
                && !connectionBound
                && !alreadyMarkedUnbound;
    }

    /**
     * 判定清扫完多余旧连接后，是否需要对保留的主连接（keeper）重调 {@code initializeService()} 重建握手。
     *
     * <p>1. 解决的真实场景与 AOSP 行为：当新旧连接已在同一应用进程内撞车后再事后 {@code unbindLocked}
     *    旧连接时，旧连接的 {@code resetLocked() -> mServiceInterface.init(null, oldId, null)}
     *    会把应用进程内单例 {@code AccessibilityService} 的标量字段 {@code mConnectionId} 清成
     *    {@code NO_ID (-1)}；此后应用无法再回传 {@code setOnKeyEventResult()}，每次按音量键都要硬等
     *    {@code KeyEventDispatcher} 500ms 超时。
     * <p>2. 前置假设与判断边界：仅当本次清扫实际执行了 {@code unbindLocked}（{@code unboundAny}）、
     *    目标连接在 150ms 延迟后仍是 AMS 的 {@code mComponentNameToServiceMap} 当前连接
     *    （{@code keeperStillAmsCurrent}）且仍处于绑定态（{@code keeperStillBound}）时才允许重握手；
     *    同一 {@code keeper} 在 {@code cooldownMs}（3s）冷却期内不重复重握手（时间回拨按过期放行）。
     * <p>3. 兜底补偿策略：若主连接在 150ms 窗口内已切换或掉线，直接安全跳过，由状态机正常接管后续恢复。
     */
    static boolean shouldReinitKeeperAfterSweep(boolean unboundAny,
            boolean keeperStillAmsCurrent, boolean keeperStillBound,
            boolean sameKeeperAsLastReinit, long lastReinitAt, long now, long cooldownMs) {
        if (!unboundAny || !keeperStillAmsCurrent || !keeperStillBound) {
            return false;
        }
        if (sameKeeperAsLastReinit && lastReinitAt > 0L && cooldownMs > 0L
                && now >= lastReinitAt && now - lastReinitAt < cooldownMs) {
            return false;
        }
        return true;
    }

    /**
     * 判断本次 initializeService 事件是否应按重复事件去重丢弃。
     *
     * <p>1. 解决场景：同一服务短时间内可能出现“旧连接 initializeService(false) 失败后，
     * 新连接 300ms 内 initializeService(true) 成功”的时序交错；若仅按 component 去重 1.5s，
     * 会把紧随其后的成功回调吞掉，导致状态机白等 2~3 秒甚至误触发关开。
     * <p>2. 前置条件与边界：仅在窗口内、同一连接对象且成败结果相同时才去重；任何失败→成功切换
     * 或不同连接对象的 initializeService 都不去重。
     * <p>3. 兜底策略：超过 {@code windowMs} 或时间回拨时一律放行，避免漏掉新连接初始化。
     */
    static boolean shouldDedupeInit(long lastAt, boolean lastSuccess, boolean sameConnection,
            long now, boolean currentSuccess, long windowMs) {
        if (lastAt <= 0L || now < lastAt || now - lastAt >= windowMs) {
            return false;
        }
        return sameConnection && lastSuccess == currentSuccess;
    }

    /**
     * 将开机相对毫秒格式化为秒（保留 1 位小数，如 142.3s）
     */
    static String formatUptimeSeconds(long elapsedRealtimeMs) {
        long tenths = Math.max(0L, elapsedRealtimeMs) / 100L;
        return (tenths / 10L) + "." + (tenths % 10L) + "s";
    }

    /**
     * 组合面向用户展示的中文描述与面向 AI/排障的原始技术参数：
     * 格式为 "[分类] 中文描述 | rawKey=val ... up=142.3s"
     */
    static String formatEventLine(String category, String message, String rawMeta,
            long elapsedRealtimeMs) {
        StringBuilder sb = new StringBuilder();
        sb.append('[').append(category).append("] ").append(message);
        sb.append(" | ");
        if (rawMeta != null && !rawMeta.isEmpty()) {
            sb.append(rawMeta).append(' ');
        }
        sb.append("up=").append(formatUptimeSeconds(elapsedRealtimeMs));
        return sb.toString();
    }

    /**
     * 判断当前设备是否属于支持超级省电自动暂停的 ColorOS 系设备（OPPO / 一加 / 真我）。
     *
     * <p>1. 解决的真实场景与 OEM 行为：Android 并非所有设备都有超级省电模式，且不同 OEM 的超级
     *    省电实现差异极大；目前仅在 ColorOS 系（OPPO / OnePlus / Realme 官方 ColorOS / RealmeUI /
     *    OxygenOS）上实测确认了私有 Settings 键，其余品牌与类原生 ROM 不应盲目监听。
     * <p>2. 前置假设与判断边界：
     *    - 优先识别 ColorOS / Oplus ROM 系统属性（{@code ro.build.version.oplusrom}、
     *      {@code ro.build.version.opporom}），任一非空即判定为 ColorOS 系 ROM；
     *    - 若系统属性可读（{@code systemPropsReadable == true}）但两个属性均为空，说明当前是刷了
     *      类原生/第三方 ROM 的设备（例如一加刷 LineageOS/PixelOS），返回 false 避免误判；
     *    - 若应用层因隐藏 API 限制无法读取系统属性（{@code systemPropsReadable == false}），
     *      保守回退到 {@code brand}/{@code manufacturer} 品牌匹配（{@code oppo} / {@code oneplus}
     *      / {@code realme}，忽略大小写）。
     * <p>3. 兜底补偿策略：返回 false 时仅关闭 ColorOS 超级省电私有键识别，普通省电暂停开关与
     *    Android 标准省电模式广播监听不受任何影响。
     */
    public static boolean isColorOsSuperPowerDevice(String brand, String manufacturer,
            String oplusRomVersion, String oppoRomVersion, boolean systemPropsReadable) {
        if (hasNonEmptyText(oplusRomVersion) || hasNonEmptyText(oppoRomVersion)) {
            return true;
        }
        if (systemPropsReadable) {
            return false;
        }
        return isOplusFamilyBrand(brand) || isOplusFamilyBrand(manufacturer);
    }

    private static boolean hasNonEmptyText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private static boolean isOplusFamilyBrand(String value) {
        if (value == null) {
            return false;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return "oppo".equals(normalized)
                || "oneplus".equals(normalized)
                || "realme".equals(normalized);
    }

    /**
     * 判断 Settings 变更回调的 URI 尾段是否属于 ColorOS 系超级省电键。
     *
     * <p>1. 解决场景：Android 原生 {@code PowerManager.isPowerSaveMode()} 无法区分普通省电与
     *    ColorOS 超级省电，需要在 ContentObserver 中精准识别超级省电开关变更事件。
     * <p>2. 前置条件与边界：仅匹配 {@link #SUPER_POWER_KEY_SPECS} 中的 ColorOS 键名，大小写精确匹配。
     * <p>3. 兜底策略：返回 false 时不会触发超级省电状态重算，避免无关系统设置写入引发高频 IPC。
     */
    static boolean isSuperPowerSaveKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        for (SuperPowerKeySpec spec : SUPER_POWER_KEY_SPECS) {
            if (key.equals(spec.key)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断指定 ColorOS 超级省电键当前是否处于开启状态。
     *
     * <p>1. 解决的真实场景与 OEM 行为：ColorOS / RealmeUI / OxygenOS 在进入超级省电时会将
     *    {@code super_powersave_mode_state} 与 {@code super_powersave_launcher_enter} 置为 {@code "1"}，
     *    退出时恢复为 {@code "0"}。
     * <p>2. 前置假设与判断边界：仅认可 {@link #SUPER_POWER_KEY_SPECS} 内的键名；{@code rawValue}
     *    允许前后空白，null 或空串视为未开启。
     * <p>3. 兜底补偿策略：未识别的键名或异常取值一律保守返回 false，绝不因异常取值误停保活。
     */
    static boolean isSuperPowerSaveKeyActive(String key, String rawValue) {
        if (!isSuperPowerSaveKey(key) || rawValue == null) {
            return false;
        }
        String val = rawValue.trim();
        if (val.isEmpty()) {
            return false;
        }
        return "1".equals(val) || "true".equalsIgnoreCase(val);
    }

    /**
     * 归并计算当前的省电暂停状态：优先级 超级省电（默认开启） > 普通省电（受用户开关控制） > 不暂停。
     *
     * <p>1. 解决的真实场景与 OEM 行为：
     *    ColorOS/HyperOS 等系统进入超级省电时往往会同时把系统 {@code low_power} 置为 {@code 1}；
     *    若先判普通省电再判超级省电，或两套开关各自独立覆盖暂停标记，会出现退出超级省电回到普通省电时
     *    状态丢失或默认策略失效的问题。
     * <p>2. 前置假设与判断边界：超级省电无需额外开关，默认始终自动暂停保活；普通省电仅当
     *    {@code pauseInNormalPowerSave == true} 时才暂停保活。
     * <p>3. 兜底补偿策略：当从超级省电切回普通省电且用户开启了普通省电暂停时，直接无缝保持
     *    {@link #POWER_PAUSE_NORMAL} 暂停态而不中断，直到普通省电也关闭再触发恢复巡检。
     */
    static int resolvePowerPauseState(boolean superPowerSaveActive, boolean normalPowerSaveActive,
            boolean pauseInNormalPowerSave) {
        if (superPowerSaveActive) {
            return POWER_PAUSE_SUPER;
        }
        if (normalPowerSaveActive && pauseInNormalPowerSave) {
            return POWER_PAUSE_NORMAL;
        }
        return POWER_PAUSE_NONE;
    }

    /**
     * 判断省电暂停状态切换后是否应当触发“恢复保活 + 延迟崩溃巡检”。
     *
     * <p>只有从任一省电暂停态（{@code POWER_PAUSE_NORMAL}/{@code POWER_PAUSE_SUPER}）完整回到
     * {@link #POWER_PAUSE_NONE} 时才触发巡检；从 {@code SUPER} 切到 {@code NORMAL} 仍在暂停中，不恢复。
     */
    static boolean shouldResumeCheckAfterPowerPause(int prevReason, int nextReason) {
        return prevReason != POWER_PAUSE_NONE && nextReason == POWER_PAUSE_NONE;
    }

    static String powerPauseLabel(int reason) {
        switch (reason) {
            case POWER_PAUSE_SUPER:
                return "super_power_save";
            case POWER_PAUSE_NORMAL:
                return "power_save";
            case POWER_PAUSE_NONE:
            default:
                return "none";
        }
    }

    /**
     * 判断省电暂停状态变化时是否弹出 Toast 提示。
     *
     * <p>1. 解决的真实场景：超级省电关闭后台与无障碍服务影响较大，默认始终用 Toast 告知用户已暂停/已恢复；
     *    普通省电模式切换则尊重用户的「修复提示 Toast」设置，避免打扰关闭了 Toast 的用户。
     * <p>2. 前置假设与判断边界：仅当 {@code prevReason != nextReason} 且未处于开机初始化静默采样时调用；
     *    只要本次迁移涉及超级省电（进入、退出或切换进出超级省电），一律弹 Toast。
     * <p>3. 兜底补偿策略：即使 Toast 被关闭（普通省电场景），{@code [省电]} 持久化事件仍写入模块日志。
     */
    static boolean shouldShowPowerPauseToast(int prevReason, int nextReason,
            boolean userToastEnabled) {
        if (prevReason == nextReason) {
            return false;
        }
        if (prevReason == POWER_PAUSE_SUPER || nextReason == POWER_PAUSE_SUPER) {
            return true;
        }
        return userToastEnabled;
    }

    /**
     * 筛选「一键暂停」应当关闭并写入暂存快照的目标服务列表。
     *
     * <p>1. 解决的真实场景：执行一键暂停时，不仅要关闭当前 {@code ENABLED_ACCESSIBILITY_SERVICES}
     *    中处于开启状态的服务，还可能恰好命中某个正在执行 500ms 关开修复事务（刚被临时移出启用列表、
     *    即将被 re-add）的包级批次成员；若漏掉该成员，暂停后旧事务被中止就再也恢复不回来了。
     * <p>2. 前置假设与判断边界：按 {@link ComponentKey} 规范形式去重并保留顺序；当 {@code ignoreSystem}
     *    为 true 时自动排除自身以外的系统无障碍服务（遵循“忽略系统应用”偏好，避免误关系统核心功能）。
     * <p>3. 兜底补偿策略：无法解析的脏 token 自动跳过，不会因为历史残留脏数据阻塞一键关闭。
     */
    static List<ComponentKey> selectOneKeyPauseTargets(String enabledRaw,
            Collection<ComponentKey> extraCandidates, boolean ignoreSystem,
            PackageSystemChecker checker) {
        List<ComponentKey> result = new ArrayList<>();
        Set<ComponentKey> seen = new LinkedHashSet<>();
        List<ComponentKey> allCandidates = new ArrayList<>(EnabledListDelta.parse(enabledRaw));
        if (extraCandidates != null) {
            allCandidates.addAll(extraCandidates);
        }
        for (ComponentKey key : allCandidates) {
            if (key == null) {
                continue;
            }
            if (shouldIgnoreApp(ignoreSystem, key.getPackageName(), checker)) {
                continue;
            }
            if (seen.add(key)) {
                result.add(key);
            }
        }
        return result;
    }

    /**
     * 把新暂停的服务与既有暂存快照合并去重，生成冒号分隔的持久化快照字符串。
     *
     * <p>1. 解决的真实场景：用户在已一键暂停期间若又手动开启某服务 B 并再次点击一键暂停，
     *    应当把 B 追加进既有快照而不是覆盖丢失原先暂停的服务 A。
     * <p>2. 前置假设与判断边界：按规范形式 {@link ComponentKey#flatten()} 序列化去重。
     * <p>3. 兜底补偿策略：两边均为空时返回空串 {@code ""}。
     */
    static String mergeOneKeySnapshot(String existingSnapshot,
            Collection<ComponentKey> newlyPaused) {
        Set<ComponentKey> merged = new LinkedHashSet<>(EnabledListDelta.parse(existingSnapshot));
        if (newlyPaused != null) {
            for (ComponentKey key : newlyPaused) {
                if (key != null) {
                    merged.add(key);
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        for (ComponentKey key : merged) {
            if (sb.length() > 0) {
                sb.append(':');
            }
            sb.append(key.flatten());
        }
        return sb.toString();
    }

    /**
     * 判断目标组件当前是否处于一键暂停快照中（支持短类名与完整类名等价匹配）。
     *
     * <p>1. 解决的真实场景：一键暂停从“全局停机”升级为“单服务粒度抑制”后，保活引擎仅跳过仍在快照内的
     *    服务，用户在暂停期间手动重新开启或新加锁的其他服务可以立刻恢复正常保活与崩溃修复；
     * <p>2. 前置假设与判断边界：空快照或空组件直接返回 {@code false}；
     * <p>3. 兜底补偿策略：底层复用 {@link EnabledListDelta#contains} 的规范化解析，忽略脏 token。
     */
    static boolean isInOneKeySnapshot(String existingSnapshot, ComponentKey target) {
        if (existingSnapshot == null || existingSnapshot.isEmpty() || target == null) {
            return false;
        }
        return EnabledListDelta.contains(existingSnapshot, target);
    }

    /**
     * 从一键暂停快照中移出单个组件（当用户在一键暂停期间手动重新开启该服务时调用）。
     *
     * <p>1. 解决的真实场景：用户在一键关闭多个服务后，中途决定临时单独开启其中一个服务（甚至加锁）；
     *    若不把它移出快照，保活引擎会继续忽略它，且后续点击一键恢复时还会产生冗余记录；
     * <p>2. 前置假设与判断边界：保持其余未移出服务的原始顺序并按规范形式去重；
     * <p>3. 兜底补偿策略：移除后若快照变空则返回 {@code ""}，自然解除整机的一键暂停横幅状态。
     */
    static String removeFromOneKeySnapshot(String existingSnapshot, ComponentKey target) {
        if (existingSnapshot == null || existingSnapshot.isEmpty()) {
            return "";
        }
        if (target == null) {
            return existingSnapshot;
        }
        StringBuilder sb = new StringBuilder();
        Set<ComponentKey> seen = new LinkedHashSet<>();
        for (ComponentKey item : EnabledListDelta.parse(existingSnapshot)) {
            if (item == null || item.equals(target) || !seen.add(item)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(':');
            }
            sb.append(item.flatten());
        }
        return sb.toString();
    }

    /**
     * 判断锁定托管列表中是否至少存在一个未被一键暂停且未被手动禁用的服务。
     *
     * <p>1. 解决的真实场景：当所有锁定服务均已被一键关闭后，系统把 {@code accessibility_enabled} 置 0
     *    属于预期行为；此时 {@code onAccessibilitySwitchChanged} 不能再强行把主开关拨回 1，而若用户中途
     *    重开并锁定了某个服务，则必须恢复对总开关与退出省电后巡检的守护；
     * <p>2. 前置假设与判断边界：托管列表为空时返回 {@code false}；
     * <p>3. 兜底补偿策略：逐项按 {@link ComponentKey#flatten()} 比对，任意一个处于活跃守护态即返回 {@code true}。
     */
    static boolean hasAnyUnpausedManagedService(String managedRaw,
            String oneKeySnapshotRaw, Set<String> userDisabledFlatKeys) {
        if (managedRaw == null || managedRaw.isEmpty()) {
            return false;
        }
        Set<ComponentKey> pausedSet = new LinkedHashSet<>(EnabledListDelta.parse(oneKeySnapshotRaw));
        for (ComponentKey key : EnabledListDelta.parse(managedRaw)) {
            if (key == null) {
                continue;
            }
            if (pausedSet.contains(key)) {
                continue;
            }
            if (userDisabledFlatKeys != null && userDisabledFlatKeys.contains(key.flatten())) {
                continue;
            }
            return true;
        }
        return false;
    }

    /**
     * 解析并白名单校验通过 ADB Settings 通道（{@code a11y_module_debug_cmd}）下发的调试命令。
     *
     * <p>1. 解决的真实场景：联调与排障时需要通过 {@code adb shell settings put secure} 直接触发
     *    一键暂停/恢复、诊断快照采集（{@code dump_info}）、手动扫描或单服务启停以复现现场。
     * <p>2. 前置假设与判断边界：
     *    - 剥离末尾 {@code #<nonce>} 去重后缀后仅放行白名单指令（{@code one_key_pause}、
     *      {@code one_key_resume}、{@code dump_info}、{@code scan}，以及校验过
     *      {@link ComponentKey#parse} 的 {@code enable:} / {@code disable:}）；
     *    - 拒绝 {@code debug_kill}、{@code enable_module} 等高危或任意配置改写命令；
     *    - 调用方须额外校验全局调试开关已开启（{@code a11y_module_debug == 1}）。
     * <p>3. 兜底补偿策略：任何格式错误、空白串或未命中白名单的命令一律返回 {@code null} 并忽略。
     */
    static String parseDebugCommand(String rawValue) {
        if (rawValue == null) {
            return null;
        }
        String trimmed = rawValue.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        int hash = trimmed.lastIndexOf('#');
        String body = hash >= 0 ? trimmed.substring(0, hash).trim() : trimmed;
        if (body.isEmpty()) {
            return null;
        }
        if ("one_key_pause".equals(body)
                || "one_key_resume".equals(body)
                || "dump_info".equals(body)
                || "scan".equals(body)
                || "reset_perf".equals(body)) {
            return body;
        }
        if (body.startsWith("enable:") || body.startsWith("disable:")) {
            int colon = body.indexOf(':');
            String comp = body.substring(colon + 1).trim();
            if (ComponentKey.parse(comp) != null) {
                return body.substring(0, colon + 1) + comp;
            }
        }
        return null;
    }

    /**
     * 判断本次模块更新是否需要执行 LSPosed {@code system_server} 热重载。
     *
     * <p>1. 解决的真实场景与 LSPosed/ART 行为：开启 {@code autoHotReload=true} 后，每次覆盖安装 APK
     *    都会触发 {@code onHotReloading} 并由 LSPosed 用 {@code InMemoryDexClassLoader} 重新映射整包 Dex
     *    （Debug 包约 10.5MB）进 {@code system_server} 的 {@code [anon:dalvik-DEX data]}；旧代匿名 Dex
     *    在热重载后难以释放，实测连续安装会累加数十至上百 MB 内存/SwapPss。若本次仅修改了 App UI / Activity /
     *    资源，未修改 {@code probe/} 及 {@code META-INF/xposed/}，完全没有必要重载 {@code system_server}。
     * <p>2. 前置假设与判断边界：{@code runningFingerprint} 为当前运行代编译期写入的 {@code BuildConfig.PROBE_FINGERPRINT}，
     *    {@code installedFingerprint} 为新安装 APK 的 {@code AndroidManifest} meta-data；
     *    仅当二者去空白后均非空且完全相等时，才判定为“未改动 system_server 逻辑”并返回 {@code false} 跳过热重载。
     * <p>3. 兜底补偿策略：任一指纹为空、读取失败（例如旧版首次升级或 PackageManager 暂不可用）或指纹不一致时，
     *    一律保守返回 {@code true} 放行热重载，绝不漏掉真正的 {@code system_server} 代码更新。
     */
    static boolean shouldHotReloadForFingerprint(String runningFingerprint,
            String installedFingerprint) {
        if (runningFingerprint == null || installedFingerprint == null) {
            return true;
        }
        String running = runningFingerprint.trim();
        String installed = installedFingerprint.trim();
        if (running.isEmpty() || installed.isEmpty()) {
            return true;
        }
        return !running.equals(installed);
    }

    /**
     * 综合探针指纹与当前运行代健康态，判断是否应放行 LSPosed {@code system_server} 热重载。
     *
     * <p>1. 解决的真实场景与 LSPosed/ART 行为：
     *    若上一轮冷启动或热重载因 ClassLoader 异常、ROM 临时竞态导致 0 挂载或核心保活 Hook
     *    （{@code binderDied} / {@code initializeService}）未挂齐，此时即便覆盖安装的是同指纹 APK，
     *    若继续按“指纹相同跳过”拦截，就会把运行代永久锁死在 0 Hook 降级状态直到重启。
     * <p>2. 前置假设与判断边界：
     *    仅当“探针指纹完全一致”<b>且</b>“当前运行代核心 Hook 完整挂载（{@code coreHooksMounted == true}）
     *    且已挂载总数大于 0”时，才允许跳过热重载以节省 Dex 匿名内存。
     * <p>3. 兜底补偿策略：
     *    一旦运行代处于未挂齐核心 Hook 或 0 挂载状态，无条件返回 {@code true} 放行热重载，
     *    允许通过同指纹覆盖安装完成自愈。
     */
    static boolean shouldAllowHotReload(String runningFingerprint,
            String installedFingerprint,
            boolean coreHooksMounted,
            int mountedHookCount) {
        if (!coreHooksMounted || mountedHookCount <= 0) {
            return true;
        }
        return shouldHotReloadForFingerprint(runningFingerprint, installedFingerprint);
    }

    /**
     * 规范化 {@code Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES} 的读取结果，
     * 严格区分“真实读取失败”与“设置项不存在（等价于空列表）”。
     *
     * <p>1. 解决的真实场景与 OEM 行为：
     *    小米 HyperOS 3（Android 15）等 ROM 在最后一个已启用的无障碍服务崩溃或被关闭时，
     *    会直接删除 {@code enabled_accessibility_services} 设置项并将 {@code accessibility_enabled}
     *    置 0；此时 {@code Settings.Secure.getString} 正常返回 {@code null} 且不抛异常。
     *    若将此 {@code null} 直接当作“读取失败”，会导致 {@code onEnabledListChanged}、
     *    {@code syncMachines}、状态快照、{@code flushPendingRestores} 与一键暂停全线跳过，
     *    单服务场景下锁定服务被系统杀掉后无法自动补回。
     * <p>2. 前置假设与判断边界：
     *    - {@code contextAvailable == false}（系统上下文尚未就绪）或 {@code readFailed == true}
     *      （{@code ContentResolver} 读取抛出异常）：属于真实不可读，必须返回 {@code null}，
     *      绝不降级为空串，防止 {@code SettingsProvider} 异常时把现有服务误清空。
     *    - {@code contextAvailable == true && !readFailed && rawValue == null}：代表查询正常完成且
     *      该键在数据库中不存在，规范化返回空字符串 {@code ""}，与 {@link SettingsWriter} 契约一致。
     *    - 其余情况原样返回 {@code rawValue}。
     * <p>3. 兜底补偿策略：
     *    当本方法返回 {@code null} 时，{@link SettingsWriter} 拒绝写入（{@code READ_FAILED}），
     *    {@link PackageRepairCoordinator} 跳过本次写入并保留延迟重试（如 {@code flushPendingRestores}
     *    重试队列与 {@code repair_read_failed} 3 秒延迟同步），待系统恢复可读后自动补偿。
     */
    static String normalizeEnabledServicesRead(boolean contextAvailable,
            String rawValue, boolean readFailed) {
        if (!contextAvailable || readFailed) {
            return null;
        }
        return rawValue == null ? "" : rawValue;
    }

    /**
     * 格式化 {@code ENABLED_ACCESSIBILITY_SERVICES} 读取失败时的可读日志原因。
     *
     * <p>仅在 {@link #normalizeEnabledServicesRead} 返回 {@code null} 时调用，
     * 清晰区分“查询抛出异常”与“系统上下文尚未就绪”，便于排障时一眼识别失败根因。
     */
    static String formatEnabledReadFailureReason(boolean contextAvailable, Throwable readError) {
        if (readError != null) {
            return "启用列表读取异常: " + readError;
        }
        if (!contextAvailable) {
            return "系统上下文未就绪";
        }
        return "启用列表读取失败";
    }
}

