package com.accessibilitymanager.probe;

import android.content.ComponentName;
import android.os.Handler;
import android.os.SystemClock;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AMS 无障碍连接探测、去重 UserState 扫描、反射缓存与重复连接延迟去重。
 */
final class AmsInspector {

    static final String STATE_CONNECTIONS = "connections";

    /** 单次绑定查询结果，替代全局副作用标志 sBoundCheckAvailable。 */
    static final class BoundLookupResult {
        final Object connection;
        final boolean checkAvailable;

        BoundLookupResult(Object connection, boolean checkAvailable) {
            this.connection = connection;
            this.checkAvailable = checkAvailable;
        }
    }

    /** 单个 UserState 及其伴随连接锁、采样连接类。 */
    static final class UserStateEntry {
        final Object userState;
        final Object lock;
        final Class<?> sampleConnectionClass;

        UserStateEntry(Object userState, Object lock, Class<?> sampleConnectionClass) {
            this.userState = userState;
            this.lock = lock;
            this.sampleConnectionClass = sampleConnectionClass;
        }
    }

    /** 一个待动用的被观察 UserState 弱引用记录（来自 bindLocked/unbindLocked 钩子）。 */
    private static final class ObservedUserState {
        final WeakReference<Object> userStateRef;
        final WeakReference<Object> lockRef;
        final Class<?> sampleConnectionClass;

        ObservedUserState(Object userState, Object lock, Class<?> sampleConnectionClass) {
            this.userStateRef = new WeakReference<>(userState);
            this.lockRef = lock == null ? null : new WeakReference<>(lock);
            this.sampleConnectionClass = sampleConnectionClass;
        }
    }

    /**
     * 批处理共享 AMS 快照：对每个去重后的 UserState 仅加锁 1 次，一次性拷贝
     * mBoundServices、mComponentNameToServiceMap 与 mBindingServices。
     */
    static final class AmsSnapshot {
        private final List<UserStateSnapshot> userStates;

        private AmsSnapshot(List<UserStateSnapshot> userStates) {
            this.userStates = userStates;
        }

        boolean isEmpty() {
            return userStates.isEmpty();
        }

        BoundLookupResult lookupBound(ComponentName target) {
            if (target == null) {
                return new BoundLookupResult(null, false);
            }
            if (userStates.isEmpty()) {
                return lookupLocalFallback(target);
            }
            boolean checkAvailable = false;
            for (UserStateSnapshot us : userStates) {
                boolean matchedItem = false;
                for (Object item : us.boundServices) {
                    if (item == null) {
                        continue;
                    }
                    ComponentName name = getComponentName(item);
                    if (target.equals(name)) {
                        matchedItem = true;
                        ConnectionBindProbe.Result probe = probeConnection(item);
                        if (probe.isAvailable()) {
                            checkAvailable = true;
                        }
                        if (probe.isBound()) {
                            return new BoundLookupResult(item, true);
                        }
                    }
                }
                Object mappedItem = us.componentToService.get(target);
                if (mappedItem != null) {
                    matchedItem = true;
                    ConnectionBindProbe.Result probe = probeConnection(mappedItem);
                    if (probe.isAvailable()) {
                        checkAvailable = true;
                    }
                    if (probe.isBound()) {
                        return new BoundLookupResult(mappedItem, true);
                    }
                }
                if (!matchedItem && us.listsReadable && us.sampleConnectionClass != null
                        && ConnectionBindProbe.isClassSupported(us.sampleConnectionClass)) {
                    checkAvailable = true;
                }
            }
            return new BoundLookupResult(null, checkAvailable);
        }

        boolean isServiceBinding(ComponentName target) {
            if (target == null) {
                return false;
            }
            for (UserStateSnapshot us : userStates) {
                if (us.bindingServices.contains(target)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * 判断同一 {@code UserState.mBoundServices} 中是否存在同一组件的重复连接（按对象身份去重 >= 2）。
         */
        boolean hasDuplicateBound(ComponentName target) {
            if (target == null) {
                return false;
            }
            for (UserStateSnapshot us : userStates) {
                List<Object> seen = null;
                for (Object item : us.boundServices) {
                    if (item == null) {
                        continue;
                    }
                    ComponentName name = getComponentName(item);
                    if (target.equals(name)) {
                        if (seen == null) {
                            seen = new ArrayList<>(2);
                        }
                        if (!containsIdentity(seen, item)) {
                            seen.add(item);
                            if (seen.size() >= 2) {
                                return true;
                            }
                        }
                    }
                }
            }
            return false;
        }
    }

    private static final class UserStateSnapshot {
        final List<Object> boundServices;
        final Map<Object, Object> componentToService;
        final List<Object> bindingServices;
        final boolean listsReadable;
        final Class<?> sampleConnectionClass;

        UserStateSnapshot(List<Object> boundServices, Map<Object, Object> componentToService,
                List<Object> bindingServices, boolean listsReadable,
                Class<?> sampleConnectionClass) {
            this.boundServices = boundServices;
            this.componentToService = componentToService;
            this.bindingServices = bindingServices;
            this.listsReadable = listsReadable;
            this.sampleConnectionClass = sampleConnectionClass;
        }
    }

    /**
     * 一条基于 AMS 真值的待清扫任务：定时核对 {@code UserState.mBoundServices}、
     * {@code mComponentNameToServiceMap} 与已知残留连接，保留唯一主连接并解除全部多余连接。
     */
    private static final class ConnectionSweepTask {
        final ComponentName component;
        final String key;
        String reason;
        int attempts;
        Runnable runnable;

        ConnectionSweepTask(ComponentName component, String reason) {
            this.component = component;
            this.key = component.flattenToString();
            this.reason = reason;
        }
    }

    private static final int MAX_OBSERVED_USER_STATES = 16;
    private static final int MAX_KNOWN_CONNECTIONS_PER_COMPONENT = 8;
    private static final Object sObservedUserStatesLock = new Object();
    private static final List<ObservedUserState> sObservedUserStates = new ArrayList<>();
    /**
     * 已执行过 unbindLocked 的连接对象登记表（叶子锁，严禁嵌套其他锁或访问 Settings）。
     *
     * <p>1. 解决场景：AMS {@code unbindLocked} 钩子与模块清扫线程分别运行在 system_server 主线程与
     *    {@code A11yAutoRepair} 线程，记录已解绑连接可避免对同一对象重复调用 {@code unbindLocked}
     *    引发 {@code Service not registered}。
     * <p>2. 兜底策略：使用 {@link WeakHashMap} 随连接对象 GC 自动释放，绝不泄漏系统连接对象。
     */
    private static final Object sUnboundConnectionsLock = new Object();
    private static final WeakHashMap<Object, Boolean> sUnboundConnections = new WeakHashMap<>();

    /** 记录最近一次对主连接重调 initializeService() 的对象引用与时间，用于 3s 防重入冷却。 */
    private static final class ReinitRecord {
        final WeakReference<Object> keeperRef;
        final long at;

        ReinitRecord(WeakReference<Object> keeperRef, long at) {
            this.keeperRef = keeperRef;
            this.at = at;
        }
    }

    // 以下集合仅在 sHandler 线程读写
    private static final Map<String, Object> sConnections = new HashMap<>();
    private static final Map<String, List<WeakReference<Object>>> sKnownConnectionsByComponent = new HashMap<>();
    private static final Map<String, ConnectionSweepTask> sPendingConnectionDedupe = new HashMap<>();
    private static final Map<String, Runnable> sPendingKeeperReinit = new HashMap<>();
    private static final Map<String, ReinitRecord> sLastKeeperReinit = new HashMap<>();
    private static boolean sBoundCheckErrorLogged;
    private static volatile String sLastBindProbeStrategy;
    private static volatile String sLastBindProbeSchema;
    private static volatile boolean sBindProbeLogged;
    private static volatile Handler sHandler;

    // 反射缓存（ConcurrentHashMap 支持 AMS 线程与 sHandler 线程并发读写）
    private static final Map<String, Field> sFieldCache = new ConcurrentHashMap<>();
    private static final Map<String, Method> sMethodCache = new ConcurrentHashMap<>();

    private AmsInspector() {
    }

    static void attachHandler(Handler handler) {
        sHandler = handler;
    }

    static Object getKnownConnection(String key) {
        return sConnections.get(key);
    }

    static void putKnownConnection(String key, Object connection) {
        if (key != null && connection != null) {
            sConnections.put(key, connection);
            recordObservedConnection(key, connection);
        }
    }

    /** 标记连接正在重新绑定（从已解绑黑名单移出），供 bindLocked 钩子调用。 */
    static void markConnectionBinding(Object connection) {
        if (connection == null) {
            return;
        }
        synchronized (sUnboundConnectionsLock) {
            sUnboundConnections.remove(connection);
        }
    }

    /** 标记连接已完成或触发过 unbindLocked，防止重复解绑同一连接对象。 */
    static void markConnectionUnbound(Object connection) {
        if (connection == null) {
            return;
        }
        synchronized (sUnboundConnectionsLock) {
            sUnboundConnections.put(connection, Boolean.TRUE);
        }
    }

    static boolean isConnectionMarkedUnbound(Object connection) {
        if (connection == null) {
            return false;
        }
        synchronized (sUnboundConnectionsLock) {
            return Boolean.TRUE.equals(sUnboundConnections.get(connection));
        }
    }

    /**
     * 登记同一组件最近出现过的连接对象弱引用（仅在 sHandler 线程读写）。
     *
     * <p>1. 解决的真实场景与 OEM 行为：Android 在服务 {@code binderDied} 时仅将其从
     *    {@code mBoundServices} 摘除，并不调用 {@code Context.unbindService()}，因此僵尸连接会脱离
     *    {@code mBoundServices} 但仍残留在 AMS {@code ConnectionRecord} 中；同时单槽位 {@code sConnections}
     *    在 3 次连续重连时会覆盖丢失第 1 条连接。
     * <p>2. 前置假设与判断边界：清理已 GC 或已标记 unbound 的条目后按对象身份（{@code ==}）去重追加，
     *    每组件上限 {@link #MAX_KNOWN_CONNECTIONS_PER_COMPONENT}（8）条，超出时淘汰最旧条目。
     * <p>3. 兜底补偿策略：强引用绝不长期持有连接对象，待清扫时还会按 {@code UserState} 身份二次校验隔离。
     */
    static void recordObservedConnection(String key, Object connection) {
        if (key == null || key.isEmpty() || connection == null) {
            return;
        }
        List<WeakReference<Object>> list = sKnownConnectionsByComponent.get(key);
        if (list == null) {
            list = new ArrayList<>(4);
            sKnownConnectionsByComponent.put(key, list);
        }
        boolean found = false;
        Iterator<WeakReference<Object>> it = list.iterator();
        while (it.hasNext()) {
            Object item = it.next().get();
            if (item == null || (item != connection && isConnectionMarkedUnbound(item))) {
                it.remove();
                continue;
            }
            if (item == connection) {
                found = true;
            }
        }
        if (!found) {
            list.add(new WeakReference<>(connection));
            while (list.size() > MAX_KNOWN_CONNECTIONS_PER_COMPONENT) {
                list.remove(0);
            }
        }
    }

    /** 判断同一组件是否观测到至少 2 个尚未标记解绑的活跃/僵尸连接对象。 */
    static boolean hasMultipleKnownActiveConnections(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        List<WeakReference<Object>> list = sKnownConnectionsByComponent.get(key);
        if (list == null || list.isEmpty()) {
            return false;
        }
        int active = 0;
        Iterator<WeakReference<Object>> it = list.iterator();
        while (it.hasNext()) {
            Object item = it.next().get();
            if (item == null || isConnectionMarkedUnbound(item)) {
                it.remove();
                continue;
            }
            active++;
        }
        if (list.isEmpty()) {
            sKnownConnectionsByComponent.remove(key);
        }
        return active >= 2;
    }

    private static List<Object> collectStaleCandidatesForUserState(String key, Object targetUserState) {
        List<Object> result = new ArrayList<>();
        if (key == null || key.isEmpty() || targetUserState == null) {
            return result;
        }
        List<WeakReference<Object>> list = sKnownConnectionsByComponent.get(key);
        if (list == null || list.isEmpty()) {
            return result;
        }
        Iterator<WeakReference<Object>> it = list.iterator();
        while (it.hasNext()) {
            Object item = it.next().get();
            if (item == null || isConnectionMarkedUnbound(item)) {
                it.remove();
                continue;
            }
            if (getUserState(item) == targetUserState && !containsIdentity(result, item)) {
                result.add(item);
            }
        }
        if (list.isEmpty()) {
            sKnownConnectionsByComponent.remove(key);
        }
        return result;
    }

    private static void removeKnownObservedConnection(String key, Object connection) {
        if (key == null || connection == null) {
            return;
        }
        List<WeakReference<Object>> list = sKnownConnectionsByComponent.get(key);
        if (list == null) {
            return;
        }
        Iterator<WeakReference<Object>> it = list.iterator();
        while (it.hasNext()) {
            Object item = it.next().get();
            if (item == null || item == connection) {
                it.remove();
            }
        }
        if (list.isEmpty()) {
            sKnownConnectionsByComponent.remove(key);
        }
    }

    /** 实时采样 AMS 快照检测目标组件是否存在 {@code mBoundServices} 多连接重复。 */
    static boolean hasDuplicateBoundLive(ComponentName target) {
        if (target == null) {
            return false;
        }
        return captureAmsSnapshot().hasDuplicateBound(target);
    }

    static int connectionCount() {
        return sConnections.size();
    }

    static String getLastBindProbeStrategy() {
        return sLastBindProbeStrategy;
    }

    static String getLastBindProbeSchema() {
        return sLastBindProbeSchema;
    }

    static void ensureBindProbeSampled() {
        if (sLastBindProbeStrategy == null && !sConnections.isEmpty()) {
            for (Object conn : sConnections.values()) {
                if (conn != null) {
                    probeConnection(conn);
                    break;
                }
            }
        }
    }

    static String connId(Object connection) {
        return connection == null
                ? "null"
                : ("@" + Integer.toHexString(System.identityHashCode(connection)));
    }

    /**
     * 在 bindLocked/unbindLocked 钩子或事件路径中被动登记 UserState 弱引用，
     * 补齐冷启动尚未收到 initializeService 时的检测盲区。
     *
     * <p>1. 解决场景：纯缓存读且不触发 Settings IPC，可在 AMS 持锁钩子线程安全执行；
     *    若服务冷启动仅经历过 bindLocked 尚未 initializeService，sConnections 为空，
     *    登记 UserState 后即可正常读取 mBoundServices / mBindingServices。
     * <p>2. 前置条件与边界：按对象身份（==）去重，列表上限 16 条；弱引用回收后自动清理。
     */
    static void recordUserStatePassive(Object connection) {
        if (connection == null) {
            return;
        }
        Object userState = getUserState(connection);
        if (userState == null) {
            return;
        }
        Object lock = getFieldValue(connection, "mLock");
        synchronized (sObservedUserStatesLock) {
            Iterator<ObservedUserState> it = sObservedUserStates.iterator();
            while (it.hasNext()) {
                ObservedUserState entry = it.next();
                Object existingUs = entry.userStateRef.get();
                if (existingUs == null) {
                    it.remove();
                    continue;
                }
                if (existingUs == userState) {
                    return;
                }
            }
            if (sObservedUserStates.size() < MAX_OBSERVED_USER_STATES) {
                sObservedUserStates.add(new ObservedUserState(userState, lock, connection.getClass()));
            }
        }
    }

    /**
     * 按对象身份（==）收集并去重所有可见的 UserState（纯集合操作，供单测验证去重效果）。
     *
     * <p>真实场景：User 0 下启用 8 个无障碍服务时，8 个连接指向同一个 AccessibilityUserState；
     * 不去重会导致每次状态检查重复锁 8 次 AMS mLock、拷贝 8 次 mBoundServices。
     */
    static List<Object> collectUniqueUserStates(Collection<?> connections,
            Collection<WeakReference<Object>> extraUserStates) {
        List<Object> unique = new ArrayList<>();
        if (connections != null) {
            for (Object conn : connections) {
                Object us = getUserState(conn);
                if (us != null && !containsIdentity(unique, us)) {
                    unique.add(us);
                }
            }
        }
        if (extraUserStates != null) {
            for (WeakReference<Object> ref : extraUserStates) {
                if (ref == null) {
                    continue;
                }
                Object us = ref.get();
                if (us != null && !containsIdentity(unique, us)) {
                    unique.add(us);
                }
            }
        }
        return unique;
    }

    private static List<UserStateEntry> collectUniqueUserStateEntries() {
        List<UserStateEntry> result = new ArrayList<>();
        List<Object> seen = new ArrayList<>();
        for (Object conn : sConnections.values()) {
            Object us = getUserState(conn);
            if (us != null && !containsIdentity(seen, us)) {
                seen.add(us);
                result.add(new UserStateEntry(us, getFieldValue(conn, "mLock"), conn.getClass()));
            }
        }
        synchronized (sObservedUserStatesLock) {
            Iterator<ObservedUserState> it = sObservedUserStates.iterator();
            while (it.hasNext()) {
                ObservedUserState entry = it.next();
                Object us = entry.userStateRef.get();
                if (us == null) {
                    it.remove();
                    continue;
                }
                if (!containsIdentity(seen, us)) {
                    seen.add(us);
                    Object lock = entry.lockRef != null ? entry.lockRef.get() : null;
                    result.add(new UserStateEntry(us, lock, entry.sampleConnectionClass));
                }
            }
        }
        return result;
    }

    private static boolean containsIdentity(List<Object> list, Object target) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == target) {
                return true;
            }
        }
        return false;
    }

    /** 采集一份批处理共享的 AMS 状态快照：每个去重后的 UserState 只加锁 1 次。 */
    static AmsSnapshot captureAmsSnapshot() {
        List<UserStateEntry> entries = collectUniqueUserStateEntries();
        List<UserStateSnapshot> snapshots = new ArrayList<>(entries.size());
        for (UserStateEntry entry : entries) {
            try {
                snapshots.add(readUserStateSnapshot(entry));
            } catch (Throwable t) {
                if (!sBoundCheckErrorLogged) {
                    sBoundCheckErrorLogged = true;
                    EventLogBuffer.event("失败", "绑定状态读取失败: " + t);
                }
            }
        }
        return new AmsSnapshot(snapshots);
    }

    private static UserStateSnapshot readUserStateSnapshot(UserStateEntry entry) {
        final List<Object> boundSnapshot = new ArrayList<>();
        final Map<Object, Object> mapSnapshot = new HashMap<>();
        final List<Object> bindingSnapshot = new ArrayList<>();
        final boolean[] flags = new boolean[2]; // [0]=sawBoundServices, [1]=sawMap
        Runnable reader = () -> {
            Object boundServices = getFieldValue(entry.userState, "mBoundServices");
            if (boundServices instanceof Iterable) {
                flags[0] = true;
                for (Object item : (Iterable<?>) boundServices) {
                    boundSnapshot.add(item);
                }
            }
            Object map = getFieldValue(entry.userState, "mComponentNameToServiceMap");
            if (map instanceof Map) {
                flags[1] = true;
                for (Map.Entry<?, ?> kv : ((Map<?, ?>) map).entrySet()) {
                    if (kv.getKey() != null && kv.getValue() != null) {
                        mapSnapshot.put(kv.getKey(), kv.getValue());
                    }
                }
            }
            Object bindingServices = getFieldValue(entry.userState, "mBindingServices");
            if (bindingServices instanceof Iterable) {
                for (Object item : (Iterable<?>) bindingServices) {
                    if (item != null) {
                        bindingSnapshot.add(item);
                    }
                }
            }
        };
        if (entry.lock != null) {
            synchronized (entry.lock) {
                reader.run();
            }
        } else {
            reader.run();
        }
        return new UserStateSnapshot(boundSnapshot, mapSnapshot, bindingSnapshot,
                flags[0] || flags[1], entry.sampleConnectionClass);
    }

    @FunctionalInterface
    interface ComponentKeyReader {
        Object readComponent(Object connection);
    }

    /**
     * 按 AMS 真值优先查询指定组件的当前已绑定连接。
     *
     * <p>1. 解决场景：旧实现优先返回本地缓存 sConnections.get(key)，一旦连接已被 AMS 摘除
     *    但本地对象仍残留接口引用，会误判为“已绑定”而漏修；现在优先扫描去重后的 AMS UserState。
     * <p>2. 兜底策略：仅在没有任何可读 UserState（如纯单测或极早期无 UserState）时退回查本地缓存。
     */
    static BoundLookupResult lookupBoundConnection(ComponentName target) {
        if (target == null) {
            return new BoundLookupResult(null, false);
        }
        List<UserStateEntry> entries = collectUniqueUserStateEntries();
        Object localFallback = sConnections.get(target.flattenToString());
        return lookupBoundInEntries(target, localFallback, entries, AmsInspector::getComponentName);
    }

    static BoundLookupResult lookupBoundInEntries(Object target, Object localFallback,
            List<UserStateEntry> entries, ComponentKeyReader keyReader) {
        if (target == null) {
            return new BoundLookupResult(null, false);
        }
        if (entries == null || entries.isEmpty()) {
            return lookupLocalFallbackConnection(localFallback);
        }
        boolean checkAvailable = false;
        for (UserStateEntry entry : entries) {
            if (entry == null || entry.userState == null) {
                continue;
            }
            try {
                List<Object> boundSnapshot = null;
                Object mappedItem = null;
                boolean sawBoundServices = false;
                boolean sawMap = false;

                if (entry.lock != null) {
                    synchronized (entry.lock) {
                        Object boundServices = getFieldValue(entry.userState, "mBoundServices");
                        if (boundServices instanceof Iterable) {
                            sawBoundServices = true;
                            boundSnapshot = new ArrayList<>();
                            for (Object item : (Iterable<?>) boundServices) {
                                boundSnapshot.add(item);
                            }
                        }
                        Object map = getFieldValue(entry.userState, "mComponentNameToServiceMap");
                        if (map instanceof Map) {
                            sawMap = true;
                            mappedItem = ((Map<?, ?>) map).get(target);
                        }
                    }
                } else {
                    Object boundServices = getFieldValue(entry.userState, "mBoundServices");
                    if (boundServices instanceof Iterable) {
                        sawBoundServices = true;
                        boundSnapshot = new ArrayList<>();
                        for (Object item : (Iterable<?>) boundServices) {
                            boundSnapshot.add(item);
                        }
                    }
                    Object map = getFieldValue(entry.userState, "mComponentNameToServiceMap");
                    if (map instanceof Map) {
                        sawMap = true;
                        mappedItem = ((Map<?, ?>) map).get(target);
                    }
                }

                boolean matchedItem = false;
                if (boundSnapshot != null) {
                    for (Object item : boundSnapshot) {
                        if (item == null) {
                            continue;
                        }
                        Object name = keyReader != null ? keyReader.readComponent(item) : null;
                        if (target.equals(name)) {
                            matchedItem = true;
                            ConnectionBindProbe.Result itemProbe = probeConnection(item);
                            if (itemProbe.isAvailable()) {
                                checkAvailable = true;
                            }
                            if (itemProbe.isBound()) {
                                return new BoundLookupResult(item, true);
                            }
                        }
                    }
                }
                if (mappedItem != null) {
                    matchedItem = true;
                    ConnectionBindProbe.Result mapProbe = probeConnection(mappedItem);
                    if (mapProbe.isAvailable()) {
                        checkAvailable = true;
                    }
                    if (mapProbe.isBound()) {
                        return new BoundLookupResult(mappedItem, true);
                    }
                }
                if (!matchedItem && (sawBoundServices || sawMap)
                        && entry.sampleConnectionClass != null
                        && ConnectionBindProbe.isClassSupported(entry.sampleConnectionClass)) {
                    checkAvailable = true;
                }
            } catch (Throwable t) {
                if (!sBoundCheckErrorLogged) {
                    sBoundCheckErrorLogged = true;
                    EventLogBuffer.event("失败", "绑定状态读取失败: " + t);
                }
            }
        }
        return new BoundLookupResult(null, checkAvailable);
    }

    private static BoundLookupResult lookupLocalFallback(ComponentName target) {
        return lookupLocalFallbackConnection(sConnections.get(target.flattenToString()));
    }

    private static BoundLookupResult lookupLocalFallbackConnection(Object known) {
        if (known == null) {
            return new BoundLookupResult(null, false);
        }
        ConnectionBindProbe.Result probe = probeConnection(known);
        return new BoundLookupResult(probe.isBound() ? known : null, probe.isAvailable());
    }

    static Object findBoundConnection(ComponentName target) {
        return lookupBoundConnection(target).connection;
    }

    static Object findAmsCurrentConnection(ComponentName target) {
        if (target == null) {
            return null;
        }
        for (UserStateEntry entry : collectUniqueUserStateEntries()) {
            if (entry.lock != null) {
                synchronized (entry.lock) {
                    Object map = getFieldValue(entry.userState, "mComponentNameToServiceMap");
                    if (map instanceof Map) {
                        Object current = ((Map<?, ?>) map).get(target);
                        if (current != null) {
                            return current;
                        }
                    }
                }
            } else {
                Object map = getFieldValue(entry.userState, "mComponentNameToServiceMap");
                if (map instanceof Map) {
                    Object current = ((Map<?, ?>) map).get(target);
                    if (current != null) {
                        return current;
                    }
                }
            }
        }
        return null;
    }

    /**
     * 检查目标组件当前是否正处于 AMS {@code mBindingServices}（已发起 {@code bindLocked}、等待回调中）。
     */
    static boolean isComponentInBindingServices(Object userState, Object lock, Object target) {
        if (userState == null || target == null) {
            return false;
        }
        try {
            if (lock != null) {
                synchronized (lock) {
                    Object bindingServices = getFieldValue(userState, "mBindingServices");
                    return bindingServices instanceof Collection
                            && ((Collection<?>) bindingServices).contains(target);
                }
            }
            Object bindingServices = getFieldValue(userState, "mBindingServices");
            return bindingServices instanceof Collection
                    && ((Collection<?>) bindingServices).contains(target);
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean isServiceBinding(ComponentName target) {
        if (target == null) {
            return false;
        }
        for (UserStateEntry entry : collectUniqueUserStateEntries()) {
            if (isComponentInBindingServices(entry.userState, entry.lock, target)) {
                return true;
            }
        }
        return false;
    }

    static boolean hasConnectionState() {
        return !collectUniqueUserStateEntries().isEmpty();
    }

    /**
     * 采集所有可见 UserState 的 {@code mBoundServices} 与 {@code mComponentNameToServiceMap} 实时明细，
     * 供 {@code dump_info} 诊断展示每个连接的 {@code mId}、{@code reqKey} 与绑定态。
     */
    static String dumpBoundServicesDetail() {
        List<UserStateEntry> entries = collectUniqueUserStateEntries();
        if (entries.isEmpty()) {
            return "  (无可用 UserState)\n";
        }
        StringBuilder sb = new StringBuilder();
        for (int idx = 0; idx < entries.size(); idx++) {
            UserStateEntry entry = entries.get(idx);
            if (entry == null || entry.userState == null) {
                continue;
            }
            final List<Object> boundList = new ArrayList<>();
            final Map<Object, Object> mapSnapshot = new HashMap<>();
            Runnable reader = () -> {
                Object boundServices = getFieldValue(entry.userState, "mBoundServices");
                if (boundServices instanceof Iterable) {
                    for (Object item : (Iterable<?>) boundServices) {
                        if (item != null) {
                            boundList.add(item);
                        }
                    }
                }
                Object map = getFieldValue(entry.userState, "mComponentNameToServiceMap");
                if (map instanceof Map) {
                    for (Map.Entry<?, ?> kv : ((Map<?, ?>) map).entrySet()) {
                        if (kv.getKey() != null && kv.getValue() != null) {
                            mapSnapshot.put(kv.getKey(), kv.getValue());
                        }
                    }
                }
            };
            if (entry.lock != null) {
                synchronized (entry.lock) {
                    reader.run();
                }
            } else {
                reader.run();
            }

            Object userId = getFieldValue(entry.userState, "mUserId");
            sb.append("  [UserState #").append(idx).append(" userId=").append(userId)
                    .append(" boundCount=").append(boundList.size())
                    .append(" mapCount=").append(mapSnapshot.size()).append("]\n");
            for (Object item : boundList) {
                ComponentName cn = getComponentName(item);
                Object mId = getFieldValue(item, "mId");
                Object reqKey = getFieldValue(item, "mRequestFilterKeyEvents");
                Object info = getFieldValue(item, "mAccessibilityServiceInfo");
                Object crashed = info == null ? null : getFieldValue(info, "crashed");
                boolean bound = probeConnection(item).isBound();
                boolean mapCurrent = cn != null && mapSnapshot.get(cn) == item;
                sb.append("  - ").append(cn == null ? "null" : cn.flattenToShortString())
                        .append(" conn=").append(connId(item))
                        .append(" mId=").append(mId)
                        .append(" bound=").append(bound)
                        .append(" reqKey=").append(reqKey)
                        .append(" mapCurrent=").append(mapCurrent)
                        .append(" crashed=").append(crashed)
                        .append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * 采集所有可见 UserState 的 {@code mInstalledServices} 实时明细，供 {@code dump_info} 对照定位
     * 「系统 AMS 是否已收录目标无障碍服务，抑或在 IPC 返回给管理器前被包可见性/HMA 过滤」。
     *
     * <p>1. 解决的真实场景与 OEM 行为：Android {@code dumpsys accessibility} 仅打印
     *    {@code installedServiceCount=N} 而不输出具体组件名；当 Android 17 / ColorOS 17 或 HMA 等
     *    机制导致某应用无障碍服务在管理器中不显示时，直接读取 {@code system_server} 内部真值
     *    {@code mInstalledServices} 可一锤定音区分“AMS 未收录”与“跨进程返回被过滤”。
     * <p>2. 前置假设与判断边界：在 {@code entry.lock} 内仅对 {@code mInstalledServices} 做浅拷贝，
     *    释放锁后再反射提取组件名与崩溃标记，严禁持锁做字符串拼接或外部调用。
     * <p>3. 兜底补偿策略：若特定 ROM 改名导致 {@code mInstalledServices} 字段不存在或非可迭代集合，
     *    仅输出可读提示而不抛异常，绝不影响其余诊断字段与保活主链路。
     */
    static String dumpInstalledServicesDetail() {
        return dumpInstalledServicesForEntries(collectUniqueUserStateEntries());
    }

    static String dumpInstalledServicesForEntries(List<UserStateEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return "  (无可用 UserState)\n";
        }
        StringBuilder sb = new StringBuilder();
        for (int idx = 0; idx < entries.size(); idx++) {
            UserStateEntry entry = entries.get(idx);
            if (entry == null || entry.userState == null) {
                continue;
            }
            final List<Object> installedCopy = new ArrayList<>();
            final boolean[] fieldReadable = new boolean[] { false };
            final Object[] userIdHolder = new Object[1];
            Runnable reader = () -> {
                userIdHolder[0] = getFieldValue(entry.userState, "mUserId");
                Object installed = getFieldValue(entry.userState, "mInstalledServices");
                if (installed instanceof Iterable) {
                    fieldReadable[0] = true;
                    for (Object item : (Iterable<?>) installed) {
                        if (item != null) {
                            installedCopy.add(item);
                        }
                    }
                }
            };
            if (entry.lock != null) {
                synchronized (entry.lock) {
                    reader.run();
                }
            } else {
                reader.run();
            }

            if (!fieldReadable[0]) {
                sb.append("  [UserState #").append(idx).append(" userId=").append(userIdHolder[0])
                        .append(" mInstalledServices 不可读]\n");
                continue;
            }
            List<String> lines = new ArrayList<>(installedCopy.size());
            for (Object info : installedCopy) {
                String id = extractAccessibilityServiceInfoId(info);
                Object crashed = getFieldValue(info, "crashed");
                String suffix = Boolean.TRUE.equals(crashed) ? " [crashed]" : "";
                lines.add((id == null || id.isEmpty() ? String.valueOf(info) : id) + suffix);
            }
            java.util.Collections.sort(lines);
            sb.append("  [UserState #").append(idx).append(" userId=").append(userIdHolder[0])
                    .append(" installedCount=").append(lines.size()).append("]\n");
            for (String line : lines) {
                sb.append("  - ").append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private static String extractAccessibilityServiceInfoId(Object info) {
        if (info == null) {
            return "";
        }
        try {
            Method getComponentName = findMethod(info.getClass(), "getComponentName");
            if (getComponentName != null) {
                Object cn = getComponentName.invoke(info);
                if (cn instanceof ComponentName) {
                    return ((ComponentName) cn).flattenToShortString();
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Method getId = findMethod(info.getClass(), "getId");
            if (getId != null) {
                Object id = getId.invoke(info);
                if (id instanceof String && !((String) id).isEmpty()) {
                    return (String) id;
                }
            }
        } catch (Throwable ignored) {
        }
        Object cnField = getFieldValue(info, "mComponentName");
        if (cnField instanceof ComponentName) {
            return ((ComponentName) cnField).flattenToShortString();
        }
        Object idField = getFieldValue(info, "mId");
        return idField instanceof String ? (String) idField : "";
    }

    /**
     * 在连接自身的 {@code mLock} 同步保护下探测绑定状态。
     */
    static ConnectionBindProbe.Result probeWithConnectionLock(Object connection) {
        if (connection == null) {
            return ConnectionBindProbe.probe(null);
        }
        Object lock = getFieldValue(connection, "mLock");
        if (lock != null) {
            synchronized (lock) {
                return ConnectionBindProbe.probe(connection);
            }
        }
        return ConnectionBindProbe.probe(connection);
    }

    static ConnectionBindProbe.Result probeConnection(Object connection) {
        ConnectionBindProbe.Result result = probeWithConnectionLock(connection);
        if (connection != null) {
            sLastBindProbeStrategy = result.getStrategy();
            if (!result.getSchemaSummary().isEmpty()) {
                sLastBindProbeSchema = result.getSchemaSummary();
            }
            String className = connection.getClass().getName();
            if (result.isUnknown()) {
                EventLogBuffer.eventSkip("probe:unknown:" + className, "失败",
                        "无法识别连接绑定字段，已暂停自动修复判断 | class=" + className
                                + " schema=" + result.getSchemaSummary());
            } else if (!sBindProbeLogged && !"field:mServiceInterface".equals(result.getStrategy())) {
                sBindProbeLogged = true;
                EventLogBuffer.event("配置", "连接绑定探测已适配: " + result.getStrategy(),
                        "class=" + className + " schema=" + result.getSchemaSummary());
            }
        }
        return result;
    }

    static boolean isConnectionBound(Object connection) {
        return connection != null && probeConnection(connection).isBound();
    }

    static void clearCrashedMarker(Object connection, ComponentName component) {
        try {
            Object info = getFieldValue(connection, "mAccessibilityServiceInfo");
            if (info != null) {
                setFieldValue(info, "crashed", false);
            }
        } catch (Throwable t) {
            EventLogBuffer.log("clear crashed flag failed: " + t);
        }
    }

    static String getCrashedMarker(ComponentName component) {
        if (component == null) {
            return "无记录";
        }
        Object connection = sConnections.get(component.flattenToString());
        if (connection == null) {
            return "无记录";
        }
        Object info = getFieldValue(connection, "mAccessibilityServiceInfo");
        Object crashed = info == null ? null : getFieldValue(info, "crashed");
        return crashed instanceof Boolean ? String.valueOf(crashed) : "未知";
    }

    static ComponentName getComponentName(Object connection) {
        if (connection == null) {
            return null;
        }
        try {
            Method m = findMethod(connection.getClass(), "getComponentName");
            if (m != null) {
                Object res = m.invoke(connection);
                if (res instanceof ComponentName) {
                    return (ComponentName) res;
                }
            }
        } catch (Throwable ignored) {
        }
        Object obj = getFieldValue(connection, "mComponentName");
        return obj instanceof ComponentName ? (ComponentName) obj : null;
    }

    static Object getUserState(Object connection) {
        if (connection == null) {
            return null;
        }
        try {
            Object ref = getFieldValue(connection, "mUserStateWeakReference");
            if (ref instanceof WeakReference) {
                return ((WeakReference<?>) ref).get();
            }
            return ref;
        } catch (Throwable t) {
            return null;
        }
    }

    static void logConnectionEvent(String kind, ComponentName component,
            Object connection, Object existing, Object amsCurrent, boolean crashed,
            boolean hasInterface, String probeStrategy, String probeStatus,
            boolean pauseUnbind, long hookSeq, long hookAt, long handleAt) {
        StringBuilder sb = new StringBuilder("conn ");
        sb.append(kind)
                .append(" hookSeq=").append(hookSeq)
                .append(" hookAt=").append(hookAt)
                .append(" handleAt=").append(handleAt)
                .append(" delay=").append(Math.max(0L, handleAt - hookAt))
                .append(" key=").append(component.flattenToShortString())
                .append(" conn=").append(connId(connection))
                .append(" existing=").append(connId(existing))
                .append(" existingBound=").append(isConnectionBound(existing))
                .append(" incomingBound=").append(isConnectionBound(connection))
                .append(" amsCurrent=").append(connId(amsCurrent))
                .append(" iface=").append(hasInterface)
                .append(" probe=").append(probeStrategy)
                .append(" bindStatus=").append(probeStatus)
                .append(" crashed=").append(crashed)
                .append(" pauseUnbind=").append(pauseUnbind);
        EventLogBuffer.log(sb.toString());
    }

    /**
     * 兼容保留入口：登记连接对象后转发至基于 AMS 真值的全量重复连接清扫。
     */
    static void scheduleConnectionDedupe(ComponentName component,
            Object incoming, Object existing) {
        if (component == null) {
            return;
        }
        String key = component.flattenToString();
        if (existing != null) {
            recordObservedConnection(key, existing);
        }
        if (incoming != null) {
            recordObservedConnection(key, incoming);
        }
        scheduleDuplicateSweep(component, "legacy_dedupe");
    }

    /**
     * 在巡检、稳定性复查或手动扫描期间按需触发重复连接清扫（优先复用已有 AMS 快照）。
     *
     * <p>1. 解决的真实场景与 OEM 行为：省电查杀、一键恢复或并发恢复期间，若 {@code initializeService}
     *    瞬时去重因竞态漏网或 {@code GIVE_UP}，多余连接会长期滞留并造成 MacroDroid 音量键延迟。
     * <p>2. 前置假设与判断边界：先校验去重总门控（模块启用、非演练、非忽略系统、已锁定）；
     *    仅当 {@code mBoundServices} 中已有 {@code >= 2} 条同组件连接，或本地追踪到至少 2 个未解绑
     *    活跃/僵尸连接对象时才调度延迟清扫，平时零开销。
     * <p>3. 兜底补偿策略：若开启了调试暂停解绑开关，仅记录调试事件并跳过解绑，便于对照抓包。
     */
    static void scheduleDuplicateSweepIfNeeded(ComponentName component, AmsSnapshot snapshot,
            String reason) {
        if (component == null) {
            return;
        }
        if (!RepairPolicy.shouldAttemptConnectionDedupe(
                ModuleConfigStore.isModuleEnabled(),
                ModuleConfigStore.isDryRun(),
                ModuleConfigStore.shouldIgnoreSystemApp(component.getPackageName()),
                ModuleConfigStore.isManaged(component))) {
            return;
        }
        String key = component.flattenToString();
        boolean dupInBound = snapshot != null
                ? snapshot.hasDuplicateBound(component)
                : hasDuplicateBoundLive(component);
        boolean multiKnown = hasMultipleKnownActiveConnections(key);
        if (!dupInBound && !multiKnown) {
            return;
        }
        if (ModuleConfigStore.isDebugPauseUnbind()) {
            EventLogBuffer.event("调试",
                    "巡检检测到重复连接但解绑已暂停: " + component.flattenToShortString(),
                    "action=duplicate_sweep_paused reason=" + (reason == null ? "" : reason));
            return;
        }
        scheduleDuplicateSweep(component, reason == null ? "sweep" : reason);
    }

    /**
     * 安排一次基于 AMS 真值的延迟全量重复连接清扫（同一组件只保留一个 pending 定时器）。
     *
     * <p>1. 解决场景：3 条以上连接并发建立或 {@code binderDied} 与 {@code initializeService} 交错时，
     *    旧的单对任务会因为覆写 {@code pending.existing/incoming} 而遗忘最早的连接对象；
     *    改用无连接引用的清扫任务，合并时仅刷新触发原因而不丢失任何候选连接。
     * <p>2. 兜底策略：500ms 延迟给 AMS 完成 {@code mComponentNameToServiceMap} 切换，绝不和 map 重建赛跑。
     */
    static void scheduleDuplicateSweep(ComponentName component, String reason) {
        if (component == null) {
            return;
        }
        Handler handler = sHandler;
        if (handler == null) {
            EventLogBuffer.log("duplicate sweep skipped (handler null): "
                    + component.flattenToShortString());
            return;
        }
        String key = component.flattenToString();
        String normalizedReason = (reason == null || reason.isEmpty()) ? "sweep" : reason;
        ConnectionSweepTask pending = sPendingConnectionDedupe.get(key);
        if (pending != null) {
            pending.reason = normalizedReason;
            if (ModuleConfigStore.isDebugCacheEnabled()) {
                EventLogBuffer.log("duplicate sweep coalesced: " + component.flattenToShortString()
                        + " reason=" + normalizedReason + " attempts=" + pending.attempts);
            }
            return;
        }
        ConnectionSweepTask task = new ConnectionSweepTask(component, normalizedReason);
        task.runnable = () -> runDuplicateSweep(task);
        sPendingConnectionDedupe.put(key, task);
        handler.postDelayed(task.runnable, RepairPolicy.CONNECTION_DEDUPE_DELAY_MS);
        EventLogBuffer.log("duplicate sweep scheduled in " + RepairPolicy.CONNECTION_DEDUPE_DELAY_MS
                + "ms: " + component.flattenToShortString() + " reason=" + normalizedReason);
    }

    private static void runDuplicateSweep(ConnectionSweepTask task) {
        if (task == null || sPendingConnectionDedupe.get(task.key) != task) {
            return;
        }
        if (sHandler == null) {
            finishConnectionSweep(task);
            return;
        }
        if (!RepairPolicy.shouldAttemptConnectionDedupe(
                ModuleConfigStore.isModuleEnabled(),
                ModuleConfigStore.isDryRun(),
                ModuleConfigStore.shouldIgnoreSystemApp(task.component.getPackageName()),
                ModuleConfigStore.isManaged(task.component))) {
            finishConnectionSweep(task);
            return;
        }
        if (ModuleConfigStore.isDebugPauseUnbind()) {
            EventLogBuffer.event("调试",
                    "重复连接清扫已暂停: " + task.component.flattenToShortString(),
                    "action=duplicate_sweep_paused reason=" + task.reason);
            finishConnectionSweep(task);
            return;
        }

        List<UserStateEntry> entries = collectUniqueUserStateEntries();
        boolean needWait = false;
        for (UserStateEntry entry : entries) {
            if (entry == null || entry.userState == null) {
                continue;
            }
            final List<Object> boundForComponent = new ArrayList<>();
            final Object[] amsCurrentHolder = new Object[1];
            Runnable reader = () -> {
                Object boundServices = getFieldValue(entry.userState, "mBoundServices");
                if (boundServices instanceof Iterable) {
                    for (Object item : (Iterable<?>) boundServices) {
                        if (item != null && task.component.equals(getComponentName(item))) {
                            boundForComponent.add(item);
                        }
                    }
                }
                Object map = getFieldValue(entry.userState, "mComponentNameToServiceMap");
                if (map instanceof Map) {
                    amsCurrentHolder[0] = ((Map<?, ?>) map).get(task.component);
                }
            };
            if (entry.lock != null) {
                synchronized (entry.lock) {
                    reader.run();
                }
            } else {
                reader.run();
            }

            Object amsCurrent = amsCurrentHolder[0];
            boolean amsCurrentBound = amsCurrent != null && isConnectionBound(amsCurrent);
            List<Object> extraStaleCandidates =
                    collectStaleCandidatesForUserState(task.key, entry.userState);

            RepairPolicy.MultiConnectionSweepPlan plan = RepairPolicy.planMultiConnectionSweep(
                    boundForComponent,
                    amsCurrent,
                    amsCurrentBound,
                    extraStaleCandidates,
                    task.attempts,
                    RepairPolicy.CONNECTION_DEDUPE_MAX_ATTEMPTS);

            switch (plan.action) {
                case UNBIND_TARGETS: {
                    List<Object> targetsToUnbind = new ArrayList<>();
                    for (Object target : plan.unbindTargets) {
                        if (target == null) {
                            continue;
                        }
                        if (isConnectionMarkedUnbound(target)) {
                            removeKnownObservedConnection(task.key, target);
                            continue;
                        }
                        targetsToUnbind.add(target);
                    }
                    if (!targetsToUnbind.isEmpty()) {
                        StringBuilder unbindIds = new StringBuilder("[");
                        for (int i = 0; i < targetsToUnbind.size(); i++) {
                            if (i > 0) {
                                unbindIds.append(',');
                            }
                            unbindIds.append(connId(targetsToUnbind.get(i)));
                        }
                        unbindIds.append(']');
                        EventLogBuffer.event("警告",
                                "AMS 清理重复连接: " + task.component.flattenToShortString()
                                        + " keep=" + connId(plan.keeper)
                                        + " unbind=" + unbindIds,
                                "action=duplicate_sweep_unbind reason=" + task.reason
                                        + " count=" + targetsToUnbind.size());
                        for (Object target : targetsToUnbind) {
                            unbindConnection(target, "duplicate_sweep:" + task.reason);
                            removeKnownObservedConnection(task.key, target);
                        }
                        if (plan.keeper != null) {
                            sConnections.put(task.key, plan.keeper);
                            recordObservedConnection(task.key, plan.keeper);
                            scheduleKeeperReinit(task.component, plan.keeper, task.reason);
                        }
                    }
                    break;
                }
                case WAIT:
                    needWait = true;
                    EventLogBuffer.log("duplicate sweep wait #" + (task.attempts + 1)
                            + ": " + task.component.flattenToShortString()
                            + " boundCount=" + boundForComponent.size()
                            + " extraCount=" + extraStaleCandidates.size()
                            + " ams=" + connId(amsCurrent)
                            + " amsBound=" + amsCurrentBound
                            + " reason=" + task.reason);
                    break;
                case GIVE_UP:
                    EventLogBuffer.log("duplicate sweep give up: "
                            + task.component.flattenToShortString()
                            + " boundCount=" + boundForComponent.size()
                            + " extraCount=" + extraStaleCandidates.size()
                            + " ams=" + connId(amsCurrent)
                            + " amsBound=" + amsCurrentBound
                            + " attempts=" + task.attempts
                            + " reason=" + task.reason);
                    break;
                case NONE:
                default:
                    break;
            }
        }

        if (needWait) {
            task.attempts++;
            sHandler.removeCallbacks(task.runnable);
            sHandler.postDelayed(task.runnable, RepairPolicy.CONNECTION_DEDUPE_DELAY_MS);
            return;
        }
        finishConnectionSweep(task);
    }

    private static void finishConnectionSweep(ConnectionSweepTask task) {
        if (task == null) {
            return;
        }
        if (sPendingConnectionDedupe.get(task.key) == task) {
            sPendingConnectionDedupe.remove(task.key);
        }
        if (task.runnable != null && sHandler != null) {
            sHandler.removeCallbacks(task.runnable);
        }
    }

    /**
     * 防线 1（事前预防）：在包级关开修复或一键暂停移出启用列表后、重新拉起前，
     * 提前将目标批次内已断开但仍滞留在 AMS 中的历史僵尸连接 {@code unbindLocked()}。
     *
     * <p>1. 解决的真实场景与 AOSP 行为：Android 在 {@code binderDied} 时只将旧连接从
     *    {@code mBoundServices} 移除而不解绑；若直接写回启用列表拉起新连接，新旧连接会同时撞进
     *    应用内同一个 {@code AccessibilityService} 单例，随后事后解绑旧连接时极易把客户端
     *    {@code mConnectionId} 清成 {@code NO_ID (-1)}。
     * <p>2. 前置假设与判断边界：仅清理通过 {@link RepairPolicy#shouldPreUnbindStaleConnection}
     *    全部门控且当前处于断开状态（{@code !isConnectionBound}）、尚未解绑的旧连接；
     *    绝对不触碰仍健康绑定的连接。
     * <p>3. 兜底补偿策略：若运行期间仍因系统自发重连产生双连接，后续 {@link #runDuplicateSweep}
     *    及 {@link #scheduleKeeperReinit} 会负责清理并重建主连接握手。
     */
    static int unbindStaleConnectionsForBatch(Collection<ComponentKey> batch, String reason) {
        if (batch == null || batch.isEmpty()) {
            return 0;
        }
        boolean moduleEnabled = ModuleConfigStore.isModuleEnabled();
        boolean dryRun = ModuleConfigStore.isDryRun();
        boolean pauseUnbind = ModuleConfigStore.isDebugPauseUnbind();
        int totalUnbound = 0;

        for (ComponentKey keyObj : batch) {
            if (keyObj == null) {
                continue;
            }
            ComponentName component = new ComponentName(
                    keyObj.getPackageName(), keyObj.getClassName());
            String flat = component.flattenToString();
            List<Object> candidates = new ArrayList<>();
            List<WeakReference<Object>> observed = sKnownConnectionsByComponent.get(flat);
            if (observed != null) {
                for (WeakReference<Object> ref : observed) {
                    Object conn = ref == null ? null : ref.get();
                    if (conn != null && !containsIdentity(candidates, conn)) {
                        candidates.add(conn);
                    }
                }
            }
            Object latest = sConnections.get(flat);
            if (latest != null && !containsIdentity(candidates, latest)) {
                candidates.add(latest);
            }
            if (candidates.isEmpty()) {
                continue;
            }

            boolean ignoreSystem = ModuleConfigStore.shouldIgnoreSystemApp(component.getPackageName());
            boolean managed = ModuleConfigStore.isManaged(component);
            List<Object> toUnbind = new ArrayList<>();
            for (Object conn : candidates) {
                boolean bound = isConnectionBound(conn);
                boolean alreadyUnbound = isConnectionMarkedUnbound(conn);
                if (RepairPolicy.shouldPreUnbindStaleConnection(
                        moduleEnabled, dryRun, pauseUnbind, ignoreSystem, managed,
                        bound, alreadyUnbound)) {
                    toUnbind.add(conn);
                }
            }
            if (toUnbind.isEmpty()) {
                continue;
            }

            StringBuilder ids = new StringBuilder("[");
            for (int i = 0; i < toUnbind.size(); i++) {
                if (i > 0) {
                    ids.append(',');
                }
                ids.append(connId(toUnbind.get(i)));
            }
            ids.append(']');
            for (Object conn : toUnbind) {
                unbindConnection(conn, "pre_clean:" + (reason == null ? "" : reason));
                removeKnownObservedConnection(flat, conn);
                totalUnbound++;
            }
            EventLogBuffer.event("保活",
                    "重开前预清理僵尸连接: " + component.flattenToShortString() + " unbind=" + ids,
                    "action=pre_clean_stale reason=" + (reason == null ? "" : reason)
                            + " count=" + toUnbind.size());
        }
        return totalUnbound;
    }

    /**
     * 防线 2（事后自愈）：清扫多余连接并调用 {@code unbindLocked()} 后，延迟 150ms 对保留主连接
     * 重调一次 {@code initializeService()}，恢复应用端可能被旧连接 {@code init(null)} 清空的
     * {@code mConnectionId}，防止 {@code KeyEventDispatcher} 出现 500ms 按键超时。
     */
    private static void scheduleKeeperReinit(ComponentName component, Object keeper,
            String reason) {
        if (component == null || keeper == null || sHandler == null) {
            return;
        }
        String key = component.flattenToString();
        Runnable old = sPendingKeeperReinit.remove(key);
        if (old != null) {
            sHandler.removeCallbacks(old);
        }
        Runnable task = () -> runKeeperReinit(component, keeper, reason);
        sPendingKeeperReinit.put(key, task);
        sHandler.postDelayed(task, RepairPolicy.KEEPER_REINIT_DELAY_MS);
    }

    private static void runKeeperReinit(ComponentName component, Object keeper, String reason) {
        if (component == null || keeper == null) {
            return;
        }
        String key = component.flattenToString();
        sPendingKeeperReinit.remove(key);

        Object amsCurrent = findAmsCurrentConnection(component);
        boolean stillCurrent = amsCurrent == keeper;
        boolean stillBound = isConnectionBound(keeper);
        ReinitRecord last = sLastKeeperReinit.get(key);
        boolean sameKeeper = last != null && last.keeperRef != null
                && last.keeperRef.get() == keeper;
        long lastAt = last == null ? 0L : last.at;
        long now = SystemClock.elapsedRealtime();

        if (!RepairPolicy.shouldReinitKeeperAfterSweep(
                true, stillCurrent, stillBound, sameKeeper, lastAt, now,
                RepairPolicy.KEEPER_REINIT_COOLDOWN_MS)) {
            if (ModuleConfigStore.isDebugCacheEnabled()) {
                EventLogBuffer.log("keeper reinit skipped: " + component.flattenToShortString()
                        + " stillCurrent=" + stillCurrent + " stillBound=" + stillBound
                        + " sameKeeper=" + sameKeeper);
            }
            return;
        }

        Method initMethod = findMethod(keeper.getClass(), "initializeService");
        if (initMethod == null) {
            EventLogBuffer.log("keeper reinit skipped: initializeService not found on "
                    + keeper.getClass());
            return;
        }
        try {
            sLastKeeperReinit.put(key, new ReinitRecord(new WeakReference<>(keeper), now));
            // 重要：绝不在外部持有 mLock 时调用 initializeService()；
            // AOSP initializeService() 内部会在持锁读取 mServiceInterface 后主动释放锁，
            // 再执行跨进程 Binder IPC (serviceInterface.init(...))，外部持锁会引入锁内 Binder IPC 风险。
            initMethod.invoke(keeper);
            EventLogBuffer.event("保活",
                    "清理旧连接后重建主连接握手: " + component.flattenToShortString()
                            + " conn=" + connId(keeper),
                    "action=keeper_reinit reason=" + (reason == null ? "" : reason));
        } catch (Throwable t) {
            EventLogBuffer.log("reinit keeper failed for " + component.flattenToShortString()
                    + ": " + t);
        }
    }

    private static void unbindConnection(Object connection, String reason) {
        if (connection == null) {
            return;
        }
        if (isConnectionMarkedUnbound(connection)) {
            EventLogBuffer.log("unbindConnection (" + reason + ") skipped (already unbound): "
                    + connId(connection));
            return;
        }
        try {
            Method unbindMethod = findMethod(connection.getClass(), "unbindLocked");
            if (unbindMethod != null) {
                Object lock = getFieldValue(connection, "mLock");
                if (lock != null) {
                    synchronized (lock) {
                        unbindMethod.invoke(connection);
                    }
                } else {
                    unbindMethod.invoke(connection);
                }
                EventLogBuffer.log("unbindConnection (" + reason + "): successfully unbound "
                        + connId(connection));
            } else {
                EventLogBuffer.log("unbindConnection (" + reason
                        + "): unbindLocked not found on " + connection.getClass());
            }
        } catch (Throwable t) {
            EventLogBuffer.log("unbindConnection (" + reason + ") failed for "
                    + connId(connection) + ": " + t);
        } finally {
            // 无论成功或系统已先注销（如 Service not registered），均标记为已解绑，杜绝无限重试同一对象
            markConnectionUnbound(connection);
        }
    }

    // 反射辅助方法
    static Field findField(Class<?> clazz, String name) {
        if (clazz == null) {
            return null;
        }
        String key = clazz.getName() + "#" + name;
        Field cached = sFieldCache.get(key);
        if (cached != null) {
            return cached;
        }
        for (Class<?> c = clazz; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                sFieldCache.put(key, f);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    static Method findMethod(Class<?> clazz, String name, Class<?>... paramTypes) {
        if (clazz == null) {
            return null;
        }
        StringBuilder keyBuilder = new StringBuilder(clazz.getName())
                .append('#').append(name).append('(');
        if (paramTypes != null) {
            for (int i = 0; i < paramTypes.length; i++) {
                if (i > 0) keyBuilder.append(',');
                keyBuilder.append(paramTypes[i] == null ? "null" : paramTypes[i].getName());
            }
        }
        keyBuilder.append(')');
        String key = keyBuilder.toString();
        Method cached = sMethodCache.get(key);
        if (cached != null) {
            return cached;
        }
        for (Class<?> c = clazz; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, paramTypes);
                m.setAccessible(true);
                sMethodCache.put(key, m);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    static Object getFieldValue(Object target, String fieldName) {
        if (target == null) {
            return null;
        }
        try {
            Field f = findField(target.getClass(), fieldName);
            if (f != null) {
                return f.get(target);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static void setFieldValue(Object target, String fieldName, Object value) {
        if (target == null) {
            return;
        }
        try {
            Field f = findField(target.getClass(), fieldName);
            if (f != null) {
                f.set(target, value);
            }
        } catch (Throwable ignored) {
        }
    }

    static ClassLoader findConnectionClassLoader() {
        List<ClassLoader> loaders = findConnectionClassLoaders();
        return loaders.isEmpty() ? null : loaders.get(0);
    }

    /**
     * 收集当前已知连接与已观测 {@code UserState} 采样连接类所属的全部去重 {@link ClassLoader}。
     *
     * <p>1. 解决的真实场景与 OEM 行为：热重载跨代交接时，部分连接可能是测试桩或由不同子加载器加载，
     *    只返回首个连接的 ClassLoader 可能漏掉真正持有 {@code services.jar} 目标类的加载器；
     *    同时冷启动早期 {@code sConnections} 为空时，{@code sObservedUserStates} 中已记录的
     *    {@code sampleConnectionClass} 同样可以提供真实的 {@code services.jar} 加载器。
     * <p>2. 前置假设与判断边界：跳过 null 与重复引用，保持“已知连接优先、被动观测类其次”的顺序。
     * <p>3. 兜底补偿策略：无可用连接或读取异常时返回空列表，交由外层继续尝试旧句柄与系统加载器。
     */
    static List<ClassLoader> findConnectionClassLoaders() {
        List<ClassLoader> result = new ArrayList<>();
        for (Object conn : sConnections.values()) {
            if (conn == null) {
                continue;
            }
            try {
                ClassLoader cl = conn.getClass().getClassLoader();
                if (cl != null && !result.contains(cl)) {
                    result.add(cl);
                }
            } catch (Throwable ignored) {
            }
        }
        synchronized (sObservedUserStatesLock) {
            for (ObservedUserState entry : sObservedUserStates) {
                if (entry == null || entry.sampleConnectionClass == null) {
                    continue;
                }
                try {
                    ClassLoader cl = entry.sampleConnectionClass.getClassLoader();
                    if (cl != null && !result.contains(cl)) {
                        result.add(cl);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return result;
    }

    /** 返回当前已知连接对象的只读快照，供热重载候选 ClassLoader 做 {@code isInstance} 身份校验。 */
    static List<Object> snapshotConnectionsForHotReload() {
        List<Object> result = new ArrayList<>(sConnections.size());
        for (Object conn : sConnections.values()) {
            if (conn != null) {
                result.add(conn);
            }
        }
        return result;
    }

    static void saveHotReloadState(Map<String, Object> state) {
        state.put(STATE_CONNECTIONS, new HashMap<>(sConnections));
    }

    static void restoreHotReloadState(Map<?, ?> state) {
        Object conns = state.get(STATE_CONNECTIONS);
        if (conns instanceof Map) {
            sConnections.clear();
            sKnownConnectionsByComponent.clear();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) conns).entrySet()) {
                if (entry.getKey() instanceof String && entry.getValue() != null) {
                    String key = (String) entry.getKey();
                    Object conn = entry.getValue();
                    sConnections.put(key, conn);
                    recordObservedConnection(key, conn);
                }
            }
        }
    }

    static void clearForHotReload() {
        Handler handler = sHandler;
        sHandler = null;
        if (handler != null) {
            for (ConnectionSweepTask task : sPendingConnectionDedupe.values()) {
                if (task != null && task.runnable != null) {
                    handler.removeCallbacks(task.runnable);
                }
            }
            for (Runnable task : sPendingKeeperReinit.values()) {
                if (task != null) {
                    handler.removeCallbacks(task);
                }
            }
        }
        sBoundCheckErrorLogged = false;
        sLastBindProbeStrategy = null;
        sLastBindProbeSchema = null;
        sBindProbeLogged = false;
        sConnections.clear();
        sKnownConnectionsByComponent.clear();
        sPendingConnectionDedupe.clear();
        sPendingKeeperReinit.clear();
        sLastKeeperReinit.clear();
        synchronized (sUnboundConnectionsLock) {
            sUnboundConnections.clear();
        }
        synchronized (sObservedUserStatesLock) {
            sObservedUserStates.clear();
        }
        sFieldCache.clear();
        sMethodCache.clear();
    }

    static void resetForTesting() {
        clearForHotReload();
    }

    static void putConnectionForTesting(String key, Object conn) {
        sConnections.put(key, conn);
    }

    static Map<String, Object> getConnectionsForTesting() {
        return new HashMap<>(sConnections);
    }
}
