package com.accessibilitymanager;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import com.google.android.material.color.DynamicColors;
import rikka.shizuku.Shizuku;

public class App extends Application {
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        // 1. 场景：targetSdk=35 在 Android 9+（API 28+）会启用 ART 隐藏 API 限制，直接调用
        //    android.app.IActivityTaskManager$Stub.asInterface 等系统隐藏接口将抛出 NoSuchMethodError，
        //    导致 Shizuku 前台任务栈监听无法启动、“按应用关闭”整条链路失效。
        // 2. 边界：在 attachBaseContext 阶段尽早完成主进程豁免；:hide_probe 为防无障碍检测自检子进程，
        //    保持纯净不注入隐藏 API 豁免。
        // 3. 兜底：TaskStackMonitor.start() 启动前也会再次幂等调用 ensureHiddenApiExemptions()。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !isHideProbeProcess()) {
            TaskStackMonitor.ensureHiddenApiExemptions();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // :hide_probe 是阅后即焚的防无障碍检测自检子进程，必须跳过全部主进程初始化，
        // 避免提前触碰 AccessibilityManager / Settings / ProcessExitMonitor / Shizuku 污染自检环境。
        if (isHideProbeProcess()) {
            return;
        }
        DynamicColors.applyToActivitiesIfAvailable(this);
        registerActivityLifecycleCallbacks(new ForegroundLifecycleCallback());

        // 检查上次管理器进程被杀/退出的诊断信息
        ProcessExitMonitor.checkProcessExit(this);

        // Shizuku 授权状态依赖服务端，服务断开时进程内的权限缓存不会自动失效，
        // 必须主动作废，否则会拿着"以为还有权限"的旧状态去 newProcess
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Shizuku.addBinderDeadListener(() -> {
                ShellUtil.logShizukuState(App.this, "binder断开");
                ShellUtil.reset();
                TaskStackMonitor.getInstance().onShizukuBinderDead();
            });
            Shizuku.addBinderReceivedListenerSticky(() -> {
                ShellUtil.logShizukuState(App.this, "binder已连接");
                ShellUtil.reset();
                daemonService.notifyShizukuReconnected(App.this);
            });
        }

        // 全局未捕获异常日志记录
        Thread.UncaughtExceptionHandler defaultHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                LogUtil.log(App.this, LogUtil.formatCrashLog(t, e));
            } catch (Exception ignored) {}
            if (defaultHandler != null) {
                defaultHandler.uncaughtException(t, e);
            }
        });
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // 本应用带有常驻 daemonService，所有界面不可见（TRIM_MEMORY_UI_HIDDEN）或内存吃紧时，
        // 立即释放前台共享的应用列表缓存，避免后台常驻期间额外占内存被系统 LMK/OEM 查杀。
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            InstalledAppCache.clear();
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        InstalledAppCache.clear();
    }

    private boolean isHideProbeProcess() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                String proc = Application.getProcessName();
                return proc != null && (proc.endsWith(":hide_probe") || proc.endsWith(":hide_probe_visible"));
            }
        } catch (Throwable ignored) {
        }
        try {
            int myPid = android.os.Process.myPid();
            android.app.ActivityManager am =
                    (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) {
                java.util.List<android.app.ActivityManager.RunningAppProcessInfo> procs =
                        am.getRunningAppProcesses();
                if (procs != null) {
                    for (android.app.ActivityManager.RunningAppProcessInfo info : procs) {
                        if (info != null && info.pid == myPid) {
                            return info.processName != null
                                    && (info.processName.endsWith(":hide_probe")
                                    || info.processName.endsWith(":hide_probe_visible"));
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static class ForegroundLifecycleCallback implements ActivityLifecycleCallbacks {
        private int startedActivityCount = 0;

        @Override
        public void onActivityResumed(Activity activity) {
            MainActivity.sIsForeground = true;
        }

        @Override
        public void onActivityPaused(Activity activity) {
            PowerManager pm = (PowerManager) activity.getSystemService(POWER_SERVICE);
            boolean interactive = pm != null && pm.isInteractive();
            // 屏幕关闭（锁屏中）不属于真正的后台，保持 sIsForeground = true
            if (pm == null || interactive) {
                MainActivity.sIsForeground = false;
            }
        }

        @Override
        public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}

        @Override
        public void onActivityStarted(Activity activity) {
            startedActivityCount++;
        }

        @Override
        public void onActivityStopped(Activity activity) {
            startedActivityCount = Math.max(0, startedActivityCount - 1);
            // 双重兜底：部分 OEM 在进程含前台服务（daemonService）时会延迟派发 onTrimMemory(TRIM_MEMORY_UI_HIDDEN)。
            // 当应用最后一个 Activity 进入不可见状态（且非旋转/主题切换配置重建）时，立即释放共享应用列表缓存，
            // 同时确保用户切去应用商店安装/卸载应用后返回本应用时会自动加载最新应用列表。
            if (startedActivityCount == 0 && !activity.isChangingConfigurations()) {
                InstalledAppCache.clear();
            }
        }

        @Override
        public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

        @Override
        public void onActivityDestroyed(Activity activity) {}
    }
}