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

    private static class DummyStubBase {
        @SuppressWarnings("unused")
        public boolean onTransact(int code, Object data, Object reply, int flags) {
            return true;
        }
    }

    private static final class DummyStubChild extends DummyStubBase {
    }

    @Test
    public void deoptOnTransactCaller_resolvesStubMethodAndHandlesErrorsSafely() {
        java.util.List<String> deopts = new java.util.ArrayList<>();
        assertTrue(AccessibilityHideGuard.deoptOnTransactCaller(
                m -> "onTransact".equals(m.getName()) && m.getParameterTypes().length == 4,
                DummyStubChild.class, "stub.onTransact", deopts));
        assertEquals(1, deopts.size());
        assertEquals("stub.onTransact=true", deopts.get(0));

        // 找不到 onTransact 时应安全记录 notFound
        deopts.clear();
        assertFalse(AccessibilityHideGuard.deoptOnTransactCaller(
                m -> true, DummyTarget.class, "missing.onTransact", deopts));
        assertEquals("missing.onTransact=notFound", deopts.get(0));

        // 框架抛异常时必须捕获并写入摘要，绝不阻断挂载
        deopts.clear();
        assertFalse(AccessibilityHideGuard.deoptOnTransactCaller(
                m -> {
                    throw new IllegalStateException("art boom");
                },
                DummyStubBase.class, "err.onTransact", deopts));
        assertTrue(deopts.get(0).startsWith("err.onTransact=err(IllegalStateException"));
    }
}
