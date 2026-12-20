package com.accessibilitymanager;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

public class MyAccessibilityService extends AccessibilityService {

    private static final long MIN_UNLOCK_TRIGGER_INTERVAL = 5000;
    private long mLastUnlockTriggerTime = 0;
    private boolean mWasLocked = true;

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }

        // 局部关闭功能已完全迁移至 Shizuku 任务栈监听，不再依赖本无障碍服务记录前台应用；
        // 本服务仅保留给“解锁崩溃检测”的可选兜底路径使用。
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km == null) return;

        boolean isLocked = km.isKeyguardLocked();

        if (mWasLocked && !isLocked) {
            mWasLocked = false;
            onDeviceUnlocked();
        } else if (isLocked) {
            mWasLocked = true;
        }
    }

    private void onDeviceUnlocked() {
        Log.d("AM_DIAG", "[MyAccessibilityService] onDeviceUnlocked 被调用");
        SharedPreferences sp = getSharedPreferences("data", Context.MODE_PRIVATE);
        if (!sp.getBoolean("unlock_crash_check", false)) return;
        if (!sp.getBoolean("crashfix", false)) return;

        long now = System.currentTimeMillis();
        if (now - mLastUnlockTriggerTime < MIN_UNLOCK_TRIGGER_INTERVAL) return;
        mLastUnlockTriggerTime = now;

        daemonService.notifyUnlockFromAccessibility();
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onServiceConnected() {
        super.onServiceConnected();
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        if (km != null) {
            mWasLocked = km.isKeyguardLocked();
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        LogUtil.log(this, "[无障碍服务] 服务已销毁");
    }
}
