package com.accessibilitymanager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class InstalledAppCacheTest {

    private static InstalledAppCache.Entry entry(String pkg, boolean isSystem,
                                                 boolean isUpdatedSystem, boolean hasLauncher) {
        return new InstalledAppCache.Entry(pkg, pkg, pkg, isSystem, isUpdatedSystem, hasLauncher);
    }

    @Test
    public void cacheStore_returnsSnapshotWithinTtlAndExpiresAfterTtl() {
        InstalledAppCache.CacheStore store = new InstalledAppCache.CacheStore(60_000L);
        assertNull(store.getIfValid(1_000L));

        long gen = store.captureGeneration();
        List<InstalledAppCache.Entry> items = Collections.singletonList(
                entry("com.example.bank", false, false, true));
        assertTrue(store.putIfCurrent(gen, items, 1_000L));

        List<InstalledAppCache.Entry> hit = store.getIfValid(60_999L);
        assertNotNull(hit);
        assertEquals(1, hit.size());
        assertEquals("com.example.bank", hit.get(0).packageName);

        // 达到 TTL 边界立即过期并清空内部引用
        assertNull(store.getIfValid(61_000L));
        assertTrue(store.isEmpty());
    }

    @Test
    public void cacheStore_clearInvalidatesAndBlocksStaleInFlightWriteBack() {
        InstalledAppCache.CacheStore store = new InstalledAppCache.CacheStore(60_000L);

        // 模拟前台发起后台扫描，先记录代数
        long inFlightGen = store.captureGeneration();
        // 扫描进行中，用户切到后台触发 clear()
        store.clear();

        // 迟到的扫描结果不允许重新回填缓存，避免常驻后台进程残留内存
        boolean stored = store.putIfCurrent(
                inFlightGen,
                Collections.singletonList(entry("com.example.app", false, false, true)),
                5_000L);
        assertFalse(stored);
        assertTrue(store.isEmpty());
        assertNull(store.getIfValid(5_000L));

        // 再次回到前台发起新一轮扫描可以正常缓存
        long nextGen = store.captureGeneration();
        assertTrue(store.putIfCurrent(
                nextGen,
                Collections.singletonList(entry("com.example.app2", false, false, true)),
                10_000L));
        assertNotNull(store.getIfValid(10_000L));
    }

    @Test
    public void cacheStore_clockRollbackInvalidatesCacheDefensively() {
        InstalledAppCache.CacheStore store = new InstalledAppCache.CacheStore(60_000L);
        long gen = store.captureGeneration();
        assertTrue(store.putIfCurrent(
                gen,
                Collections.singletonList(entry("com.example.a", false, false, true)),
                10_000L));

        assertNull(store.getIfValid(9_000L));
        assertTrue(store.isEmpty());
    }

    @Test
    public void pickerSystemAndEligibilityRules_matchBothDialogs() {
        InstalledAppCache.Entry userApp = entry("com.user.app", false, false, true);
        InstalledAppCache.Entry updatedSysApp = entry("com.sys.updated", true, true, true);
        InstalledAppCache.Entry pureSysWithLauncher = entry("com.sys.settings", true, false, true);
        InstalledAppCache.Entry pureSysHidden = entry("com.sys.daemon", true, false, false);

        // 防检测选择器：FLAG_SYSTEM 即视为系统应用
        assertFalse(InstalledAppCache.isSystemForHidePicker(userApp));
        assertTrue(InstalledAppCache.isSystemForHidePicker(updatedSysApp));
        assertTrue(InstalledAppCache.isSystemForHidePicker(pureSysWithLauncher));
        assertTrue(InstalledAppCache.isSystemForHidePicker(pureSysHidden));

        // 自动关闭选择器：updated system 不视为系统应用；无桌面入口的纯系统组件默认不进候选池，但已选中必须保留
        assertFalse(InstalledAppCache.isSystemForWhitelistPicker(userApp));
        assertFalse(InstalledAppCache.isSystemForWhitelistPicker(updatedSysApp));
        assertTrue(InstalledAppCache.isSystemForWhitelistPicker(pureSysWithLauncher));
        assertTrue(InstalledAppCache.isSystemForWhitelistPicker(pureSysHidden));

        Set<String> emptySelected = Collections.emptySet();
        assertTrue(InstalledAppCache.isEligibleForWhitelistPicker(userApp, emptySelected));
        assertTrue(InstalledAppCache.isEligibleForWhitelistPicker(updatedSysApp, emptySelected));
        assertTrue(InstalledAppCache.isEligibleForWhitelistPicker(pureSysWithLauncher, emptySelected));
        assertFalse(InstalledAppCache.isEligibleForWhitelistPicker(pureSysHidden, emptySelected));

        Set<String> selectedHidden = new HashSet<>(Arrays.asList("com.sys.daemon"));
        assertTrue(InstalledAppCache.isEligibleForWhitelistPicker(pureSysHidden, selectedHidden));
    }
}
