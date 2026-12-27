package com.accessibilitymanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.pm.PackageManager;

import org.junit.Test;

import java.util.Set;

public class ServiceListDiagnosticsTest {

    @Test
    public void normalizeAndShortenComponentId_handlesShortAndFullForms() {
        assertEquals(
                "com.omarea.vtools/com.omarea.vtools.AccessibilitySceneMode",
                ServiceListDiagnostics.normalizeComponentId("com.omarea.vtools/.AccessibilitySceneMode"));
        assertEquals(
                "com.omarea.vtools/com.omarea.vtools.AccessibilitySceneMode",
                ServiceListDiagnostics.normalizeComponentId("com.omarea.vtools/com.omarea.vtools.AccessibilitySceneMode"));
        assertEquals(
                "com.omarea.vtools/.AccessibilitySceneMode",
                ServiceListDiagnostics.shortenComponentId("com.omarea.vtools/com.omarea.vtools.AccessibilitySceneMode"));
        assertEquals(
                "com.foo/com.bar.OtherService",
                ServiceListDiagnostics.shortenComponentId("com.foo/com.bar.OtherService"));
        assertEquals("", ServiceListDiagnostics.normalizeComponentId(""));
        assertEquals("", ServiceListDiagnostics.normalizeComponentId("Exception: Unknown option"));
        assertEquals("", ServiceListDiagnostics.normalizeComponentId("a/b/c"));
    }

    @Test
    public void parsePmQueryServicesOutput_extractsValidComponentsAndIgnoresErrors() {
        String raw = "\n"
                + "Exception occurred while executing 'query-services':\n"
                + "java.lang.IllegalArgumentException: Unknown option: --query-flags\n"
                + "  at com.android.server.pm.PackageManagerShellCommand.run(Test.java:1)\n"
                + "com.omarea.vtools/.AccessibilitySceneMode\n"
                + "com.lele.llpower/com.lele.llpower.service.KeepAliveAccessibilityService\n"
                + "Warning: something\n"
                + "not-a-package/Foo\n";

        Set<String> parsed = ServiceListDiagnostics.parsePmQueryServicesOutput(raw);

        assertEquals(2, parsed.size());
        assertTrue(parsed.contains("com.omarea.vtools/com.omarea.vtools.AccessibilitySceneMode"));
        assertTrue(parsed.contains("com.lele.llpower/com.lele.llpower.service.KeepAliveAccessibilityService"));
    }

    @Test
    public void matchesSearchQuery_matchesShortClassPackageAndLabelsCaseInsensitively() {
        String shortId = "com.omarea.vtools/.AccessibilitySceneMode";
        assertTrue(ServiceListDiagnostics.matchesSearchQuery("scene", shortId, "Scene", "Scene - 场景模式"));
        assertTrue(ServiceListDiagnostics.matchesSearchQuery("场景模式", shortId, "Scene", "Scene - 场景模式"));
        assertTrue(ServiceListDiagnostics.matchesSearchQuery("vtools", shortId, "Scene", "Scene - 场景模式"));
        assertTrue(ServiceListDiagnostics.matchesSearchQuery("AccessibilitySceneMode", shortId, "Scene", "Scene - 场景模式"));
        assertTrue(ServiceListDiagnostics.matchesSearchQuery(".accessibilityscenemode", shortId, "Scene", "Scene - 场景模式"));
        assertFalse(ServiceListDiagnostics.matchesSearchQuery("macrodroid", shortId, "Scene", "Scene - 场景模式"));
    }

    @Test
    public void formatReport_distinguishesHmaHiddenDisabledComponentAndAmsFilter() {
        ServiceListDiagnostics.Snapshot snap = new ServiceListDiagnostics.Snapshot();
        snap.queryAllPackagesGranted = true;
        snap.userOnly = false;
        snap.favoritesTab = false;
        snap.visiblePkgTotal = 120;
        snap.visiblePkgUser = 40;
        snap.visiblePkgSystem = 80;

        // 1. 正常可见服务（存在于 AM / App PM / Shell PM）
        String normalId = "com.lele.llpower/com.lele.llpower.service.KeepAliveAccessibilityService";
        snap.amServices.add(new ServiceListDiagnostics.AmServiceRecord(
                normalId, "LLPower", "LLPower", false, false, 34, ""));
        snap.pmEnabledComponents.add(normalId);
        snap.pmAllServices.add(new ServiceListDiagnostics.PmServiceRecord(
                normalId, "LLPower", "LLPower",
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                true, true, ServiceListDiagnostics.BIND_ACCESSIBILITY_PERMISSION,
                true, false, false, 34));

        // 2. 疑似 HMA / 包可见性屏蔽（Shell 可见但 App PM 不可见）
        String hmaHiddenId = "com.omarea.vtools/com.omarea.vtools.AccessibilitySceneMode";
        snap.shellSource = "Root";
        snap.shellAllSupported = true;
        snap.shellEnabledComponents.add(normalId);
        snap.shellEnabledComponents.add(hmaHiddenId);
        snap.shellAllComponents.add(normalId);
        snap.shellAllComponents.add(hmaHiddenId);

        // 3. 组件被禁用（App PM 含禁用可见，compState=DISABLED）
        String disabledId = "com.example.disabled/com.example.disabled.DisabledService";
        snap.pmAllServices.add(new ServiceListDiagnostics.PmServiceRecord(
                disabledId, "DisabledApp", "DisabledSvc",
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                true, true, ServiceListDiagnostics.BIND_ACCESSIBILITY_PERMISSION,
                true, false, false, 33));
        snap.shellAllComponents.add(disabledId);

        // 4. App PM 已启用且权限/meta-data 完整，但 AM 列表缺失 -> 重点标记 [!]
        String amsFilteredId = "com.example.filtered/com.example.filtered.FilteredService";
        snap.pmEnabledComponents.add(amsFilteredId);
        snap.pmAllServices.add(new ServiceListDiagnostics.PmServiceRecord(
                amsFilteredId, "FilteredApp", "FilteredSvc",
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                true, true, ServiceListDiagnostics.BIND_ACCESSIBILITY_PERMISSION,
                true, false, false, 30));
        snap.shellEnabledComponents.add(amsFilteredId);
        snap.shellAllComponents.add(amsFilteredId);

        String report = ServiceListDiagnostics.formatReport(snap);

        assertTrue(report.contains("QUERY_ALL_PACKAGES=true"));
        assertTrue(report.contains("可见应用总数=120 (用户=40, 系统=80)"));
        assertTrue(report.contains("仅 Shell(Root) 可见但 App PM 不可见 (1)"));
        assertTrue(report.contains("com.omarea.vtools/.AccessibilitySceneMode [shellEnabled=true inAM=false]"));
        assertTrue(report.contains("App PM 可见但 AM 列表缺失 (2)"));
        assertTrue(report.contains("com.example.disabled/.DisabledService | app=\"DisabledApp\" pmEnabled=false"));
        assertTrue(report.contains("compState=DISABLED"));
        assertTrue(report.contains("com.example.filtered/.FilteredService [!] | app=\"FilteredApp\" pmEnabled=true"));
        assertTrue(report.contains("App AM.getInstalledAccessibilityServiceList() 明细 (1)"));
        assertTrue(report.contains("com.lele.llpower/.service.KeepAliveAccessibilityService | \"LLPower\" [user sdk=34]"));
    }
}
