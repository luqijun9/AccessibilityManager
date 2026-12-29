package com.accessibilitymanager.probe;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.os.Bundle;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModuleInterface;

public class AutoRepairEntryTest {

    @Before
    public void setUp() {
        AutoRepairEntry.resetForTesting();
    }

    @After
    public void tearDown() {
        AutoRepairEntry.resetForTesting();
    }

    @Test
    public void bootGraceDeadline_withoutFirstConnect_usesBaseBootGrace() {
        assertEquals(RepairPolicy.BOOT_GRACE_MS,
                RepairPolicy.getBootGraceDeadlineMs(0L));
        assertEquals(20_000L,
                RepairPolicy.getRemainingBootGraceMs(70_000L, 0L));
        assertEquals(0L,
                RepairPolicy.getRemainingBootGraceMs(90_000L, 0L));
    }

    @Test
    public void bootGraceDeadline_withFirstConnectDuringBootWave_extendsGraceWindow() {
        // 模拟开机第 70s 用户解锁后首个无障碍服务连接，冷却期应延长至 70s + 30s = 100s
        long firstConnectAt = 70_000L;
        assertEquals(100_000L,
                RepairPolicy.getBootGraceDeadlineMs(firstConnectAt));
        assertEquals(25_000L,
                RepairPolicy.getRemainingBootGraceMs(75_000L, firstConnectAt));
        assertEquals(0L,
                RepairPolicy.getRemainingBootGraceMs(100_000L, firstConnectAt));
    }

    @Test
    public void bootGraceDeadline_withLateFirstConnect_doesNotTriggerBootGrace() {
        // 手机已开机超过 3 分钟后首次连接，不应再进入开机冷却期
        long firstConnectAt = 200_000L;
        assertEquals(RepairPolicy.BOOT_GRACE_MS,
                RepairPolicy.getBootGraceDeadlineMs(firstConnectAt));
        assertEquals(0L,
                RepairPolicy.getRemainingBootGraceMs(201_000L, firstConnectAt));
    }

    @Test
    public void shouldKillPackage_excludesSystemAndSelfPackages() {
        assertFalse(RepairPolicy.shouldKillPackage(
                "android", "android", true, "", "android/foo", null, 100_000L));
        // system_server 下 contextPkg 为 "android"，仍应排除管理器自身包名
        assertFalse(RepairPolicy.shouldKillPackage(
                "com.accessibilitymanager.pro", "android", true, "",
                "com.accessibilitymanager.pro/com.accessibilitymanager.MyAccessibilityService",
                null, 100_000L));
        assertFalse(RepairPolicy.shouldKillPackage(
                "com.accessibilitymanager", "android", true, "",
                "com.accessibilitymanager/.MyAccessibilityService",
                null, 100_000L));
    }

    @Test
    public void shouldKillPackage_preventsDuplicateKillForMultiServiceAppWithinCooldown() {
        String pkg = "com.arlosoft.macrodroid";
        String svcA = pkg + "/com.arlosoft.macrodroid.action.services.UIInteractionAccessibilityService";
        String svcB = pkg + "/com.arlosoft.macrodroid.triggers.services.MacroDroidAccessibilityServiceJellyBean";

        long firstKillAt = 100_000L;
        // 第一个服务修复时允许强杀
        assertTrue(RepairPolicy.shouldKillPackage(
                pkg, "android", true, "", svcA, null, firstKillAt));

        // 4 秒后同包的第二个服务修复时，处于 15 秒同包冷却期内，禁止二次强杀
        assertFalse(RepairPolicy.shouldKillPackage(
                pkg, "android", true, "", svcB, firstKillAt, firstKillAt + 4_000L));

        // 超过 15 秒同包冷却期后，允许再次强杀
        assertTrue(RepairPolicy.shouldKillPackage(
                pkg, "android", true, "", svcB,
                firstKillAt, firstKillAt + RepairPolicy.PACKAGE_KILL_COOLDOWN_MS));
    }

    @Test
    public void shouldKillPackage_respectsFixModeAndDisabledList() {
        String pkg = "com.arlosoft.macrodroid";
        String svcA = pkg + "/com.arlosoft.macrodroid.action.services.UIInteractionAccessibilityService";

        assertFalse(RepairPolicy.shouldKillPackage(
                pkg, "android", false, "", svcA, null, 100_000L));
        assertFalse(RepairPolicy.shouldKillPackage(
                pkg, "android", true, svcA, svcA, null, 100_000L));
    }

    @Test
    public void classifyPackageState_mapsEnabledSettingToThreeStates() {
        // 0=DEFAULT / 1=ENABLED 都代表包可运行
        assertEquals(RepairPolicy.PKG_STATE_ENABLED, RepairPolicy.classifyPackageState(0));
        assertEquals(RepairPolicy.PKG_STATE_ENABLED, RepairPolicy.classifyPackageState(1));
        // 2=DISABLED，3=DISABLED_USER（冰箱/pm disable-user 冻结），4=DISABLED_UNTIL_USED
        assertEquals(RepairPolicy.PKG_STATE_DISABLED, RepairPolicy.classifyPackageState(2));
        assertEquals(RepairPolicy.PKG_STATE_DISABLED, RepairPolicy.classifyPackageState(3));
        assertEquals(RepairPolicy.PKG_STATE_DISABLED, RepairPolicy.classifyPackageState(4));
        // ROM 私有值：保守按可运行处理，避免误跳过正常服务
        assertEquals(RepairPolicy.PKG_STATE_ENABLED, RepairPolicy.classifyPackageState(99));
    }

    @Test
    public void shouldRecoverOnPackageChange_onlyWhenPackageIsUsable() {
        // 解冻（3 -> 0/1）归一化为 ENABLED，应触发补回
        assertTrue(RepairPolicy.shouldRecoverOnPackageChange(RepairPolicy.PKG_STATE_ENABLED));
        // 冻结事件、卸载事件不触发补回，避免冻结期间重新写入启用列表形成循环
        assertFalse(RepairPolicy.shouldRecoverOnPackageChange(RepairPolicy.PKG_STATE_DISABLED));
        assertFalse(RepairPolicy.shouldRecoverOnPackageChange(RepairPolicy.PKG_STATE_UNINSTALLED));
    }

    @Test
    public void unfrozenGuard_suppressesKillOnlyForNormalMode() {
        long unfrozenAt = 10_000L;
        // 普通模式保守期：0 ~ 60s 内禁止强杀；模块模式已删除 15s 静默期与解冻自动恢复
        assertTrue(RepairPolicy.isInUnfrozenGuard(unfrozenAt + 1L, unfrozenAt));
        assertTrue(RepairPolicy.isInUnfrozenGuard(
                unfrozenAt + RepairPolicy.UNFROZEN_GUARD_MS - 1L, unfrozenAt));
        assertFalse(RepairPolicy.isInUnfrozenGuard(
                unfrozenAt + RepairPolicy.UNFROZEN_GUARD_MS, unfrozenAt));
        // 时间未知/时钟回拨时不启用窗口，保持原行为
        assertFalse(RepairPolicy.isInUnfrozenGuard(unfrozenAt - 1L, unfrozenAt));
        assertFalse(RepairPolicy.isInUnfrozenGuard(unfrozenAt, 0L));
    }

    @Test
    public void isWellKnownSystemPackage_identifiesOemAndAndroidPackages() {
        assertTrue(RepairPolicy.isWellKnownSystemPackage("android"));
        assertTrue(RepairPolicy.isWellKnownSystemPackage("com.android.settings"));
        assertTrue(RepairPolicy.isWellKnownSystemPackage("com.coloros.codebook"));
        assertTrue(RepairPolicy.isWellKnownSystemPackage("com.oplus.autofill"));
        assertTrue(RepairPolicy.isWellKnownSystemPackage("com.miui.securitycenter"));
        assertTrue(RepairPolicy.isWellKnownSystemPackage("com.huawei.systemmanager"));
        assertTrue(RepairPolicy.isWellKnownSystemPackage("com.samsung.accessibility"));

        assertFalse(RepairPolicy.isWellKnownSystemPackage("com.arlosoft.macrodroid"));
        assertFalse(RepairPolicy.isWellKnownSystemPackage("li.songe.gkd"));
        assertFalse(RepairPolicy.isWellKnownSystemPackage("com.moting.linkgo"));
        assertFalse(RepairPolicy.isWellKnownSystemPackage("com.ksxkq.loaftoday"));
    }

    @Test
    public void shouldIgnoreApp_respectsToggleAndChecker() {
        // 开启忽略系统应用：系统应用被忽略，第三方应用不被忽略
        assertTrue(RepairPolicy.shouldIgnoreApp(true, "com.coloros.codebook", null));
        assertFalse(RepairPolicy.shouldIgnoreApp(true, "com.arlosoft.macrodroid", null));

        // 支持自定义系统包检查器识别特殊厂商系统应用
        RepairPolicy.PackageSystemChecker customChecker = pkg -> "com.custom.vendor.service".equals(pkg);
        assertTrue(RepairPolicy.shouldIgnoreApp(true, "com.custom.vendor.service", customChecker));
        assertFalse(RepairPolicy.shouldIgnoreApp(true, "com.other.userapp", customChecker));

        // 关闭忽略系统应用：无论系统还是第三方均不忽略
        assertFalse(RepairPolicy.shouldIgnoreApp(false, "com.coloros.codebook", null));
        assertFalse(RepairPolicy.shouldIgnoreApp(false, "com.custom.vendor.service", customChecker));
    }

    @Test
    public void filterOutSystemComponents_filtersSystemAppsFromDiffString() {
        String mixed = "com.coloros.codebook/com.oplus.autofill.service.AutofillAccessibilityServiceText,"
                + "com.arlosoft.macrodroid/com.arlosoft.macrodroid.action.services.UIInteractionAccessibilityService,"
                + "com.android.settings/com.android.settings.accessibility.MyService";

        // 开启忽略系统应用时，过滤掉 coloros 和 android 组件，仅保留 macrodroid
        assertEquals(
                "com.arlosoft.macrodroid/com.arlosoft.macrodroid.action.services.UIInteractionAccessibilityService",
                RepairPolicy.filterOutSystemComponents(mixed, true, null));

        // 纯系统应用列表被全部过滤为空字符串
        String onlySystem = "com.coloros.codebook/com.oplus.autofill.service.AutofillAccessibilityServiceText,"
                + "com.oplus.test/com.oplus.test.Service";
        assertEquals("", RepairPolicy.filterOutSystemComponents(onlySystem, true, null));

        // 关闭忽略系统应用时，原样保留
        assertEquals(mixed, RepairPolicy.filterOutSystemComponents(mixed, false, null));
    }

    @Test
    public void formatEventLine_appendsRawMetaAndUptime() {
        assertEquals("142.3s", RepairPolicy.formatUptimeSeconds(142_340L));
        assertEquals(
                "[检测] 崩溃: com.foo/.BarService | hook=binderDied conn=@1a2b crashed=true up=142.3s",
                RepairPolicy.formatEventLine(
                        "检测", "崩溃: com.foo/.BarService",
                        "hook=binderDied conn=@1a2b crashed=true", 142_340L));
        assertEquals(
                "[配置] 模块已启用 | up=5.0s",
                RepairPolicy.formatEventLine("配置", "模块已启用", null, 5_000L));
    }

    @Test
    public void hotReload_preservesConnectionsAndStateAcrossGenerations() {
        AutoRepairEntry oldGen = new AutoRepairEntry();
        Object fakeConnA = new Object();
        Object fakeConnB = new Object();
        String svcA = "com.foo/.ServiceA";
        String svcB = "com.bar/.ServiceB";

        AutoRepairEntry.putConnectionForTesting(svcA, fakeConnA);
        AutoRepairEntry.putConnectionForTesting(svcB, fakeConnB);
        AutoRepairEntry.setFirstServiceConnectAtForTesting(68_500L);
        AutoRepairEntry.putLastPackageKillAtForTesting("com.foo", 120_000L);

        final Object[] savedStateBox = new Object[1];
        XposedModuleInterface.HotReloadingParam reloadingParam =
                new XposedModuleInterface.HotReloadingParam() {
                    @Override
                    public Bundle getExtras() {
                        return null;
                    }

                    @Override
                    public void setSavedInstanceState(Object outState) {
                        savedStateBox[0] = outState;
                    }
                };

        assertTrue(oldGen.onHotReloading(reloadingParam));

        // 验证旧代内存已被清理，且保存状态为跨 ClassLoader 安全的标准 Map
        assertTrue("onHotReloading 后旧代连接映射应已清空",
                AutoRepairEntry.getConnectionsForTesting().isEmpty());
        assertNotNull("savedInstanceState 不应为空", savedStateBox[0]);
        assertTrue("savedInstanceState 应为标准 Map", savedStateBox[0] instanceof Map);

        // 模拟新代实例通过 onHotReloaded 接管
        AutoRepairEntry newGen = new AutoRepairEntry();
        XposedModuleInterface.HotReloadedParam reloadedParam =
                new XposedModuleInterface.HotReloadedParam() {
                    @Override
                    public boolean isSystemServer() {
                        return true;
                    }

                    @Override
                    public String getProcessName() {
                        return "system_server";
                    }

                    @Override
                    public Bundle getExtras() {
                        return null;
                    }

                    @Override
                    public Object getSavedInstanceState() {
                        return savedStateBox[0];
                    }

                    @Override
                    public List<XposedInterface.HookHandle> getOldHookHandles() {
                        return Collections.emptyList();
                    }
                };

        newGen.onHotReloaded(reloadedParam);

        Map<String, Object> restoredConns = AutoRepairEntry.getConnectionsForTesting();
        assertEquals(2, restoredConns.size());
        assertSame(fakeConnA, restoredConns.get(svcA));
        assertSame(fakeConnB, restoredConns.get(svcB));
        assertEquals(68_500L, AutoRepairEntry.getFirstServiceConnectAtForTesting());
        assertEquals(Long.valueOf(120_000L), AutoRepairEntry.getLastPackageKillAtForTesting("com.foo"));
        assertEquals(1, AutoRepairEntry.getHotReloadCountForTesting());
    }

    @Test
    public void hotReload_skipsNonSystemProcess() {
        AutoRepairEntry entry = new AutoRepairEntry();
        entry.onModuleLoaded(new XposedModuleInterface.ModuleLoadedParam() {
            @Override
            public boolean isSystemServer() {
                return false;
            }

            @Override
            public String getProcessName() {
                return "com.example.userapp";
            }
        });

        boolean accepted = entry.onHotReloading(new XposedModuleInterface.HotReloadingParam() {
            @Override
            public Bundle getExtras() {
                return null;
            }

            @Override
            public void setSavedInstanceState(Object outState) {
            }
        });

        assertFalse("非 system_server 进程应拒绝热重载", accepted);
    }

    @Test
    public void bootGrace_softRebootWithLargeKernelUptime_stillEnforcesGraceWindow() {
        // 模拟手机已开机 6585s 后执行软重启（system_server 重启但内核 elapsedRealtime 未清零）
        long moduleStartAt = 6_585_000L;
        // 软重启后 30s（6615s），无障碍尚未连接，仍处于 90s 冷却期内（剩余 60s）
        assertEquals(60_000L,
                RepairPolicy.getRemainingBootGraceMs(6_615_000L, moduleStartAt, 0L));
        // 软重启后 70s（6655s）首个服务连接，冷却期应延展至软重启后 100s（6685s）
        long firstConnectAt = 6_655_000L;
        assertEquals(20_000L,
                RepairPolicy.getRemainingBootGraceMs(6_665_000L, moduleStartAt, firstConnectAt));
        assertEquals(0L,
                RepairPolicy.getRemainingBootGraceMs(6_685_000L, moduleStartAt, firstConnectAt));
    }

    @Test
    public void buildTailWithinCharLimit_trimsOldestLinesAndRespectsLimit() {
        List<String> lines = new ArrayList<>();
        StringBuilder padding = new StringBuilder();
        for (int p = 0; p < 180; p++) {
            padding.append('x');
        }
        for (int i = 1; i <= 300; i++) {
            lines.add("sess|" + i + "|" + (1000L + i) + "|msg_" + i + "_" + padding);
        }

        String tail = AutoRepairEntry.buildTailWithinCharLimit(lines, AutoRepairEntry.SECURE_MAX_CHARS);
        assertTrue(tail.length() <= AutoRepairEntry.SECURE_MAX_CHARS);
        assertFalse(tail.contains("sess|1|1001|"));
        assertTrue(tail.contains("sess|300|1300|"));
        assertEquals("abcd", AutoRepairEntry.truncateToCharLimit("abcdef", 4));
    }

    @Test
    public void ackAndPullBatches_filtersConsumedAndSplitsBatches() {
        Deque<String> queue = new ArrayDeque<>();
        for (int i = 1; i <= 25; i++) {
            queue.addLast("s1|" + i + "|" + (1000L + i) + "|msg_" + i);
        }

        List<ArrayList<String>> batches = AutoRepairEntry.buildPullBatchesLocked(
                queue, "s1", "s1", 10L, 6, 1000);
        assertEquals(3, batches.size());
        assertEquals(6, batches.get(0).size());
        assertEquals(6, batches.get(1).size());
        assertEquals(3, batches.get(2).size());
        assertTrue(batches.get(0).get(0).startsWith("s1|11|"));
        assertTrue(batches.get(2).get(2).startsWith("s1|25|"));

        assertEquals(0, AutoRepairEntry.ackEventsUpToLocked(queue, "s1", "other", 25L));
        int removed = AutoRepairEntry.ackEventsUpToLocked(queue, "s1", "s1", 25L);
        assertEquals(24, removed);
        assertEquals(1, queue.size());
        assertTrue(queue.peekFirst().startsWith("s1|25|"));
    }

    @Test
    public void hotReload_preservesSessionAndNormalizesMixedSessionLines() {
        AutoRepairEntry oldGen = new AutoRepairEntry();
        AutoRepairEntry.setEventSessionForTesting("sessNew");
        AutoRepairEntry.putEventLineForTesting("oldA|1|1000|a", 1L);
        AutoRepairEntry.putEventLineForTesting("oldB|2|2000|b", 2L);

        final Object[] savedStateBox = new Object[1];
        XposedModuleInterface.HotReloadingParam reloadingParam =
                new XposedModuleInterface.HotReloadingParam() {
                    @Override
                    public Bundle getExtras() {
                        return null;
                    }

                    @Override
                    public void setSavedInstanceState(Object outState) {
                        savedStateBox[0] = outState;
                    }
                };
        assertTrue(oldGen.onHotReloading(reloadingParam));

        AutoRepairEntry newGen = new AutoRepairEntry();
        newGen.onHotReloaded(new XposedModuleInterface.HotReloadedParam() {
            @Override
            public boolean isSystemServer() {
                return true;
            }

            @Override
            public String getProcessName() {
                return "system_server";
            }

            @Override
            public Bundle getExtras() {
                return null;
            }

            @Override
            public Object getSavedInstanceState() {
                return savedStateBox[0];
            }

            @Override
            public List<XposedInterface.HookHandle> getOldHookHandles() {
                return Collections.emptyList();
            }
        });

        assertEquals("sessNew", AutoRepairEntry.getEventSessionForTesting());
        List<String> restored = AutoRepairEntry.getEventLinesForTesting();
        assertTrue(restored.size() >= 2);
        assertEquals("sessNew|1|1000|a", restored.get(0));
        assertEquals("sessNew|2|2000|b", restored.get(1));
        for (String line : restored) {
            assertTrue("所有日志行应统一为同一个 session 前缀: " + line, line.startsWith("sessNew|"));
        }
    }

    @Test
    public void selectRepairBatch_keepsHealthySiblingsOnlyWhenKillingProcess() {
        ComponentKey a = ComponentKey.parse("com.macro/.ServiceA");
        ComponentKey b = ComponentKey.parse("com.macro/.ServiceB");
        List<ComponentKey> candidates = new ArrayList<>();
        candidates.add(a);
        candidates.add(b);

        java.util.Set<ComponentKey> unbound = new java.util.LinkedHashSet<>();
        unbound.add(a);

        // 不强杀：只关开真正未绑定的 A，健康的 B 不参与，避免按键监听服务被无谓重绑
        List<ComponentKey> noKill = RepairPolicy.selectRepairBatch(candidates, false, unbound);
        assertEquals(1, noKill.size());
        assertEquals(a, noKill.get(0));

        // 强杀会杀死整包进程：A、B 都必须回加
        List<ComponentKey> kill = RepairPolicy.selectRepairBatch(candidates, true, unbound);
        assertEquals(2, kill.size());
        assertTrue(kill.contains(a));
        assertTrue(kill.contains(b));

        // 没有未绑定成员时，不强杀不应产生空批次之外的动作
        assertTrue(RepairPolicy.selectRepairBatch(
                candidates, false, Collections.<ComponentKey>emptySet()).isEmpty());
    }

    @Test
    public void decideConnectionDedupe_waitsForAmsMapToSwitch() {
        // AMS 仍指向旧连接：不能立即解绑旧连接，先等待
        assertEquals(RepairPolicy.ConnectionDedupeAction.WAIT,
                RepairPolicy.decideConnectionDedupe(true, true, true,
                        false, true, 0, 2));
        // 等待次数用尽后，AMS 仍指向旧连接：incoming 是多余绑定，解绑 incoming
        assertEquals(RepairPolicy.ConnectionDedupeAction.UNBIND_INCOMING,
                RepairPolicy.decideConnectionDedupe(true, true, true,
                        false, true, 2, 2));
        // incoming 自己没 bound：没有重复连接，放弃
        assertEquals(RepairPolicy.ConnectionDedupeAction.GIVE_UP,
                RepairPolicy.decideConnectionDedupe(true, false, true,
                        false, true, 2, 2));

        // AMS 已指向 incoming 且 incoming 仍 bound：可以解绑旧连接
        assertEquals(RepairPolicy.ConnectionDedupeAction.UNBIND_EXISTING,
                RepairPolicy.decideConnectionDedupe(true, true, true,
                        true, false, 0, 2));
        // AMS 已指向 incoming，但模块 map 已被更新连接替换：放弃，避免操作过期对象
        assertEquals(RepairPolicy.ConnectionDedupeAction.GIVE_UP,
                RepairPolicy.decideConnectionDedupe(true, true, false,
                        true, false, 0, 2));
        // 旧连接已经死亡：无需 dedupe
        assertEquals(RepairPolicy.ConnectionDedupeAction.GIVE_UP,
                RepairPolicy.decideConnectionDedupe(false, true, true,
                        true, false, 0, 2));
        // AMS map 完全读不到：先等，超时后放弃，绝不在未知状态下动手
        assertEquals(RepairPolicy.ConnectionDedupeAction.WAIT,
                RepairPolicy.decideConnectionDedupe(true, true, true,
                        false, false, 0, 2));
        assertEquals(RepairPolicy.ConnectionDedupeAction.GIVE_UP,
                RepairPolicy.decideConnectionDedupe(true, true, true,
                        false, false, 2, 2));
    }

    @Test
    public void nextFastFailCount_usesConnectionLifetime() {
        // 寿命未知（热重载/加载前已绑定）按健康处理，避免一上来就退避
        assertEquals(0, RepairPolicy.nextFastFailCount(3, -1L));
        // 健康连接的新故障清零快速失败计数
        assertEquals(0, RepairPolicy.nextFastFailCount(3,
                RepairPolicy.HEALTHY_CONNECTION_MS));
        // 5s~30s 之间保持原计数，不额外惩罚
        assertEquals(3, RepairPolicy.nextFastFailCount(3, 10_000L));
        // 短命连接累计计数，并封顶
        assertEquals(4, RepairPolicy.nextFastFailCount(3, 1_000L));
        assertEquals(RepairPolicy.MAX_FAST_FAIL_COUNT,
                RepairPolicy.nextFastFailCount(RepairPolicy.MAX_FAST_FAIL_COUNT, 1_000L));
        assertEquals(0, RepairPolicy.nextFastFailCount(-5, 40_000L));
    }

    @Test
    public void repairBackoffMs_escalatesAndCaps() {
        assertEquals(0L, RepairPolicy.repairBackoffMs(0));
        assertEquals(0L, RepairPolicy.repairBackoffMs(1));
        assertEquals(3_000L, RepairPolicy.repairBackoffMs(2));
        assertEquals(8_000L, RepairPolicy.repairBackoffMs(3));
        assertEquals(15_000L, RepairPolicy.repairBackoffMs(4));
        assertEquals(30_000L, RepairPolicy.repairBackoffMs(5));
        assertEquals(60_000L, RepairPolicy.repairBackoffMs(6));
        assertEquals(180_000L, RepairPolicy.repairBackoffMs(7));
        assertEquals(300_000L, RepairPolicy.repairBackoffMs(8));
        assertEquals(300_000L, RepairPolicy.repairBackoffMs(99));
        assertEquals(0L, RepairPolicy.repairBackoffMs(-1));

        assertTrue(RepairPolicy.shouldResetFastFail(RepairPolicy.HEALTHY_CONNECTION_MS));
        assertFalse(RepairPolicy.shouldResetFastFail(1_000L));
    }

    @Test
    public void fastFailAlertPolicy_respectsThresholdInteractiveAndCooldown() {
        // 未达到告警阈值（5 次）不触发
        assertFalse(RepairPolicy.shouldAlertFastFail(4, false));
        // 首次达到阈值且未告警过 -> 触发；已告警过 -> 抑制
        assertTrue(RepairPolicy.shouldAlertFastFail(5, false));
        assertFalse(RepairPolicy.shouldAlertFastFail(5, true));
        assertFalse(RepairPolicy.shouldAlertFastFail(8, true));

        long cooldown = RepairPolicy.FAST_FAIL_TOAST_COOLDOWN_MS;
        long t0 = 1_000_000L;
        // 息屏状态绝不弹 Toast
        assertFalse(RepairPolicy.shouldShowFastFailToast(false, null, t0, cooldown));
        // 亮屏首次允许
        assertTrue(RepairPolicy.shouldShowFastFailToast(true, null, t0, cooldown));
        // 冷却期内抑制，满冷却后恢复允许，时钟回拨按过期放行
        assertFalse(RepairPolicy.shouldShowFastFailToast(true, t0, t0 + cooldown - 1L, cooldown));
        assertTrue(RepairPolicy.shouldShowFastFailToast(true, t0, t0 + cooldown, cooldown));
        assertTrue(RepairPolicy.shouldShowFastFailToast(true, t0, t0 - 10L, cooldown));

        // 死亡路径全系统进程枚举节流：仅在 <2 次或调试模式下全量枚举
        assertTrue(RepairPolicy.shouldCollectProcessSummaryOnDeath(0, false));
        assertTrue(RepairPolicy.shouldCollectProcessSummaryOnDeath(1, false));
        assertFalse(RepairPolicy.shouldCollectProcessSummaryOnDeath(2, false));
        assertTrue(RepairPolicy.shouldCollectProcessSummaryOnDeath(5, true));
    }

    @Test
    public void shouldUseKillForFastFail_disablesKillAfterRepeatedShortFailures() {
        assertTrue(RepairPolicy.shouldUseKillForFastFail(0));
        assertTrue(RepairPolicy.shouldUseKillForFastFail(1));
        assertFalse(RepairPolicy.shouldUseKillForFastFail(2));

        String pkg = "com.arlosoft.macrodroid";
        String svc = pkg
                + "/com.arlosoft.macrodroid.action.services.UIInteractionAccessibilityService";
        // 即使 fixMode 开启且不在冷却期，快速失败 >= 2 也必须禁止强杀
        assertFalse(RepairPolicy.shouldKillPackage(
                pkg, "android", true, "", svc, null, 100_000L, 2));
        assertTrue(RepairPolicy.shouldKillPackage(
                pkg, "android", true, "", svc, null, 100_000L, 1));
    }

    @Test
    public void planPackageBatch_onlyIncludesManagedAndEnabledSamePackage() {
        String managed = "com.macro/.ServiceA:com.macro/.ServiceB:com.other/.ServiceC";
        String enabled = "com.macro/.ServiceA:com.other/.ServiceC";
        ComponentKey triggerB = ComponentKey.parse("com.macro/.ServiceB");

        // B 已不在启用列表（用户关闭/OEM 移除），批量修复只能包含 A，不能把 B 复活
        List<ComponentKey> onlyA = RepairPolicy.planPackageBatch(
                managed, enabled, "com.macro", triggerB);
        assertEquals(1, onlyA.size());
        assertEquals(ComponentKey.parse("com.macro/.ServiceA"), onlyA.get(0));

        // A/B 都在启用列表时，同包两个服务一起进入批次
        List<ComponentKey> both = RepairPolicy.planPackageBatch(
                managed,
                "com.macro/.ServiceA:com.macro/.ServiceB:com.other/.ServiceC",
                "com.macro", triggerB);
        assertEquals(2, both.size());
        assertTrue(both.contains(ComponentKey.parse("com.macro/.ServiceA")));
        assertTrue(both.contains(triggerB));

        // 脏数据/空包名不能导致异常或误加成员
        assertTrue(RepairPolicy.planPackageBatch("bad-token", "bad-token", "com.macro", null)
                .isEmpty());
        assertTrue(RepairPolicy.planPackageBatch(managed, enabled, null, triggerB).isEmpty());
    }

    private interface IAccessibilityServiceClient {
    }

    private static class FakeLegacyBaseConnection {
        Object mService;
        Object mServiceInterface;

        boolean isConnectedLocked() {
            return mService != null;
        }
    }

    private static final class FakeLegacyConnection extends FakeLegacyBaseConnection {
    }

    private static class FakeAndroid17BaseConnection {
        Object mClientBinder;
        Object mClient;

        boolean isConnectedLocked() {
            return mClientBinder != null;
        }
    }

    private static final class FakeAndroid17Connection extends FakeAndroid17BaseConnection {
    }

    private static final class FakeTypeFallbackConnection {
        IAccessibilityServiceClient mRenamedRemoteProxy;
    }

    private static final class FakeBinderOnlyConnection {
        Object mClientBinder;
    }

    private static final class FakeMethodOnlyConnection {
        private final boolean connected;

        FakeMethodOnlyConnection(boolean connected) {
            this.connected = connected;
        }

        boolean isConnectedLocked() {
            return connected;
        }
    }

    private static final class FakeHybridRomConnection {
        Object mServiceInterface;
        Object mClient;
    }

    private static final class FakeUnknownConnection {
        Object mOpaqueToken = new Object();
        int mConnectionId = 42;
    }

    @Test
    public void connectionBindProbe_supportsLegacyAndAndroid17AndTypeFallbackAndUnknown() {
        // 1. Android 10~16 连接类：mServiceInterface 非空为 BOUND，置空为 UNBOUND
        FakeLegacyConnection legacy = new FakeLegacyConnection();
        legacy.mServiceInterface = new Object();
        legacy.mService = new Object();
        ConnectionBindProbe.Result legacyBound = ConnectionBindProbe.probe(legacy);
        assertEquals(ConnectionBindProbe.Status.BOUND, legacyBound.getStatus());
        assertEquals("field:mServiceInterface", legacyBound.getStrategy());
        assertTrue(legacyBound.isAvailable());

        legacy.mServiceInterface = null;
        legacy.mService = null;
        ConnectionBindProbe.Result legacyUnbound = ConnectionBindProbe.probe(legacy);
        assertEquals(ConnectionBindProbe.Status.UNBOUND, legacyUnbound.getStatus());
        assertTrue(legacyUnbound.isAvailable());

        // 2. Android 17 连接类：无 mServiceInterface，改为 mClient / mClientBinder + isConnectedLocked()
        FakeAndroid17Connection a17 = new FakeAndroid17Connection();
        a17.mClient = new Object();
        a17.mClientBinder = new Object();
        ConnectionBindProbe.Result a17Bound = ConnectionBindProbe.probe(a17);
        assertEquals(ConnectionBindProbe.Status.BOUND, a17Bound.getStatus());
        assertEquals("field:mClient", a17Bound.getStrategy());
        assertTrue(a17Bound.getSchemaSummary().contains("mClient"));
        assertTrue(a17Bound.getSchemaSummary().contains("mClientBinder"));

        a17.mClient = null;
        a17.mClientBinder = null;
        assertEquals(ConnectionBindProbe.Status.UNBOUND, ConnectionBindProbe.probe(a17).getStatus());

        // 3. 类型兜底（字段名被未来版本改名，但类型仍为 IAccessibilityServiceClient）
        FakeTypeFallbackConnection typeFallback = new FakeTypeFallbackConnection();
        typeFallback.mRenamedRemoteProxy = new IAccessibilityServiceClient() {
        };
        ConnectionBindProbe.Result typeResult = ConnectionBindProbe.probe(typeFallback);
        assertEquals(ConnectionBindProbe.Status.BOUND, typeResult.getStatus());
        assertEquals("type:mRenamedRemoteProxy", typeResult.getStrategy());

        // 4. 仅保留 mClientBinder 或仅保留 isConnectedLocked()
        FakeBinderOnlyConnection binderOnly = new FakeBinderOnlyConnection();
        binderOnly.mClientBinder = new Object();
        ConnectionBindProbe.Result binderResult = ConnectionBindProbe.probe(binderOnly);
        assertEquals(ConnectionBindProbe.Status.BOUND, binderResult.getStatus());
        assertEquals("field:mClientBinder", binderResult.getStrategy());
        binderOnly.mClientBinder = null;
        assertEquals(ConnectionBindProbe.Status.UNBOUND,
                ConnectionBindProbe.probe(binderOnly).getStatus());

        ConnectionBindProbe.Result methodBound =
                ConnectionBindProbe.probe(new FakeMethodOnlyConnection(true));
        assertEquals(ConnectionBindProbe.Status.BOUND, methodBound.getStatus());
        assertEquals("method:isConnectedLocked", methodBound.getStrategy());
        assertEquals(ConnectionBindProbe.Status.UNBOUND,
                ConnectionBindProbe.probe(new FakeMethodOnlyConnection(false)).getStatus());

        // 5. 魔改 ROM 同时保留了为 null 的 mServiceInterface 与有效的 mClient
        FakeHybridRomConnection hybrid = new FakeHybridRomConnection();
        hybrid.mServiceInterface = null;
        hybrid.mClient = new Object();
        ConnectionBindProbe.Result hybridResult = ConnectionBindProbe.probe(hybrid);
        assertEquals(ConnectionBindProbe.Status.BOUND, hybridResult.getStatus());
        assertEquals("field:mClient", hybridResult.getStrategy());

        // 6. 完全无法识别的未来连接类：绝不能伪装成 UNBOUND，必须返回 UNKNOWN 暂停误修
        FakeUnknownConnection unknown = new FakeUnknownConnection();
        ConnectionBindProbe.Result unknownResult = ConnectionBindProbe.probe(unknown);
        assertEquals(ConnectionBindProbe.Status.UNKNOWN, unknownResult.getStatus());
        assertFalse(unknownResult.isBound());
        assertFalse(unknownResult.isAvailable());
        assertFalse(ConnectionBindProbe.isClassSupported(FakeUnknownConnection.class));
        assertTrue(ConnectionBindProbe.isClassSupported(FakeAndroid17Connection.class));
        assertEquals("none", unknownResult.getStrategy());
    }

    private static class FakeLockCheckedAndroid17BaseConnection {
        final Object mLock = new Object();
        Object mClient;
        Object mClientBinder;
        boolean observedLockHeld;

        boolean isConnectedLocked() {
            observedLockHeld = Thread.holdsLock(mLock);
            if (!observedLockHeld) {
                throw new IllegalStateException("mLock not held during isConnectedLocked()");
            }
            return mClientBinder != null;
        }
    }

    private static final class FakeLockCheckedAndroid17Connection
            extends FakeLockCheckedAndroid17BaseConnection {
    }

    @Test
    public void probeWithConnectionLock_acquiresMLockWhenProbingAndroid17Connection() {
        FakeLockCheckedAndroid17Connection conn = new FakeLockCheckedAndroid17Connection();
        // 未绑定路径会一路探测到 isConnectedLocked()，借此校验 mLock 确实全程处于持有状态
        ConnectionBindProbe.Result unbound = AutoRepairEntry.probeWithConnectionLock(conn);
        assertEquals(ConnectionBindProbe.Status.UNBOUND, unbound.getStatus());
        assertTrue("探测 Android 17 连接状态时必须持有 mLock", conn.observedLockHeld);

        // 模拟仅通过 mClientBinder / isConnectedLocked 判定为已连接（mClient 尚未赋值或已置空）
        conn.observedLockHeld = false;
        conn.mClientBinder = new Object();
        ConnectionBindProbe.Result boundByBinder = AutoRepairEntry.probeWithConnectionLock(conn);
        assertEquals(ConnectionBindProbe.Status.BOUND, boundByBinder.getStatus());
        assertEquals("field:mClientBinder", boundByBinder.getStrategy());

        conn.mClient = new Object();
        ConnectionBindProbe.Result boundByClient = AutoRepairEntry.probeWithConnectionLock(conn);
        assertEquals(ConnectionBindProbe.Status.BOUND, boundByClient.getStatus());
        assertEquals("field:mClient", boundByClient.getStrategy());

        // 空连接与无 mLock 连接也应安全降级，不抛异常
        assertEquals(ConnectionBindProbe.Status.UNBOUND,
                AutoRepairEntry.probeWithConnectionLock(null).getStatus());
        FakeAndroid17Connection noLockConn = new FakeAndroid17Connection();
        noLockConn.mClient = new Object();
        assertEquals(ConnectionBindProbe.Status.BOUND,
                AutoRepairEntry.probeWithConnectionLock(noLockConn).getStatus());
    }

    @Test
    public void shouldAttemptConnectionDedupe_requiresModuleEnabledNonDryRunNonSystemManaged() {
        assertTrue(RepairPolicy.shouldAttemptConnectionDedupe(true, false, false, true));
        assertFalse("模块停用时不得解绑任何服务的重复连接",
                RepairPolicy.shouldAttemptConnectionDedupe(false, false, false, true));
        assertFalse("演练模式下不得主动解绑连接",
                RepairPolicy.shouldAttemptConnectionDedupe(true, true, false, true));
        assertFalse("开启忽略系统应用时不得解绑系统服务",
                RepairPolicy.shouldAttemptConnectionDedupe(true, false, true, true));
        assertFalse("未在锁定列表中的第三方服务不得主动解绑",
                RepairPolicy.shouldAttemptConnectionDedupe(true, false, false, false));
    }

    @Test
    public void shouldDedupeInit_neverSwallowsSuccessAfterFailureOrDifferentConnection() {
        // 1. 同一连接、同一结果、在 1.5s 窗口内：应去重
        assertTrue(RepairPolicy.shouldDedupeInit(1_000L, false, true, 1_500L, false, 1_500L));
        assertTrue(RepairPolicy.shouldDedupeInit(1_000L, true, true, 1_500L, true, 1_500L));

        // 2. 失败后 300ms 同一连接或新连接初始化成功：绝不能吞掉成功事件
        assertFalse(RepairPolicy.shouldDedupeInit(1_000L, false, true, 1_300L, true, 1_500L));
        assertFalse(RepairPolicy.shouldDedupeInit(1_000L, false, false, 1_300L, true, 1_500L));

        // 3. 不同连接对象先后回调：不去重
        assertFalse(RepairPolicy.shouldDedupeInit(1_000L, false, false, 1_300L, false, 1_500L));

        // 4. 超过去重窗口：放行
        assertFalse(RepairPolicy.shouldDedupeInit(1_000L, true, true, 2_500L, true, 1_500L));
    }

    @Test
    public void hotReload_preservesUserDisabledKeys() {
        AutoRepairEntry oldGen = new AutoRepairEntry();
        String disabledSvc = "com.foo/com.foo.DisabledService";
        AutoRepairEntry.putUserDisabledKeyForTesting(disabledSvc);

        final Object[] savedStateBox = new Object[1];
        assertTrue(oldGen.onHotReloading(new XposedModuleInterface.HotReloadingParam() {
            @Override
            public Bundle getExtras() {
                return null;
            }

            @Override
            public void setSavedInstanceState(Object outState) {
                savedStateBox[0] = outState;
            }
        }));
        assertTrue("onHotReloading 后旧代用户关闭标记应清空",
                AutoRepairEntry.getUserDisabledKeysForTesting().isEmpty());

        AutoRepairEntry newGen = new AutoRepairEntry();
        newGen.onHotReloaded(new XposedModuleInterface.HotReloadedParam() {
            @Override
            public boolean isSystemServer() {
                return true;
            }

            @Override
            public String getProcessName() {
                return "system_server";
            }

            @Override
            public Bundle getExtras() {
                return null;
            }

            @Override
            public Object getSavedInstanceState() {
                return savedStateBox[0];
            }

            @Override
            public List<XposedInterface.HookHandle> getOldHookHandles() {
                return Collections.emptyList();
            }
        });

        assertTrue("热重载后应保留用户明确关闭的服务意图，避免误复活",
                AutoRepairEntry.getUserDisabledKeysForTesting().contains(disabledSvc));
    }

    private static final class LockTrackingBindingSet extends HashSet<Object> {
        private final Object expectedLock;
        boolean lockHeldOnContains;

        LockTrackingBindingSet(Object expectedLock) {
            this.expectedLock = expectedLock;
        }

        @Override
        public boolean contains(Object o) {
            lockHeldOnContains = Thread.holdsLock(expectedLock);
            return super.contains(o);
        }
    }

    private static final class FakeUserStateWithBinding {
        final Set<Object> mBindingServices;

        FakeUserStateWithBinding(Set<Object> bindingServices) {
            this.mBindingServices = bindingServices;
        }
    }

    @Test
    public void isComponentInBindingServices_checksBindingSetUnderMLock() {
        Object lock = new Object();
        Object token = new Object();
        LockTrackingBindingSet bindingSet = new LockTrackingBindingSet(lock);
        bindingSet.add(token);
        FakeUserStateWithBinding userState = new FakeUserStateWithBinding(bindingSet);

        assertTrue(AutoRepairEntry.isComponentInBindingServices(userState, lock, token));
        assertTrue("读取 mBindingServices 时必须持有连接 mLock", bindingSet.lockHeldOnContains);
        assertFalse(AutoRepairEntry.isComponentInBindingServices(userState, lock, new Object()));
        assertFalse(AutoRepairEntry.isComponentInBindingServices(null, lock, token));
    }

    @Test
    public void shouldKillPackage_checksAllBatchCandidatesAndNormalizesShortLongForms() {
        String pkg = "com.arlosoft.macrodroid";
        ComponentKey svcA = ComponentKey.parse(pkg + "/.ServiceA");
        ComponentKey svcB = ComponentKey.parse(pkg + "/com.arlosoft.macrodroid.ServiceB");
        List<ComponentKey> batch = Arrays.asList(svcA, svcB);

        // 免强杀名单里用长形式写了 A，B 触发整包修复时也必须禁止强杀整包
        String disabledLong = pkg + "/com.arlosoft.macrodroid.ServiceA";
        assertFalse("同包任一成员在免强杀名单（长形式）时不得强杀",
                RepairPolicy.shouldKillPackage(
                        pkg, "android", true, disabledLong, batch, null, 100_000L, 0));

        // 单参数旧重载同样应兼容 short/long 规范匹配
        assertFalse("单组件校验也应兼容 short/long 互认",
                RepairPolicy.shouldKillPackage(
                        pkg, "android", true, disabledLong, pkg + "/.ServiceA", null, 100_000L));

        // 都不在名单内时允许强杀
        assertTrue(RepairPolicy.shouldKillPackage(
                pkg, "android", true, "com.other/.OtherService", batch, null, 100_000L, 0));
    }

    private static final class FakeConnWithUserState {
        final WeakReference<Object> mUserStateWeakReference;

        FakeConnWithUserState(Object userState) {
            this.mUserStateWeakReference = new WeakReference<>(userState);
        }
    }

    @Test
    public void collectUniqueUserStates_deduplicatesSharedUserStateAcrossConnections() {
        Object user0State = new Object();
        Object user10State = new Object();

        List<Object> connections = Arrays.asList(
                new FakeConnWithUserState(user0State),
                new FakeConnWithUserState(user0State),
                new FakeConnWithUserState(user0State),
                new FakeConnWithUserState(user0State),
                new FakeConnWithUserState(user0State),
                new FakeConnWithUserState(user10State));
        List<WeakReference<Object>> extras = Arrays.asList(
                new WeakReference<>(user0State),
                new WeakReference<>(null),
                new WeakReference<>(user10State));

        List<Object> unique = AmsInspector.collectUniqueUserStates(connections, extras);
        assertEquals("同用户的多个连接必须按对象身份去重", 2, unique.size());
        assertSame(user0State, unique.get(0));
        assertSame(user10State, unique.get(1));
    }

    private static final class FakeAmsUserState {
        final List<Object> mBoundServices = new ArrayList<>();
        final Map<Object, Object> mComponentNameToServiceMap = new HashMap<>();
    }

    private static final class FakeAmsConnection {
        final Object mLock = new Object();
        final Object key;
        Object mClient;

        FakeAmsConnection(Object key, boolean bound) {
            this.key = key;
            this.mClient = bound ? new Object() : null;
        }
    }

    @Test
    public void amsInspector_lookupPrefersAmsTruthOverStaleLocalCache() {
        Object targetKey = "com.foo/.ServiceA";
        FakeAmsConnection staleLocalBound = new FakeAmsConnection(targetKey, true);
        FakeAmsUserState emptyUserState = new FakeAmsUserState();
        List<AmsInspector.UserStateEntry> entries = Collections.singletonList(
                new AmsInspector.UserStateEntry(
                        emptyUserState, new Object(), FakeAmsConnection.class));

        // 即使本地缓存仍持有带 mClient 的脏连接，但 AMS UserState 内既无 mBoundServices 也无 map 映射，
        // 必须以 AMS 真值为准返回未绑定（null）且 checkAvailable=true。
        AmsInspector.BoundLookupResult miss = AmsInspector.lookupBoundInEntries(
                targetKey, staleLocalBound, entries, c -> ((FakeAmsConnection) c).key);
        assertEquals(null, miss.connection);
        assertTrue(miss.checkAvailable);

        // 当 AMS map/mBoundServices 中确实有有效连接时，返回 AMS 连接
        FakeAmsConnection amsConn = new FakeAmsConnection(targetKey, true);
        emptyUserState.mBoundServices.add(amsConn);
        emptyUserState.mComponentNameToServiceMap.put(targetKey, amsConn);
        AmsInspector.BoundLookupResult hit = AmsInspector.lookupBoundInEntries(
                targetKey, staleLocalBound, entries, c -> ((FakeAmsConnection) c).key);
        assertSame(amsConn, hit.connection);
        assertTrue(hit.checkAvailable);

        // 若无任何 UserState 可读（entries 为空），退化使用本地缓存兜底
        AmsInspector.BoundLookupResult fallback = AmsInspector.lookupBoundInEntries(
                targetKey, staleLocalBound, Collections.emptyList(),
                c -> ((FakeAmsConnection) c).key);
        assertSame(staleLocalBound, fallback.connection);
        assertTrue(fallback.checkAvailable);
    }

    @Test
    public void eventLogBuffer_coalescesFlushesAndPreservesLines() {
        List<Runnable> scheduled = new ArrayList<>();
        int[] flushCount = { 0 };
        EventLogBuffer.FlushDebouncer debouncer = new EventLogBuffer.FlushDebouncer(
                EventLogBuffer.EVENT_FLUSH_DEBOUNCE_MS,
                new EventLogBuffer.DebounceScheduler() {
                    @Override
                    public void postDelayed(Runnable task, long delayMs) {
                        assertEquals(EventLogBuffer.EVENT_FLUSH_DEBOUNCE_MS, delayMs);
                        scheduled.add(task);
                    }

                    @Override
                    public void removeCallbacks(Runnable task) {
                        scheduled.remove(task);
                    }
                },
                () -> flushCount[0]++);

        // 连续 4 次写入请求在 300ms 窗口内合并为 1 次调度
        debouncer.requestFlush();
        debouncer.requestFlush();
        debouncer.requestFlush();
        debouncer.requestFlush();
        assertTrue(debouncer.isPending());
        assertEquals(1, scheduled.size());
        assertEquals(0, flushCount[0]);

        // 到点触发一次真实落盘
        scheduled.remove(0).run();
        assertFalse(debouncer.isPending());
        assertEquals(1, flushCount[0]);

        // 再次请求后调用 flushNow 立即落盘并取消待执行回调
        debouncer.requestFlush();
        assertEquals(1, scheduled.size());
        debouncer.flushNow();
        assertFalse(debouncer.isPending());
        assertEquals(0, scheduled.size());
        assertEquals(2, flushCount[0]);
    }

    @Test
    public void shouldRedirectAccessibilitySettings_onlyForManagerEntry() {
        String action = "android.settings.ACCESSIBILITY_SETTINGS";
        String manager = "com.accessibilitymanager.pro";

        // 标准系统无障碍设置入口（未指定组件 / 由系统设置承接）都需要重定向到管理器
        assertTrue(AutoRepairEntry.shouldRedirectAccessibilitySettings(
                action, null, manager, true));
        assertTrue(AutoRepairEntry.shouldRedirectAccessibilitySettings(
                action, "com.android.settings", manager, true));

        // 非标准 action、空 action 不拦截，避免误伤其它设置页
        assertFalse(AutoRepairEntry.shouldRedirectAccessibilitySettings(
                "android.settings.SETTINGS", null, manager, true));
        assertFalse(AutoRepairEntry.shouldRedirectAccessibilitySettings(
                null, null, manager, true));

        // 管理器被卸载/冻结时放行原始跳转，避免把用户导向不存在的界面
        assertFalse(AutoRepairEntry.shouldRedirectAccessibilitySettings(
                action, null, manager, false));

        // 目标已经是管理器自身时放行，防止重定向形成循环
        assertFalse(AutoRepairEntry.shouldRedirectAccessibilitySettings(
                action, manager, manager, true));

        // 管理器包名为空时无法构造目标组件，保持原样放行
        assertFalse(AutoRepairEntry.shouldRedirectAccessibilitySettings(
                action, null, "", true));
    }

    @Test
    public void unhookStaleHandles_unhooksRetiredAndNullIdHandlesSafely() {
        List<String> unhookedOrder = new ArrayList<>();
        XposedInterface.HookHandle activeExecute = new FakeHookHandle(
                AutoRepairEntry.HOOK_ID_REDIRECT_SETTINGS + "_execute", false, unhookedOrder);
        XposedInterface.HookHandle staleObtain = new FakeHookHandle(
                AutoRepairEntry.HOOK_ID_REDIRECT_SETTINGS + "_obtain_0", false, unhookedOrder);
        XposedInterface.HookHandle throwingHandle = new FakeHookHandle(
                AutoRepairEntry.HOOK_ID_REDIRECT_SETTINGS + "_obtain_1", true, unhookedOrder);
        XposedInterface.HookHandle nullIdHandle = new FakeHookHandle(
                null, false, unhookedOrder);

        Set<String> activeIds = new HashSet<>(Collections.singletonList(
                AutoRepairEntry.HOOK_ID_REDIRECT_SETTINGS + "_execute"));

        List<String> result = AutoRepairEntry.unhookStaleHandles(
                Arrays.asList(activeExecute, staleObtain, throwingHandle, nullIdHandle),
                activeIds);

        assertEquals(Arrays.asList(
                AutoRepairEntry.HOOK_ID_REDIRECT_SETTINGS + "_obtain_0",
                "null"), result);
        assertEquals(Arrays.asList(
                AutoRepairEntry.HOOK_ID_REDIRECT_SETTINGS + "_obtain_0",
                "null"), unhookedOrder);
    }

    @Test
    public void superPowerSaveKeyRecognition_matchesColorOsFamilyOnly() {
        assertTrue(RepairPolicy.isSuperPowerSaveKey("super_powersave_mode_state"));
        assertTrue(RepairPolicy.isSuperPowerSaveKey("super_powersave_launcher_enter"));
        // 非 ColorOS 私有键与普通省电键不应被识别为超级省电键
        assertFalse(RepairPolicy.isSuperPowerSaveKey("power_supersave_mode_open"));
        assertFalse(RepairPolicy.isSuperPowerSaveKey("bbk_super_save_power_mode"));
        assertFalse(RepairPolicy.isSuperPowerSaveKey("SmartModeStatus"));
        assertFalse(RepairPolicy.isSuperPowerSaveKey("ultra_powersaving_mode"));
        assertFalse(RepairPolicy.isSuperPowerSaveKey("EXTREME_POWER_MODE"));
        assertFalse(RepairPolicy.isSuperPowerSaveKey("low_power"));
        assertFalse(RepairPolicy.isSuperPowerSaveKey(null));

        // ColorOS 超级省电键以 "1" 或 "true" 表示开启，非 ColorOS 键一律返回 false
        assertTrue(RepairPolicy.isSuperPowerSaveKeyActive("super_powersave_mode_state", "1"));
        assertTrue(RepairPolicy.isSuperPowerSaveKeyActive("super_powersave_launcher_enter", "true"));
        assertFalse(RepairPolicy.isSuperPowerSaveKeyActive("super_powersave_mode_state", "0"));
        assertFalse(RepairPolicy.isSuperPowerSaveKeyActive("super_powersave_mode_state", null));
        assertFalse(RepairPolicy.isSuperPowerSaveKeyActive("power_supersave_mode_open", "1"));
        assertFalse(RepairPolicy.isSuperPowerSaveKeyActive("SmartModeStatus", "3"));
    }

    @Test
    public void colorOsSuperPowerDeviceMatching_prefersRomPropsAndFallsBackToBrand() {
        // 存在 ColorOS / Oplus ROM 属性时直接命中（含 OPPO / 一加 / 真我）
        assertTrue(RepairPolicy.isColorOsSuperPowerDevice(
                "OnePlus", "OnePlus", "V15.0.0", "", true));
        assertTrue(RepairPolicy.isColorOsSuperPowerDevice(
                "realme", "realme", "", "V14.0.0", true));
        assertTrue(RepairPolicy.isColorOsSuperPowerDevice(
                "OPPO", "OPPO", "V16.0.0", "V16.0.0", true));

        // 系统属性可读但无 ColorOS 属性：即使品牌是一加/真我（如刷了类原生 ROM）也不命中
        assertFalse(RepairPolicy.isColorOsSuperPowerDevice(
                "OnePlus", "OnePlus", "", "", true));
        assertFalse(RepairPolicy.isColorOsSuperPowerDevice(
                "Xiaomi", "Xiaomi", "", "", true));
        assertFalse(RepairPolicy.isColorOsSuperPowerDevice(
                "google", "Google", "", "", true));

        // 系统属性因隐藏 API 不可读时，回退匹配 OPPO / OnePlus / Realme 品牌与制造商
        assertTrue(RepairPolicy.isColorOsSuperPowerDevice(
                "OPPO", "OPPO", "", "", false));
        assertTrue(RepairPolicy.isColorOsSuperPowerDevice(
                "OnePlus", "OnePlus", "", "", false));
        assertTrue(RepairPolicy.isColorOsSuperPowerDevice(
                "realme", "realme", "", "", false));
        assertTrue(RepairPolicy.isColorOsSuperPowerDevice(
                "unknown", "OnePlus", "", "", false));
        assertFalse(RepairPolicy.isColorOsSuperPowerDevice(
                "Xiaomi", "Xiaomi", "", "", false));
        assertFalse(RepairPolicy.isColorOsSuperPowerDevice(
                "vivo", "vivo", "", "", false));
        assertFalse(RepairPolicy.isColorOsSuperPowerDevice(
                null, null, null, null, false));
    }

    @Test
    public void powerPauseResolution_prioritizesSuperPowerAndSupportsNormalToggle() {
        // 超级省电默认自动暂停，且优先级高于普通省电（ColorOS 进超级省电会同时置 low_power=1）
        assertEquals(RepairPolicy.POWER_PAUSE_SUPER,
                RepairPolicy.resolvePowerPauseState(true, false, false));
        assertEquals(RepairPolicy.POWER_PAUSE_SUPER,
                RepairPolicy.resolvePowerPauseState(true, true, false));
        assertEquals(RepairPolicy.POWER_PAUSE_SUPER,
                RepairPolicy.resolvePowerPauseState(true, true, true));

        // 普通省电开关默认关闭（false）时不暂停；开启（true）时暂停
        assertEquals(RepairPolicy.POWER_PAUSE_NONE,
                RepairPolicy.resolvePowerPauseState(false, true, false));
        assertEquals(RepairPolicy.POWER_PAUSE_NORMAL,
                RepairPolicy.resolvePowerPauseState(false, true, true));
        assertEquals(RepairPolicy.POWER_PAUSE_NONE,
                RepairPolicy.resolvePowerPauseState(false, false, true));

        // 仅当彻底退出暂停态才触发恢复巡检；从超级省电切回普通省电继续暂停时不触发恢复
        assertFalse(RepairPolicy.shouldResumeCheckAfterPowerPause(
                RepairPolicy.POWER_PAUSE_SUPER, RepairPolicy.POWER_PAUSE_NORMAL));
        assertTrue(RepairPolicy.shouldResumeCheckAfterPowerPause(
                RepairPolicy.POWER_PAUSE_SUPER, RepairPolicy.POWER_PAUSE_NONE));
        assertTrue(RepairPolicy.shouldResumeCheckAfterPowerPause(
                RepairPolicy.POWER_PAUSE_NORMAL, RepairPolicy.POWER_PAUSE_NONE));
        assertFalse(RepairPolicy.shouldResumeCheckAfterPowerPause(
                RepairPolicy.POWER_PAUSE_NONE, RepairPolicy.POWER_PAUSE_NONE));
    }

    @Test
    public void powerPauseToast_alwaysShowsForSuperPowerAndRespectsSettingForNormal() {
        // 超级省电进入/退出即使关闭普通 Toast 开关也应提示
        assertTrue(RepairPolicy.shouldShowPowerPauseToast(
                RepairPolicy.POWER_PAUSE_NONE, RepairPolicy.POWER_PAUSE_SUPER, false));
        assertTrue(RepairPolicy.shouldShowPowerPauseToast(
                RepairPolicy.POWER_PAUSE_SUPER, RepairPolicy.POWER_PAUSE_NONE, false));
        assertTrue(RepairPolicy.shouldShowPowerPauseToast(
                RepairPolicy.POWER_PAUSE_SUPER, RepairPolicy.POWER_PAUSE_NORMAL, false));

        // 普通省电跟随用户 Toast 开关
        assertFalse(RepairPolicy.shouldShowPowerPauseToast(
                RepairPolicy.POWER_PAUSE_NONE, RepairPolicy.POWER_PAUSE_NORMAL, false));
        assertTrue(RepairPolicy.shouldShowPowerPauseToast(
                RepairPolicy.POWER_PAUSE_NONE, RepairPolicy.POWER_PAUSE_NORMAL, true));
        assertFalse(RepairPolicy.shouldShowPowerPauseToast(
                RepairPolicy.POWER_PAUSE_NORMAL, RepairPolicy.POWER_PAUSE_NONE, false));

        // 无状态变化不重复弹 Toast
        assertFalse(RepairPolicy.shouldShowPowerPauseToast(
                RepairPolicy.POWER_PAUSE_SUPER, RepairPolicy.POWER_PAUSE_SUPER, true));
    }

    @Test
    public void oneKeyPauseSelectionAndMerge_filtersSystemMergesInFlightAndDeduplicates() {
        String enabled = "com.android.systemui/.SysA11yService:"
                + "li.songe.gkd/.GkdService:"
                + "com.arlosoft.macrodroid/com.arlosoft.macrodroid.triggers.services.MacroDroidAccessibilityServiceJellyBean";
        List<ComponentKey> inFlight = Arrays.asList(
                ComponentKey.parse("li.songe.gkd/li.songe.gkd.GkdService"),
                ComponentKey.parse("com.example.foo/.BarService"));

        List<ComponentKey> filtered = RepairPolicy.selectOneKeyPauseTargets(
                enabled, inFlight, true, pkg -> "com.android.systemui".equals(pkg));
        assertEquals(3, filtered.size());
        assertEquals("li.songe.gkd/li.songe.gkd.GkdService", filtered.get(0).flatten());
        assertEquals("com.arlosoft.macrodroid/com.arlosoft.macrodroid.triggers.services.MacroDroidAccessibilityServiceJellyBean",
                filtered.get(1).flatten());
        assertEquals("com.example.foo/com.example.foo.BarService", filtered.get(2).flatten());

        // 关闭忽略系统应用时，系统服务也会被纳入暂停与快照
        List<ComponentKey> includeSystem = RepairPolicy.selectOneKeyPauseTargets(
                enabled, null, false, pkg -> "com.android.systemui".equals(pkg));
        assertEquals(3, includeSystem.size());

        // 合并既有快照时保序去重
        String merged = RepairPolicy.mergeOneKeySnapshot(
                "com.example.old/.OldService:li.songe.gkd/.GkdService", filtered);
        assertEquals(
                "com.example.old/com.example.old.OldService:"
                        + "li.songe.gkd/li.songe.gkd.GkdService:"
                        + "com.arlosoft.macrodroid/com.arlosoft.macrodroid.triggers.services.MacroDroidAccessibilityServiceJellyBean:"
                        + "com.example.foo/com.example.foo.BarService",
                merged);
    }

    @Test
    public void oneKeySnapshot_supportsPerServiceRemovalAndUnpausedManagedCheck() {
        String snapshot = "li.songe.gkd/li.songe.gkd.GkdService:"
                + "com.arlosoft.macrodroid/com.arlosoft.macrodroid.MacroSvc";
        ComponentKey gkdShort = ComponentKey.parse("li.songe.gkd/.GkdService");
        ComponentKey macroFull = ComponentKey.parse("com.arlosoft.macrodroid/com.arlosoft.macrodroid.MacroSvc");
        ComponentKey other = ComponentKey.parse("com.other/.OtherSvc");

        // 短类名与完整类名等价命中
        assertTrue(RepairPolicy.isInOneKeySnapshot(snapshot, gkdShort));
        assertTrue(RepairPolicy.isInOneKeySnapshot(snapshot, macroFull));
        assertFalse(RepairPolicy.isInOneKeySnapshot(snapshot, other));

        // 中途手动开启 GKD -> 仅把 GKD 移出快照，其余服务保持暂停
        String afterRemoveGkd = RepairPolicy.removeFromOneKeySnapshot(snapshot, gkdShort);
        assertEquals("com.arlosoft.macrodroid/com.arlosoft.macrodroid.MacroSvc", afterRemoveGkd);
        assertFalse(RepairPolicy.isInOneKeySnapshot(afterRemoveGkd, gkdShort));
        assertTrue(RepairPolicy.isInOneKeySnapshot(afterRemoveGkd, macroFull));

        // 最后一个也手动开启 -> 快照自然归空
        assertEquals("", RepairPolicy.removeFromOneKeySnapshot(afterRemoveGkd, macroFull));

        // 全部锁定服务都在一键暂停快照内 -> 无活跃保活目标（不强拉 accessibility_enabled）
        assertFalse(RepairPolicy.hasAnyUnpausedManagedService(snapshot, snapshot, Collections.<String>emptySet()));
        // 移出 GKD 后 -> 存在活跃保活目标
        assertTrue(RepairPolicy.hasAnyUnpausedManagedService(snapshot, afterRemoveGkd, Collections.<String>emptySet()));
        // 若 GKD 同时被 userDisabled，则仍然无活跃目标
        assertFalse(RepairPolicy.hasAnyUnpausedManagedService(
                snapshot,
                afterRemoveGkd,
                Collections.singleton("li.songe.gkd/li.songe.gkd.GkdService")));
    }

    @Test
    public void planMultiConnectionSweep_clearsTwoThreeAndZombieConnections() {
        Object c0 = new Object();
        Object c1 = new Object();
        Object c2 = new Object();
        Object c3 = new Object();

        // 1. 2 条已绑定连接 + amsCurrent 指向新连接 -> 保留 c2，解绑 c1
        RepairPolicy.MultiConnectionSweepPlan twoPlan = RepairPolicy.planMultiConnectionSweep(
                Arrays.asList(c1, c2), c2, true, null, 0, 2);
        assertEquals(RepairPolicy.MultiConnectionSweepAction.UNBIND_TARGETS, twoPlan.action);
        assertEquals(c2, twoPlan.keeper);
        assertEquals(Collections.singletonList(c1), twoPlan.unbindTargets);

        // 2. 3 条已绑定连接 (c1, c2, c3) + amsCurrent == c3 -> 同时解绑 [c1, c2]
        RepairPolicy.MultiConnectionSweepPlan threePlan = RepairPolicy.planMultiConnectionSweep(
                Arrays.asList(c1, c2, c3), c3, true, null, 0, 2);
        assertEquals(RepairPolicy.MultiConnectionSweepAction.UNBIND_TARGETS, threePlan.action);
        assertEquals(c3, threePlan.keeper);
        assertEquals(Arrays.asList(c1, c2), threePlan.unbindTargets);

        // 3. 2 条已绑定 + 1 条脱离 mBoundServices 的僵尸连接 c0 -> 同时解绑 [c1, c0] 且不重复
        RepairPolicy.MultiConnectionSweepPlan zombiePlan = RepairPolicy.planMultiConnectionSweep(
                Arrays.asList(c1, c2), c2, true, Arrays.asList(c0, c1, c2), 0, 2);
        assertEquals(RepairPolicy.MultiConnectionSweepAction.UNBIND_TARGETS, zombiePlan.action);
        assertEquals(c2, zombiePlan.keeper);
        assertEquals(Arrays.asList(c1, c0), zombiePlan.unbindTargets);
    }

    @Test
    public void planMultiConnectionSweep_handlesIdentityDedupeWaitGiveUpAndSingleHealthy() {
        Object c1 = new Object();
        Object c2 = new Object();
        Object c3 = new Object();

        // 4. 相同对象重复出现 -> 按对象身份去重，返回 NONE，绝不误解绑 keeper
        RepairPolicy.MultiConnectionSweepPlan sameObjPlan = RepairPolicy.planMultiConnectionSweep(
                Arrays.asList(c1, c1), c1, true, Collections.singletonList(c1), 0, 2);
        assertEquals(RepairPolicy.MultiConnectionSweepAction.NONE, sameObjPlan.action);
        assertEquals(c1, sameObjPlan.keeper);
        assertTrue(sameObjPlan.unbindTargets.isEmpty());

        // 5. amsCurrent 为 null / 未绑定 / 不在 mBoundServices 且存在多连接 -> 先 WAIT，耗尽后 GIVE_UP
        assertEquals(RepairPolicy.MultiConnectionSweepAction.WAIT,
                RepairPolicy.planMultiConnectionSweep(
                        Arrays.asList(c1, c2), null, false, null, 0, 2).action);
        assertEquals(RepairPolicy.MultiConnectionSweepAction.WAIT,
                RepairPolicy.planMultiConnectionSweep(
                        Arrays.asList(c1, c2), c2, false, null, 1, 2).action);
        assertEquals(RepairPolicy.MultiConnectionSweepAction.WAIT,
                RepairPolicy.planMultiConnectionSweep(
                        Arrays.asList(c1, c2), c3, true, null, 0, 2).action);
        assertEquals(RepairPolicy.MultiConnectionSweepAction.GIVE_UP,
                RepairPolicy.planMultiConnectionSweep(
                        Arrays.asList(c1, c2), c3, true, null, 2, 2).action);

        // 6. 单连接健康且无残留 -> 返回 NONE
        RepairPolicy.MultiConnectionSweepPlan healthyPlan = RepairPolicy.planMultiConnectionSweep(
                Collections.singletonList(c1), c1, true, null, 0, 2);
        assertEquals(RepairPolicy.MultiConnectionSweepAction.NONE, healthyPlan.action);
        assertEquals(c1, healthyPlan.keeper);
        assertTrue(healthyPlan.unbindTargets.isEmpty());

        // 7. 全崩溃无存活连接（mBoundServices 为空、amsCurrent == null、存在残留连接）-> 不盲目解绑，先 WAIT 后 GIVE_UP
        assertEquals(RepairPolicy.MultiConnectionSweepAction.WAIT,
                RepairPolicy.planMultiConnectionSweep(
                        Collections.emptyList(), null, false, Collections.singletonList(c1), 0, 2).action);
        assertEquals(RepairPolicy.MultiConnectionSweepAction.GIVE_UP,
                RepairPolicy.planMultiConnectionSweep(
                        Collections.emptyList(), null, false, Collections.singletonList(c1), 2, 2).action);
    }

    @Test
    public void shouldPreUnbindStaleConnection_onlyAllowsUnboundManagedConnections() {
        // 1. 已断开且未标记解绑的托管服务 -> 允许预清理
        assertTrue(RepairPolicy.shouldPreUnbindStaleConnection(
                true, false, false, false, true, false, false));

        // 2. 当前已绑定连接 -> 绝不误清
        assertFalse(RepairPolicy.shouldPreUnbindStaleConnection(
                true, false, false, false, true, true, false));

        // 3. 已标记解绑 -> 不重复解绑
        assertFalse(RepairPolicy.shouldPreUnbindStaleConnection(
                true, false, false, false, true, false, true));

        // 4. 任一门控不满足（停用 / 演练 / 暂停解绑 / 忽略系统 / 未锁定）-> 禁止预清理
        assertFalse(RepairPolicy.shouldPreUnbindStaleConnection(
                false, false, false, false, true, false, false));
        assertFalse(RepairPolicy.shouldPreUnbindStaleConnection(
                true, true, false, false, true, false, false));
        assertFalse(RepairPolicy.shouldPreUnbindStaleConnection(
                true, false, true, false, true, false, false));
        assertFalse(RepairPolicy.shouldPreUnbindStaleConnection(
                true, false, false, true, true, false, false));
        assertFalse(RepairPolicy.shouldPreUnbindStaleConnection(
                true, false, false, false, false, false, false));
    }

    @Test
    public void shouldReinitKeeperAfterSweep_respectsGuardAndCooldown() {
        long cooldown = RepairPolicy.KEEPER_REINIT_COOLDOWN_MS;

        // 1. 实际解绑且主连接仍为 AMS 当前连接且已绑定 -> 允许重建握手
        assertTrue(RepairPolicy.shouldReinitKeeperAfterSweep(
                true, true, true, false, 0L, 10_000L, cooldown));

        // 2. 未解绑 / 非当前主连接 / 主连接已断开 -> 禁止重建握手
        assertFalse(RepairPolicy.shouldReinitKeeperAfterSweep(
                false, true, true, false, 0L, 10_000L, cooldown));
        assertFalse(RepairPolicy.shouldReinitKeeperAfterSweep(
                true, false, true, false, 0L, 10_000L, cooldown));
        assertFalse(RepairPolicy.shouldReinitKeeperAfterSweep(
                true, true, false, false, 0L, 10_000L, cooldown));

        // 3. 同一 keeper 在 3s 冷却期内跳过，满 3s 后放行
        assertFalse(RepairPolicy.shouldReinitKeeperAfterSweep(
                true, true, true, true, 10_000L, 12_999L, cooldown));
        assertTrue(RepairPolicy.shouldReinitKeeperAfterSweep(
                true, true, true, true, 10_000L, 13_000L, cooldown));

        // 4. 换成新 keeper 即使在 3s 内也立即放行
        assertTrue(RepairPolicy.shouldReinitKeeperAfterSweep(
                true, true, true, false, 10_000L, 10_500L, cooldown));

        // 5. 时钟回拨按冷却过期放行
        assertTrue(RepairPolicy.shouldReinitKeeperAfterSweep(
                true, true, true, true, 10_000L, 9_000L, cooldown));
    }

    @Test
    public void parseDebugCommand_enforcesWhitelistAndStripsNonce() {
        assertEquals("one_key_pause", RepairPolicy.parseDebugCommand("one_key_pause#123"));
        assertEquals("one_key_resume", RepairPolicy.parseDebugCommand("one_key_resume"));
        assertEquals("dump_info", RepairPolicy.parseDebugCommand("dump_info#1"));
        assertEquals("scan", RepairPolicy.parseDebugCommand(" scan #99 "));
        assertEquals("reset_perf", RepairPolicy.parseDebugCommand("reset_perf#42"));
        assertEquals("enable:pkg/.Cls", RepairPolicy.parseDebugCommand("enable:pkg/.Cls#2"));
        assertEquals("disable:pkg/pkg.Cls", RepairPolicy.parseDebugCommand("disable:pkg/pkg.Cls"));

        assertNull(RepairPolicy.parseDebugCommand(null));
        assertNull(RepairPolicy.parseDebugCommand(""));
        assertNull(RepairPolicy.parseDebugCommand("   "));
        assertNull(RepairPolicy.parseDebugCommand("#123"));
        assertNull(RepairPolicy.parseDebugCommand("debug_kill:com.example/.Svc"));
        assertNull(RepairPolicy.parseDebugCommand("enable_module:0"));
        assertNull(RepairPolicy.parseDebugCommand("enable:bad"));
        assertNull(RepairPolicy.parseDebugCommand("unknown_cmd#1"));
    }

    @Test
    public void shouldHotReloadForFingerprint_skipsOnlyWhenBothNonEmptyAndEqual() {
        // 仅改 App UI 未改 system_server 探针：新旧指纹完全一致 -> 跳过热重载，避免无谓加载新 Dex
        assertFalse(RepairPolicy.shouldHotReloadForFingerprint("a1b2c3d4e5f60718", "a1b2c3d4e5f60718"));
        assertFalse(RepairPolicy.shouldHotReloadForFingerprint(" a1b2c3d4e5f60718 ", "a1b2c3d4e5f60718\n"));

        // probe/ 或 META-INF/xposed/ 变更导致指纹变化 -> 放行热重载
        assertTrue(RepairPolicy.shouldHotReloadForFingerprint("a1b2c3d4e5f60718", "ffffffff00000001"));

        // 任一指纹缺失/为空（旧版升级、读取 meta-data 失败等）-> 保守放行热重载，绝不漏更新
        assertTrue(RepairPolicy.shouldHotReloadForFingerprint(null, "a1b2c3d4e5f60718"));
        assertTrue(RepairPolicy.shouldHotReloadForFingerprint("a1b2c3d4e5f60718", null));
        assertTrue(RepairPolicy.shouldHotReloadForFingerprint("", "a1b2c3d4e5f60718"));
        assertTrue(RepairPolicy.shouldHotReloadForFingerprint("a1b2c3d4e5f60718", "   "));
        assertTrue(RepairPolicy.shouldHotReloadForFingerprint(null, null));
    }

    @Test
    public void hookPerfStats_tracksCallsWorkMaxAndFormatsReport() {
        HookPerfStats.resetAll();
        ModuleConfigStore.setDebugCache("0");
        assertFalse(HookPerfStats.isEnabled());
        assertTrue(HookPerfStats.formatReport().contains("已关闭"));

        ModuleConfigStore.setDebugCache("1");
        assertTrue(HookPerfStats.isEnabled());

        HookPerfStats.TRANSPORT_CALL.record(1_500L, false);
        HookPerfStats.TRANSPORT_CALL.record(8_500L, true);
        HookPerfStats.TRANSPORT_CALL.record(-100L, false);

        assertEquals(3L, HookPerfStats.TRANSPORT_CALL.getCalls());
        assertEquals(1L, HookPerfStats.TRANSPORT_CALL.getWorkCalls());
        assertEquals(10_000L, HookPerfStats.TRANSPORT_CALL.getTotalNs());
        assertEquals(8_500L, HookPerfStats.TRANSPORT_CALL.getMaxNs());

        String report = HookPerfStats.formatReportForWindow(10_000L, 12L);
        assertTrue(report.contains("Transport.call"));
        assertTrue(report.contains("总Hook调用=3"));
        assertTrue(report.contains("纯Hook总耗时=0.010ms"));

        ModuleConfigStore.setDebugCache("0");
        assertTrue(HookPerfStats.formatReport().contains("已暂停"));

        HookPerfStats.resetAll();
        assertEquals(0L, HookPerfStats.TRANSPORT_CALL.getCalls());
        assertEquals(0L, HookPerfStats.TRANSPORT_CALL.getTotalNs());
    }

    @Test
    public void normalizeEnabledServicesRead_distinguishesMissingSettingFromRealReadFailure() {
        // HyperOS 3 等 ROM 删除 enabled_accessibility_services 键时正常返回 null 且无异常，应等价空列表 ""
        assertEquals("", RepairPolicy.normalizeEnabledServicesRead(true, null, false));
        assertEquals("", RepairPolicy.normalizeEnabledServicesRead(true, "", false));
        assertEquals("com.omarea.vtools/com.omarea.vtools.AccessibilitySceneMode",
                RepairPolicy.normalizeEnabledServicesRead(
                        true,
                        "com.omarea.vtools/com.omarea.vtools.AccessibilitySceneMode",
                        false));

        // 系统上下文未就绪或查询抛异常属于真实不可读，必须返回 null 禁止降级为空串
        assertNull(RepairPolicy.normalizeEnabledServicesRead(false, null, false));
        assertNull(RepairPolicy.normalizeEnabledServicesRead(false, "com.a/.S", false));
        assertNull(RepairPolicy.normalizeEnabledServicesRead(true, null, true));
        assertNull(RepairPolicy.normalizeEnabledServicesRead(true, "com.a/.S", true));
    }

    @Test
    public void formatEnabledReadFailureReason_describesErrorAndUnavailableContext() {
        RuntimeException err = new RuntimeException("provider died");
        assertTrue(RepairPolicy.formatEnabledReadFailureReason(true, err)
                .contains("启用列表读取异常"));
        assertTrue(RepairPolicy.formatEnabledReadFailureReason(true, err)
                .contains("provider died"));
        assertEquals("系统上下文未就绪",
                RepairPolicy.formatEnabledReadFailureReason(false, null));
        assertEquals("启用列表读取失败",
                RepairPolicy.formatEnabledReadFailureReason(true, null));
    }

    @Test
    public void missingEnabledSetting_hyperOsSingleServiceRemoved_triggersRestoreAndWritesBack() {
        ComponentKey scene = ComponentKey.parse(
                "com.omarea.vtools/com.omarea.vtools.AccessibilitySceneMode");
        assertNotNull(scene);

        // 模拟 HyperOS 3 杀掉唯一服务并删除 enabled_accessibility_services（无异常返回 null）
        String normalized = RepairPolicy.normalizeEnabledServicesRead(true, null, false);
        assertEquals("", normalized);
        boolean enabledReadFailed = normalized == null;
        assertFalse(enabledReadFailed);

        ServiceRepairStateMachine machine = new ServiceRepairStateMachine();
        ServiceRepairStateMachine.Snapshot boundSnap = new ServiceRepairStateMachine.Snapshot();
        boundSnap.now = 10_000L;
        boundSnap.managed = true;
        boundSnap.moduleEnabled = true;
        boundSnap.inEnabledList = true;
        boundSnap.bound = true;
        boundSnap.bindCheckAvailable = true;
        assertEquals(ServiceRepairStateMachine.State.BOUND,
                machine.handle(ServiceRepairStateMachine.Event.initialized(true), boundSnap)
                        .getTo());

        ServiceRepairStateMachine.Snapshot removedSnap = new ServiceRepairStateMachine.Snapshot();
        removedSnap.now = 12_000L;
        removedSnap.managed = true;
        removedSnap.moduleEnabled = true;
        removedSnap.inEnabledList = EnabledListDelta.contains(normalized, scene);
        removedSnap.bound = false;
        removedSnap.bindCheckAvailable = !enabledReadFailed;
        ServiceRepairStateMachine.Transition tr = machine.handle(
                ServiceRepairStateMachine.Event.enabledListChanged(), removedSnap);
        assertEquals(ServiceRepairStateMachine.State.RESTORING, tr.getTo());
        assertTrue(tr.hasEffect(ServiceRepairStateMachine.ActionType.REQUEST_RESTORE));

        // SettingsWriter 面对“设置项不存在（null 无异常）”时可正常补回，面对真实异常时拒绝写入
        final String[] db = new String[]{null};
        final boolean[] simulateError = new boolean[]{false};
        SettingsWriter writer = new SettingsWriter(new SettingsWriter.Store() {
            @Override
            public String read() {
                if (simulateError[0]) {
                    throw new IllegalStateException("settings provider crashed");
                }
                return RepairPolicy.normalizeEnabledServicesRead(true, db[0], false);
            }

            @Override
            public boolean write(String value) {
                db[0] = value;
                return true;
            }
        });

        SettingsWriter.WriteResult ok = writer.applyDelta(
                Collections.singletonList(scene), Collections.<ComponentKey>emptyList());
        assertTrue(ok.isWritten());
        assertEquals(scene.flatten(), db[0]);

        simulateError[0] = true;
        SettingsWriter.WriteResult fail = writer.applyDelta(
                Collections.<ComponentKey>emptyList(), Collections.singletonList(scene));
        assertEquals(SettingsWriter.Status.READ_FAILED, fail.getStatus());
        assertEquals(scene.flatten(), db[0]);

        // 回归验证：ModuleConfigStore 在 sContext == null 时绝不可伪装成空列表
        assertNull(ModuleConfigStore.readEnabled());
        assertEquals("系统上下文未就绪", ModuleConfigStore.enabledReadSkipReason());
        assertEquals(SettingsWriter.Status.READ_FAILED,
                ModuleConfigStore.settingsWriter()
                        .applyDelta(Collections.singletonList(scene),
                                Collections.<ComponentKey>emptyList())
                        .getStatus());
    }

    @Test
    public void dumpInstalledServicesForEntries_listsInstalledServicesAndHandlesMissingField() {
        class FakeInstalledInfo {
            final String id;
            final boolean crashed;

            FakeInstalledInfo(String id, boolean crashed) {
                this.id = id;
                this.crashed = crashed;
            }

            @SuppressWarnings("unused")
            public String getId() {
                return id;
            }
        }
        class FakeUserState {
            final int mUserId = 0;
            final List<Object> mInstalledServices = Arrays.<Object>asList(
                    new FakeInstalledInfo("com.omarea.vtools/.AccessibilitySceneMode", false),
                    new FakeInstalledInfo("com.lele.llpower/.service.KeepAliveAccessibilityService", true));
        }
        class FakeUnreadableUserState {
            final int mUserId = 999;
        }

        AmsInspector.UserStateEntry entry0 = new AmsInspector.UserStateEntry(
                new FakeUserState(), new Object(), null);
        AmsInspector.UserStateEntry entry1 = new AmsInspector.UserStateEntry(
                new FakeUnreadableUserState(), null, null);

        String dump = AmsInspector.dumpInstalledServicesForEntries(Arrays.asList(entry0, entry1));

        assertTrue(dump.contains("[UserState #0 userId=0 installedCount=2]"));
        assertTrue(dump.contains("- com.omarea.vtools/.AccessibilitySceneMode"));
        assertTrue(dump.contains("- com.lele.llpower/.service.KeepAliveAccessibilityService [crashed]"));
        assertTrue(dump.contains("[UserState #1 userId=999 mInstalledServices 不可读]"));
    }

    @Test
    public void pickServicesClassLoader_skipsBootLikeLoaderAndReturnsNullWhenAllInvalid() {
        // 模拟真我 RMX8899 热重载现场：首个候选是无法加载 services.jar 类的 BootClassLoader，
        // 第二个候选才是持有目标类的 services.jar ClassLoader，必须跳过前者选中后者。
        ClassLoader bootLike = new ClassLoader(null) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                throw new ClassNotFoundException(name);
            }
        };
        ClassLoader servicesLike = AutoRepairEntry.class.getClassLoader();

        ClassLoader picked = AutoRepairEntry.pickServicesClassLoader(
                Arrays.asList(bootLike, servicesLike),
                AutoRepairEntry.class.getName());
        assertSame(servicesLike, picked);

        // 带 sampleInstance 校验时，能够加载且 isInstance 匹配应直接命中
        StringBuilder okDiag = new StringBuilder();
        ClassLoader pickedWithSample = AutoRepairEntry.pickServicesClassLoader(
                Arrays.asList(bootLike, servicesLike),
                AutoRepairEntry.class.getName(),
                Collections.singletonList(new AutoRepairEntry()),
                okDiag);
        assertSame(servicesLike, pickedWithSample);

        // 所有候选均无法加载目标类时必须返回 null（绝不返回已知无效的 BootClassLoader 污染缓存）
        StringBuilder failDiag = new StringBuilder();
        ClassLoader fallback = AutoRepairEntry.pickServicesClassLoader(
                Arrays.asList(null, bootLike),
                "com.nonexistent.RomRenamedClass",
                null,
                failDiag);
        assertNull(fallback);
        assertTrue("失败诊断应包含候选加载器异常信息", failDiag.toString().contains("ClassNotFoundException"));
    }

    @Test
    public void unhookStaleHandles_unhooksRetiredHandlesOnZeroMountAndChecksExecutablePair()
            throws Exception {
        java.lang.reflect.Method methodA = Object.class.getMethod("toString");
        java.lang.reflect.Method methodB = Object.class.getMethod("hashCode");

        // 1. 当新代 0 挂载（activeHooksById 为空或 null）时，必须卸载所有退休旧句柄，杜绝僵尸 Hook 残留
        List<String> unhookedOnZero = new ArrayList<>();
        XposedInterface.HookHandle oldHide = new FakeHookHandle(
                AccessibilityHideGuard.HOOK_ID_ADD_CLIENT, methodA, false, false, unhookedOnZero);
        XposedInterface.HookHandle oldRepair = new FakeHookHandle(
                AutoRepairEntry.HOOK_ID_BINDER_DIED, methodB, false, false, unhookedOnZero);

        List<String> resEmpty = AutoRepairEntry.unhookStaleHandles(
                Arrays.asList(oldHide, oldRepair),
                Collections.<String, java.lang.reflect.Executable>emptyMap());
        assertEquals(2, resEmpty.size());
        assertEquals(Arrays.asList(
                AccessibilityHideGuard.HOOK_ID_ADD_CLIENT,
                AutoRepairEntry.HOOK_ID_BINDER_DIED), unhookedOnZero);

        // 2. 相同 id 且 Executable 一致 -> 保留；相同 id 但 Executable 不同 -> 卸载；损坏句柄异常需被隔离
        List<String> unhookedMixed = new ArrayList<>();
        XposedInterface.HookHandle keptSamePair = new FakeHookHandle(
                "hook_same", methodA, false, false, unhookedMixed);
        XposedInterface.HookHandle staleDiffExec = new FakeHookHandle(
                "hook_diff_exec", methodA, false, false, unhookedMixed);
        XposedInterface.HookHandle brokenInspect = new FakeHookHandle(
                "hook_broken", methodB, true, true, unhookedMixed);
        XposedInterface.HookHandle staleOther = new FakeHookHandle(
                "hook_removed", methodB, false, false, unhookedMixed);

        Map<String, java.lang.reflect.Executable> activeMap = new HashMap<>();
        activeMap.put("hook_same", methodA);
        activeMap.put("hook_diff_exec", methodB);

        List<String> resMixed = AutoRepairEntry.unhookStaleHandles(
                Arrays.asList(keptSamePair, staleDiffExec, brokenInspect, staleOther), activeMap);
        assertEquals(Arrays.asList("hook_diff_exec", "hook_removed"), resMixed);
        assertEquals(Arrays.asList("hook_diff_exec", "hook_removed"), unhookedMixed);
    }

    @Test
    public void shouldAllowHotReload_allowsSameFingerprintWhenPreviousGenerationFailed() {
        // 指纹一致且核心 Hook 完整挂载 -> 跳过热重载以节省匿名 Dex 内存
        assertFalse(RepairPolicy.shouldAllowHotReload(
                "a1b2c3d4e5f60718", "a1b2c3d4e5f60718", true, 11));
        // 指纹一致但核心 Hook 未挂齐或 0 挂载 -> 必须放行同指纹覆盖安装以自愈
        assertTrue(RepairPolicy.shouldAllowHotReload(
                "a1b2c3d4e5f60718", "a1b2c3d4e5f60718", false, 0));
        assertTrue(RepairPolicy.shouldAllowHotReload(
                "a1b2c3d4e5f60718", "a1b2c3d4e5f60718", false, 3));
        assertTrue(RepairPolicy.shouldAllowHotReload(
                "a1b2c3d4e5f60718", "a1b2c3d4e5f60718", true, 0));
        // 指纹变更 -> 始终放行
        assertTrue(RepairPolicy.shouldAllowHotReload(
                "a1b2c3d4e5f60718", "ffffffff00000001", true, 11));
    }

    @Test
    public void postSystemManagerLaunch_neverRunsSynchronouslyWhenRetiredOrHandlerMissing() {
        // 默认测试态 sHandler == null：必须返回 false 放行原跳转，绝不同步触发 startActivity
        assertFalse(AutoRepairEntry.postSystemManagerLaunch());

        AutoRepairEntry.setRetiredForTesting(true);
        assertFalse(AutoRepairEntry.postSystemManagerLaunch());
    }

    @Test
    public void onHotReloaded_zeroMountDoesNotStickInstalledOrPoisonClassLoaderOrClaimSuccess() {
        // 模拟无效候选（JVM 下无法加载 Android services.jar 的 AccessibilityServiceConnection）
        ClassLoader bootLike = new ClassLoader(null) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                throw new ClassNotFoundException(name);
            }
        };
        List<String> unhookedSink = new ArrayList<>();
        XposedInterface.HookHandle oldHandle = new FakeHookHandle(
                AutoRepairEntry.HOOK_ID_BINDER_DIED, null, false, false, unhookedSink);

        AutoRepairEntry entry = new AutoRepairEntry();
        entry.onHotReloaded(new XposedModuleInterface.HotReloadedParam() {
            @Override
            public boolean isSystemServer() {
                return true;
            }

            @Override
            public String getProcessName() {
                return "system_server";
            }

            @Override
            public Bundle getExtras() {
                return null;
            }

            @Override
            public Object getSavedInstanceState() {
                Map<String, Object> saved = new HashMap<>();
                saved.put(AutoRepairEntry.STATE_CLASS_LOADER, bootLike);
                return saved;
            }

            @Override
            public List<XposedInterface.HookHandle> getOldHookHandles() {
                return Collections.singletonList(oldHandle);
            }
        });

        assertFalse("挂载失败后 sInstalled 不得卡死在 true", AutoRepairEntry.isInstalledForTesting());
        assertFalse("挂载失败后核心 Hook 标志应为 false", AutoRepairEntry.isCoreHooksMountedForTesting());
        assertEquals("退休旧代句柄必须全部被卸载",
                Collections.singletonList(AutoRepairEntry.HOOK_ID_BINDER_DIED), unhookedSink);

        // 即使旧代句柄数为 0 且新代挂载数为 0（0/0），也不得误报“模块已热重载生效”
        AutoRepairEntry.resetForTesting();
        entry.onHotReloaded(new XposedModuleInterface.HotReloadedParam() {
            @Override
            public boolean isSystemServer() {
                return true;
            }

            @Override
            public String getProcessName() {
                return "system_server";
            }

            @Override
            public Bundle getExtras() {
                return null;
            }

            @Override
            public Object getSavedInstanceState() {
                return null;
            }

            @Override
            public List<XposedInterface.HookHandle> getOldHookHandles() {
                return Collections.emptyList();
            }
        });
        List<String> events = AutoRepairEntry.getEventLinesForTesting();
        boolean sawFailureWarn = false;
        boolean sawFakeSuccess = false;
        for (String line : events) {
            if (line.contains("action=hot_reload_mount_failed")) {
                sawFailureWarn = true;
            }
            if (line.contains("模块已热重载生效")) {
                sawFakeSuccess = true;
            }
        }
        assertTrue("0/0 挂载失败应记录告警事件", sawFailureWarn);
        assertFalse("0/0 挂载失败严禁误报热重载生效", sawFakeSuccess);
        assertNull("无效加载器绝不可写入 ModuleConfigStore 缓存", ModuleConfigStore.getClassLoader());
    }

    @Test
    public void buildTransportCallHookId_isStableBySignature() throws Exception {
        java.lang.reflect.Method m1 = String.class.getMethod("substring", int.class, int.class);
        String id1 = AccessibilityHideGuard.buildTransportCallHookId(m1);
        String id2 = AccessibilityHideGuard.buildTransportCallHookId(m1);
        assertEquals(id1, id2);
        assertEquals(AccessibilityHideGuard.HOOK_ID_TRANSPORT_CALL_PREFIX + "2_int_int", id1);
    }

    private static final class FakeHookHandle implements XposedInterface.HookHandle {
        private final String id;
        private final java.lang.reflect.Executable executable;
        private final boolean throwOnInspect;
        private final boolean throwOnUnhook;
        private final List<String> unhookedSink;

        FakeHookHandle(String id, boolean throwOnUnhook, List<String> unhookedSink) {
            this(id, null, false, throwOnUnhook, unhookedSink);
        }

        FakeHookHandle(String id, java.lang.reflect.Executable executable,
                boolean throwOnInspect, boolean throwOnUnhook, List<String> unhookedSink) {
            this.id = id;
            this.executable = executable;
            this.throwOnInspect = throwOnInspect;
            this.throwOnUnhook = throwOnUnhook;
            this.unhookedSink = unhookedSink;
        }

        @Override
        public java.lang.reflect.Executable getExecutable() {
            if (throwOnInspect) {
                throw new IllegalStateException("mock inspect error");
            }
            return executable;
        }

        @Override
        public void unhook() {
            if (throwOnUnhook) {
                throw new IllegalStateException("mock unhook error");
            }
            unhookedSink.add(String.valueOf(id));
        }

        @Override
        public String getId() {
            if (throwOnInspect) {
                throw new IllegalStateException("mock getId error");
            }
            return id;
        }

        @Override
        public XposedInterface.HookHandle replaceHook(XposedInterface.Hooker hooker) {
            return this;
        }
    }
}
