package com.accessibilitymanager;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.view.accessibility.AccessibilityManager;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 已安装无障碍服务四层对照诊断采集与报告格式化器。
 *
 * <p>解决的真实场景：当用户反馈「某个应用（如 Scene）的无障碍服务在管理器里不显示」时，
 * 系统 {@code dumpsys accessibility} 仅打印 {@code installedServiceCount=N} 而不打印具体组件名，
 * 导致无法判断缺失环节。本类在同一份导出日志中对四层视图做精准对照：
 * <ol>
 *   <li>App 进程调用 {@code AccessibilityManager.getInstalledAccessibilityServiceList()}（管理器列表真实数据源）；</li>
 *   <li>App 进程调用 {@code PackageManager.queryIntentServices()}（含禁用/直启组件，用于识别组件禁用、冻结或缺少声明）；</li>
 *   <li>Shell（Root / Shizuku）执行 {@code pm query-services}（绕过 App 级包可见性、HMA 隐藏应用列表或 OEM「读取应用列表」权限限制）；</li>
 *   <li>模块侧 {@code system_server} {@code UserState.mInstalledServices}（由 {@code AmsInspector} 在同份日志的模块诊断段输出）。</li>
 * </ol>
 */
final class ServiceListDiagnostics {

    static final String BIND_ACCESSIBILITY_PERMISSION = "android.permission.BIND_ACCESSIBILITY_SERVICE";
    static final String ACCESSIBILITY_META_DATA_KEY = "android.accessibilityservice";
    /** MATCH_DISABLED_COMPONENTS (0x200) | MATCH_DISABLED_UNTIL_USED_COMPONENTS (0x8000) | MATCH_DIRECT_BOOT_UNAWARE (0x40000) | MATCH_DIRECT_BOOT_AWARE (0x80000) */
    static final int SHELL_QUERY_FLAGS_ALL = 0x000C8200;

    private static final String MARKER_ENABLED_START = "__AM_DIAG_ENABLED_START__";
    private static final String MARKER_ALL_START = "__AM_DIAG_ALL_START__";
    private static final String MARKER_DONE = "__AM_DIAG_DONE__";

    private ServiceListDiagnostics() {
    }

    static final class AmServiceRecord {
        final String componentId;
        final String appLabel;
        final String serviceLabel;
        final boolean systemApp;
        final boolean updatedSystemApp;
        final int targetSdk;
        final String labelError;

        AmServiceRecord(String componentId, String appLabel, String serviceLabel,
                boolean systemApp, boolean updatedSystemApp, int targetSdk, String labelError) {
            this.componentId = componentId;
            this.appLabel = appLabel;
            this.serviceLabel = serviceLabel;
            this.systemApp = systemApp;
            this.updatedSystemApp = updatedSystemApp;
            this.targetSdk = targetSdk;
            this.labelError = labelError;
        }
    }

    static final class PmServiceRecord {
        final String componentId;
        final String appLabel;
        final String serviceLabel;
        final int pkgEnabledSetting;
        final int compEnabledSetting;
        final boolean manifestEnabled;
        final boolean exported;
        final String permission;
        final boolean hasA11yMeta;
        final boolean systemApp;
        final boolean updatedSystemApp;
        final int targetSdk;

        PmServiceRecord(String componentId, String appLabel, String serviceLabel,
                int pkgEnabledSetting, int compEnabledSetting, boolean manifestEnabled,
                boolean exported, String permission, boolean hasA11yMeta,
                boolean systemApp, boolean updatedSystemApp, int targetSdk) {
            this.componentId = componentId;
            this.appLabel = appLabel;
            this.serviceLabel = serviceLabel;
            this.pkgEnabledSetting = pkgEnabledSetting;
            this.compEnabledSetting = compEnabledSetting;
            this.manifestEnabled = manifestEnabled;
            this.exported = exported;
            this.permission = permission;
            this.hasA11yMeta = hasA11yMeta;
            this.systemApp = systemApp;
            this.updatedSystemApp = updatedSystemApp;
            this.targetSdk = targetSdk;
        }
    }

    static final class Snapshot {
        boolean queryAllPackagesGranted;
        boolean userOnly;
        boolean favoritesTab;
        int visiblePkgTotal = -1;
        int visiblePkgUser = -1;
        int visiblePkgSystem = -1;
        String visiblePkgError;

        final List<AmServiceRecord> amServices = new ArrayList<>();
        String amError;

        final Set<String> pmEnabledComponents = new LinkedHashSet<>();
        final List<PmServiceRecord> pmAllServices = new ArrayList<>();
        String pmError;

        String shellSource = "None";
        final Set<String> shellEnabledComponents = new LinkedHashSet<>();
        final Set<String> shellAllComponents = new LinkedHashSet<>();
        boolean shellAllSupported;
        String shellError;
    }

    /** 采集当前设备的完整无障碍服务清单与多源差异快照（请在后台线程调用）。 */
    static String collectAndFormat(Context context) {
        if (context == null) {
            return "无法采集：context=null\n";
        }
        Snapshot snapshot = collect(context);
        return formatReport(snapshot);
    }

    static Snapshot collect(Context context) {
        Snapshot snapshot = new Snapshot();
        Context app = context.getApplicationContext();
        PackageManager pm = app.getPackageManager();
        SharedPreferences sp = app.getSharedPreferences("data", Context.MODE_PRIVATE);

        snapshot.userOnly = sp.getBoolean("useronly", false);
        snapshot.favoritesTab = sp.getBoolean("favorites_tab_active", false);
        snapshot.queryAllPackagesGranted = hasQueryAllPackagesPermission(app);

        collectVisiblePackageCounts(pm, snapshot);
        collectAmServices(app, pm, snapshot);
        collectPmServices(pm, snapshot);
        collectShellServices(snapshot);
        return snapshot;
    }

    private static boolean hasQueryAllPackagesPermission(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return true;
        }
        try {
            return context.checkSelfPermission("android.permission.QUERY_ALL_PACKAGES")
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void collectVisiblePackageCounts(PackageManager pm, Snapshot snapshot) {
        try {
            List<PackageInfo> packages = pm.getInstalledPackages(0);
            int total = 0;
            int user = 0;
            int sys = 0;
            if (packages != null) {
                total = packages.size();
                for (PackageInfo pi : packages) {
                    if (pi != null && pi.applicationInfo != null
                            && (pi.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0) {
                        sys++;
                    } else {
                        user++;
                    }
                }
            }
            snapshot.visiblePkgTotal = total;
            snapshot.visiblePkgUser = user;
            snapshot.visiblePkgSystem = sys;
        } catch (Throwable t) {
            snapshot.visiblePkgError = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    private static void collectAmServices(Context app, PackageManager pm, Snapshot snapshot) {
        try {
            AccessibilityManager am = (AccessibilityManager) app.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am == null) {
                snapshot.amError = "AccessibilityManager=null";
                return;
            }
            List<AccessibilityServiceInfo> list = am.getInstalledAccessibilityServiceList();
            if (list == null) {
                snapshot.amError = "list=null";
                return;
            }
            for (AccessibilityServiceInfo info : list) {
                if (info == null) {
                    continue;
                }
                String normalized = normalizeComponentId(info.getId());
                if (normalized.isEmpty()) {
                    continue;
                }
                String pkg = extractPackageName(normalized);
                String cls = extractClassName(normalized);
                String appLabel = "";
                String svcLabel = "";
                boolean isSys = false;
                boolean isUpdSys = false;
                int targetSdk = -1;
                StringBuilder err = new StringBuilder();

                ResolveInfo ri = null;
                try {
                    ri = info.getResolveInfo();
                } catch (Throwable ignored) {
                }
                ServiceInfo si = ri != null ? ri.serviceInfo : null;
                ApplicationInfo ai = si != null ? si.applicationInfo : null;

                if (ai == null && !pkg.isEmpty()) {
                    try {
                        ai = pm.getApplicationInfo(pkg, PackageManager.GET_META_DATA);
                    } catch (Throwable t) {
                        err.append("appInfo:").append(t.getClass().getSimpleName());
                    }
                }
                if (ai != null) {
                    isSys = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                    isUpdSys = (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
                    targetSdk = ai.targetSdkVersion;
                    try {
                        CharSequence cs = pm.getApplicationLabel(ai);
                        appLabel = cs == null ? "" : cs.toString();
                    } catch (Throwable t) {
                        if (err.length() > 0) err.append(',');
                        err.append("appLabel:").append(t.getClass().getSimpleName());
                    }
                }
                if (si == null && !pkg.isEmpty() && !cls.isEmpty()) {
                    try {
                        si = pm.getServiceInfo(new ComponentName(pkg, cls), getServiceInfoCompatFlags());
                    } catch (Throwable t) {
                        if (err.length() > 0) err.append(',');
                        err.append("svcInfo:").append(t.getClass().getSimpleName());
                    }
                }
                if (si != null) {
                    try {
                        CharSequence cs = si.loadLabel(pm);
                        svcLabel = cs == null ? "" : cs.toString();
                    } catch (Throwable t) {
                        if (err.length() > 0) err.append(',');
                        err.append("svcLabel:").append(t.getClass().getSimpleName());
                    }
                }

                snapshot.amServices.add(new AmServiceRecord(
                        normalized,
                        appLabel,
                        svcLabel,
                        isSys,
                        isUpdSys,
                        targetSdk,
                        err.toString()));
            }
        } catch (Throwable t) {
            snapshot.amError = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    private static void collectPmServices(PackageManager pm, Snapshot snapshot) {
        try {
            Intent intent = new Intent(AccessibilityService.SERVICE_INTERFACE);
            int enabledFlags = PackageManager.GET_META_DATA;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                enabledFlags |= PackageManager.MATCH_DIRECT_BOOT_AWARE
                        | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
            }
            List<ResolveInfo> enabledList = pm.queryIntentServices(intent, enabledFlags);
            if (enabledList != null) {
                for (ResolveInfo ri : enabledList) {
                    if (ri == null || ri.serviceInfo == null) {
                        continue;
                    }
                    String id = normalizeComponentId(
                            ri.serviceInfo.packageName + "/" + ri.serviceInfo.name);
                    if (!id.isEmpty()) {
                        snapshot.pmEnabledComponents.add(id);
                    }
                }
            }

            int allFlags = getServiceInfoCompatFlags() | PackageManager.GET_META_DATA;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                allFlags |= PackageManager.MATCH_ALL;
            }
            List<ResolveInfo> allList = pm.queryIntentServices(intent, allFlags);
            Set<String> seen = new LinkedHashSet<>();
            if (allList != null) {
                for (ResolveInfo ri : allList) {
                    if (ri == null || ri.serviceInfo == null) {
                        continue;
                    }
                    ServiceInfo si = ri.serviceInfo;
                    String id = normalizeComponentId(si.packageName + "/" + si.name);
                    if (id.isEmpty() || !seen.add(id)) {
                        continue;
                    }
                    ApplicationInfo ai = si.applicationInfo;
                    String appLabel = "";
                    String svcLabel = "";
                    boolean isSys = false;
                    boolean isUpdSys = false;
                    int targetSdk = -1;
                    if (ai != null) {
                        isSys = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                        isUpdSys = (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
                        targetSdk = ai.targetSdkVersion;
                        try {
                            CharSequence cs = pm.getApplicationLabel(ai);
                            appLabel = cs == null ? "" : cs.toString();
                        } catch (Throwable ignored) {
                        }
                    }
                    try {
                        CharSequence cs = si.loadLabel(pm);
                        svcLabel = cs == null ? "" : cs.toString();
                    } catch (Throwable ignored) {
                    }
                    int pkgState = -1;
                    int compState = -1;
                    try {
                        pkgState = pm.getApplicationEnabledSetting(si.packageName);
                    } catch (Throwable ignored) {
                    }
                    try {
                        compState = pm.getComponentEnabledSetting(
                                new ComponentName(si.packageName, si.name));
                    } catch (Throwable ignored) {
                    }
                    boolean hasMeta = si.metaData != null
                            && si.metaData.containsKey(ACCESSIBILITY_META_DATA_KEY);
                    snapshot.pmAllServices.add(new PmServiceRecord(
                            id,
                            appLabel,
                            svcLabel,
                            pkgState,
                            compState,
                            si.enabled,
                            si.exported,
                            si.permission,
                            hasMeta,
                            isSys,
                            isUpdSys,
                            targetSdk));
                }
            }
        } catch (Throwable t) {
            snapshot.pmError = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    /**
     * 通过已有 Root / Shizuku 权限调用系统侧 {@code pm query-services}，作为对照真值：
     * 1. 若某服务仅出现在 Shell 而 App 进程 {@code PackageManager} 查不到，说明该应用被包可见性
     *    （如 HMA 隐藏应用列表或 OEM「读取应用列表」权限限制）从本管理器视野中屏蔽。
     * 2. 无 Root/Shizuku 时直接跳过，不额外弹窗或申请权限。
     */
    private static void collectShellServices(Snapshot snapshot) {
        int permState = ShellUtil.getPermissionState();
        if (permState == ShellUtil.PERM_ROOT) {
            snapshot.shellSource = "Root";
        } else if (permState == ShellUtil.PERM_SHIZUKU) {
            snapshot.shellSource = "Shizuku";
        } else {
            snapshot.shellSource = "None";
            return;
        }
        Process process = null;
        try {
            process = ShellUtil.exec();
            DataOutputStream os = new DataOutputStream(process.getOutputStream());
            os.writeBytes("echo " + MARKER_ENABLED_START + "\n");
            os.writeBytes("pm query-services --components -a "
                    + AccessibilityService.SERVICE_INTERFACE + " 2>&1\n");
            os.writeBytes("echo " + MARKER_ALL_START + "\n");
            os.writeBytes("pm query-services --components --query-flags "
                    + SHELL_QUERY_FLAGS_ALL + " -a "
                    + AccessibilityService.SERVICE_INTERFACE + " 2>&1\n");
            os.writeBytes("echo " + MARKER_DONE + "\nexit\n");
            os.flush();
            os.close();

            StringBuilder enabledOut = new StringBuilder();
            StringBuilder allOut = new StringBuilder();
            int section = 0;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (MARKER_ENABLED_START.equals(trimmed)) {
                        section = 1;
                        continue;
                    }
                    if (MARKER_ALL_START.equals(trimmed)) {
                        section = 2;
                        continue;
                    }
                    if (MARKER_DONE.equals(trimmed)) {
                        section = 0;
                        continue;
                    }
                    if (section == 1) {
                        enabledOut.append(line).append('\n');
                    } else if (section == 2) {
                        allOut.append(line).append('\n');
                    }
                }
            }
            process.waitFor();

            snapshot.shellEnabledComponents.addAll(parsePmQueryServicesOutput(enabledOut.toString()));
            Set<String> parsedAll = parsePmQueryServicesOutput(allOut.toString());
            if (!parsedAll.isEmpty()) {
                snapshot.shellAllSupported = true;
                snapshot.shellAllComponents.addAll(parsedAll);
            } else {
                snapshot.shellAllSupported = false;
            }
        } catch (Throwable t) {
            snapshot.shellError = t.getClass().getSimpleName() + ": " + t.getMessage();
        } finally {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 跨 Android 5~17 兼容的 ServiceInfo 查询标志（替代误用的 MATCH_DEFAULT_ONLY）。 */
    @SuppressWarnings("deprecation")
    static int getServiceInfoCompatFlags() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            return PackageManager.MATCH_DISABLED_COMPONENTS
                    | PackageManager.MATCH_DIRECT_BOOT_AWARE
                    | PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
        }
        return PackageManager.GET_DISABLED_COMPONENTS;
    }

    /**
     * 规范化组件 ID（将短类名 {@code pkg/.Cls} 展开为 {@code pkg/pkg.Cls}），不依赖 Android Framework
     * 以便纯 JVM 单元测试可直接校验。
     */
    static String normalizeComponentId(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        int slash = trimmed.indexOf('/');
        if (slash <= 0 || slash >= trimmed.length() - 1) {
            return "";
        }
        // 包含空格或第二个斜杠的一律视为非组件行（例如异常堆栈、路径或提示文本）
        if (trimmed.indexOf(' ') >= 0 || trimmed.indexOf('\t') >= 0
                || trimmed.indexOf('/', slash + 1) >= 0) {
            return "";
        }
        String pkg = trimmed.substring(0, slash);
        String cls = trimmed.substring(slash + 1);
        if (pkg.isEmpty() || cls.isEmpty()) {
            return "";
        }
        if (cls.startsWith(".")) {
            cls = pkg + cls;
        }
        return pkg + "/" + cls;
    }

    static String shortenComponentId(String normalized) {
        if (normalized == null || normalized.isEmpty()) {
            return "";
        }
        int slash = normalized.indexOf('/');
        if (slash <= 0 || slash >= normalized.length() - 1) {
            return normalized;
        }
        String pkg = normalized.substring(0, slash);
        String cls = normalized.substring(slash + 1);
        if (cls.startsWith(pkg + ".")) {
            return pkg + "/" + cls.substring(pkg.length());
        }
        return normalized;
    }

    static String extractPackageName(String normalized) {
        if (normalized == null) {
            return "";
        }
        int slash = normalized.indexOf('/');
        return slash > 0 ? normalized.substring(0, slash) : "";
    }

    static String extractClassName(String normalized) {
        if (normalized == null) {
            return "";
        }
        int slash = normalized.indexOf('/');
        return slash > 0 && slash < normalized.length() - 1 ? normalized.substring(slash + 1) : "";
    }

    /**
     * 解析 {@code pm query-services --components ...} 的标准输出为规范化组件集合。
     * 自动过滤空行、Exception/Error 堆栈、Usage 提示及非组件行。
     */
    static Set<String> parsePmQueryServicesOutput(String output) {
        Set<String> result = new LinkedHashSet<>();
        if (output == null || output.isEmpty()) {
            return result;
        }
        for (String rawLine : output.split("\\r?\\n")) {
            String line = rawLine == null ? "" : rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("Exception") || line.startsWith("Error")
                    || line.startsWith("Warning") || line.startsWith("Usage")
                    || line.startsWith("at ") || line.startsWith("Caused by")) {
                continue;
            }
            String normalized = normalizeComponentId(line);
            if (!normalized.isEmpty()) {
                String pkg = extractPackageName(normalized);
                // Android 包名至少含有一个 '.'（或系统特殊包名 "android"）
                if (pkg.contains(".") || "android".equals(pkg)) {
                    result.add(normalized);
                }
            }
        }
        return result;
    }

    static String describeEnabledSetting(int state) {
        switch (state) {
            case PackageManager.COMPONENT_ENABLED_STATE_DEFAULT:
                return "DEFAULT";
            case PackageManager.COMPONENT_ENABLED_STATE_ENABLED:
                return "ENABLED";
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED:
                return "DISABLED";
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER:
                return "DISABLED_USER";
            case PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED:
                return "DISABLED_UNTIL_USED";
            case -1:
                return "ERR";
            default:
                return "STATE(" + state + ")";
        }
    }

    /**
     * 纯逻辑搜索匹配器（供 {@link MainActivity} 复用与单元测试覆盖）：
     * 同时匹配包名、完整类名、短类名、应用显示名与服务显示名（均不区分大小写）。
     */
    static boolean matchesSearchQuery(String query, String rawOrNormalizedId,
            String appLabel, String serviceLabel) {
        if (query == null) {
            return true;
        }
        String trimmed = query.trim();
        if (trimmed.isEmpty()) {
            return true;
        }
        String lowerQuery = trimmed.toLowerCase(Locale.ROOT);
        String normalized = normalizeComponentId(rawOrNormalizedId);
        if (normalized.isEmpty() && rawOrNormalizedId != null) {
            normalized = rawOrNormalizedId.trim();
        }
        String shortened = shortenComponentId(normalized);
        if (containsIgnoreCase(normalized, lowerQuery)
                || containsIgnoreCase(shortened, lowerQuery)
                || containsIgnoreCase(appLabel, lowerQuery)
                || containsIgnoreCase(serviceLabel, lowerQuery)) {
            return true;
        }
        return false;
    }

    private static boolean containsIgnoreCase(String text, String lowerQuery) {
        return text != null && !text.isEmpty()
                && text.toLowerCase(Locale.ROOT).contains(lowerQuery);
    }

    /** 将四层对照快照格式化为简洁、易排查的纯文本诊断段。 */
    static String formatReport(Snapshot snapshot) {
        StringBuilder sb = new StringBuilder();
        if (snapshot == null) {
            return "无快照数据\n";
        }

        Map<String, AmServiceRecord> amMap = new LinkedHashMap<>();
        int amUserCount = 0;
        for (AmServiceRecord rec : snapshot.amServices) {
            if (rec != null && rec.componentId != null && !rec.componentId.isEmpty()) {
                amMap.put(rec.componentId, rec);
                if (!rec.systemApp) {
                    amUserCount++;
                }
            }
        }
        int uiCount = snapshot.userOnly ? amUserCount : amMap.size();

        Map<String, PmServiceRecord> pmAllMap = new LinkedHashMap<>();
        for (PmServiceRecord rec : snapshot.pmAllServices) {
            if (rec != null && rec.componentId != null && !rec.componentId.isEmpty()) {
                pmAllMap.put(rec.componentId, rec);
            }
        }

        sb.append("包可见性: QUERY_ALL_PACKAGES=").append(snapshot.queryAllPackagesGranted);
        if (snapshot.visiblePkgError != null && !snapshot.visiblePkgError.isEmpty()) {
            sb.append("  可见应用查询失败=").append(snapshot.visiblePkgError);
        } else {
            sb.append("  可见应用总数=").append(snapshot.visiblePkgTotal)
                    .append(" (用户=").append(snapshot.visiblePkgUser)
                    .append(", 系统=").append(snapshot.visiblePkgSystem).append(')');
        }
        sb.append('\n');

        sb.append("列表过滤状态: useronly=").append(snapshot.userOnly)
                .append("  favorites_tab=").append(snapshot.favoritesTab).append('\n');

        sb.append("各层服务计数: AM=").append(amMap.size())
                .append(" (经useronly后=").append(uiCount).append(')')
                .append(" | App PM(启用)=").append(snapshot.pmEnabledComponents.size())
                .append(" | App PM(含禁用)=").append(pmAllMap.size());
        if (!"None".equals(snapshot.shellSource)) {
            sb.append(" | Shell(").append(snapshot.shellSource).append(") PM(启用)=")
                    .append(snapshot.shellEnabledComponents.size());
            if (snapshot.shellAllSupported) {
                sb.append(" / PM(含禁用)=").append(snapshot.shellAllComponents.size());
            } else {
                sb.append(" / PM(含禁用)=不支持");
            }
        } else {
            sb.append(" | Shell=未授权跳过");
        }
        sb.append('\n');

        if (snapshot.amError != null && !snapshot.amError.isEmpty()) {
            sb.append("[异常] AM 查询失败: ").append(snapshot.amError).append('\n');
        }
        if (snapshot.pmError != null && !snapshot.pmError.isEmpty()) {
            sb.append("[异常] App PM 查询失败: ").append(snapshot.pmError).append('\n');
        }
        if (snapshot.shellError != null && !snapshot.shellError.isEmpty()) {
            sb.append("[异常] Shell PM 查询失败: ").append(snapshot.shellError).append('\n');
        }

        // 差异 1：Shell 可见但 App PM 不可见（精准暴露 HMA 隐藏应用列表 / ColorOS 读取应用列表限制）
        if (!"None".equals(snapshot.shellSource)) {
            Set<String> shellUnion = new LinkedHashSet<>(snapshot.shellEnabledComponents);
            shellUnion.addAll(snapshot.shellAllComponents);
            List<String> hiddenFromApp = new ArrayList<>();
            for (String id : shellUnion) {
                if (!pmAllMap.containsKey(id)) {
                    hiddenFromApp.add(id);
                }
            }
            Collections.sort(hiddenFromApp);
            sb.append("\n--- 差异1: 仅 Shell(").append(snapshot.shellSource)
                    .append(") 可见但 App PM 不可见 (").append(hiddenFromApp.size())
                    .append(") [疑似 HMA 隐藏应用列表 / 包可见性拦截] ---\n");
            if (hiddenFromApp.isEmpty()) {
                sb.append("  (无)\n");
            } else {
                for (String id : hiddenFromApp) {
                    boolean shellEnabled = snapshot.shellEnabledComponents.contains(id);
                    boolean inAm = amMap.containsKey(id);
                    sb.append("  - ").append(shortenComponentId(id))
                            .append(" [shellEnabled=").append(shellEnabled)
                            .append(" inAM=").append(inAm).append("]\n");
                }
            }
        }

        // 差异 2：App PM 可见但 AM.getInstalledAccessibilityServiceList() 缺失
        List<PmServiceRecord> missingFromAm = new ArrayList<>();
        for (PmServiceRecord rec : pmAllMap.values()) {
            if (!amMap.containsKey(rec.componentId)) {
                missingFromAm.add(rec);
            }
        }
        Collections.sort(missingFromAm, Comparator.comparing(r -> r.componentId));
        sb.append("\n--- 差异2: App PM 可见但 AM 列表缺失 (").append(missingFromAm.size())
                .append(") [组件禁用 / 应用冻结 / 声明不全 / 系统 AMS 过滤] ---\n");
        if (missingFromAm.isEmpty()) {
            sb.append("  (无)\n");
        } else {
            for (PmServiceRecord rec : missingFromAm) {
                boolean pmEnabled = snapshot.pmEnabledComponents.contains(rec.componentId);
                boolean permOk = BIND_ACCESSIBILITY_PERMISSION.equals(rec.permission);
                boolean suspiciousAmsFilter = pmEnabled && permOk && rec.hasA11yMeta;
                sb.append("  - ").append(shortenComponentId(rec.componentId));
                if (suspiciousAmsFilter) {
                    sb.append(" [!]");
                }
                sb.append(" | app=\"").append(sanitize(rec.appLabel)).append('"')
                        .append(" pmEnabled=").append(pmEnabled)
                        .append(" pkgState=").append(describeEnabledSetting(rec.pkgEnabledSetting))
                        .append(" compState=").append(describeEnabledSetting(rec.compEnabledSetting))
                        .append(" manifestEn=").append(rec.manifestEnabled)
                        .append(" exported=").append(rec.exported)
                        .append(" perm=").append(permOk ? "OK" : (rec.permission == null ? "null" : rec.permission))
                        .append(" meta=").append(rec.hasA11yMeta)
                        .append(" sys=").append(rec.systemApp)
                        .append(" sdk=").append(rec.targetSdk)
                        .append('\n');
            }
        }

        // 完整 AM 列表（用于确认是否改名/隐藏在其它名称下，或标签读取报错）
        List<AmServiceRecord> sortedAm = new ArrayList<>(amMap.values());
        Collections.sort(sortedAm, Comparator.comparing(r -> r.componentId));
        sb.append("\n--- App AM.getInstalledAccessibilityServiceList() 明细 (")
                .append(sortedAm.size()).append(") ---\n");
        if (sortedAm.isEmpty()) {
            sb.append("  (空)\n");
        } else {
            for (AmServiceRecord rec : sortedAm) {
                sb.append("  - ").append(shortenComponentId(rec.componentId))
                        .append(" | \"").append(sanitize(rec.appLabel));
                if (rec.serviceLabel != null && !rec.serviceLabel.isEmpty()
                        && !rec.serviceLabel.equals(rec.appLabel)) {
                    sb.append(" / ").append(sanitize(rec.serviceLabel));
                }
                sb.append("\" [").append(rec.systemApp ? (rec.updatedSystemApp ? "updSys" : "sys") : "user")
                        .append(" sdk=").append(rec.targetSdk).append(']');
                if (rec.labelError != null && !rec.labelError.isEmpty()) {
                    sb.append(" [err=").append(rec.labelError).append(']');
                }
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private static String sanitize(String s) {
        if (s == null) {
            return "";
        }
        return s.replace('\n', ' ').replace('\r', ' ').trim();
    }
}
