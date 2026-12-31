package com.accessibilitymanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;

public class ModuleConfigTest {

    @Test
    public void isLoadedValueValid_matchesCurrentBootCount() {
        assertTrue(ModuleConfig.isLoadedValueValid("15|1", 15));
        assertFalse(ModuleConfig.isLoadedValueValid("14|1", 15));
    }

    @Test
    public void isLoadedValueValid_fallsBackWhenRomHasNoBootCount() {
        assertTrue(ModuleConfig.isLoadedValueValid("-1|1", -1));
        assertTrue(ModuleConfig.isLoadedValueValid("10|1", -1));
    }

    @Test
    public void isLoadedValueValid_rejectsNullEmptyOrMalformed() {
        assertFalse(ModuleConfig.isLoadedValueValid(null, 10));
        assertFalse(ModuleConfig.isLoadedValueValid("", 10));
        assertFalse(ModuleConfig.isLoadedValueValid("invalid|1", 10));
    }

    @Test
    public void hasUnconsumedGapInSecure_detectsTrimmedHeadOrSessionChange() {
        assertFalse(ModuleConfig.hasUnconsumedGapInSecure(null, "s1", 10L));
        assertFalse(ModuleConfig.hasUnconsumedGapInSecure("", "s1", 10L));
        assertFalse(ModuleConfig.hasUnconsumedGapInSecure("s1|15|1000|msg", "", 0L));
        assertFalse(ModuleConfig.hasUnconsumedGapInSecure("s1|10|1000|msg\ns1|11|1001|msg2", "s1", 10L));
        assertFalse(ModuleConfig.hasUnconsumedGapInSecure("s1|11|1001|msg2", "s1", 10L));
        assertTrue(ModuleConfig.hasUnconsumedGapInSecure("s1|15|1000|msg", "s1", 10L));
        assertTrue(ModuleConfig.hasUnconsumedGapInSecure("s2|1|1000|msg", "s1", 10L));
    }

    @Test
    public void shouldDrainForSecureKey_onlyAllowsEventsOrParentUri() {
        assertTrue(ModuleConfig.shouldDrainForSecureKey(null));
        assertTrue(ModuleConfig.shouldDrainForSecureKey(""));
        assertTrue(ModuleConfig.shouldDrainForSecureKey("secure"));
        assertTrue(ModuleConfig.shouldDrainForSecureKey(ModuleConfig.KEY_EVENTS));

        assertFalse("cmd_ack 变更不得触发日志拉取，避免自激广播刷屏",
                ModuleConfig.shouldDrainForSecureKey(ModuleConfig.KEY_CMD_ACK));
        assertFalse(ModuleConfig.shouldDrainForSecureKey(ModuleConfig.KEY_SERVICES));
        assertFalse(ModuleConfig.shouldDrainForSecureKey("enabled_accessibility_services"));
        assertFalse(ModuleConfig.shouldDrainForSecureKey(ModuleConfig.KEY_PAUSE_IN_POWER_SAVE));
        assertFalse(ModuleConfig.shouldDrainForSecureKey(ModuleConfig.KEY_ONE_KEY_SNAPSHOT));
        assertFalse(ModuleConfig.shouldDrainForSecureKey(ModuleConfig.KEY_HIDE_ENABLE));
        assertFalse(ModuleConfig.shouldDrainForSecureKey(ModuleConfig.KEY_HIDE_PACKAGES));
        assertFalse(ModuleConfig.shouldDrainForSecureKey(ModuleConfig.KEY_HIDE_SPOOF_PACKAGES));
        assertFalse(ModuleConfig.shouldDrainForSecureKey(ModuleConfig.KEY_HIDE_VISIBLE_MODE));
        assertFalse(ModuleConfig.shouldDrainForSecureKey(ModuleConfig.KEY_HIDE_VISIBLE_SERVICES));
    }

    @Test
    public void parseSnapshotList_handlesEmptyWhitespaceAndDuplicates() {
        assertEquals(0, ModuleConfig.countSnapshotServices(null));
        assertEquals(0, ModuleConfig.countSnapshotServices(""));
        assertEquals(0, ModuleConfig.countSnapshotServices(" :  : "));
        assertEquals(
                Arrays.asList("com.foo/.SvcA", "com.bar/com.bar.SvcB"),
                ModuleConfig.parseSnapshotList(" com.foo/.SvcA : com.bar/com.bar.SvcB : com.foo/.SvcA "));
        assertEquals(2, ModuleConfig.countSnapshotServices("com.foo/.SvcA:com.bar/com.bar.SvcB"));
    }

    @Test
    public void shouldPullLogsViaBinder_skipsUnnecessaryBroadcastOnObserverWhenNoGap() {
        // 观察器路径：KEY_EVENTS 可读且无缺口时，不需要再发 pull_logs 广播
        assertFalse(ModuleConfig.shouldPullLogsViaBinder(false, false, "s1|10|1000|msg"));
        // 观察器路径：出现 session/seq 缺口或读不到 KEY_EVENTS 时，必须走 Binder 分批补拉
        assertTrue(ModuleConfig.shouldPullLogsViaBinder(false, true, "s1|15|1000|msg"));
        assertTrue(ModuleConfig.shouldPullLogsViaBinder(false, false, null));
        // 显式调用 drainLogs（如打开界面/日志页）时允许 Binder 拉取全量尾段
        assertTrue(ModuleConfig.shouldPullLogsViaBinder(true, false, "s1|10|1000|msg"));
    }

    @Test
    public void parseAndFormatHidePackages_handlesDelimitersSortingAndDuplicates() {
        assertEquals(0, ModuleConfig.countHidePackages(null));
        assertEquals(0, ModuleConfig.countHidePackages(""));
        assertEquals(
                Arrays.asList("com.b.app", "com.a.app"),
                ModuleConfig.parseHidePackages(" com.b.app : com.a.app , com.b.app "));
        assertEquals(
                "com.a.app:com.b.app",
                ModuleConfig.formatHidePackages(Arrays.asList("com.b.app", " com.a.app ", "com.b.app")));
        assertEquals(
                "com.a.app",
                ModuleConfig.subtractHidePackages("com.b.app:com.a.app", Arrays.asList("com.b.app")));
        assertEquals(
                "",
                ModuleConfig.subtractHidePackages("com.b.app", Arrays.asList("com.b.app")));
    }

    @Test
    public void parseAndFormatVisibleServices_expandsShortClassAndDeduplicates() {
        assertEquals("com.foo/com.foo.SvcA", ModuleConfig.normalizeServiceComponent("com.foo/.SvcA"));
        assertEquals("com.foo/com.other.SvcB", ModuleConfig.normalizeServiceComponent("com.foo/com.other.SvcB"));
        assertEquals(
                Arrays.asList("com.foo/com.foo.SvcA", "com.bar/com.bar.SvcB"),
                ModuleConfig.parseVisibleServices(" com.foo/.SvcA : com.bar/com.bar.SvcB , com.foo/com.foo.SvcA "));
        assertEquals(
                "com.bar/com.bar.SvcB:com.foo/com.foo.SvcA",
                ModuleConfig.formatVisibleServices(
                        Arrays.asList("com.foo/.SvcA", "com.bar/com.bar.SvcB", "com.foo/com.foo.SvcA")));
        assertEquals(ModuleConfig.VISIBLE_MODE_AUTO, ModuleConfig.normalizeVisibleMode(null));
        assertEquals(ModuleConfig.VISIBLE_MODE_MANUAL, ModuleConfig.normalizeVisibleMode("manual"));
        assertTrue(ModuleConfig.scoreVisibleServiceCandidate(
                "com.heytap.speechassist", "com.heytap.speechassist.BreenoService", true, 16, false) >= 500);
        assertEquals(-1, ModuleConfig.scoreVisibleServiceCandidate(
                "li.songe.gkd", "li.songe.gkd.service.A11yService", false, 16, false));
    }

    @Test
    public void formatAndTruncateLastHideSelfTestDiag_handlesEmptyNormalAndOversizedInputs() {
        assertEquals("尚未执行过防无障碍检测自检\n",
                ModuleConfig.formatLastHideSelfTestSection(null, 0L, null));
        assertEquals("尚未执行过防无障碍检测自检\n",
                ModuleConfig.formatLastHideSelfTestSection("PASS", 1000L, "   "));

        String formatted = ModuleConfig.formatLastHideSelfTestSection(
                "ABNORMAL", 1798508676841L, "  line1\nline2  ");
        assertTrue(formatted.contains("记录状态: ABNORMAL"));
        assertTrue(formatted.contains("(1798508676841)"));
        assertTrue(formatted.contains("line1\nline2"));

        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 20_000; i++) {
            huge.append('a');
        }
        String truncated = ModuleConfig.truncateSavedSelfTestDiag(huge.toString());
        assertTrue(truncated.endsWith("\n...[已截断]"));
        assertTrue(truncated.length() < huge.length());
    }

    @Test
    public void stripRemovedOwnAccessibilityService_removesLegacySelfEntriesAndPreservesOthers() {
        String pkg = "com.accessibilitymanager";
        String proPkg = "com.accessibilitymanager.pro";

        assertTrue(ModuleConfig.isRemovedOwnAccessibilityService(
                "com.accessibilitymanager/.MyAccessibilityService", pkg));
        assertTrue(ModuleConfig.isRemovedOwnAccessibilityService(
                "com.accessibilitymanager/com.accessibilitymanager.MyAccessibilityService", pkg));
        assertTrue(ModuleConfig.isRemovedOwnAccessibilityService(
                "com.accessibilitymanager.pro/com.accessibilitymanager.MyAccessibilityService", proPkg));
        assertTrue(ModuleConfig.isRemovedOwnAccessibilityService(
                "com.accessibilitymanager.pro/.MyAccessibilityService", proPkg));

        // 绝不误伤其他应用（哪怕类名碰巧相同）或无效格式
        assertFalse(ModuleConfig.isRemovedOwnAccessibilityService(
                "com.other.app/.MyAccessibilityService", pkg));
        assertFalse(ModuleConfig.isRemovedOwnAccessibilityService(
                "com.accessibilitymanager/.OtherService", pkg));
        assertFalse(ModuleConfig.isRemovedOwnAccessibilityService(null, pkg));
        assertFalse(ModuleConfig.isRemovedOwnAccessibilityService("invalid", pkg));

        // 保留其他服务原有顺序与短/长类名格式
        String mixed = "com.foo/.SvcA:com.accessibilitymanager/.MyAccessibilityService:"
                + "com.bar/com.bar.SvcB:com.accessibilitymanager/com.accessibilitymanager.MyAccessibilityService";
        assertEquals(
                "com.foo/.SvcA:com.bar/com.bar.SvcB",
                ModuleConfig.stripRemovedOwnAccessibilityService(mixed, pkg));

        // 仅含自身服务时清空为空串
        assertEquals(
                "",
                ModuleConfig.stripRemovedOwnAccessibilityService(
                        "com.accessibilitymanager/.MyAccessibilityService", pkg));

        // 无残留项时原样返回，不擅自改动格式
        String clean = "com.foo/.SvcA:com.bar/com.bar.SvcB";
        assertEquals(
                clean,
                ModuleConfig.stripRemovedOwnAccessibilityService(clean, pkg));
    }
}

