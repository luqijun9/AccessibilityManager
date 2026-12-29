package com.accessibilitymanager.probe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.os.Bundle;

import org.junit.Before;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

public class AccessibilityHideGuardTest {

    @Before
    public void setUp() {
        AccessibilityHideGuard.resetForTesting();
        ModuleConfigStore.resetForTesting();
    }

    @Test
    public void parsePackageSet_supportsMultipleDelimitersAndDeduplicates() {
        assertTrue(AccessibilityHideGuard.parsePackageSet(null).isEmpty());
        assertTrue(AccessibilityHideGuard.parsePackageSet("").isEmpty());
        assertTrue(AccessibilityHideGuard.parsePackageSet(" : , \n ").isEmpty());

        Set<String> parsed = AccessibilityHideGuard.parsePackageSet(
                " com.foo.app : com.bar.app,com.foo.app\ncom.baz.app ");
        assertEquals(3, parsed.size());
        assertTrue(parsed.contains("com.foo.app"));
        assertTrue(parsed.contains("com.bar.app"));
        assertTrue(parsed.contains("com.baz.app"));
    }

    @Test
    public void normalizePackageList_sortsAndDeduplicates() {
        assertEquals("", AccessibilityHideGuard.normalizePackageList(null));
        assertEquals("", AccessibilityHideGuard.normalizePackageList(Collections.<String>emptyList()));
        assertEquals("com.a.app:com.b.app:com.c.app",
                AccessibilityHideGuard.normalizePackageList(
                        Arrays.asList("com.c.app", " com.a.app ", "com.b.app", "com.a.app", "")));
    }

    @Test
    public void resolveTransportCallIndices_handlesAndroid9ThroughAndroid17Signatures() {
        // Android 12~17: call(AttributionSource, String authority, String method, String arg, Bundle)
        AccessibilityHideGuard.TransportCallLayout api31 =
                AccessibilityHideGuard.resolveTransportCallIndices(new Class<?>[] {
                        Object.class, String.class, String.class, String.class, Bundle.class
                });
        assertNotNull(api31);
        assertTrue(api31.hasAuthorityArg());
        assertEquals(1, api31.authorityIndex);
        assertEquals(2, api31.methodIndex);
        assertEquals(3, api31.argIndex);

        // Android 11: call(String callingPkg, String attributionTag, String authority, String method, String arg, Bundle)
        AccessibilityHideGuard.TransportCallLayout api30 =
                AccessibilityHideGuard.resolveTransportCallIndices(new Class<?>[] {
                        String.class, String.class, String.class, String.class, String.class, Bundle.class
                });
        assertNotNull(api30);
        assertTrue(api30.hasAuthorityArg());
        assertEquals(2, api30.authorityIndex);
        assertEquals(3, api30.methodIndex);
        assertEquals(4, api30.argIndex);

        // Android 10: call(String callingPkg, String authority, String method, String arg, Bundle)
        AccessibilityHideGuard.TransportCallLayout api29 =
                AccessibilityHideGuard.resolveTransportCallIndices(new Class<?>[] {
                        String.class, String.class, String.class, String.class, Bundle.class
                });
        assertNotNull(api29);
        assertTrue(api29.hasAuthorityArg());
        assertEquals(1, api29.authorityIndex);
        assertEquals(2, api29.methodIndex);
        assertEquals(3, api29.argIndex);

        // Android 9 及更早: call(String callingPkg, String method, String arg, Bundle)
        AccessibilityHideGuard.TransportCallLayout api28 =
                AccessibilityHideGuard.resolveTransportCallIndices(new Class<?>[] {
                        String.class, String.class, String.class, Bundle.class
                });
        assertNotNull(api28);
        assertFalse(api28.hasAuthorityArg());
        assertEquals(-1, api28.authorityIndex);
        assertEquals(1, api28.methodIndex);
        assertEquals(2, api28.argIndex);

        // 非法签名应返回 null 跳过挂载
        assertNull(AccessibilityHideGuard.resolveTransportCallIndices(new Class<?>[] {
                String.class, String.class, Bundle.class
        }));
        assertNull(AccessibilityHideGuard.resolveTransportCallIndices(new Class<?>[] {
                Object.class, String.class, String.class, String.class, String.class
        }));
    }

    @Test
    public void replacementValueForSecureKey_onlyMatchesTwoAccessibilityKeys() {
        assertEquals("", AccessibilityHideGuard.replacementValueForSecureKey(
                AccessibilityHideGuard.KEY_ENABLED_SERVICES));
        assertEquals("0", AccessibilityHideGuard.replacementValueForSecureKey(
                AccessibilityHideGuard.KEY_ACCESSIBILITY_ENABLED));
        assertNull(AccessibilityHideGuard.replacementValueForSecureKey("MULTI_SIM_DATA_CALL_SUBSCRIPTION"));
        assertNull(AccessibilityHideGuard.replacementValueForSecureKey(null));
    }

    @Test
    public void isHideGuardActive_requiresAllThreeConditions() {
        Set<String> nonEmpty = AccessibilityHideGuard.parsePackageSet("com.target.app");
        Set<String> empty = Collections.emptySet();

        assertTrue(AccessibilityHideGuard.isHideGuardActive(true, true, nonEmpty));
        assertFalse(AccessibilityHideGuard.isHideGuardActive(false, true, nonEmpty));
        assertFalse(AccessibilityHideGuard.isHideGuardActive(true, false, nonEmpty));
        assertFalse(AccessibilityHideGuard.isHideGuardActive(true, true, empty));
        assertFalse(AccessibilityHideGuard.isHideGuardActive(true, true, null));
    }

    @Test
    public void maskSettingsCallBundleIfMatched_shortCircuitsNonMatchingCallsWithoutResolvingUid() {
        AccessibilityHideGuard.TransportCallLayout layout =
                new AccessibilityHideGuard.TransportCallLayout(1, 2, 3);
        Set<String> blocked = AccessibilityHideGuard.parsePackageSet("com.target.app");
        AtomicInteger uidLookups = new AtomicInteger();
        Bundle result = new Bundle();

        // 1. 非 settings authority -> 绝不查 UID
        assertFalse(AccessibilityHideGuard.maskSettingsCallBundleIfMatched(
                layout,
                Arrays.asList(new Object(), "media", "GET_secure",
                        AccessibilityHideGuard.KEY_ENABLED_SERVICES, null),
                null, result, blocked, () -> {
                    uidLookups.incrementAndGet();
                    return new String[] { "com.target.app" };
                }));
        assertEquals(0, uidLookups.get());

        // 2. 非 GET_secure 方法 -> 绝不查 UID
        assertFalse(AccessibilityHideGuard.maskSettingsCallBundleIfMatched(
                layout,
                Arrays.asList(new Object(), "settings", "GET_global",
                        "MULTI_SIM_DATA_CALL_SUBSCRIPTION", null),
                null, result, blocked, () -> {
                    uidLookups.incrementAndGet();
                    return new String[] { "com.target.app" };
                }));
        assertEquals(0, uidLookups.get());

        // 3. null authority 绝不会导致参数左移误匹配（修复原版 ArrayList 过滤 Bug）
        assertFalse(AccessibilityHideGuard.maskSettingsCallBundleIfMatched(
                layout,
                Arrays.asList(null, null, "settings", "GET_secure",
                        AccessibilityHideGuard.KEY_ENABLED_SERVICES),
                null, result, blocked, () -> {
                    uidLookups.incrementAndGet();
                    return new String[] { "com.target.app" };
                }));
        assertEquals(0, uidLookups.get());

        // 4. 命中黑名单调用方 -> 返回 true 并计入 hits
        List<Object> matchingArgs = Arrays.asList(
                new Object(), "settings", "GET_secure",
                AccessibilityHideGuard.KEY_ACCESSIBILITY_ENABLED, null);
        assertTrue(AccessibilityHideGuard.maskSettingsCallBundleIfMatched(
                layout, matchingArgs, null, result, blocked, () -> {
                    uidLookups.incrementAndGet();
                    return new String[] { "com.target.app" };
                }));
        assertEquals(1, uidLookups.get());
        assertEquals(1L, AccessibilityHideGuard.getHitsForTesting());

        // 5. 非黑名单调用方 -> 返回 false 且 hits 不增
        assertFalse(AccessibilityHideGuard.maskSettingsCallBundleIfMatched(
                layout, matchingArgs, null, result, blocked, () -> {
                    uidLookups.incrementAndGet();
                    return new String[] { "com.safe.app" };
                }));
        assertEquals(2, uidLookups.get());
        assertEquals(1L, AccessibilityHideGuard.getHitsForTesting());
    }

    @Test
    public void hotReload_preservesHideConfigAndCountersAcrossGenerations() {
        ModuleConfigStore.setModuleEnabledCache("1");
        ModuleConfigStore.setHideEnableCache("1");
        ModuleConfigStore.setHidePackagesCache("com.alpha.app:com.beta.app");

        AccessibilityHideGuard.TransportCallLayout layout =
                new AccessibilityHideGuard.TransportCallLayout(1, 2, 3);
        assertTrue(AccessibilityHideGuard.maskSettingsCallBundleIfMatched(
                layout,
                Arrays.asList(new Object(), "settings", "GET_secure",
                        AccessibilityHideGuard.KEY_ENABLED_SERVICES, null),
                null, new Bundle(), ModuleConfigStore.getHidePackagesSet(),
                () -> new String[] { "com.alpha.app" }));

        Map<String, Object> saved = new HashMap<>();
        ModuleConfigStore.saveHotReloadState(saved);
        AccessibilityHideGuard.saveHotReloadState(saved);

        // 模拟旧代卸载清理
        ModuleConfigStore.clearForHotReload();
        AccessibilityHideGuard.clearForHotReload();
        assertFalse(ModuleConfigStore.isHideEnabled());
        assertTrue(ModuleConfigStore.getHidePackagesSet().isEmpty());

        // 模拟新代接管恢复
        ModuleConfigStore.restoreHotReloadState(saved);
        AccessibilityHideGuard.restoreHotReloadState(saved);

        assertTrue(ModuleConfigStore.isModuleEnabled());
        assertTrue(ModuleConfigStore.isHideEnabled());
        assertEquals(2, ModuleConfigStore.getHidePackagesSet().size());
        assertTrue(ModuleConfigStore.getHidePackagesSet().contains("com.beta.app"));
        assertEquals(1L, AccessibilityHideGuard.getHitsForTesting());
        assertEquals(1L, AccessibilityHideGuard.getQueriesForTesting());
    }

    @Test
    public void getActiveBlockedPackages_neverReadsSettingsWhenModuleEnableCacheIsNull() {
        // 回归测试：模拟从旧代热重载后 sModuleEnabledCache 尚未预热（null），
        // 即使 hide 开关与黑名单已就绪也必须纯内存返回 null，绝不能触发 Settings.Secure 递归。
        ModuleConfigStore.setModuleEnabledCache(null);
        ModuleConfigStore.setHideEnableCache("1");
        ModuleConfigStore.setHidePackagesCache("com.target.app");
        assertNull(AccessibilityHideGuard.getActiveBlockedPackages());

        ModuleConfigStore.setModuleEnabledCache("1");
        Set<String> active = AccessibilityHideGuard.getActiveBlockedPackages();
        assertNotNull(active);
        assertTrue(active.contains("com.target.app"));
    }

    @Test
    public void selfTest_isStrictlyScopedToProbePidExpiresAutomaticallyAndTracksPointHits() {
        long t0 = 10_000L;
        int probePid = 42424;
        int mainPid = 10101;

        AccessibilityHideGuard.startSelfTestAt(probePid, t0);
        // 仅匹配自检子进程 PID，主进程 PID 绝不受影响
        assertTrue(AccessibilityHideGuard.isSelfTestPidActive(probePid, t0 + 100L));
        assertFalse(AccessibilityHideGuard.isSelfTestPidActive(mainPid, t0 + 100L));

        // 即使生产黑名单为空，自检模式也能独立命中并只计入自检点计数而不污染生产 hits
        AccessibilityHideGuard.TransportCallLayout layout =
                new AccessibilityHideGuard.TransportCallLayout(1, 2, 3);
        assertTrue(AccessibilityHideGuard.maskSettingsCallBundleIfMatched(
                layout,
                Arrays.asList(new Object(), "settings", "GET_secure",
                        AccessibilityHideGuard.KEY_ACCESSIBILITY_ENABLED, null),
                null, new Bundle(), Collections.<String>emptySet(), true, null));
        assertTrue(AccessibilityHideGuard.maskSettingsCallBundleIfMatched(
                layout,
                Arrays.asList(new Object(), "settings", "GET_secure",
                        AccessibilityHideGuard.KEY_ENABLED_SERVICES, null),
                null, new Bundle(), Collections.<String>emptySet(), true, null));
        assertEquals(0L, AccessibilityHideGuard.getHitsForTesting());

        String summary = AccessibilityHideGuard.stopSelfTest(probePid);
        assertTrue(summary.contains("GET_secure(accessibility_enabled)=1"));
        assertTrue(summary.contains("GET_secure(enabled_accessibility_services)=1"));
        assertFalse(AccessibilityHideGuard.isSelfTestPidActive(probePid, t0 + 200L));

        // 超过 SELF_TEST_TTL_MS 未调用 stop 时也必须自动过期失效
        AccessibilityHideGuard.startSelfTestAt(probePid, t0);
        assertFalse(AccessibilityHideGuard.isSelfTestPidActive(
                probePid, t0 + AccessibilityHideGuard.SELF_TEST_TTL_MS));
    }

    @Test
    public void stopSelfTestAt_reportsWindowStatesAndDoesNotClearForeignActiveSession() {
        long t0 = 50_000L;
        int activePid = 11111;
        int otherPid = 22222;

        // 1. 未启动时停检 -> already_cleared
        AccessibilityHideGuard.stopSelfTestAt(activePid, t0);
        assertEquals("already_cleared", AccessibilityHideGuard.getLastSelfTestStopStateForTesting());

        // 2. 正常窗口内停检并附带 Transport 追踪摘要 -> active
        AccessibilityHideGuard.startSelfTestAt(activePid, t0);
        AccessibilityHideGuard.recordSelfTestTransportEventForTesting("method=GET_global");
        AccessibilityHideGuard.recordSelfTestTransportEventForTesting(null);
        AccessibilityHideGuard.stopSelfTestAt(activePid, t0 + 300L);
        assertEquals("active", AccessibilityHideGuard.getLastSelfTestStopStateForTesting());
        assertEquals("transportSeen=2; notes=[method=GET_global]",
                AccessibilityHideGuard.getLastSelfTestTraceSummaryForTesting());

        // 3. 并发另一个 PID 误停检 -> pid_mismatch 且绝不能清掉当前活跃 PID
        AccessibilityHideGuard.startSelfTestAt(activePid, t0);
        AccessibilityHideGuard.stopSelfTestAt(otherPid, t0 + 100L);
        assertEquals("pid_mismatch(active=11111,req=22222)",
                AccessibilityHideGuard.getLastSelfTestStopStateForTesting());
        assertTrue(AccessibilityHideGuard.isSelfTestPidActive(activePid, t0 + 200L));

        // 4. 超过 5s TTL 才停检 -> expired(over=...) 并完成清理
        AccessibilityHideGuard.stopSelfTestAt(activePid,
                t0 + AccessibilityHideGuard.SELF_TEST_TTL_MS + 250L);
        assertEquals("expired(over=250ms)",
                AccessibilityHideGuard.getLastSelfTestStopStateForTesting());
        assertFalse(AccessibilityHideGuard.isSelfTestPidActive(activePid, t0 + 100L));
    }

    @Test
    public void describeTransportCallMiss_pinpointsExactFilterReason() {
        AccessibilityHideGuard.TransportCallLayout layout =
                new AccessibilityHideGuard.TransportCallLayout(1, 2, 3);

        assertEquals("argsShort(2<4)", AccessibilityHideGuard.describeTransportCallMiss(
                layout, Arrays.asList("a", "b"), null));
        assertEquals("auth=media", AccessibilityHideGuard.describeTransportCallMiss(
                layout, Arrays.asList(new Object(), "media", "GET_secure",
                        AccessibilityHideGuard.KEY_ENABLED_SERVICES, null), null));
        assertEquals("method=GET_global", AccessibilityHideGuard.describeTransportCallMiss(
                layout, Arrays.asList(new Object(), "settings", "GET_global",
                        AccessibilityHideGuard.KEY_ENABLED_SERVICES, null), null));
        assertEquals("otherKey=android_id", AccessibilityHideGuard.describeTransportCallMiss(
                layout, Arrays.asList(new Object(), "settings", "GET_secure",
                        "android_id", null), null));
        assertEquals("nonStringKey=Integer", AccessibilityHideGuard.describeTransportCallMiss(
                layout, Arrays.asList(new Object(), "settings", "GET_secure",
                        123, null), null));
    }

    private static final class DummyTarget {
        @SuppressWarnings("unused")
        long addClient(Object client, int userId, int flags) {
            return 0L;
        }
    }

    @Test
    public void describeDeclaredMethods_formatsOverloadSignaturesForDiagnostics() {
        assertEquals("addClient(Object,int,int)->long",
                AccessibilityHideGuard.describeDeclaredMethods(DummyTarget.class, "addClient"));
        assertEquals("<none>",
                AccessibilityHideGuard.describeDeclaredMethods(DummyTarget.class, "nonExistent"));
    }

    @Test
    public void scoreSpoofReaderCandidate_prioritizesSelectToSpeakAndFiltersThirdParty() {
        // 1. Google 随选朗读（即使在国产 ROM 上用户手动安装无 FLAG_SYSTEM）得分最高
        int googleSelect = AccessibilityHideGuard.scoreSpoofReaderCandidate(
                AccessibilityHideGuard.PKG_GOOGLE_TALKBACK,
                "com.google.android.accessibility.selecttospeak.SelectToSpeakService",
                false, AccessibilityHideGuard.FEEDBACK_SPOKEN_BIT, true);
        int googleTalkBack = AccessibilityHideGuard.scoreSpoofReaderCandidate(
                AccessibilityHideGuard.PKG_GOOGLE_TALKBACK,
                "com.google.android.marvin.talkback.TalkBackService",
                true, AccessibilityHideGuard.FEEDBACK_SPOKEN_BIT, true);
        int oemSelect = AccessibilityHideGuard.scoreSpoofReaderCandidate(
                "com.oplus.accessibility",
                "com.oplus.accessibility.SelectToSpeakService",
                true, AccessibilityHideGuard.FEEDBACK_SPOKEN_BIT, true);
        int oemReader = AccessibilityHideGuard.scoreSpoofReaderCandidate(
                "com.miui.accessibility",
                "com.miui.accessibility.ScreenReaderService",
                true, AccessibilityHideGuard.FEEDBACK_SPOKEN_BIT, true);
        int sysSpoken = AccessibilityHideGuard.scoreSpoofReaderCandidate(
                "com.android.systema11y",
                "com.android.systema11y.AssistService",
                true, AccessibilityHideGuard.FEEDBACK_SPOKEN_BIT, false);
        int sysFallback = AccessibilityHideGuard.scoreSpoofReaderCandidate(
                "com.android.systema11y",
                "com.android.systema11y.OtherService",
                true, 16, false);

        assertTrue(googleSelect > googleTalkBack);
        assertTrue(googleTalkBack > oemSelect);
        assertTrue(oemSelect > oemReader);
        assertTrue(oemReader > sysSpoken);
        assertTrue(sysSpoken > sysFallback);
        assertTrue(sysFallback > 0);

        // 2. 第三方自动化服务与管理器自身必须被拒绝（-1）
        assertEquals(-1, AccessibilityHideGuard.scoreSpoofReaderCandidate(
                "li.songe.gkd", "li.songe.gkd.service.A11yService",
                false, 16, false));
        assertEquals(-1, AccessibilityHideGuard.scoreSpoofReaderCandidate(
                AutoRepairEntry.MANAGER_PACKAGE,
                "com.accessibilitymanager.MyAccessibilityService",
                true, AccessibilityHideGuard.FEEDBACK_SPOKEN_BIT, true));
    }

    @Test
    public void matchesFeedbackType_respectsBitmaskAndAllMask() {
        assertTrue(AccessibilityHideGuard.matchesFeedbackType(1, -1));
        assertTrue(AccessibilityHideGuard.matchesFeedbackType(1, 1));
        assertFalse(AccessibilityHideGuard.matchesFeedbackType(1, 16));
        assertFalse(AccessibilityHideGuard.matchesFeedbackType(1, 0));
        // serviceFeedbackType=0 时按 FEEDBACK_SPOKEN(1) 兜底
        assertTrue(AccessibilityHideGuard.matchesFeedbackType(0, 1));
        assertFalse(AccessibilityHideGuard.matchesFeedbackType(0, 16));
    }

    @Test
    public void ensureAccessibilityEnabledState_setsEnabledBitWithoutTouchingTouchExploration() {
        // 原始为 0L：置位 ACCESSIBILITY_ENABLED(0x1)，高 32 位补全 TYPES_ALL_MASK，且绝不开启 TOUCH_EXPLORATION(0x2)
        long fromZero = AccessibilityHideGuard.ensureAccessibilityEnabledState(0L);
        assertEquals(AccessibilityHideGuard.STATE_FLAG_ACCESSIBILITY_ENABLED,
                fromZero & 0xFFFFFFFFL);
        assertEquals(0L, fromZero & AccessibilityHideGuard.STATE_FLAG_TOUCH_EXPLORATION_ENABLED);
        assertEquals(AccessibilityHideGuard.TYPES_ALL_MASK_UINT, (fromZero >>> 32) & 0xFFFFFFFFL);

        // 已有高 32 位事件掩码与其它低位标志：原样保留高 32 位和低位，并保证 bit0=1、bit1 不被误开
        long raw = (0x00001234L << 32) | 0x4L;
        long adjusted = AccessibilityHideGuard.ensureAccessibilityEnabledState(raw);
        assertEquals(0x00001234L, (adjusted >>> 32) & 0xFFFFFFFFL);
        assertEquals(0x5L, adjusted & 0xFFFFFFFFL);
        assertEquals(0L, adjusted & AccessibilityHideGuard.STATE_FLAG_TOUCH_EXPLORATION_ENABLED);
    }

    @Test
    public void parseSyncHidePayload_supportsLegacyTwoPartAndEnforcesMutualExclusion() {
        // 旧版 2 段格式保留 fallbackSpoof，并对与 hide 冲突的包自动剔除
        AccessibilityHideGuard.SyncHidePayload legacy =
                AccessibilityHideGuard.parseSyncHidePayload("1|com.bank.app", "com.bank.app:com.shop.app");
        assertEquals("1", legacy.enable);
        assertEquals("com.bank.app", legacy.hidePackages);
        assertEquals("com.shop.app", legacy.spoofPackages);

        // 新版 3 段格式：完全隐藏优先于伪装系统读屏
        AccessibilityHideGuard.SyncHidePayload v3 =
                AccessibilityHideGuard.parseSyncHidePayload(
                        "1|com.b.app:com.a.app|com.c.app:com.a.app", "");
        assertEquals("1", v3.enable);
        assertEquals("com.a.app:com.b.app", v3.hidePackages);
        assertEquals("com.c.app", v3.spoofPackages);
    }

    @Test
    public void spoofMode_replacesSecureKeysAndDegradesSafelyWhenNoSystemReader() {
        String spoofComp = "com.google.android.marvin.talkback/com.google.android.accessibility.selecttospeak.SelectToSpeakService";
        assertEquals("1", AccessibilityHideGuard.replacementValueForSecureKey(
                AccessibilityHideGuard.KEY_ACCESSIBILITY_ENABLED,
                AccessibilityHideGuard.MODE_SPOOF_READER, spoofComp));
        assertEquals(spoofComp, AccessibilityHideGuard.replacementValueForSecureKey(
                AccessibilityHideGuard.KEY_ENABLED_SERVICES,
                AccessibilityHideGuard.MODE_SPOOF_READER, spoofComp));
        // 无可用系统读屏时返回 null 安全放行
        assertNull(AccessibilityHideGuard.replacementValueForSecureKey(
                AccessibilityHideGuard.KEY_ENABLED_SERVICES,
                AccessibilityHideGuard.MODE_SPOOF_READER, ""));

        AccessibilityHideGuard.TransportCallLayout layout =
                new AccessibilityHideGuard.TransportCallLayout(1, 2, 3);
        Set<String> hideSet = AccessibilityHideGuard.parsePackageSet("com.bank.app");
        Set<String> spoofSet = AccessibilityHideGuard.parsePackageSet("com.flutter.app:com.bank.app");
        List<Object> args = Arrays.asList(new Object(), "settings", "GET_secure",
                AccessibilityHideGuard.KEY_ENABLED_SERVICES, null);

        // 1. 伪装名单命中且有可用系统读屏 -> 返回 true 并计入命中
        assertTrue(AccessibilityHideGuard.maskSettingsCallBundleIfMatched(
                layout, args, null, new Bundle(), hideSet, spoofSet, spoofComp, false,
                () -> new String[] { "com.flutter.app" }));
        assertEquals(1L, AccessibilityHideGuard.getHitsForTesting());

        // 2. 伪装名单命中但本机无系统读屏（spoofComp 为空） -> 返回 false 安全降级，不计命中
        assertFalse(AccessibilityHideGuard.maskSettingsCallBundleIfMatched(
                layout, args, null, new Bundle(), hideSet, spoofSet, "", false,
                () -> new String[] { "com.flutter.app" }));
        assertEquals(1L, AccessibilityHideGuard.getHitsForTesting());

        // 3. 同一包同时出现在两名单时，完全隐藏优先
        AccessibilityHideGuard.CallerMatch conflict = AccessibilityHideGuard.matchCallerAction(
                hideSet, spoofSet, () -> new String[] { "com.bank.app" });
        assertNotNull(conflict);
        assertEquals(AccessibilityHideGuard.MODE_HIDE, conflict.mode);
    }

    @Test
    public void hotReload_preservesSpoofPackagesAcrossGenerations() {
        ModuleConfigStore.setModuleEnabledCache("1");
        ModuleConfigStore.setHideEnableCache("1");
        ModuleConfigStore.setHidePackagesCache("com.bank.app");
        ModuleConfigStore.setHideSpoofPackagesCache("com.flutter.app:com.web.app");

        Map<String, Object> saved = new HashMap<>();
        ModuleConfigStore.saveHotReloadState(saved);
        ModuleConfigStore.clearForHotReload();
        assertTrue(ModuleConfigStore.getHideSpoofPackagesSet().isEmpty());

        ModuleConfigStore.restoreHotReloadState(saved);
        assertEquals(2, ModuleConfigStore.getHideSpoofPackagesSet().size());
        assertTrue(ModuleConfigStore.getHideSpoofPackagesSet().contains("com.flutter.app"));
        assertNotNull(AccessibilityHideGuard.getActiveSpoofPackages());
    }

    @Test
    public void selectSpoofTargetWithPrimaryUserFallback_recoversUserZeroReaderForDualApp() {
        AccessibilityHideGuard.SpoofReaderTarget user0Select =
                new AccessibilityHideGuard.SpoofReaderTarget(
                        new Object(), "com.google.android.marvin.talkback/.SelectToSpeakService",
                        "随选朗读", 1, 1000, 100L);
        AccessibilityHideGuard.SpoofReaderTarget user999Low =
                new AccessibilityHideGuard.SpoofReaderTarget(
                        new Object(), "com.oem.assist/.MenuService",
                        "无障碍菜单", 16, 200, 100L);

        // 1. 双开空间(999)查不到任何读屏 -> 自动回退主空间(0)
        AtomicInteger calls1 = new AtomicInteger();
        AccessibilityHideGuard.SpoofReaderTarget res1 =
                AccessibilityHideGuard.selectSpoofTargetWithPrimaryUserFallback(999, uid -> {
                    calls1.incrementAndGet();
                    return uid == 0 ? user0Select : null;
                });
        assertEquals(2, calls1.get());
        assertEquals(user0Select, res1);

        // 2. 双开空间(999)仅查到低分系统杂项(200) -> 回退主空间(0)并择优采用随选朗读(1000)
        AtomicInteger calls2 = new AtomicInteger();
        AccessibilityHideGuard.SpoofReaderTarget res2 =
                AccessibilityHideGuard.selectSpoofTargetWithPrimaryUserFallback(999, uid -> {
                    calls2.incrementAndGet();
                    return uid == 0 ? user0Select : user999Low;
                });
        assertEquals(2, calls2.get());
        assertEquals(user0Select, res2);

        // 3. 主空间(0)查询 -> 仅查一次，绝不重复查询
        AtomicInteger calls3 = new AtomicInteger();
        AccessibilityHideGuard.SpoofReaderTarget res3 =
                AccessibilityHideGuard.selectSpoofTargetWithPrimaryUserFallback(0, uid -> {
                    calls3.incrementAndGet();
                    return user0Select;
                });
        assertEquals(1, calls3.get());
        assertEquals(user0Select, res3);

        // 4. 双开空间(999)本身已安装高优随选朗读(1000) -> 短路不再回退主空间
        AtomicInteger calls4 = new AtomicInteger();
        AccessibilityHideGuard.SpoofReaderTarget res4 =
                AccessibilityHideGuard.selectSpoofTargetWithPrimaryUserFallback(999, uid -> {
                    calls4.incrementAndGet();
                    return user0Select;
                });
        assertEquals(1, calls4.get());
        assertEquals(user0Select, res4);
    }

    @Test
    public void getDiagnosticSummary_includesPmBoundErrorsAndLastSelfTestState() {
        String cleanSummary = AccessibilityHideGuard.getDiagnosticSummary();
        assertTrue(cleanSummary.contains("pmBound=false"));
        assertFalse(cleanSummary.contains("mountIssues="));
        assertFalse(cleanSummary.contains("lastError="));
        assertFalse(cleanSummary.contains("lastSelfTest="));

        AccessibilityHideGuard.setDiagnosticErrorsForTesting(
                "addClientNotFound", "Transport.call: NPE");
        AccessibilityHideGuard.startSelfTestAt(12345, 1000L);
        AccessibilityHideGuard.recordSelfTestTransportEventForTesting("auth=media");
        AccessibilityHideGuard.stopSelfTestAt(12345, 1100L);

        String richSummary = AccessibilityHideGuard.getDiagnosticSummary();
        assertTrue(richSummary.contains("pmBound=false"));
        assertTrue(richSummary.contains("mountIssues={addClientNotFound}"));
        assertTrue(richSummary.contains("lastError={Transport.call: NPE}"));
        assertTrue(richSummary.contains("lastSelfTest=active(transportSeen=1; notes=[auth=media])"));
    }
}
