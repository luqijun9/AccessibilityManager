package com.accessibilitymanager;

import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

import androidx.annotation.RequiresApi;

import com.accessibilitymanager.probe.RepairPolicy;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 下拉控制中心快捷磁贴：一键暂停 / 恢复当前已开启的无障碍服务（LSPosed 模式）。
 *
 * <p>1. 解决场景：用户临时需要规避银行/支付/游戏对无障碍状态的检测时，无需切回管理器界面，
 *    直接下拉状态栏点按磁贴即可原子关闭并暂存服务，用完再点一次即可恢复。
 * <p>2. 兜底策略：磁贴图标使用不含 {@code ?attr/} 的纯白矢量图避免 SystemUI 渲染异常；
 *    操作指令直接由广播送达 {@code system_server}，不依赖 App 前台存活。
 */
@RequiresApi(api = Build.VERSION_CODES.N)
public class QuickToggleTileService extends TileService {

    private final Handler mHandler = new Handler(Looper.getMainLooper());

    @Override
    public void onStartListening() {
        super.onStartListening();
        updateTileState();
    }

    @Override
    public void onClick() {
        super.onClick();
        SharedPreferences sp = getSharedPreferences("data", 0);
        if (!sp.getBoolean("lsposed_mode", false)) {
            Toast.makeText(this, "请先在设置中开启 LSPosed 模块模式", Toast.LENGTH_SHORT).show();
            updateTileState();
            return;
        }
        if (!ModuleConfig.isModuleLoaded(this)) {
            ModuleConfig.requestModuleHeartbeat(this, this::updateTileState);
            Toast.makeText(this, "LSPosed 模块未加载生效，请检查激活状态", Toast.LENGTH_SHORT).show();
            updateTileState();
            return;
        }
        if (ModuleConfig.isOneKeyPaused(this)) {
            ModuleConfig.triggerOneKeyResume(this);
        } else {
            ModuleConfig.triggerOneKeyPause(this);
        }
        // 等待 system_server 处理广播写回 Settings.Secure 后刷新磁贴状态
        mHandler.postDelayed(this::updateTileState, 350L);
    }

    private void updateTileState() {
        Tile tile = getQsTile();
        if (tile == null) {
            return;
        }
        SharedPreferences sp = getSharedPreferences("data", 0);
        boolean lsposedMode = sp.getBoolean("lsposed_mode", false);
        boolean loaded = lsposedMode && ModuleConfig.isModuleLoaded(this);

        tile.setIcon(Icon.createWithResource(this, R.drawable.ic_qs_a11y_toggle));
        if (!lsposedMode) {
            tile.setState(Tile.STATE_INACTIVE);
            tile.setLabel("一键无障碍");
            setSubtitleCompat(tile, "仅LSPosed模式");
        } else if (!loaded) {
            tile.setState(Tile.STATE_INACTIVE);
            tile.setLabel("一键无障碍");
            setSubtitleCompat(tile, "模块未激活");
        } else {
            int pausedCount = ModuleConfig.getOneKeyPausedCount(this);
            if (pausedCount > 0) {
                tile.setState(Tile.STATE_INACTIVE);
                tile.setLabel("无障碍已暂停");
                setSubtitleCompat(tile, "点击恢复(" + pausedCount + ")");
            } else {
                int activeCount = countActiveTargetServices();
                tile.setState(activeCount > 0 ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
                tile.setLabel("一键无障碍");
                setSubtitleCompat(tile, activeCount > 0
                        ? "点击暂停(" + activeCount + ")"
                        : "无已开启服务");
            }
        }
        try {
            tile.updateTile();
        } catch (Throwable ignored) {
        }
    }

    private int countActiveTargetServices() {
        String enabledRaw = Settings.Secure.getString(
                getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabledRaw == null || enabledRaw.trim().isEmpty()) {
            return 0;
        }
        boolean ignoreSystem = ModuleConfig.isIgnoreSystem(this);
        PackageManager pm = getPackageManager();
        Set<String> seen = new LinkedHashSet<>();
        for (String token : enabledRaw.split(":")) {
            ComponentName cn = ComponentName.unflattenFromString(token == null ? "" : token.trim());
            if (cn == null) {
                continue;
            }
            String pkg = cn.getPackageName();
            if (RepairPolicy.shouldIgnoreApp(ignoreSystem, pkg,
                    candidate -> isSystemPackage(pm, candidate))) {
                continue;
            }
            seen.add(cn.flattenToString());
        }
        return seen.size();
    }

    private static boolean isSystemPackage(PackageManager pm, String pkg) {
        if (pm == null || pkg == null || pkg.isEmpty()) {
            return false;
        }
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            return (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void setSubtitleCompat(Tile tile, String subtitle) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.setSubtitle(subtitle);
        }
    }

    /** 通知系统控制中心主动刷新磁贴文案与高亮状态。 */
    public static void requestSync(Context context) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return;
        }
        try {
            requestListeningState(context.getApplicationContext(),
                    new ComponentName(context.getApplicationContext(), QuickToggleTileService.class));
        } catch (Throwable ignored) {
        }
    }
}
