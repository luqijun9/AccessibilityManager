package com.accessibilitymanager;

import android.content.SharedPreferences;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 按应用局部关闭配置与暂停快照的持久化仓库（封装 {@code SharedPreferences("data", 0)} 键读写与一次性旧数据迁移）。
 */
public final class AppDisableRuleStore {

    public static final String KEY_ENABLED = "app_disable_enable";
    public static final String KEY_RULES = "app_disable_rules";
    public static final String KEY_PAUSED_SNAPSHOT = "app_disable_paused_snapshot";
    private static final String KEY_LEGACY_MIGRATED = "app_disable_legacy_migrated";

    private AppDisableRuleStore() {
    }

    public static boolean isEnabled(SharedPreferences sp) {
        return sp != null && sp.getBoolean(KEY_ENABLED, false);
    }

    public static void setEnabled(SharedPreferences sp, boolean enabled) {
        if (sp == null) {
            return;
        }
        sp.edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    /**
     * 读取按应用规则表；首次读取且新版尚未配置时，自动把旧版按服务配置的白名单无损迁入（总开关保持关闭，
     * 等待用户确认 Shizuku 授权后再开启）。
     */
    public static Map<String, AppDisablePolicy.Rule> loadRules(SharedPreferences sp) {
        if (sp == null) {
            return new LinkedHashMap<>();
        }
        ensureLegacyMigrated(sp);
        return AppDisablePolicy.parseRules(sp.getString(KEY_RULES, ""));
    }

    public static void saveRules(SharedPreferences sp, Map<String, AppDisablePolicy.Rule> rules) {
        if (sp == null) {
            return;
        }
        sp.edit()
                .putString(KEY_RULES, AppDisablePolicy.serializeRules(rules))
                .putBoolean(KEY_LEGACY_MIGRATED, true)
                .apply();
    }

    public static AppDisablePolicy.PauseSnapshot loadPausedSnapshot(SharedPreferences sp) {
        if (sp == null) {
            return null;
        }
        return AppDisablePolicy.parseSnapshot(sp.getString(KEY_PAUSED_SNAPSHOT, ""));
    }

    public static void savePausedSnapshot(SharedPreferences sp, AppDisablePolicy.PauseSnapshot snapshot) {
        if (sp == null) {
            return;
        }
        if (snapshot == null) {
            sp.edit().remove(KEY_PAUSED_SNAPSHOT).apply();
        } else {
            sp.edit().putString(KEY_PAUSED_SNAPSHOT, AppDisablePolicy.serializeSnapshot(snapshot)).apply();
        }
    }

    /** 判断普通模式守护服务是否应启动/保活（含保活列表、按应用局部关闭、待恢复快照三项条件）。 */
    public static boolean shouldDaemonStayAlive(SharedPreferences sp) {
        if (sp == null) {
            return false;
        }
        boolean lsposedMode = sp.getBoolean("lsposed_mode", false);
        String daemon = sp.getString("daemon", "");
        boolean enabled = isEnabled(sp);
        int ruleCount = enabled ? loadRules(sp).size() : 0;
        boolean hasSnapshot = loadPausedSnapshot(sp) != null;
        return AppDisablePolicy.shouldDaemonStayAlive(lsposedMode, daemon, enabled, ruleCount, hasSnapshot);
    }

    private static void ensureLegacyMigrated(SharedPreferences sp) {
        if (sp.getBoolean(KEY_LEGACY_MIGRATED, false) || sp.contains(KEY_RULES)) {
            return;
        }
        String legacyServices = sp.getString("whitelist_services", "");
        if (legacyServices == null || legacyServices.trim().isEmpty()) {
            sp.edit().putBoolean(KEY_LEGACY_MIGRATED, true).apply();
            return;
        }
        Map<String, String> perServiceApps = new HashMap<>();
        for (String svc : AppDisablePolicy.parseEnabledServices(legacyServices)) {
            String apps = sp.getString("whitelist_apps_" + svc, "");
            if (!apps.isEmpty()) {
                perServiceApps.put(svc, apps);
            }
        }
        Map<String, AppDisablePolicy.Rule> migrated =
                AppDisablePolicy.migrateLegacyWhitelistRules(legacyServices, perServiceApps);
        sp.edit()
                .putString(KEY_RULES, AppDisablePolicy.serializeRules(migrated))
                .putBoolean(KEY_LEGACY_MIGRATED, true)
                .apply();
    }
}
