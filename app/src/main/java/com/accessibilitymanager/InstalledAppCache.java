package com.accessibilitymanager;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 前台期共享的轻量级已安装应用列表缓存，供「选择防检测目标应用」与「选择自动关闭无障碍的应用」复用。
 *
 * <p>内存与生命周期边界说明：
 * 1. 本缓存刻意只保存纯文本/布尔元数据（包名、名称、拼音、系统标志、是否有桌面入口），
 *    不持有 {@link ApplicationInfo}、{@link android.graphics.drawable.Drawable} 或任何 Context/Activity 引用，
 *    避免图标 Bitmap 或重型系统对象在内存中驻留。
 * 2. 本应用包含常驻后台的 {@link daemonService}，若进程级缓存不主动释放，会在后台长期占内存增加被系统 LMK/OEM 查杀风险。
 *    因此 {@link App} 在所有页面退到后台（{@code startedActivityCount == 0}）、{@code onTrimMemory(TRIM_MEMORY_UI_HIDDEN)}
 *    以及 {@code onLowMemory()} 时均会调用 {@link #clear()} 立即释放缓存。
 * 3. 为应对“加载线程仍在扫描时用户切回后台触发 {@link #clear()}”的竞态，以及“用户在分屏/小窗下装卸应用未触发退后台”的陈旧场景，
 *    内部通过单调递增 {@code generation} 阻止过期加载结果回填缓存，并设置 {@link #CACHE_TTL_MS}（5 分钟）作为兜底过期窗口。
 */
public final class InstalledAppCache {

    /**
     * 缓存兜底有效时长（5 分钟）。
     * 正常切换去应用商店安装/卸载应用时，离开本应用即会触发退后台自动清空；
     * 该 TTL 仅用于兜底分屏/小窗或长期停留在设置页期间发生的包变更，避免列表长时间陈旧。
     */
    static final long CACHE_TTL_MS = 5L * 60L * 1000L;

    public static final class Entry {
        public final String packageName;
        public final String label;
        public final String pinyin;
        /** 对应 ApplicationInfo.FLAG_SYSTEM（包含系统更新后的系统应用），供防检测选择器区分系统应用。 */
        public final boolean isSystem;
        /** 对应 ApplicationInfo.FLAG_UPDATED_SYSTEM_APP，供自动关闭选择器与原逻辑保持一致。 */
        public final boolean isUpdatedSystem;
        /** 是否存在 ACTION_MAIN + CATEGORY_LAUNCHER 入口，避免循环调用 N 次 getLaunchIntentForPackage。 */
        public final boolean hasLauncher;

        public Entry(String packageName, String label, String pinyin,
                     boolean isSystem, boolean isUpdatedSystem, boolean hasLauncher) {
            this.packageName = packageName;
            this.label = label;
            this.pinyin = pinyin;
            this.isSystem = isSystem;
            this.isUpdatedSystem = isUpdatedSystem;
            this.hasLauncher = hasLauncher;
        }
    }

    public interface Callback {
        void onLoaded(List<Entry> entries);
    }

    /**
     * 纯 Java、无 Android 依赖的缓存状态机容器，便于单元测试完整验证命中、TTL 过期、清空与并发防回填。
     */
    static final class CacheStore {
        private final long ttlMs;
        private List<Entry> cachedEntries;
        private long cachedAtMs;
        private long generation;

        CacheStore(long ttlMs) {
            this.ttlMs = ttlMs;
        }

        synchronized List<Entry> getIfValid(long nowMs) {
            if (cachedEntries == null) {
                return null;
            }
            // 使用单调时钟差值判断；同时防御时钟异常倒退导致永不过期。
            long ageMs = nowMs - cachedAtMs;
            if (ageMs < 0L || ageMs >= ttlMs) {
                cachedEntries = null;
                cachedAtMs = 0L;
                return null;
            }
            return cachedEntries;
        }

        synchronized long captureGeneration() {
            return generation;
        }

        /**
         * 仅在代数未变化时写入缓存。
         * 若后台扫描期间外部触发了 {@link #clear()}（例如用户按 Home 退到后台），
         * generation 已递增，此处会拒绝写入，防止迟到的后台扫描把已释放的缓存重新回填进常驻进程内存。
         */
        synchronized boolean putIfCurrent(long expectedGeneration, List<Entry> entries, long nowMs) {
            if (expectedGeneration != generation || entries == null) {
                return false;
            }
            cachedEntries = Collections.unmodifiableList(new ArrayList<>(entries));
            cachedAtMs = nowMs;
            return true;
        }

        synchronized void clear() {
            generation++;
            cachedEntries = null;
            cachedAtMs = 0L;
        }

        synchronized boolean isEmpty() {
            return cachedEntries == null;
        }
    }

    private static final Object LOAD_LOCK = new Object();
    private static final CacheStore STORE = new CacheStore(CACHE_TTL_MS);
    private static boolean sLoading = false;
    private static final List<Callback> sWaiters = new ArrayList<>();

    private InstalledAppCache() {
    }

    /**
     * 在主线程同步尝试获取有效缓存快照；命中时调用方可跳过转圈直接渲染列表。
     */
    public static List<Entry> getCachedSnapshot() {
        return STORE.getIfValid(SystemClock.elapsedRealtime());
    }

    /**
     * 异步加载全机已安装应用列表并写入缓存。
     * 若已有后台扫描在途，则复用同一次扫描并在完成后统一通知所有等待回调，避免重复全机 Binder 查询。
     */
    public static void loadAsync(Context context, Callback callback) {
        if (context == null || callback == null) {
            return;
        }
        List<Entry> snapshot = getCachedSnapshot();
        if (snapshot != null) {
            callback.onLoaded(snapshot);
            return;
        }

        final Context appContext = context.getApplicationContext();
        final long loadGeneration;
        synchronized (LOAD_LOCK) {
            // 拿锁后二次检查，避免刚完成加载又多起一次线程
            List<Entry> secondCheck = getCachedSnapshot();
            if (secondCheck != null) {
                callback.onLoaded(secondCheck);
                return;
            }
            sWaiters.add(callback);
            if (sLoading) {
                return;
            }
            sLoading = true;
            loadGeneration = STORE.captureGeneration();
        }

        new Thread(() -> {
            List<Entry> loaded = scanInstalledApps(appContext);
            List<Entry> delivered = Collections.unmodifiableList(loaded);
            List<Callback> callbacks;
            synchronized (LOAD_LOCK) {
                // 仅当扫描期间未发生 clear()（例如未退到后台）才写入全局缓存，杜绝退后台后内存回填
                STORE.putIfCurrent(loadGeneration, delivered, SystemClock.elapsedRealtime());
                callbacks = new ArrayList<>(sWaiters);
                sWaiters.clear();
                sLoading = false;
            }
            for (Callback cb : callbacks) {
                try {
                    cb.onLoaded(delivered);
                } catch (Throwable ignored) {
                }
            }
        }, "installed-app-cache-loader").start();
    }

    /**
     * 立即释放应用列表缓存并递增代数，阻止在途扫描完成后回填缓存。
     */
    public static void clear() {
        STORE.clear();
    }

    /** 防检测目标应用选择器的系统应用判定（与既有行为完全一致）。 */
    static boolean isSystemForHidePicker(Entry entry) {
        return entry != null && entry.isSystem;
    }

    /** 自动关闭无障碍应用选择器的系统应用判定（排除已更新为普通应用形态的系统应用）。 */
    static boolean isSystemForWhitelistPicker(Entry entry) {
        return entry != null && entry.isSystem && !entry.isUpdatedSystem;
    }

    /**
     * 自动关闭无障碍应用选择器的候选池过滤：
     * 隐藏无桌面入口的纯系统组件（减少干扰项），但若用户此前已选中该包则必须保留以便查看和取消勾选。
     */
    static boolean isEligibleForWhitelistPicker(Entry entry, Set<String> selectedPkgs) {
        if (entry == null || entry.packageName == null) {
            return false;
        }
        if (!isSystemForWhitelistPicker(entry)) {
            return true;
        }
        if (entry.hasLauncher) {
            return true;
        }
        return selectedPkgs != null && selectedPkgs.contains(entry.packageName);
    }

    private static List<Entry> scanInstalledApps(Context appContext) {
        List<Entry> loaded = new ArrayList<>();
        try {
            PackageManager pm = appContext.getPackageManager();
            String selfPkg = appContext.getPackageName();

            // 一次性查询全机带桌面启动入口的包名（单次 IPC），替代循环内逐包调用 getLaunchIntentForPackage
            Set<String> launcherPkgs = new HashSet<>();
            try {
                Intent launcherIntent = new Intent(Intent.ACTION_MAIN);
                launcherIntent.addCategory(Intent.CATEGORY_LAUNCHER);
                List<ResolveInfo> resolved = pm.queryIntentActivities(launcherIntent, 0);
                if (resolved != null) {
                    for (ResolveInfo ri : resolved) {
                        if (ri != null && ri.activityInfo != null && ri.activityInfo.packageName != null) {
                            launcherPkgs.add(ri.activityInfo.packageName);
                        }
                    }
                }
            } catch (Throwable ignored) {
            }

            List<ApplicationInfo> apps = pm.getInstalledApplications(0);
            if (apps == null) {
                return loaded;
            }
            for (ApplicationInfo info : apps) {
                if (info == null || info.packageName == null || selfPkg.equals(info.packageName)) {
                    continue;
                }
                boolean isSys = (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                boolean isUpdatedSys = (info.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
                String label = info.packageName;
                try {
                    CharSequence cs = pm.getApplicationLabel(info);
                    if (cs != null && cs.length() > 0) {
                        label = cs.toString();
                    }
                } catch (Throwable ignored) {
                }
                String pinyin = PinyinUtils.getPinyin(label);
                if (pinyin == null) {
                    pinyin = "";
                }
                loaded.add(new Entry(
                        info.packageName,
                        label,
                        pinyin,
                        isSys,
                        isUpdatedSys,
                        launcherPkgs.contains(info.packageName)
                ));
            }
        } catch (Throwable ignored) {
        }
        return loaded;
    }
}
