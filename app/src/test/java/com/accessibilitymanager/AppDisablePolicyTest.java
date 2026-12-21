package com.accessibilitymanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

public class AppDisablePolicyTest {

    private static final String MANAGER_PKG = "com.accessibilitymanager.pro";
    private static final String SVC_GKD = "li.songe.gkd/li.songe.gkd.service.A11yService";
    private static final String SVC_MACRO = "com.arlosoft.macrodroid/com.arlosoft.macrodroid.triggers.services.MacroDroidAccessibilityServiceJellyBean";
    private static final String SVC_EXTRA = "com.other.tool/com.other.tool.MyService";

    private static Set<String> setOf(String... items) {
        return new LinkedHashSet<>(Arrays.asList(items));
    }

    @Test
    public void normalizeComponent_expandsShortClassNameAndFiltersMalformed() {
        assertEquals("com.foo/com.foo.MySvc", AppDisablePolicy.normalizeComponent("com.foo/.MySvc"));
        assertEquals("com.foo/com.bar.MySvc", AppDisablePolicy.normalizeComponent(" com.foo/com.bar.MySvc "));
        assertEquals("", AppDisablePolicy.normalizeComponent(null));
        assertEquals("", AppDisablePolicy.normalizeComponent("com.foo"));
        assertEquals("", AppDisablePolicy.normalizeComponent("/com.foo.MySvc"));
    }

    @Test
    public void enterAppWithAllMode_clearsAllServicesAndDisablesMasterSwitch() {
        Map<String, AppDisablePolicy.Rule> rules = new LinkedHashMap<>();
        rules.put("com.bank.app", AppDisablePolicy.Rule.disableAll("com.bank.app"));

        AppDisablePolicy.Transition t = AppDisablePolicy.evaluateForeground(
                "com.bank.app",
                MANAGER_PKG,
                setOf(SVC_GKD, SVC_MACRO),
                null,
                rules);

        assertEquals(AppDisablePolicy.Action.APPLY_PAUSE, t.action);
        assertTrue(t.nextEnabled.isEmpty());
        assertEquals(setOf(SVC_GKD, SVC_MACRO), t.disabledNow);
        assertEquals(0, t.targetAccessibilityEnabled);
        assertNotNull(t.nextPause);
        assertEquals("com.bank.app", t.nextPause.pausedPackage);
        assertEquals(setOf(SVC_GKD, SVC_MACRO), t.nextPause.pausedServices);
    }

    @Test
    public void enterAppWithSpecificMode_onlyDisablesConfiguredServices() {
        Map<String, AppDisablePolicy.Rule> rules = new LinkedHashMap<>();
        rules.put("com.tencent.mm", AppDisablePolicy.Rule.disableSpecific(
                "com.tencent.mm", Collections.singletonList("li.songe.gkd/.service.A11yService")));

        AppDisablePolicy.Transition t = AppDisablePolicy.evaluateForeground(
                "com.tencent.mm",
                MANAGER_PKG,
                setOf(SVC_GKD, SVC_MACRO),
                null,
                rules);

        assertEquals(AppDisablePolicy.Action.APPLY_PAUSE, t.action);
        assertEquals(setOf(SVC_MACRO), t.nextEnabled);
        assertEquals(setOf(SVC_GKD), t.disabledNow);
        assertEquals(1, t.targetAccessibilityEnabled);
        assertNotNull(t.nextPause);
        assertEquals(setOf(SVC_GKD), t.nextPause.pausedServices);
    }

    @Test
    public void switchDirectlyBetweenTwoTargetApps_transitionsSmoothlyWithoutFlicker() {
        Map<String, AppDisablePolicy.Rule> rules = new LinkedHashMap<>();
        rules.put("com.bank.a", AppDisablePolicy.Rule.disableAll("com.bank.a"));
        rules.put("com.bank.b", AppDisablePolicy.Rule.disableAll("com.bank.b"));
        rules.put("com.game.c", AppDisablePolicy.Rule.disableSpecific(
                "com.game.c", Collections.singletonList(SVC_GKD)));

        // 进入银行 A（全关）
        AppDisablePolicy.Transition t1 = AppDisablePolicy.evaluateForeground(
                "com.bank.a", MANAGER_PKG, setOf(SVC_GKD, SVC_MACRO), null, rules);
        assertTrue(t1.nextEnabled.isEmpty());

        // 直切银行 B（全关）：保持全空，不发生先开再关闪烁
        AppDisablePolicy.Transition t2 = AppDisablePolicy.evaluateForeground(
                "com.bank.b", MANAGER_PKG, t1.nextEnabled, t1.nextPause, rules);
        assertEquals(AppDisablePolicy.Action.APPLY_PAUSE, t2.action);
        assertTrue(t2.nextEnabled.isEmpty());
        assertFalse(t2.hasSettingChange(t1.nextEnabled, 0));
        assertEquals("com.bank.b", t2.nextPause.pausedPackage);
        assertEquals(setOf(SVC_GKD, SVC_MACRO), t2.nextPause.pausedServices);

        // 从银行 B（全关）直切游戏 C（仅关 GKD）：MacroDroid 立即恢复，GKD 继续保持暂停
        AppDisablePolicy.Transition t3 = AppDisablePolicy.evaluateForeground(
                "com.game.c", MANAGER_PKG, t2.nextEnabled, t2.nextPause, rules);
        assertEquals(AppDisablePolicy.Action.APPLY_PAUSE, t3.action);
        assertEquals(setOf(SVC_MACRO), t3.nextEnabled);
        assertEquals(setOf(SVC_MACRO), t3.restoredNow);
        assertEquals(1, t3.targetAccessibilityEnabled);
        assertEquals(setOf(SVC_GKD), t3.nextPause.pausedServices);
    }

    @Test
    public void transientSystemOverlay_isIgnoredWithoutRestoringServices() {
        Map<String, AppDisablePolicy.Rule> rules = new LinkedHashMap<>();
        rules.put("com.bank.app", AppDisablePolicy.Rule.disableAll("com.bank.app"));
        AppDisablePolicy.PauseSnapshot pause = new AppDisablePolicy.PauseSnapshot(
                "com.bank.app", setOf(SVC_GKD));

        AppDisablePolicy.Transition t = AppDisablePolicy.evaluateForeground(
                "com.android.systemui", MANAGER_PKG, Collections.emptySet(), pause, rules);

        assertEquals(AppDisablePolicy.Action.IGNORE_TRANSIENT, t.action);
        assertEquals(pause, t.nextPause);
        assertFalse(t.hasSettingChange(Collections.emptySet(), 0));
    }

    @Test
    public void exitTargetApp_restoresSnapshotAndPreservesManuallyEnabledServices() {
        Map<String, AppDisablePolicy.Rule> rules = new LinkedHashMap<>();
        rules.put("com.bank.app", AppDisablePolicy.Rule.disableAll("com.bank.app"));
        AppDisablePolicy.PauseSnapshot pause = new AppDisablePolicy.PauseSnapshot(
                "com.bank.app", setOf(SVC_GKD, SVC_MACRO));

        // 离开银行应用回到桌面，且期间用户手动打开了 SVC_EXTRA
        AppDisablePolicy.Transition t = AppDisablePolicy.evaluateForeground(
                "com.android.launcher", MANAGER_PKG, setOf(SVC_EXTRA), pause, rules);

        assertEquals(AppDisablePolicy.Action.RESTORE_ON_EXIT, t.action);
        assertNull(t.nextPause);
        assertEquals(setOf(SVC_EXTRA, SVC_GKD, SVC_MACRO), t.nextEnabled);
        assertEquals(setOf(SVC_GKD, SVC_MACRO), t.restoredNow);
        assertEquals(1, t.targetAccessibilityEnabled);
    }

    @Test
    public void forceRestore_filtersOutUninstalledOrFrozenServices() {
        AppDisablePolicy.PauseSnapshot pause = new AppDisablePolicy.PauseSnapshot(
                "com.bank.app", setOf(SVC_GKD, SVC_MACRO));

        // 假设 SVC_MACRO 在暂停期间被冻结或卸载，不在 eligibleFilter 中
        AppDisablePolicy.Transition t = AppDisablePolicy.evaluateForceRestore(
                Collections.emptySet(), pause, setOf(SVC_GKD));

        assertEquals(AppDisablePolicy.Action.RESTORE_ON_EXIT, t.action);
        assertNull(t.nextPause);
        assertEquals(setOf(SVC_GKD), t.nextEnabled);
        assertEquals(1, t.targetAccessibilityEnabled);
    }

    @Test
    public void shouldSuppressKeepalive_respectsAllAndSpecificRuleScopes() {
        Map<String, AppDisablePolicy.Rule> rules = new LinkedHashMap<>();
        rules.put("com.bank.app", AppDisablePolicy.Rule.disableAll("com.bank.app"));
        rules.put("com.tencent.mm", AppDisablePolicy.Rule.disableSpecific(
                "com.tencent.mm", Collections.singletonList(SVC_GKD)));

        // 全关模式下即使原本没开启的服务，也禁止保活将其强行拉起
        AppDisablePolicy.PauseSnapshot bankPause = new AppDisablePolicy.PauseSnapshot(
                "com.bank.app", Collections.emptySet());
        assertTrue(AppDisablePolicy.shouldSuppressKeepalive(SVC_GKD, bankPause, rules));
        assertTrue(AppDisablePolicy.shouldSuppressKeepalive(SVC_MACRO, bankPause, rules));

        // 指定服务模式下仅抑制 GKD，MacroDroid 正常保活
        AppDisablePolicy.PauseSnapshot wxPause = new AppDisablePolicy.PauseSnapshot(
                "com.tencent.mm", setOf(SVC_GKD));
        assertTrue(AppDisablePolicy.shouldSuppressKeepalive(SVC_GKD, wxPause, rules));
        assertFalse(AppDisablePolicy.shouldSuppressKeepalive(SVC_MACRO, wxPause, rules));
    }

    @Test
    public void shouldRestoreImmediatelyOnExit_onlyForDirectManagerReturn() {
        assertTrue(AppDisablePolicy.shouldRestoreImmediatelyOnExit(MANAGER_PKG, MANAGER_PKG, false));
        assertFalse(AppDisablePolicy.shouldRestoreImmediatelyOnExit(MANAGER_PKG, MANAGER_PKG, true));
        assertFalse(AppDisablePolicy.shouldRestoreImmediatelyOnExit("com.android.launcher", MANAGER_PKG, false));
    }

    @Test
    public void shouldDaemonStayAlive_keepsServiceRunningWhenOnlyAppDisableIsEnabled() {
        assertFalse(AppDisablePolicy.shouldDaemonStayAlive(true, SVC_GKD, true, 3, true));
        assertTrue(AppDisablePolicy.shouldDaemonStayAlive(false, SVC_GKD, false, 0, false));
        assertTrue(AppDisablePolicy.shouldDaemonStayAlive(false, "", true, 1, false));
        assertFalse(AppDisablePolicy.shouldDaemonStayAlive(false, "", true, 0, false));
        assertTrue(AppDisablePolicy.shouldDaemonStayAlive(false, "", false, 0, true));
    }

    @Test
    public void serializeAndParseRulesAndSnapshot_roundTripsCleanly() {
        Map<String, AppDisablePolicy.Rule> rules = new LinkedHashMap<>();
        rules.put("com.bank.app", AppDisablePolicy.Rule.disableAll("com.bank.app"));
        rules.put("com.tencent.mm", AppDisablePolicy.Rule.disableSpecific(
                "com.tencent.mm", Arrays.asList(SVC_MACRO, SVC_GKD)));

        String serialized = AppDisablePolicy.serializeRules(rules);
        Map<String, AppDisablePolicy.Rule> parsed = AppDisablePolicy.parseRules(serialized);
        assertEquals(2, parsed.size());
        assertEquals(AppDisablePolicy.Mode.ALL, parsed.get("com.bank.app").mode);
        assertEquals(AppDisablePolicy.Mode.SPECIFIC, parsed.get("com.tencent.mm").mode);
        assertEquals(setOf(SVC_GKD, SVC_MACRO), parsed.get("com.tencent.mm").specificServices);

        AppDisablePolicy.PauseSnapshot snap = new AppDisablePolicy.PauseSnapshot(
                "com.bank.app", setOf(SVC_GKD, SVC_MACRO));
        AppDisablePolicy.PauseSnapshot parsedSnap = AppDisablePolicy.parseSnapshot(
                AppDisablePolicy.serializeSnapshot(snap));
        assertNotNull(parsedSnap);
        assertEquals("com.bank.app", parsedSnap.pausedPackage);
        assertEquals(setOf(SVC_GKD, SVC_MACRO), parsedSnap.pausedServices);
    }

    @Test
    public void migrateLegacyWhitelistRules_preservesPerAppSpecificServices() {
        Map<String, String> legacyApps = new HashMap<>();
        legacyApps.put(SVC_GKD, "com.bank.app,com.tencent.mm");
        legacyApps.put(SVC_MACRO, "com.bank.app");

        Map<String, AppDisablePolicy.Rule> migrated = AppDisablePolicy.migrateLegacyWhitelistRules(
                SVC_GKD + ":" + SVC_MACRO, legacyApps);

        assertEquals(2, migrated.size());
        assertEquals(AppDisablePolicy.Mode.SPECIFIC, migrated.get("com.bank.app").mode);
        assertEquals(setOf(SVC_GKD, SVC_MACRO), migrated.get("com.bank.app").specificServices);
        assertEquals(setOf(SVC_GKD), migrated.get("com.tencent.mm").specificServices);
    }

    @Test
    public void resolveShizukuAlert_classifiesMissingPreconditionsInPriorityOrder() {
        // LSPosed 模式 / 开关未开 / 无规则 -> 不告警
        assertEquals(AppDisablePolicy.ShizukuAlertType.NONE,
                AppDisablePolicy.resolveShizukuAlert(true, true, 2, false, false, false, false, false));
        assertEquals(AppDisablePolicy.ShizukuAlertType.NONE,
                AppDisablePolicy.resolveShizukuAlert(false, false, 2, false, false, false, false, false));
        assertEquals(AppDisablePolicy.ShizukuAlertType.NONE,
                AppDisablePolicy.resolveShizukuAlert(false, true, 0, false, false, false, false, false));

        // 依次按系统版本 -> 安装 -> 运行 -> 授权 -> 写权限分流
        assertEquals(AppDisablePolicy.ShizukuAlertType.UNSUPPORTED_API,
                AppDisablePolicy.resolveShizukuAlert(false, true, 1, false, false, false, false, false));
        assertEquals(AppDisablePolicy.ShizukuAlertType.NOT_INSTALLED,
                AppDisablePolicy.resolveShizukuAlert(false, true, 1, true, false, false, false, false));
        assertEquals(AppDisablePolicy.ShizukuAlertType.NOT_RUNNING,
                AppDisablePolicy.resolveShizukuAlert(false, true, 1, true, true, false, false, false));
        assertEquals(AppDisablePolicy.ShizukuAlertType.NOT_GRANTED,
                AppDisablePolicy.resolveShizukuAlert(false, true, 1, true, true, true, false, false));
        assertEquals(AppDisablePolicy.ShizukuAlertType.NO_WRITE_SECURE,
                AppDisablePolicy.resolveShizukuAlert(false, true, 1, true, true, true, true, false));
        assertEquals(AppDisablePolicy.ShizukuAlertType.NONE,
                AppDisablePolicy.resolveShizukuAlert(false, true, 1, true, true, true, true, true));
    }

    @Test
    public void shouldNotifyBackgroundShizukuLost_onlyFiresOnceAfterActiveMonitorDrops() {
        // 刚开机从未成功连接过监听 -> 不发通知防误报
        assertFalse(AppDisablePolicy.shouldNotifyBackgroundShizukuLost(false, true, 2, false));
        // 活跃监测中途断线 -> 发一次通知
        assertTrue(AppDisablePolicy.shouldNotifyBackgroundShizukuLost(true, true, 2, false));
        // 同一断线周期已提醒过 -> 不重复刷屏
        assertFalse(AppDisablePolicy.shouldNotifyBackgroundShizukuLost(true, true, 2, true));
        // 开关已关或无规则 -> 不发通知
        assertFalse(AppDisablePolicy.shouldNotifyBackgroundShizukuLost(true, false, 2, false));
        assertFalse(AppDisablePolicy.shouldNotifyBackgroundShizukuLost(true, true, 0, false));
    }

    @Test
    public void selectInstalledShizukuPackage_prefersOfficialPrivilegedApiPackage() {
        assertEquals("moe.shizuku.privileged.api", AppDisablePolicy.SHIZUKU_MANAGER_PACKAGES.get(0));
        assertEquals("moe.shizuku.privileged.api",
                AppDisablePolicy.selectInstalledShizukuPackage(
                        Arrays.asList("moe.shizuku.manager", "moe.shizuku.privileged.api")));
        assertEquals("moe.shizuku.privileged.api",
                AppDisablePolicy.selectInstalledShizukuPackage(
                        Collections.singletonList("moe.shizuku.privileged.api")));
        assertEquals("moe.shizuku.manager",
                AppDisablePolicy.selectInstalledShizukuPackage(
                        Collections.singletonList("moe.shizuku.manager")));
        assertNull(AppDisablePolicy.selectInstalledShizukuPackage(
                Collections.singletonList("com.example.unrelated")));
        assertNull(AppDisablePolicy.selectInstalledShizukuPackage(Collections.emptyList()));
        assertNull(AppDisablePolicy.selectInstalledShizukuPackage(null));
    }
}
