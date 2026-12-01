package com.accessibilitymanager.probe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 单个无障碍服务的修复状态机（纯逻辑，无 Android / Xposed 依赖）。
 *
 * <p>重构背景：
 * 旧实现用 sSuppressUntil、sSelfRemovedUntil、sManualHiddenUntil、sPendingCheck、
 * sVerifyRun、sStabilityRun、sCheckRetries 等十几份时间窗口/任务表，隐式表达服务当前阶段。
 * 每个事件处理函数都要同时检查多份表，导致同包多服务、抑制期二次查杀、用户关闭竞态等场景
 * 互相叠加，分支快速膨胀。
 *
 * <p>本类把“服务现在处于什么阶段”显式建模为状态，把“下一步做什么”显式建模为效果（Effect）。
 * 所有输入都来自事件 + 快照，所有时间都来自快照/事件，不直接读取系统时钟，便于单元测试。
 *
 * <p>线程模型：
 * 状态机本身不做同步，约定只由单线程事件循环调用；因此不需要全局保护锁。
 * 唯一需要串行的是 Settings 的 read-modify-write，由 {@link SettingsWriter} 负责。
 */
final class ServiceRepairStateMachine {

    /**
     * 服务生命周期状态。
     *
     * <p>状态不要与“绑定状态”混淆：
     * BOUND 表示最近一次已知连接是健康的；SUSPECT 表示观察到断开但还没确认是否真死；
     * REPAIRING 表示已加入包级事务，此期间的断开是预期行为。
     */
    enum State {
        /** 不在锁定列表，或系统应用被忽略：不参与任何修复 */
        UNMANAGED,
        /** 用户明确关闭：不得复活，直到用户重新开启/重新加入锁定列表 */
        DISABLED,
        /** 模块被关闭：暂停所有修复，保留已有状态，模块重新启用后重新评估 */
        SUSPENDED,
        /** 最近一次已知连接健康 */
        BOUND,
        /** 观察到断开，等待 AMS 自愈/OEM 瞬态恢复 */
        SUSPECT,
        /** 已确认未绑定且允许修复，等待包级协调器收编 */
        NEEDS_REPAIR,
        /** 正在执行包级关开/强杀事务；此期间的断开是预期行为 */
        REPAIRING,
        /** 关开写入已完成，等待绑定校验 */
        VERIFYING,
        /** 快速失败退避中，定时器到点后重新评估 */
        BACKOFF,
        /** 锁定服务从启用列表消失（OEM force-stop/外部移除），只做 delta 补回，不强杀 */
        RESTORING
    }

    /** 状态机自己持有的定时器类型；每个服务最多只有一个有效定时器。 */
    enum TimerType {
        /** 断开后的 settle 等待 */
        SETTLE,
        /** 关开写入后的绑定校验 */
        VERIFY,
        /** 修复成功后的稳定性复查 */
        STABILITY,
        /** 快速失败后等待连接存活满 30s 再清零计数 */
        HEALTHY_RESET,
        /** 快速失败退避 */
        BACKOFF,
        /** 开机/解锁启动潮冷却，期间不修复 */
        BOOT_GRACE,
        /** 绑定状态不可读时的重试 */
        BIND_RETRY,
        /** AMS 正在绑定中（mBindingServices 包含该组件）的有界宽限等待 */
        BINDING_GRACE
    }

    /** 状态机向外部执行层发出的动作；执行层负责真正的 Settings 写入、强杀、日志/Toast。 */
    enum ActionType {
        /** 取消该服务当前所有定时器 */
        CANCEL_TIMERS,
        /** 安排一个带 generation 的定时器 */
        SCHEDULE_TIMER,
        /** 请求包级协调器收编修复（可带 allowKill 策略） */
        REQUEST_REPAIR,
        /** 请求 delta 补回启用列表（不加强杀） */
        REQUEST_RESTORE,
        /** 清除 AMS 的 crashed 标记 */
        CLEAR_CRASHED_MARKER,
        /** 服务从故障状态恢复；执行层据此记录日志/决定是否 Toast */
        NOTIFY_RECOVERED,
        /** 连续快速失败达到长退避阈值；执行层记录警告日志并在满足亮屏与冷却条件时弹单次 Toast */
        NOTIFY_FAST_FAIL,
        /** 用户关闭/移出锁定列表时，通知包级协调器把该成员从当前批次移除 */
        REMOVE_FROM_BATCH
    }

    /** 一个待执行效果。只有 SCHEDULE_TIMER 会携带 timerType/delay/generation。 */
    static final class Effect {
        private final ActionType type;
        private final TimerType timerType;
        private final long delayMs;
        private final long generation;
        private final boolean allowKill;
        private final String reason;

        private Effect(ActionType type, TimerType timerType, long delayMs, long generation,
                boolean allowKill, String reason) {
            this.type = type;
            this.timerType = timerType;
            this.delayMs = delayMs;
            this.generation = generation;
            this.allowKill = allowKill;
            this.reason = reason;
        }

        static Effect cancel(String reason) {
            return new Effect(ActionType.CANCEL_TIMERS, null, 0L, 0L, false, reason);
        }

        static Effect timer(TimerType timerType, long delayMs, String reason) {
            return new Effect(ActionType.SCHEDULE_TIMER, timerType, Math.max(0L, delayMs),
                    0L, false, reason);
        }

        static Effect requestRepair(boolean allowKill, String reason) {
            return new Effect(ActionType.REQUEST_REPAIR, null, 0L, 0L, allowKill, reason);
        }

        static Effect requestRestore(String reason) {
            return new Effect(ActionType.REQUEST_RESTORE, null, 0L, 0L, false, reason);
        }

        static Effect clearCrashedMarker() {
            return new Effect(ActionType.CLEAR_CRASHED_MARKER, null, 0L, 0L, false, null);
        }

        static Effect notifyRecovered() {
            return new Effect(ActionType.NOTIFY_RECOVERED, null, 0L, 0L, false, null);
        }

        static Effect notifyFastFail(long backoffMs, String reason) {
            return new Effect(ActionType.NOTIFY_FAST_FAIL, null, Math.max(0L, backoffMs),
                    0L, false, reason);
        }

        static Effect removeFromBatch() {
            return new Effect(ActionType.REMOVE_FROM_BATCH, null, 0L, 0L, false, null);
        }

        ActionType getType() {
            return type;
        }

        TimerType getTimerType() {
            return timerType;
        }

        long getDelayMs() {
            return delayMs;
        }

        long getGeneration() {
            return generation;
        }

        boolean isAllowKill() {
            return allowKill;
        }

        String getReason() {
            return reason;
        }

        Effect withGeneration(long value) {
            if (type != ActionType.SCHEDULE_TIMER) {
                return this;
            }
            return new Effect(type, timerType, delayMs, value, allowKill, reason);
        }
    }

    /** 一次事件处理结果：状态迁移、generation 和需要执行的效果列表。 */
    static final class Transition {
        private final State from;
        private final State to;
        private final long generation;
        private final List<Effect> effects;

        Transition(State from, State to, long generation, List<Effect> effects) {
            this.from = from;
            this.to = to;
            this.generation = generation;
            this.effects = Collections.unmodifiableList(new ArrayList<>(effects));
        }

        State getFrom() {
            return from;
        }

        State getTo() {
            return to;
        }

        long getGeneration() {
            return generation;
        }

        List<Effect> getEffects() {
            return effects;
        }

        boolean isNoOp() {
            return from == to && effects.isEmpty();
        }

        boolean hasEffect(ActionType type) {
            return findEffect(type) != null;
        }

        Effect findEffect(ActionType type) {
            for (Effect effect : effects) {
                if (effect.getType() == type) {
                    return effect;
                }
            }
            return null;
        }

        Effect findTimer(TimerType type) {
            for (Effect effect : effects) {
                if (effect.getType() == ActionType.SCHEDULE_TIMER
                        && effect.getTimerType() == type) {
                    return effect;
                }
            }
            return null;
        }
    }

    /**
     * 事件发生时刻的外部世界快照。
     *
     * <p>约定：快照必须反映“事件已经应用之后”的世界状态，例如 USER_ENABLE 时
     * userDisabled 必须为 false；否则全局门控会仍然把服务按关闭处理。
     *
     * <p>默认值全部取 false 的保守语义：调用方漏填字段时状态机倾向于“不修复”，
     * 避免因为快照构造错误去复活不该复活的服务。
     */
    static final class Snapshot {
        boolean managed;
        boolean moduleEnabled;
        boolean inEnabledList;
        boolean bound;
        boolean bindCheckAvailable;
        boolean userDisabled;
        boolean bootGraceActive;
        long bootGraceRemainingMs;
        boolean bindingInProgress;
        boolean dryRun;
        long now;
    }

    /** 状态机输入事件。 */
    static final class Event {
        enum Type {
            SYNC,
            BINDER_DIED,
            INITIALIZED,
            ENABLED_LIST_CHANGED,
            MANAGED_CHANGED,
            USER_DISABLE,
            USER_ENABLE,
            MODULE_DISABLED,
            MODULE_ENABLED,
            TIMER,
            PACKAGE_REPAIR_STARTED,
            PACKAGE_REPAIR_APPLIED,
            PACKAGE_REPAIR_FAILED
        }

        private final Type type;
        private boolean success;
        private boolean newerConnectionBound;
        private TimerType timerType;
        private long generation;

        private Event(Type type) {
            this.type = type;
        }

        static Event sync() {
            return new Event(Type.SYNC);
        }

        static Event binderDied(boolean newerConnectionBound) {
            Event event = new Event(Type.BINDER_DIED);
            event.newerConnectionBound = newerConnectionBound;
            return event;
        }

        static Event initialized(boolean success) {
            Event event = new Event(Type.INITIALIZED);
            event.success = success;
            return event;
        }

        static Event enabledListChanged() {
            return new Event(Type.ENABLED_LIST_CHANGED);
        }

        static Event managedChanged() {
            return new Event(Type.MANAGED_CHANGED);
        }

        static Event userDisable() {
            return new Event(Type.USER_DISABLE);
        }

        static Event userEnable() {
            return new Event(Type.USER_ENABLE);
        }

        static Event moduleDisabled() {
            return new Event(Type.MODULE_DISABLED);
        }

        static Event moduleEnabled() {
            return new Event(Type.MODULE_ENABLED);
        }

        static Event timer(TimerType timerType, long generation) {
            Event event = new Event(Type.TIMER);
            event.timerType = timerType;
            event.generation = generation;
            return event;
        }

        static Event packageRepairStarted() {
            return new Event(Type.PACKAGE_REPAIR_STARTED);
        }

        static Event packageRepairApplied() {
            return new Event(Type.PACKAGE_REPAIR_APPLIED);
        }

        static Event packageRepairFailed() {
            return new Event(Type.PACKAGE_REPAIR_FAILED);
        }

        Type getType() {
            return type;
        }

        boolean isSuccess() {
            return success;
        }

        boolean isNewerConnectionBound() {
            return newerConnectionBound;
        }

        TimerType getTimerType() {
            return timerType;
        }

        long getGeneration() {
            return generation;
        }
    }

    private State state = State.UNMANAGED;
    private long generation;
    private long boundAt;
    private int fastFailCount;
    private boolean fastFailAlerted;
    private int bindRetryAttempts;
    private int bindingGraceAttempts;
    private long lastDeathAt;

    State getState() {
        return state;
    }

    long getGeneration() {
        return generation;
    }

    long getBoundAt() {
        return boundAt;
    }

    int getFastFailCount() {
        return fastFailCount;
    }

    boolean isFastFailAlerted() {
        return fastFailAlerted;
    }

    long getLastDeathAt() {
        return lastDeathAt;
    }

    /**
     * 处理一个事件并返回迁移结果。
     *
     * <p>防御性约定：
     * - event/snapshot 为 null 时返回 no-op，绝不让 system_server 内的状态机因空指针抛异常；
     * - 过期定时器（generation 不匹配）直接忽略，避免旧 verify/stability 穿透到新状态；
     * - 模块停用、未锁定、用户关闭三个全局门控优先于所有事件，防止复活不该复活的服务。
     */
    Transition handle(Event event, Snapshot snapshot) {
        State from = state;
        if (event == null || snapshot == null) {
            return noop(from);
        }
        if (event.getType() == Event.Type.TIMER
                && event.getGeneration() != generation) {
            return noop(from);
        }

        // 显式关闭/停用事件优先于快照门控，避免调用方漏更新快照时继续修复
        if (event.getType() == Event.Type.MODULE_DISABLED) {
            return toSuspended(from);
        }
        if (event.getType() == Event.Type.USER_DISABLE) {
            return toDisabled(from);
        }

        if (!snapshot.moduleEnabled) {
            return toSuspended(from);
        }
        if (!snapshot.managed) {
            return toUnmanaged(from);
        }
        if (snapshot.userDisabled) {
            return toDisabled(from);
        }

        switch (event.getType()) {
            case SYNC:
            case MANAGED_CHANGED:
            case MODULE_ENABLED:
                return handleSync(snapshot, from);
            case BINDER_DIED:
                return handleBinderDied(event, snapshot, from);
            case INITIALIZED:
                return handleInitialized(event, snapshot, from);
            case ENABLED_LIST_CHANGED:
                return handleEnabledListChanged(snapshot, from);
            case USER_ENABLE:
                return handleUserEnable(snapshot, from);
            case TIMER:
                return handleTimer(event, snapshot, from);
            case PACKAGE_REPAIR_STARTED:
                return handlePackageStarted(snapshot, from);
            case PACKAGE_REPAIR_APPLIED:
                return handlePackageApplied(from);
            case PACKAGE_REPAIR_FAILED:
                return handlePackageFailed(from);
            default:
                return noop(from);
        }
    }

    private Transition handleSync(Snapshot snapshot, State from) {
        // 1. 解决场景：包级事务进行中（REPAIRING）或成员已入包级修复队列（NEEDS_REPAIR）、
        //    正在等待校验/退避（VERIFYING/BACKOFF）时，管理器 onResume/配置同步或定时扫描会投递 SYNC。
        // 2. 前置条件与边界：
        //    - REPAIRING 期间的移除/断开均为预期行为，完全忽略 SYNC；
        //    - NEEDS_REPAIR 成员若已自愈则迁入 BOUND 并通知协调器退队，若从启用列表消失（非开机冷却）
        //      则迁入 RESTORING 并退队，仍在等待队列时返回 no-op 绝不打回 SUSPECT；
        //    - VERIFYING / BACKOFF 成员同理仅在已绑定或缺失时切换，否则保留现有 VERIFY/BACKOFF 定时器；
        //    - RESTORING 在演练模式下不再重复触发补回，避免写日志风暴。
        if (from == State.REPAIRING) {
            return noop(from);
        }
        if (from == State.NEEDS_REPAIR) {
            if (snapshot.bound) {
                return recoveryTransitionWithBatchRemoval(from, snapshot, "sync_bound_while_queued");
            }
            if (!snapshot.inEnabledList && !snapshot.bootGraceActive) {
                return change(from, State.RESTORING, "sync_missing_enabled",
                        Effect.removeFromBatch(),
                        Effect.requestRestore("sync"));
            }
            return noop(from);
        }
        if (from == State.VERIFYING || from == State.BACKOFF) {
            if (snapshot.bound) {
                return recoveryTransition(from, snapshot, "sync_bound");
            }
            if (!snapshot.inEnabledList && !snapshot.bootGraceActive) {
                return change(from, State.RESTORING, "sync_missing_enabled",
                        Effect.requestRestore("sync"));
            }
            return noop(from);
        }
        if (snapshot.bootGraceActive && !snapshot.bound) {
            return change(from, State.SUSPECT, "sync_boot_grace",
                    Effect.timer(TimerType.BOOT_GRACE, bootGraceDelay(snapshot), "sync"));
        }
        if (!snapshot.inEnabledList) {
            if (from == State.RESTORING && snapshot.dryRun) {
                return noop(from);
            }
            return change(from, State.RESTORING, "sync_missing_enabled",
                    Effect.requestRestore("sync"));
        }
        if (snapshot.bound) {
            // 1. 解决场景：管理器每次 onResume/配置对账都会发送 SYNC，若服务刚恢复并处于 BOUND 阶段，
            //    此时仍可能挂着 5 秒 STABILITY 稳定性复查（或 30 秒 HEALTHY_RESET）定时器。
            // 2. 前置条件与边界：仅当状态已为 BOUND 且快照确认 bound==true 时，保持当前状态与 generation 不变，
            //    避免 change() 递增 generation 并下发 CANCEL_TIMERS 把尚在倒计时的定时器提前取消。
            // 3. 兜底策略：若期间发生二次崩溃，binderDied / INITIALIZED(false) 会照常将状态切回 SUSPECT 并重新排期；
            //    若原定时器到期时连接仍健康，则顺手清理 crashed 标记；若状态原本不是 BOUND，仍走 change() 切入 BOUND。
            if (from == State.BOUND) {
                return stay(from, Effect.clearCrashedMarker());
            }
            return change(from, State.BOUND, "sync_bound",
                    Effect.clearCrashedMarker());
        }
        if (!snapshot.bindCheckAvailable) {
            return change(from, State.SUSPECT, "sync_bind_unknown",
                    Effect.timer(TimerType.BIND_RETRY,
                            RepairPolicy.FSM_BIND_RETRY_MS, "sync"));
        }
        return change(from, State.SUSPECT, "sync_settle",
                Effect.timer(TimerType.SETTLE, RepairPolicy.FSM_SETTLE_MS, "sync"));
    }

    private Transition handleBinderDied(Event event, Snapshot snapshot, State from) {
        // 包级事务正在关开/强杀，断开是预期行为；由 PACKAGE_REPAIR_APPLIED 统一进入 VERIFYING
        if (from == State.REPAIRING) {
            return noop(from);
        }
        // 旧连接退役：AMS 中已经有更新连接，清掉可能被写入的 crashed 标记即可
        if (event.isNewerConnectionBound()) {
            if (from == State.BOUND) {
                return stay(from, Effect.clearCrashedMarker());
            }
            if (from == State.NEEDS_REPAIR) {
                return recoveryTransitionWithBatchRemoval(
                        from, snapshot, "old_connection_died_new_bound");
            }
            if (from == State.SUSPECT || from == State.VERIFYING
                    || from == State.BACKOFF || from == State.RESTORING
                    || from == State.DISABLED) {
                return recoveryTransition(from, snapshot, "old_connection_died_new_bound");
            }
            return stay(from, Effect.clearCrashedMarker());
        }
        if (from == State.UNMANAGED || from == State.DISABLED || from == State.SUSPENDED) {
            return noop(from);
        }
        // 已经排队等待修复时，新的断开事件不重复入队；协调器会按批次统一校验
        if (from == State.NEEDS_REPAIR) {
            return noop(from);
        }

        if (from == State.BOUND || from == State.VERIFYING) {
            // VERIFYING 阶段没有 boundAt 说明“修复写入完成但尚未见到有效连接”，
            // 此时再次断开必须按快速失败累计，不能当成“寿命未知=健康”清零；
            // BOUND 阶段的 boundAt 未知则多发生在热重载/加载前已绑定，按健康处理更稳妥。
            long lifetime;
            if (boundAt > 0L) {
                lifetime = Math.max(0L, snapshot.now - boundAt);
            } else {
                lifetime = from == State.VERIFYING ? 0L : -1L;
            }
            fastFailCount = RepairPolicy.nextFastFailCount(fastFailCount, lifetime);
            if (fastFailCount == 0) {
                fastFailAlerted = false;
            }
            boundAt = 0L;
        }
        lastDeathAt = snapshot.now;
        bindingGraceAttempts = 0;
        if (snapshot.bootGraceActive) {
            return change(from, State.SUSPECT, "died_boot_grace",
                    Effect.timer(TimerType.BOOT_GRACE, bootGraceDelay(snapshot), "died"));
        }
        return change(from, State.SUSPECT, "died_settle",
                Effect.timer(TimerType.SETTLE, RepairPolicy.FSM_SETTLE_MS, "died"));
    }

    private Transition handleInitialized(Event event, Snapshot snapshot, State from) {
        if (event.isSuccess()) {
            // 重复 initializeService：不重置 boundAt，也不取消尚未到期的稳定性复查
            if (from == State.BOUND) {
                return stay(from, Effect.clearCrashedMarker());
            }
            if (from == State.NEEDS_REPAIR || from == State.REPAIRING) {
                return recoveryTransitionWithBatchRemoval(from, snapshot, "init_success");
            }
            boundAt = snapshot.now;
            bindRetryAttempts = 0;
            bindingGraceAttempts = 0;
            boolean recovered = from == State.SUSPECT || from == State.VERIFYING
                    || from == State.RESTORING || from == State.BACKOFF
                    || from == State.DISABLED;
            if (recovered) {
                return recoveryTransition(from, snapshot, "init_success");
            }
            return change(from, State.BOUND, "init_success",
                    Effect.clearCrashedMarker());
        }

        // 重绑失败：事务/队列中的服务由协调器统一校验，不在单服务路径重复排期
        if (from == State.REPAIRING || from == State.NEEDS_REPAIR) {
            return noop(from);
        }
        if (from == State.UNMANAGED || from == State.DISABLED || from == State.SUSPENDED) {
            return noop(from);
        }
        if (from == State.VERIFYING || from == State.BOUND) {
            // 修复写入完成后进入 VERIFYING 阶段若立即收到重绑失败（INITIALIZED(false)），
            // 说明新连接未能成功建立；若不累加 fastFailCount，状态机会直接切回 SUSPECT
            // 并以 0ms 退避在 3.5s 后再次关开，在兼容异常或连续重绑失败时形成高频关开风暴。
            long lifetime;
            if (boundAt > 0L) {
                lifetime = Math.max(0L, snapshot.now - boundAt);
            } else {
                lifetime = from == State.VERIFYING ? 0L : -1L;
            }
            fastFailCount = RepairPolicy.nextFastFailCount(fastFailCount, lifetime);
            if (fastFailCount == 0) {
                fastFailAlerted = false;
            }
        }
        boundAt = 0L;
        if (snapshot.bootGraceActive) {
            return change(from, State.SUSPECT, "init_failed_boot_grace",
                    Effect.timer(TimerType.BOOT_GRACE, bootGraceDelay(snapshot), "init_failed"));
        }
        return change(from, State.SUSPECT, "init_failed_settle",
                Effect.timer(TimerType.SETTLE, RepairPolicy.FSM_SETTLE_MS, "init_failed"));
    }

    private Transition handleEnabledListChanged(Snapshot snapshot, State from) {
        // 包级事务自己的移除/回加：不能当成用户关闭或 OEM 移除
        if (from == State.REPAIRING) {
            return noop(from);
        }
        if (!snapshot.inEnabledList) {
            if (from == State.DISABLED || from == State.UNMANAGED
                    || from == State.SUSPENDED) {
                return noop(from);
            }
            if (snapshot.bootGraceActive) {
                if (from == State.NEEDS_REPAIR) {
                    return change(from, State.SUSPECT, "enabled_missing_boot_grace",
                            Effect.removeFromBatch(),
                            Effect.timer(TimerType.BOOT_GRACE,
                                    bootGraceDelay(snapshot), "enabled_changed"));
                }
                return change(from, State.SUSPECT, "enabled_missing_boot_grace",
                        Effect.timer(TimerType.BOOT_GRACE,
                                bootGraceDelay(snapshot), "enabled_changed"));
            }
            if (from == State.RESTORING && snapshot.dryRun) {
                return noop(from);
            }
            // OEM force-stop 会直接把整包服务从启用列表移除；这里只补回，不强杀
            if (from == State.NEEDS_REPAIR) {
                return change(from, State.RESTORING, "enabled_missing",
                        Effect.removeFromBatch(),
                        Effect.requestRestore("enabled_changed"));
            }
            return change(from, State.RESTORING, "enabled_missing",
                    Effect.requestRestore("enabled_changed"));
        }
        // 重新出现在启用列表：用户重新开启、补回写入完成、或外部重新启用
        if (from == State.RESTORING || from == State.DISABLED
                || from == State.UNMANAGED) {
            if (snapshot.bound) {
                return recoveryTransition(from, snapshot, "enabled_present_bound");
            }
            return change(from, State.SUSPECT, "enabled_present_settle",
                    Effect.timer(TimerType.SETTLE, RepairPolicy.FSM_SETTLE_MS,
                            "enabled_present"));
        }
        return noop(from);
    }

    private Transition handleUserEnable(Snapshot snapshot, State from) {
        if (from == State.BOUND) {
            return noop(from);
        }
        if (snapshot.bound) {
            return recoveryTransition(from, snapshot, "user_enable_bound");
        }
        return change(from, State.SUSPECT, "user_enable_settle",
                Effect.timer(TimerType.SETTLE, RepairPolicy.FSM_SETTLE_MS, "user_enable"));
    }

    private Transition handlePackageStarted(Snapshot snapshot, State from) {
        // 全局门控已经保证 managed/moduleEnabled/userDisabled 合法；
        // 这里仍以快照为准，避免批次里混入已被关闭/移出锁定列表的成员。
        if (!snapshot.managed || snapshot.userDisabled || !snapshot.moduleEnabled) {
            return stay(from, Effect.removeFromBatch());
        }
        // 同包健康兄弟服务随触发者一起关开时必须清零旧 boundAt，避免 VERIFYING 期间重绑失败
        // 误用关开前的旧连接寿命，错误把 fastFailCount 清零。
        boundAt = 0L;
        bindingGraceAttempts = 0;
        return change(from, State.REPAIRING, "package_repair_started");
    }

    private Transition handlePackageApplied(State from) {
        if (from != State.REPAIRING) {
            return noop(from);
        }
        return change(from, State.VERIFYING, "package_repair_applied",
                Effect.timer(TimerType.VERIFY, RepairPolicy.FSM_VERIFY_MS, "package_applied"));
    }

    private Transition handlePackageFailed(State from) {
        if (from != State.REPAIRING) {
            return noop(from);
        }
        long delay = RepairPolicy.repairBackoffMs(fastFailCount);
        if (RepairPolicy.shouldAlertFastFail(fastFailCount, fastFailAlerted)) {
            fastFailAlerted = true;
            return change(from, State.BACKOFF, "package_repair_failed",
                    Effect.timer(TimerType.BACKOFF, delay, "package_failed"),
                    Effect.notifyFastFail(delay, "fast_fail_" + fastFailCount));
        }
        return change(from, State.BACKOFF, "package_repair_failed",
                Effect.timer(TimerType.BACKOFF, delay, "package_failed"));
    }

    private Transition handleTimer(Event event, Snapshot snapshot, State from) {
        if (event.getTimerType() == null) {
            return noop(from);
        }
        if (event.getTimerType() == TimerType.STABILITY) {
            if (snapshot.bound) {
                long lifetime = boundAt > 0L
                        ? Math.max(0L, snapshot.now - boundAt) : -1L;
                if (RepairPolicy.shouldResetFastFail(lifetime)) {
                    fastFailCount = 0;
                    fastFailAlerted = false;
                } else if (fastFailCount > 0 && boundAt > 0L) {
                    // 1. 解决场景：STABILITY(5s) 到点时连接尚未满 30s 健康门槛，若不续排一次
                    //    HEALTHY_RESET 定时器，fastFailCount 将永远不会在稳定运行后自动清零。
                    // 2. 前置条件与边界：仅当 fastFailCount > 0 且 boundAt 已知、尚未满 30s 时，
                    //    补排唯一一次 HEALTHY_RESET 定时器等待至满 30s。
                    // 3. 兜底策略：若等待期间发生掉线，binderDied/HEALTHY_RESET_UNBOUND 会照常接管。
                    long remaining = RepairPolicy.remainingHealthyResetMs(lifetime);
                    return change(from, State.BOUND, "stability_schedule_healthy_reset",
                            Effect.clearCrashedMarker(),
                            Effect.timer(TimerType.HEALTHY_RESET, remaining, "healthy_reset"));
                }
                if (from == State.BOUND) {
                    // 确认已绑定时顺手清掉 AMS 可能残留的 crashed 标记，避免设置页显示崩溃
                    return stay(from, Effect.clearCrashedMarker());
                }
                return recoveryTransition(from, snapshot, "stability_ok");
            }
            return evaluateUnbound(snapshot, from, "stability_unbound");
        }
        if (event.getTimerType() == TimerType.HEALTHY_RESET) {
            if (snapshot.bound) {
                long lifetime = boundAt > 0L
                        ? Math.max(0L, snapshot.now - boundAt) : -1L;
                if (RepairPolicy.shouldResetFastFail(lifetime)) {
                    fastFailCount = 0;
                    fastFailAlerted = false;
                }
                if (from == State.BOUND) {
                    return stay(from, Effect.clearCrashedMarker());
                }
                return recoveryTransition(from, snapshot, "healthy_reset_ok");
            }
            return evaluateUnbound(snapshot, from, "healthy_reset_unbound");
        }
        if (event.getTimerType() == TimerType.SETTLE
                || event.getTimerType() == TimerType.VERIFY
                || event.getTimerType() == TimerType.BINDING_GRACE) {
            if (!snapshot.bound
                    && snapshot.bindCheckAvailable
                    && snapshot.inEnabledList
                    && !snapshot.bootGraceActive) {
                // 1. 解决场景（ColorOS 日志 20:25/20:55 实证）：AMS 已发起 bindLocked（处于 mBindingServices）
                //    但目标应用冷启动尚未完成 onServiceConnected；此时若立刻关开修复会打断正在进行的正常绑定。
                // 2. 前置条件与边界：仅在确认“未绑定 + 探测可读 + 仍在启用列表 + 非开机保护期”且
                //    bindingInProgress==true 时宽限，最多宽限 FSM_MAX_BINDING_GRACE_ATTEMPTS(2) 次（每次 2s），
                //    且保留原有 VERIFYING/SUSPECT 阶段语义，暂不累加 fastFailCount。
                // 3. 兜底策略：若 2 次宽限后仍卡在绑定中或系统撤出 mBindingServices，立即清零宽限计数；
                //    若源自 VERIFY 流程则计入 fastFailCount 并进入正常退避/修复决策，绝不无限等待。
                if (snapshot.bindingInProgress
                        && bindingGraceAttempts < RepairPolicy.FSM_MAX_BINDING_GRACE_ATTEMPTS) {
                    bindingGraceAttempts++;
                    State targetState = from == State.VERIFYING ? State.VERIFYING : State.SUSPECT;
                    return change(from, targetState, "binding_grace_" + bindingGraceAttempts,
                            Effect.timer(TimerType.BINDING_GRACE,
                                    RepairPolicy.FSM_BINDING_GRACE_MS, "binding_in_progress"));
                }
                bindingGraceAttempts = 0;
                if (event.getTimerType() == TimerType.VERIFY
                        || (event.getTimerType() == TimerType.BINDING_GRACE && from == State.VERIFYING)) {
                    // 关开修复后的 VERIFY（或宽限耗尽的 VERIFY）到点仍未绑定，且期间未触发 binderDied 或 INITIALIZED(false)：
                    // 按快速失败累计计数，避免在无断开回调的 ROM 上每 2.5s 无退避重复关开；
                    // 注意 fastFailCount=0->1 时 repairBackoffMs(1)==0L，首次校验失败仍会立即重修，第 2 次起逐步退避。
                    fastFailCount = RepairPolicy.nextFastFailCount(fastFailCount, 0L);
                }
            } else {
                bindingGraceAttempts = 0;
            }
        }
        return evaluateUnbound(snapshot, from, "timer_" + event.getTimerType());
    }

    /**
     * 定时器到点后的统一评估：先看是否已恢复，再看环境/配置门控，最后决定重试、退避或请求修复。
     */
    private Transition evaluateUnbound(Snapshot snapshot, State from, String reason) {
        if (from == State.REPAIRING) {
            // 事务进行中不应由单服务定时器介入，等协调器 APPLIED/FAILED
            return noop(from);
        }
        if (snapshot.bound) {
            return recoveryTransition(from, snapshot, reason + "_bound");
        }
        if (snapshot.bootGraceActive) {
            return change(from, State.SUSPECT, reason + "_boot_grace",
                    Effect.timer(TimerType.BOOT_GRACE, bootGraceDelay(snapshot), reason));
        }
        if (!snapshot.inEnabledList) {
            return change(from, State.RESTORING, reason + "_missing_enabled",
                    Effect.requestRestore(reason));
        }
        if (!snapshot.bindCheckAvailable) {
            if (bindRetryAttempts >= RepairPolicy.FSM_MAX_BIND_RETRY_ATTEMPTS) {
                // 绑定状态长期不可读：停止定时器空转，等服务/配置事件重新触发
                return change(from, State.SUSPECT, reason + "_bind_unknown_give_up");
            }
            bindRetryAttempts++;
            return change(from, State.SUSPECT, reason + "_bind_unknown_retry",
                    Effect.timer(TimerType.BIND_RETRY,
                            RepairPolicy.FSM_BIND_RETRY_MS, reason));
        }
        bindRetryAttempts = 0;
        long backoff = RepairPolicy.repairBackoffMs(fastFailCount);
        // BACKOFF 定时器到点时即使还有退避值也要前进，否则会永远停在退避
        if (backoff > 0L && from != State.BACKOFF) {
            if (RepairPolicy.shouldAlertFastFail(fastFailCount, fastFailAlerted)) {
                fastFailAlerted = true;
                return change(from, State.BACKOFF, reason + "_backoff",
                        Effect.timer(TimerType.BACKOFF, backoff, reason),
                        Effect.notifyFastFail(backoff, "fast_fail_" + fastFailCount));
            }
            return change(from, State.BACKOFF, reason + "_backoff",
                    Effect.timer(TimerType.BACKOFF, backoff, reason));
        }
        boolean allowKill = RepairPolicy.shouldUseKillForFastFail(fastFailCount);
        if (snapshot.dryRun) {
            // 演练模式：发出一次请求供协调器记录日志，但停留在 SUSPECT 而不进入 NEEDS_REPAIR 队列，
            // 避免把服务锁死在 NEEDS_REPAIR，关闭演练后可由 SYNC 立即恢复修复。
            return change(from, State.SUSPECT, reason + "_dry_run",
                    Effect.requestRepair(allowKill, reason));
        }
        return change(from, State.NEEDS_REPAIR, reason + "_needs_repair",
                Effect.requestRepair(allowKill, reason));
    }

    /** 从故障/关闭状态恢复为 BOUND：清 crashed 标记、通知恢复，并安排一次稳定性复查。 */
    private Transition recoveryTransition(State from, Snapshot snapshot, String reason) {
        boundAt = snapshot.now;
        bindRetryAttempts = 0;
        bindingGraceAttempts = 0;
        return change(from, State.BOUND, reason,
                Effect.clearCrashedMarker(),
                Effect.notifyRecovered(),
                Effect.timer(TimerType.STABILITY, RepairPolicy.FSM_STABILITY_MS, reason));
    }

    /** 从排队/修复态直接恢复为 BOUND：额外通知协调器把该成员移出队列。 */
    private Transition recoveryTransitionWithBatchRemoval(
            State from, Snapshot snapshot, String reason) {
        boundAt = snapshot.now;
        bindRetryAttempts = 0;
        bindingGraceAttempts = 0;
        return change(from, State.BOUND, reason,
                Effect.removeFromBatch(),
                Effect.clearCrashedMarker(),
                Effect.notifyRecovered(),
                Effect.timer(TimerType.STABILITY, RepairPolicy.FSM_STABILITY_MS, reason));
    }

    private Transition toSuspended(State from) {
        if (from == State.SUSPENDED) {
            return noop(from);
        }
        bindingGraceAttempts = 0;
        List<Effect> effects = new ArrayList<>();
        if (from == State.NEEDS_REPAIR || from == State.REPAIRING) {
            effects.add(Effect.removeFromBatch());
        }
        return change(from, State.SUSPENDED, "module_disabled", effects);
    }

    private Transition toDisabled(State from) {
        if (from == State.DISABLED) {
            return noop(from);
        }
        bindingGraceAttempts = 0;
        fastFailAlerted = false;
        List<Effect> effects = new ArrayList<>();
        if (from == State.NEEDS_REPAIR || from == State.REPAIRING) {
            effects.add(Effect.removeFromBatch());
        }
        return change(from, State.DISABLED, "user_disabled", effects);
    }

    private Transition toUnmanaged(State from) {
        if (from == State.UNMANAGED) {
            return noop(from);
        }
        bindingGraceAttempts = 0;
        fastFailAlerted = false;
        List<Effect> effects = new ArrayList<>();
        if (from == State.NEEDS_REPAIR || from == State.REPAIRING) {
            effects.add(Effect.removeFromBatch());
        }
        return change(from, State.UNMANAGED, "unmanaged", effects);
    }

    private Transition noop(State from) {
        return new Transition(from, state, generation, Collections.<Effect>emptyList());
    }

    private Transition stay(State from, Effect... effects) {
        return new Transition(from, state, generation, Arrays.asList(effects));
    }

    /**
     * 状态迁移：自动取消旧定时器、递增 generation，并把定时器效果绑定到新 generation。
     * 这样旧 verify/stability/backoff 回调到达时会被 handle 开头的 generation 校验丢弃。
     */
    private Transition change(State from, State to, String reason, Effect... extra) {
        return change(from, to, reason, Arrays.asList(extra));
    }

    private Transition change(State from, State to, String reason, List<Effect> extra) {
        long newGeneration = ++generation;
        state = to;
        List<Effect> effects = new ArrayList<>();
        effects.add(Effect.cancel(reason));
        if (extra != null) {
            for (Effect effect : extra) {
                if (effect == null) {
                    continue;
                }
                effects.add(effect.withGeneration(newGeneration));
            }
        }
        return new Transition(from, to, newGeneration, effects);
    }

    private static long bootGraceDelay(Snapshot snapshot) {
        // 避免快照剩余时间为 0/负数时形成 0ms 定时器忙循环
        return Math.max(1000L, snapshot.bootGraceRemainingMs);
    }
}
