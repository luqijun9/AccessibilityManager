package com.accessibilitymanager;

import android.app.ActivityManager;
import android.app.IActivityTaskManager;
import android.app.ITaskStackListener;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.util.List;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuBinderWrapper;
import rikka.shizuku.SystemServiceHelper;

/**
 * 基于 Shizuku + {@code IActivityTaskManager} + {@code ITaskStackListener} 的无障碍无关前台应用监听器。
 *
 * <p>设计要点（吸收 GKD Shizuku / 特权前台监听演进经验）：
 * <ol>
 *   <li><b>彻底摆脱自身无障碍服务</b>：仅依赖 Shizuku 代理调用系统 {@code activity_task} 服务，
 *       因此进入敏感应用时可将系统 {@code ENABLED_ACCESSIBILITY_SERVICES} 清空且将
 *       {@code ACCESSIBILITY_ENABLED} 置 0，实现真正意义上的“全部无障碍归零”。</li>
 *   <li><b>多版本 {@code getTasks} 重载自适应</b>：不同 Android 版本及 OEM ROM（MIUI/HyperOS/ColorOS 等）
 *       中 {@code IActivityTaskManager.getTasks} 存在 1 参 / 3 参 / 4 参三种签名差异，
 *       启动时自动探测并缓存可用重载，避免单参调用直接抛出 {@code NoSuchMethodError}。</li>
 *   <li><b>Binder 跨版本安全兜底</b>：{@link FixedTaskStackListener} 重写 {@code onTransact} 吞掉
 *       OEM 魔改或高版本新增回调导致的解析异常，防止异常穿透 Binder 线程拖垮守护进程。</li>
 *   <li><b>Shizuku 断线补偿与重连自愈</b>：Shizuku 服务断开时立即触发 {@link Callback#onMonitorLost}
 *       以便上层把已暂停的无障碍安全恢复；重连后在策略仍启用时自动重新注册监听并同步当前前台。</li>
 * </ol>
 */
public final class TaskStackMonitor {

    private static final String TAG = "TaskStackMonitor";
    private static final String ACTIVITY_TASK_SERVICE = "activity_task";

    /** getTasks 重载探测结果缓存：0=未探测, 1=1参, 3=3参, 4=4参, -1=全部不可用 */
    private static final int GET_TASKS_UNKNOWN = 0;
    private static final int GET_TASKS_1_ARG = 1;
    private static final int GET_TASKS_3_ARGS = 3;
    private static final int GET_TASKS_4_ARGS = 4;
    private static final int GET_TASKS_UNAVAILABLE = -1;

    private static volatile TaskStackMonitor sInstance;
    private static volatile boolean sHiddenApiExempted = false;

    public static synchronized TaskStackMonitor getInstance() {
        if (sInstance == null) {
            sInstance = new TaskStackMonitor();
        }
        return sInstance;
    }

    public interface Callback {
        /**
         * 前台应用变更时回调（可能在 Binder 线程或调用线程触发，上层需切到串行工作线程处理）。
         *
         * @param packageName          新前台应用包名
         * @param fromTaskStackChanged true 表示来自 {@code onTaskStackChanged} 兜底查询，
         *                             在冷启动/弹窗动画期间可能短暂闪报桌面，上层应配合离开防抖处理
         */
        void onForegroundChanged(String packageName, boolean fromTaskStackChanged);

        /**
         * 监测通道失效时回调（例如 Shizuku Binder 断开或权限被撤销）。
         * 上层必须据此执行安全恢复兜底，避免无障碍服务因失去离开事件而永久停留在关闭态。
         */
        void onMonitorLost(String reason);
    }

    private volatile boolean mRunning = false;
    private volatile int mGetTasksMode = GET_TASKS_UNKNOWN;
    private IActivityTaskManager mAtm;
    private FixedTaskStackListener mListener;
    private Context mContext;
    private Callback mCallback;

    private TaskStackMonitor() {
    }

    /** 当前系统是否支持 IActivityTaskManager（Android 10 / API 29 及以上）。 */
    public static boolean isApiSupported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
    }

    /** Shizuku 服务端当前是否在线（Binder 可达）。 */
    public static boolean isShizukuRunning() {
        if (!isApiSupported()) {
            return false;
        }
        try {
            return Shizuku.pingBinder();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 在 Android 9+（API 28+）上向 ART 注册隐藏 API 全局豁免前缀 {@code "L"}。
     *
     * <p>1. 解决的真实场景：本应用 {@code targetSdk=35}，在 Android 10~17 上直接调用
     *    {@code IActivityTaskManager.Stub.asInterface}、{@code registerTaskStackListener}、
     *    {@code getTasks} 或继承 {@code ITaskStackListener.Stub} 时，若未豁免非 SDK 接口限制，
     *    ART 会拦截并抛出 {@code NoSuchMethodError}，导致 Shizuku 按应用关闭完全失效；
     * 2. 前置假设与边界：仅在 API 28+ 执行，幂等调用；主进程在 {@link App#attachBaseContext}
     *    最先触发，{@link #start} 前再做一次兜底确保生效；
     * 3. 兜底策略：若极端 ROM 豁免失败则记告警不崩溃，由 {@link #start} 捕获异常并输出诊断日志。
     */
    public static void ensureHiddenApiExemptions() {
        if (sHiddenApiExempted || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return;
        }
        try {
            boolean ok = HiddenApiBypass.addHiddenApiExemptions("L");
            if (ok) {
                sHiddenApiExempted = true;
            } else {
                Log.w(TAG, "HiddenApiBypass.addHiddenApiExemptions(\"L\") returned false");
            }
        } catch (Throwable t) {
            Log.w(TAG, "HiddenApiBypass.addHiddenApiExemptions failed", t);
        }
    }

    /**
     * 解析设备上实际安装的 Shizuku 管理器包名（优先官方 {@code moe.shizuku.privileged.api}）。
     *
     * <p>1. 场景：解决此前写死 {@code moe.shizuku.manager} 导致已安装官方 Shizuku 却误报“未安装”的缺陷；
     * 2. 边界：按 {@link AppDisablePolicy#SHIZUKU_MANAGER_PACKAGES} 顺序检查 {@code PackageManager}；
     * 3. 兜底：未找到任何候选包名时返回 {@code null}。
     */
    public static String resolveShizukuPackage(Context context) {
        if (context == null) {
            return null;
        }
        PackageManager pm = context.getPackageManager();
        if (pm == null) {
            return null;
        }
        for (String pkg : AppDisablePolicy.SHIZUKU_MANAGER_PACKAGES) {
            try {
                pm.getPackageInfo(pkg, 0);
                return pkg;
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** 检查设备上是否已安装 Shizuku 管理器应用。 */
    public static boolean isShizukuInstalled(Context context) {
        return resolveShizukuPackage(context) != null;
    }

    /** 构建打开 Shizuku 管理器的启动 Intent；未安装或无启动入口时返回 {@code null}。 */
    public static Intent createLaunchShizukuIntent(Context context) {
        if (context == null) {
            return null;
        }
        String pkg = resolveShizukuPackage(context);
        if (pkg == null) {
            return null;
        }
        try {
            return context.getPackageManager().getLaunchIntentForPackage(pkg);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Shizuku 服务端在线且已授予本应用权限（启动前台监听的唯一硬性前置条件）。 */
    public static boolean isShizukuReady() {
        if (!isShizukuRunning()) {
            return false;
        }
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 返回当前是否处于激活监听状态。 */
    public boolean isRunning() {
        return mRunning;
    }

    /**
     * 启动 Shizuku 前台任务栈监听。
     *
     * <p>1. 场景：普通模式下开启按应用局部关闭后，由 {@code daemonService} 启动监听；
     * 2. 前置条件：Android 10+ 且 Shizuku 在线并已授权；不满足时绝不静默降级为自身无障碍服务；
     * 3. 兜底策略：若系统服务代理或注册失败，彻底清理半初始化引用并返回 false，供上层记日志与等待重连。
     */
    public synchronized boolean start(Context context, Callback callback) {
        if (context == null || callback == null) {
            return false;
        }
        mContext = context.getApplicationContext();
        mCallback = callback;

        if (mRunning && isShizukuReady() && mAtm != null && mListener != null) {
            return true;
        }
        // 清理可能残留的失效 Binder 引用后再重建
        cleanupInternal(false);

        if (!isApiSupported()) {
            LogUtil.log(mContext, "[按应用关闭] 当前系统低于 Android 10，不支持 Shizuku 任务栈监听");
            return false;
        }
        if (!isShizukuReady()) {
            LogUtil.log(mContext, "[按应用关闭] Shizuku 未运行或未授权，前台监听未启动");
            return false;
        }

        // 启动隐藏接口代理前兜底确保 ART 已豁免非 SDK 接口限制
        ensureHiddenApiExemptions();

        try {
            IBinder rawBinder = SystemServiceHelper.getSystemService(ACTIVITY_TASK_SERVICE);
            if (rawBinder == null) {
                LogUtil.log(mContext, "[按应用关闭] 获取 activity_task 系统服务失败（binder 为 null）");
                return false;
            }
            IActivityTaskManager atm = IActivityTaskManager.Stub.asInterface(
                    new ShizukuBinderWrapper(rawBinder));
            if (atm == null) {
                LogUtil.log(mContext, "[按应用关闭] IActivityTaskManager 代理创建失败");
                return false;
            }

            FixedTaskStackListener listener = new FixedTaskStackListener();
            atm.registerTaskStackListener(listener);

            mAtm = atm;
            mListener = listener;
            mRunning = true;
            mGetTasksMode = GET_TASKS_UNKNOWN;

            LogUtil.log(mContext, "[按应用关闭] Shizuku 前台监听启动成功");

            // 启动后立刻查询一次当前前台应用，确保用户在目标应用内重启守护服务或修改规则后能及时对齐
            String initialPkg = queryCurrentForegroundPackage();
            if (initialPkg != null && !initialPkg.isEmpty()) {
                dispatchForeground(initialPkg, false);
            }
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "start failed", t);
            LogUtil.log(mContext, "[按应用关闭] Shizuku 前台监听启动失败: "
                    + t.getClass().getSimpleName() + ": " + t.getMessage());
            cleanupInternal(false);
            return false;
        }
    }

    /** 主动停止监听并注销系统回调（服务销毁、关闭局部关闭开关或切换 LSPosed 模式时调用）。 */
    public synchronized void stop() {
        boolean wasRunning = mRunning;
        Context ctx = mContext;
        cleanupInternal(true);
        mCallback = null;
        if (wasRunning && ctx != null) {
            LogUtil.log(ctx, "[按应用关闭] 已停止 Shizuku 前台监听");
        }
    }

    /**
     * Shizuku Binder 意外断开时调用（由 {@link App} 的全局 BinderDead 监听转发）。
     *
     * <p>1. 场景：用户关闭 Shizuku、系统查杀 Shizuku 进程或无线调试失效；
     * 2. 边界：旧的 {@code mAtm} 与 {@code mListener} 已不可达，直接丢弃不再发起跨进程注销；
     * 3. 兜底补偿：主动回调 {@link Callback#onMonitorLost}，强制上层立刻恢复被暂停的无障碍服务，
     *    防止服务在失去前台事件后永久停在关闭状态。
     */
    public void onShizukuBinderDead() {
        Callback cb;
        Context ctx;
        boolean wasRunning;
        synchronized (this) {
            wasRunning = mRunning;
            cb = mCallback;
            ctx = mContext;
            cleanupInternal(false);
        }
        if (wasRunning && ctx != null) {
            LogUtil.log(ctx, "[按应用关闭] Shizuku 连接已断开，暂停前台监听并触发安全恢复");
        }
        if (cb != null) {
            try {
                cb.onMonitorLost("Shizuku连接断开");
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 主动查询当前栈顶任务所属包名（用于规则保存后即时重算、服务启动对账及 {@code onTaskStackChanged} 兜底）。
     */
    public String queryCurrentForegroundPackage() {
        IActivityTaskManager atm = mAtm;
        if (atm == null || !isShizukuReady()) {
            return null;
        }
        List<ActivityManager.RunningTaskInfo> tasks = safeGetTasks(atm);
        if (tasks == null || tasks.isEmpty()) {
            return null;
        }
        ActivityManager.RunningTaskInfo top = tasks.get(0);
        return extractTaskPackageName(top);
    }

    /** 从 RunningTaskInfo 提取最可靠的前台包名（topActivity 为空时依次回退 baseActivity / baseIntent）。 */
    private static String extractTaskPackageName(ActivityManager.RunningTaskInfo taskInfo) {
        if (taskInfo == null) {
            return null;
        }
        if (taskInfo.topActivity != null) {
            return taskInfo.topActivity.getPackageName();
        }
        if (taskInfo.baseActivity != null) {
            return taskInfo.baseActivity.getPackageName();
        }
        if (taskInfo.baseIntent != null && taskInfo.baseIntent.getComponent() != null) {
            return taskInfo.baseIntent.getComponent().getPackageName();
        }
        return null;
    }

    private void cleanupInternal(boolean tryUnregister) {
        mRunning = false;
        IActivityTaskManager atm = mAtm;
        FixedTaskStackListener listener = mListener;
        mAtm = null;
        mListener = null;
        if (tryUnregister && atm != null && listener != null && isShizukuRunning()) {
            try {
                atm.unregisterTaskStackListener(listener);
            } catch (Throwable t) {
                Log.w(TAG, "unregisterTaskStackListener failed", t);
            }
        }
    }

    private void dispatchForeground(String pkg, boolean fromTaskStackChanged) {
        if (pkg == null || pkg.isEmpty()) {
            return;
        }
        Callback cb = mCallback;
        if (cb == null) {
            return;
        }
        try {
            cb.onForegroundChanged(pkg, fromTaskStackChanged);
        } catch (Throwable t) {
            Log.w(TAG, "callback dispatch failed", t);
        }
    }

    /**
     * 跨 Android 10~17 与国产 ROM 的 {@code IActivityTaskManager.getTasks} 兼容调用器。
     *
     * <p>1. 场景：不同 ROM 对 {@code getTasks} 保留了 1 参、3 参或 4 参重载（参考 GKD {@code safeGetTasks}）；
     * 2. 边界：首次调用按 1→3→4 顺序探测并缓存命中的签名，后续零反射直接调用；
     * 3. 兜底：若当前设备全部重载均不可用，返回 {@code null}（仍可依赖 {@code onTaskMovedToFront(RunningTaskInfo)}
     *    直接获取前台包名，不会崩溃）。
     */
    private List<ActivityManager.RunningTaskInfo> safeGetTasks(IActivityTaskManager atm) {
        int mode = mGetTasksMode;
        if (mode == GET_TASKS_UNAVAILABLE) {
            return null;
        }
        if (mode == GET_TASKS_1_ARG) {
            try {
                return atm.getTasks(1);
            } catch (Throwable ignored) {
                return null;
            }
        }
        if (mode == GET_TASKS_3_ARGS) {
            try {
                return atm.getTasks(1, false, false);
            } catch (Throwable ignored) {
                return null;
            }
        }
        if (mode == GET_TASKS_4_ARGS) {
            try {
                return atm.getTasks(1, false, false, 0);
            } catch (Throwable ignored) {
                return null;
            }
        }

        // 首次探测：依次尝试 1 参 -> 3 参 -> 4 参
        try {
            List<ActivityManager.RunningTaskInfo> res = atm.getTasks(1);
            mGetTasksMode = GET_TASKS_1_ARG;
            return res;
        } catch (NoSuchMethodError | AbstractMethodError ignored) {
        } catch (Throwable t) {
            Log.w(TAG, "getTasks(1) probe failed: " + t.getMessage());
        }

        try {
            List<ActivityManager.RunningTaskInfo> res = atm.getTasks(1, false, false);
            mGetTasksMode = GET_TASKS_3_ARGS;
            return res;
        } catch (NoSuchMethodError | AbstractMethodError ignored) {
        } catch (Throwable t) {
            Log.w(TAG, "getTasks(3) probe failed: " + t.getMessage());
        }

        try {
            List<ActivityManager.RunningTaskInfo> res = atm.getTasks(1, false, false, 0);
            mGetTasksMode = GET_TASKS_4_ARGS;
            return res;
        } catch (NoSuchMethodError | AbstractMethodError ignored) {
        } catch (Throwable t) {
            Log.w(TAG, "getTasks(4) probe failed: " + t.getMessage());
        }

        mGetTasksMode = GET_TASKS_UNAVAILABLE;
        return null;
    }

    /**
     * 跨版本防崩 {@code ITaskStackListener} 实现。
     *
     * <p>1. 场景：Android 10~17 与各 OEM ROM 会不断给 {@code ITaskStackListener} 新增回调或改动 Parcel 字段；
     * 2. 边界：覆盖 {@code onTransact} 捕获任意解析/签名异常并返回 {@code true} 告知系统已消费，
     *    避免未捕获异常中断 Binder 分发；
     * 3. 兜底：{@code onTaskMovedToFront(RunningTaskInfo)} 作为高置信度主信号，
     *    {@code onTaskStackChanged()} 作为返回桌面/划掉任务时的补充兜底信号。
     */
    private final class FixedTaskStackListener extends ITaskStackListener.Stub {

        @Override
        public boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            try {
                return super.onTransact(code, data, reply, flags);
            } catch (AbstractMethodError ignored) {
                // ITaskStackListener 在 Android 10~17 与各 OEM ROM 中包含数十个非核心回调，
                // 编译时 Stub 仅实现本项目需要的 onTaskMovedToFront / onTaskStackChanged，
                // 其余回调触发 AbstractMethodError 属于预期，静默消费避免日志刷屏。
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "onTransact swallowed code=" + code + ": " + t.getClass().getSimpleName());
                return true;
            }
        }

        @Override
        public void onTaskMovedToFront(ActivityManager.RunningTaskInfo taskInfo) {
            try {
                String pkg = extractTaskPackageName(taskInfo);
                if (pkg == null || pkg.isEmpty()) {
                    return;
                }
                dispatchForeground(pkg, false);
            } catch (Throwable t) {
                Log.w(TAG, "onTaskMovedToFront(taskInfo) failed", t);
            }
        }

        @Override
        public void onTaskMovedToFront(int taskId) {
            // Android 10+ 走 RunningTaskInfo 重载；留空防止旧签名事务异常
        }

        @Override
        public void onTaskStackChanged() {
            try {
                String pkg = queryCurrentForegroundPackage();
                if (pkg != null && !pkg.isEmpty()) {
                    dispatchForeground(pkg, true);
                }
            } catch (Throwable t) {
                Log.w(TAG, "onTaskStackChanged failed", t);
            }
        }
    }
}
