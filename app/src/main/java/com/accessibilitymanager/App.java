package com.accessibilitymanager;

import android.app.Activity;
import android.app.Application;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import com.google.android.material.color.DynamicColors;
import rikka.shizuku.Shizuku;

public class App extends Application {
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

    private boolean isHideProbeProcess() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                String proc = Application.getProcessName();
                return proc != null && proc.endsWith(":hide_probe");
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
                                    && info.processName.endsWith(":hide_probe");
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static class ForegroundLifecycleCallback implements ActivityLifecycleCallbacks {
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
        public void onActivityStarted(Activity activity) {}

        @Override
        public void onActivityStopped(Activity activity) {}

        @Override
        public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

        @Override
        public void onActivityDestroyed(Activity activity) {}
    }
}