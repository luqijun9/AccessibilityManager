package com.accessibilitymanager;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AlertDialog;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.graphics.Typeface;
import android.view.MenuItem;
import android.view.View;
import android.view.WindowManager;
import android.view.WindowInsetsController;
import android.view.accessibility.AccessibilityManager;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import com.google.android.material.materialswitch.MaterialSwitch;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Collections;
import java.util.List;
import java.util.ArrayList;
import android.widget.ListView;
import android.widget.BaseAdapter;
import android.view.ViewGroup;
import rikka.shizuku.Shizuku;

public class SettingsActivity extends AppCompatActivity {

    private SharedPreferences sp;
    private View rootView;
    private final android.util.LruCache<String, android.graphics.drawable.Drawable> mIconCache = new android.util.LruCache<>(30);

    // 子项视图引用
    private MaterialSwitch switchBoot, switchToast, switchUserOnly, switchCompactList, switchHide, switchDelayDaemon, switchManualCloseDaemon;
    private View compactListRow, manualCloseDaemonLayout;
    private MaterialSwitch switchCrashFix, switchUnlockCrashCheck, switchNotifyCrashCheck, switchFixMode;
    private MaterialSwitch switchPeriodicCheck, switchWakeIdle, switchIgnoreSystemCrash;
    private MaterialSwitch switchAutoUpdate;
    private MaterialSwitch switchPauseInPowerSave, switchHideA11y;
    private View modeCardLsposed, modeCardNormal, lsposedFeaturesSectionContainer;
    private android.widget.RadioButton modeNormalRadio, modeLsposedRadio;
    private TextView modeNormalTitle, modeNormalDesc, modeLsposedTitle;
    private View pauseInPowerSaveRow, crashFixRow, crashFixFixmodeDivider, fixmodeRow, crashFixSectionContainer;
    private View hideA11yRow, hideA11yAppsLayout, hideA11yAppsBtn,
            hideA11ySpoofLayout, hideA11ySpoofBtn,
            hideA11yVisibleServicesLayout, hideA11yVisibleServicesBtn,
            hideA11ySelfTestLayout, hideA11ySelfTestBtn;
    private LinearLayout workModeFixmodeSlot, normalModeFixmodeSlot;
    private LinearLayout workModeIgnoreSystemSlot, normalModeIgnoreSystemSlot, workModePowerSaveSlot;
    private View ignoreSystemWrapper;
    private TextView ignoreSystemTitle, ignoreSystemDesc;
    private TextView lsposedModuleBadge, lsposedModuleStatus, lsposedSwitchHint,
            modeLsposedSelected, modeNormalSelected, fixmodeDesc, hideA11yDesc, hideA11yAppsDesc,
            hideA11ySpoofDesc, hideA11yVisibleServicesDesc, hideA11ySelfTestDesc, pauseInPowerSaveDesc;
    private boolean mHideStatsLoaded = false;
    private String mCachedVisibleEffectiveServices = "";
    private String mCachedVisibleEffectiveLabels = "";
    private String mCachedVisibleRecommendedLabels = "";
    private int mCachedVisibleConfiguredCount = 0;
    private int mCachedVisibleMissingCount = 0;
    private View debugToolsRow;
    private TextView debugToolsStatus;
    private android.widget.CompoundButton.OnCheckedChangeListener mCrashFixListener;
    private android.widget.CompoundButton.OnCheckedChangeListener mNotifyCrashCheckListener;
    private android.widget.CompoundButton.OnCheckedChangeListener mHideA11yListener;
    private LinearLayout crashDependentLayout, fixmodeServicesLayout, periodicSubLayout,
            notifyCrashEnableLayout, notifyCrashAppsLayout;
    private View fixmodeServicesBtn, notifyCrashAppsBtn;
    private View fixmodeWrapper, periodicWrapper, notifyCrashWrapper;
    private TextView intervalLabel, notifyCustomBtn, crashTutorialBtn, aboutBtn, checkUpdateBtn,
            notifyCrashAppsDesc;
    private View btnThemeColor;
    private TextView tvThemeDesc;

    // Shizuku / 通知使用权权限状态
    private boolean mPendingCrashFixRequest = false;
    private boolean mPendingFixModeRequest = false;
    private boolean mPendingNotifyListenerRequest = false;
    private boolean night;
    private final android.database.ContentObserver mModuleLoadedObserver =
            new android.database.ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    refreshLsposedModeUi();
                }
            };

    private final Shizuku.OnRequestPermissionResultListener mShizukuListener = (requestCode, grantResult) -> {
        LogUtil.log(this, "[权限] SettingsActivity Shizuku回调, grantResult=" + grantResult
                + (grantResult == PackageManager.PERMISSION_GRANTED ? "(授权成功)" : "(拒绝)")
                + ", " + ShellUtil.shizukuDiag()
                + ", pendingCrashFix=" + mPendingCrashFixRequest
                + ", pendingFixMode=" + mPendingFixModeRequest);
        ShellUtil.logShizukuState(SettingsActivity.this, "授权回调");
        if (mPendingCrashFixRequest) {
            mPendingCrashFixRequest = false;
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                // 通过 Shizuku 授予 DUMP 权限，必须校验命令执行结果，
                // 授予失败时不能启用崩溃修复（否则显示"已授权"但实际没有 DUMP 权限）
                boolean granted = false;
                int exitCode = -1;
                String errText = "";
                try {
                    if (!Shizuku.pingBinder()) {
                        LogUtil.log(this, "[权限] Shizuku 授予 DUMP 失败: binder未连接");
                    } else {
                        Process p = Shizuku.newProcess(
                                new String[] { "sh" }, null, null);
                        java.io.OutputStream out = p.getOutputStream();
                        out.write(("pm grant " + getPackageName()
                                + " android.permission.DUMP\nexit\n").getBytes());
                        out.flush();
                        out.close();
                        // pm grant 的报错在 stderr，必须记下来才能判断"激活失败"的真实原因
                        errText = ShellUtil.readProcessError(p);
                        p.waitFor();
                        exitCode = p.exitValue();
                        granted = exitCode == 0;
                    }
                } catch (Throwable t) {
                    LogUtil.log(this, "[权限] Shizuku 授予 DUMP 失败: " + t);
                }
                ShellUtil.reset();
                if (granted && ShellUtil.hasDumpPermission(this)) {
                    LogUtil.log(this, "[权限] DUMP 授予成功, exitCode=" + exitCode);
                    Toast.makeText(SettingsActivity.this, "成功激活", Toast.LENGTH_SHORT).show();
                    enableCrashFix(false);
                } else {
                    LogUtil.log(this, "[权限] DUMP 授予失败, exitCode=" + exitCode
                            + ", stderr=" + (errText.isEmpty() ? "无" : errText)
                            + ", 已回滚：不启用崩溃修复");
                    ShellUtil.logShizukuState(SettingsActivity.this, "激活结果(失败)");
                    Toast.makeText(this, "激活失败，未能授予 DUMP 权限", Toast.LENGTH_SHORT).show();
                }
            } else {
                Toast.makeText(this, "获取Shizuku权限失败", Toast.LENGTH_SHORT).show();
            }
        }
        if (mPendingFixModeRequest) {
            mPendingFixModeRequest = false;
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                LogUtil.log(this, "[权限] Shizuku 已授权，启用强杀模式");
                enableFixMode();
            } else {
                ShellUtil.reset();
                LogUtil.log(this, "[权限] Shizuku 授权被拒绝");
                Toast.makeText(this, "获取Shizuku权限失败，强杀模式未开启", Toast.LENGTH_SHORT).show();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        ThemeUtils.applyTheme(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        int nightMode = getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        night = nightMode == android.content.res.Configuration.UI_MODE_NIGHT_YES;

        sp = getSharedPreferences("data", 0);
        rootView = findViewById(android.R.id.content);

        initToolbar();
        initViews();
        loadValues();
        setupListeners();

        if (getIntent().getBooleanExtra("scroll_to_crash_fix", false)) {
            View targetView = findViewById(R.id.section_crash_fix);
            android.widget.ScrollView scrollView = findViewById(R.id.settings_scroll_view);
            if (targetView != null && scrollView != null) {
                scrollView.post(() -> scrollView.smoothScrollTo(0, targetView.getTop()));
            }
        }
    }

    @Override
    public void finish() {
        super.finish();
        overridePendingTransition(R.anim.slide_in_left, R.anim.slide_out_right);
    }

    @Override
    public void onBackPressed() {
        super.onBackPressed();
        overridePendingTransition(R.anim.slide_in_left, R.anim.slide_out_right);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Shizuku.addRequestPermissionResultListener(mShizukuListener);
        }
        try {
            getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(ModuleConfig.KEY_LOADED), false, mModuleLoadedObserver);
            getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor(ModuleConfig.KEY_CMD_ACK), false, mModuleLoadedObserver);
        } catch (Throwable ignored) {
        }
        ModuleConfig.requestModuleHeartbeat(this);
        refreshLsposedModeUi();
        requestHideStatsForUi();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Shizuku.removeRequestPermissionResultListener(mShizukuListener);
        }
        try {
            getContentResolver().unregisterContentObserver(mModuleLoadedObserver);
        } catch (Throwable ignored) {
        }
    }

    // ========== 初始化 ==========

    private void initToolbar() {
        androidx.appcompat.widget.Toolbar toolbar = findViewById(R.id.toolbar);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            toolbar.setNavigationIcon(R.drawable.ic_back_arrow);
        }
        toolbar.setNavigationOnClickListener(v -> finish());

        toolbar.setPaddingRelative(
                toolbar.getPaddingStart(),
                toolbar.getPaddingTop(),
                (int) (8 * getResources().getDisplayMetrics().density + 0.5f),
                toolbar.getPaddingBottom());

        toolbar.inflateMenu(R.menu.settings_menu);
        toolbar.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == R.id.viewlog) {
                startActivity(new Intent(this, LogActivity.class));
                overridePendingTransition(R.anim.slide_in_right, R.anim.slide_out_left);
                return true;
            }
            return false;
        });

        if (!night) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsetsController controller = getWindow().getInsetsController();
                if (controller != null) {
                    controller.setSystemBarsAppearance(
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
                    controller.setSystemBarsAppearance(
                            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                }
            } else {
                getWindow().getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                                | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            }
        }

        // 与主界面保持一致的透明状态栏/导航栏配置，消除系统栏遮罩及底部对比度色带
        android.view.Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setNavigationBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.setStatusBarColor(Color.TRANSPARENT);
            window.setNavigationBarColor(Color.TRANSPARENT);
        }
    }

    private void initViews() {
        switchBoot = findViewById(R.id.boot);
        switchToast = findViewById(R.id.toast);
        switchUserOnly = findViewById(R.id.useronly);
        switchCompactList = findViewById(R.id.compact_list);
        compactListRow = findViewById(R.id.compact_list_row);
        switchHide = findViewById(R.id.hide);
        switchDelayDaemon = findViewById(R.id.delay_daemon);
        switchManualCloseDaemon = findViewById(R.id.manual_close_daemon);
        manualCloseDaemonLayout = findViewById(R.id.manual_close_daemon_layout);
        switchCrashFix = findViewById(R.id.crashfix);
        crashFixSectionContainer = findViewById(R.id.crash_fix_section_container);
        crashFixRow = findViewById(R.id.crashfix_row);
        crashFixFixmodeDivider = findViewById(R.id.crashfix_fixmode_divider);
        workModeFixmodeSlot = findViewById(R.id.work_mode_fixmode_slot);
        normalModeFixmodeSlot = findViewById(R.id.normal_mode_fixmode_slot);
        workModeIgnoreSystemSlot = findViewById(R.id.work_mode_ignore_system_slot);
        normalModeIgnoreSystemSlot = findViewById(R.id.normal_mode_ignore_system_slot);
        workModePowerSaveSlot = findViewById(R.id.work_mode_power_save_slot);
        pauseInPowerSaveRow = findViewById(R.id.pause_in_power_save_row);
        pauseInPowerSaveDesc = findViewById(R.id.pause_in_power_save_desc);
        switchPauseInPowerSave = findViewById(R.id.pause_in_power_save);
        if (pauseInPowerSaveDesc != null) {
            pauseInPowerSaveDesc.setText(isColorOsSuperPowerDevice()
                    ? "开启省电模式时暂停自动保活，关闭后恢复并自动检查崩溃服务（ColorOS 系超级省电默认自动暂停与恢复）"
                    : "开启省电模式时暂停自动保活，关闭后恢复并自动检查崩溃服务");
        }
        ignoreSystemWrapper = findViewById(R.id.ignore_system_wrapper);
        ignoreSystemTitle = findViewById(R.id.ignore_system_title);
        ignoreSystemDesc = findViewById(R.id.ignore_system_desc);
        modeCardLsposed = findViewById(R.id.mode_card_lsposed);
        modeCardNormal = findViewById(R.id.mode_card_normal);
        modeNormalRadio = findViewById(R.id.mode_normal_radio);
        modeLsposedRadio = findViewById(R.id.mode_lsposed_radio);
        modeNormalTitle = findViewById(R.id.mode_normal_title);
        modeNormalDesc = findViewById(R.id.mode_normal_desc);
        modeLsposedTitle = findViewById(R.id.mode_lsposed_title);
        modeLsposedSelected = findViewById(R.id.mode_lsposed_selected);
        modeNormalSelected = findViewById(R.id.mode_normal_selected);
        lsposedModuleBadge = findViewById(R.id.lsposed_module_badge);
        lsposedModuleStatus = findViewById(R.id.lsposed_module_status);
        lsposedSwitchHint = findViewById(R.id.lsposed_switch_hint);
        lsposedFeaturesSectionContainer = findViewById(R.id.lsposed_features_section_container);
        hideA11yRow = findViewById(R.id.hide_a11y_row);
        switchHideA11y = findViewById(R.id.hide_a11y_switch);
        hideA11yDesc = findViewById(R.id.hide_a11y_desc);
        hideA11yAppsLayout = findViewById(R.id.hide_a11y_apps_layout);
        hideA11yAppsDesc = findViewById(R.id.hide_a11y_apps_desc);
        hideA11yAppsBtn = findViewById(R.id.hide_a11y_apps_btn);
        hideA11ySpoofLayout = findViewById(R.id.hide_a11y_spoof_layout);
        hideA11ySpoofDesc = findViewById(R.id.hide_a11y_spoof_desc);
        hideA11ySpoofBtn = findViewById(R.id.hide_a11y_spoof_btn);
        hideA11yVisibleServicesLayout = findViewById(R.id.hide_a11y_visible_services_layout);
        hideA11yVisibleServicesDesc = findViewById(R.id.hide_a11y_visible_services_desc);
        hideA11yVisibleServicesBtn = findViewById(R.id.hide_a11y_visible_services_btn);
        hideA11ySelfTestLayout = findViewById(R.id.hide_a11y_self_test_layout);
        hideA11ySelfTestDesc = findViewById(R.id.hide_a11y_self_test_desc);
        hideA11ySelfTestBtn = findViewById(R.id.hide_a11y_self_test_btn);
        debugToolsRow = findViewById(R.id.debug_tools_row);
        debugToolsStatus = findViewById(R.id.debug_tools_status);
        switchUnlockCrashCheck = findViewById(R.id.unlock_crash_check);
        switchNotifyCrashCheck = findViewById(R.id.notify_crash_check);
        notifyCrashWrapper = findViewById(R.id.notify_crash_wrapper);
        notifyCrashEnableLayout = findViewById(R.id.notify_crash_enable_layout);
        notifyCrashAppsLayout = findViewById(R.id.notify_crash_apps_layout);
        notifyCrashAppsBtn = findViewById(R.id.notify_crash_apps_btn);
        notifyCrashAppsDesc = findViewById(R.id.notify_crash_apps_desc);
        switchFixMode = findViewById(R.id.fixmode);
        fixmodeRow = findViewById(R.id.fixmode_row);
        fixmodeDesc = findViewById(R.id.fixmode_desc);
        switchPeriodicCheck = findViewById(R.id.periodic_check);
        switchWakeIdle = findViewById(R.id.periodic_check_wake_idle);
        switchIgnoreSystemCrash = findViewById(R.id.ignore_system_crash);
        switchAutoUpdate = findViewById(R.id.auto_update);
        crashDependentLayout = findViewById(R.id.crash_dependent_layout);
        fixmodeServicesLayout = findViewById(R.id.fixmode_services_layout);
        periodicSubLayout = findViewById(R.id.periodic_sub_layout);
        fixmodeServicesBtn = findViewById(R.id.fixmode_services_btn);
        intervalLabel = findViewById(R.id.periodic_interval_label);
        notifyCustomBtn = findViewById(R.id.notify_custom_btn);
        crashTutorialBtn = findViewById(R.id.crash_tutorial_btn);
        aboutBtn = findViewById(R.id.about_btn);
        checkUpdateBtn = findViewById(R.id.check_update_btn);
        btnThemeColor = findViewById(R.id.btn_theme_color);
        tvThemeDesc = findViewById(R.id.tv_theme_desc);
        fixmodeWrapper = findViewById(R.id.fixmode_wrapper);
        periodicWrapper = findViewById(R.id.periodic_wrapper);
    }

    private void loadValues() {
        switchBoot.setChecked(sp.getBoolean("boot", true));
        switchAutoUpdate.setChecked(sp.getBoolean("auto_update", true));
        switchToast.setChecked(sp.getBoolean("toast", true));
        switchUserOnly.setChecked(sp.getBoolean("useronly", false));
        switchCompactList.setChecked(sp.getBoolean(MainActivity.KEY_COMPACT_LIST, false));
        switchHide.setChecked(sp.getBoolean("hide", false));
        switchDelayDaemon.setChecked(sp.getBoolean("delay_daemon", false));
        switchManualCloseDaemon.setChecked(sp.getBoolean("manual_close_daemon", false));
        boolean lsposedMode = sp.getBoolean("lsposed_mode", false);
        switchCrashFix.setChecked(!lsposedMode && sp.getBoolean("crashfix", false));
        switchUnlockCrashCheck.setChecked(sp.getBoolean("unlock_crash_check", false));
        switchNotifyCrashCheck.setChecked(sp.getBoolean(NotificationMonitorService.KEY_NOTIFY_CRASH_CHECK, false));
        updateNotifyCrashAppsDesc();
        boolean fixMode = sp.getBoolean("fixmode", false);
        switchFixMode.setChecked(fixMode);
        switchPeriodicCheck.setChecked(sp.getBoolean("periodic_check", false));
        switchWakeIdle.setChecked(sp.getBoolean("periodic_check_wake_idle", true));
        boolean ignoreSystem = sp.getBoolean("ignore_system_crash_trigger", true);
        switchIgnoreSystemCrash.setChecked(ignoreSystem);
        if (lsposedMode && ModuleConfig.isIgnoreSystem(this) != ignoreSystem) {
            // 设置页每次 onCreate 都会走到这里；仅在模块当前值确实不同时才下发，
            // 避免重复出现“模块已生效忽略系统应用配置”日志与无意义的回执广播。
            ModuleConfig.setIgnoreSystem(this, ignoreSystem);
        }
        boolean pauseInPowerSave = sp.getBoolean("pause_in_power_save", false);
        if (switchPauseInPowerSave != null) {
            switchPauseInPowerSave.setChecked(pauseInPowerSave);
        }
        if (lsposedMode && ModuleConfig.isPauseInPowerSave(this) != pauseInPowerSave) {
            ModuleConfig.setPauseInPowerSave(this, pauseInPowerSave);
        }
        boolean hideEnable = sp.getBoolean(ModuleConfig.PREF_HIDE_ENABLE, false);
        String hidePackages = sp.getString(ModuleConfig.PREF_HIDE_PACKAGES, "");
        String hideSpoofPackages = sp.getString(ModuleConfig.PREF_HIDE_SPOOF_PACKAGES, "");
        String hideVisibleMode = ModuleConfig.normalizeVisibleMode(
                sp.getString(ModuleConfig.PREF_HIDE_VISIBLE_MODE, ModuleConfig.VISIBLE_MODE_AUTO));
        String hideVisibleServices = ModuleConfig.formatVisibleServices(
                ModuleConfig.parseVisibleServices(
                        sp.getString(ModuleConfig.PREF_HIDE_VISIBLE_SERVICES, "")));
        if (switchHideA11y != null) {
            switchHideA11y.setChecked(hideEnable);
        }
        if (lsposedMode
                && (ModuleConfig.isHideEnabled(this) != hideEnable
                || !ModuleConfig.formatHidePackages(ModuleConfig.parseHidePackages(hidePackages))
                        .equals(ModuleConfig.getHidePackages(this))
                || !ModuleConfig.formatHidePackages(ModuleConfig.parseHidePackages(hideSpoofPackages))
                        .equals(ModuleConfig.getHideSpoofPackages(this))
                || !hideVisibleMode.equals(ModuleConfig.getHideVisibleMode(this))
                || !hideVisibleServices.equals(ModuleConfig.getHideVisibleServices(this)))) {
            ModuleConfig.setHideConfig(this, hideEnable, hidePackages, hideSpoofPackages,
                    hideVisibleMode, hideVisibleServices);
        }
        refreshHideA11yUi();
        intervalLabel.setText(sp.getInt("periodic_check_interval", 10) + "分钟");

        SharedPreferences mainSp = getSharedPreferences("Main", Context.MODE_PRIVATE);
        String theme = mainSp.getString(ThemeUtils.PREF_THEME, ThemeUtils.THEME_BLUE);
        switch (theme) {
            case ThemeUtils.THEME_GREEN:
                tvThemeDesc.setText("护眼绿");
                break;
            case ThemeUtils.THEME_PURPLE:
                tvThemeDesc.setText("优雅紫");
                break;
            case ThemeUtils.THEME_BLUE:
                tvThemeDesc.setText("经典蓝");
                break;
            case ThemeUtils.THEME_DYNAMIC:
            default:
                tvThemeDesc.setText("跟随系统 (莫奈取色)");
                break;
        }

        refreshCrashFixDependent();
        refreshLsposedModeUi();
    }

    // ========== 事件绑定 ==========

    private void setupListeners() {
        btnThemeColor.setOnClickListener(v -> showThemeDialog());

        switchBoot.setOnCheckedChangeListener((btn, checked) -> sp.edit().putBoolean("boot", checked).apply());

        switchToast.setOnCheckedChangeListener((btn, checked) -> {
            sp.edit().putBoolean("toast", checked).apply();
            ModuleConfig.setToastEnabled(SettingsActivity.this, checked);
        });

        switchUserOnly.setOnCheckedChangeListener((btn, checked) -> sp.edit().putBoolean("useronly", checked).apply());
        if (switchUserOnly.getParent() instanceof View) {
            ((View) switchUserOnly.getParent()).setOnClickListener(v -> switchUserOnly.toggle());
        }

        switchCompactList.setOnCheckedChangeListener((btn, checked) ->
                sp.edit().putBoolean(MainActivity.KEY_COMPACT_LIST, checked).apply());
        if (compactListRow != null) {
            compactListRow.setOnClickListener(v -> switchCompactList.toggle());
        }

        switchHide.setOnCheckedChangeListener((btn, checked) -> {
            sp.edit().putBoolean("hide", checked).apply();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                java.util.List<android.app.ActivityManager.AppTask> tasks = ((android.app.ActivityManager) getSystemService(
                        Context.ACTIVITY_SERVICE))
                        .getAppTasks();
                if (!tasks.isEmpty())
                    tasks.get(0).setExcludeFromRecents(checked);
            }
        });

        switchDelayDaemon
                .setOnCheckedChangeListener((btn, checked) -> sp.edit().putBoolean("delay_daemon", checked).apply());

        switchManualCloseDaemon
                .setOnCheckedChangeListener((btn, checked) -> sp.edit().putBoolean("manual_close_daemon", checked).apply());

        if (manualCloseDaemonLayout != null) {
            manualCloseDaemonLayout.setOnClickListener(v -> switchManualCloseDaemon.toggle());
        }

        // 崩溃服务检测总开关
        mCrashFixListener = (btn, checked) -> {
            if (checked && sp.getBoolean("lsposed_mode", false)) {
                setCrashFixCheckedSilently(false);
                Toast.makeText(this, "LSPosed 模块模式下由模块接管崩溃修复",
                        Toast.LENGTH_SHORT).show();
                return;
            }
            if (checked && !ShellUtil.hasDumpPermission(SettingsActivity.this)) {
                setCrashFixCheckedSilently(false);
                showDumpPermissionDialog();
                return;
            }
            sp.edit().putBoolean("crashfix", checked)
                    .putBoolean("crashfix_auto_disabled", false).apply();
            if (checked) {
                TimerReceiver.scheduleNext(SettingsActivity.this);
            } else {
                TimerReceiver.cancel(SettingsActivity.this, "崩溃修复已关闭");
            }
            refreshCrashFixDependent();
        };
        switchCrashFix.setOnCheckedChangeListener(mCrashFixListener);
        if (crashFixRow != null) {
            crashFixRow.setOnClickListener(v -> switchCrashFix.toggle());
        }

        // 工作模式双态卡片切换
        if (modeCardLsposed != null) {
            modeCardLsposed.setOnClickListener(v -> {
                boolean alreadyLsposed = sp.getBoolean("lsposed_mode", false);
                if (alreadyLsposed) {
                    if (!ModuleConfig.isModuleLoaded(SettingsActivity.this)) {
                        ModuleConfig.requestModuleHeartbeat(SettingsActivity.this, this::refreshLsposedModeUi);
                        ModuleConfig.showLsposedNotActivatedDialog(SettingsActivity.this, null);
                    }
                    return;
                }
                handleLsposedModeChanged(true);
            });
        }
        if (modeCardNormal != null) {
            modeCardNormal.setOnClickListener(v -> {
                if (!sp.getBoolean("lsposed_mode", false)) {
                    return;
                }
                handleLsposedModeChanged(false);
            });
        }
        if (lsposedModuleBadge != null) {
            lsposedModuleBadge.setOnClickListener(v -> {
                if (ModuleConfig.isModuleLoaded(SettingsActivity.this)) {
                    Toast.makeText(SettingsActivity.this,
                            "LSPosed 模块已在本次开机正常加载生效（支持自动热重载）",
                            Toast.LENGTH_SHORT).show();
                } else {
                    ModuleConfig.requestModuleHeartbeat(SettingsActivity.this, this::refreshLsposedModeUi);
                    ModuleConfig.showLsposedNotActivatedDialog(SettingsActivity.this, null);
                }
            });
        }

        // 防无障碍检测（隐藏全部服务 + 仅显示指定服务 + 向应用显示的服务）
        mHideA11yListener = (btn, checked) -> {
            sp.edit().putBoolean(ModuleConfig.PREF_HIDE_ENABLE, checked).apply();
            syncCurrentHideConfigToModule();
            refreshHideA11yUi();
        };
        if (switchHideA11y != null) {
            switchHideA11y.setOnCheckedChangeListener(mHideA11yListener);
        }
        if (hideA11yRow != null && switchHideA11y != null) {
            hideA11yRow.setOnClickListener(v -> switchHideA11y.toggle());
        }
        if (hideA11yAppsLayout != null) {
            hideA11yAppsLayout.setOnClickListener(v -> showHideAccessibilityAppsDialog(false));
        }
        if (hideA11yAppsBtn != null) {
            hideA11yAppsBtn.setOnClickListener(v -> showHideAccessibilityAppsDialog(false));
        }
        if (hideA11ySpoofLayout != null) {
            hideA11ySpoofLayout.setOnClickListener(v -> showHideAccessibilityAppsDialog(true));
        }
        if (hideA11ySpoofBtn != null) {
            hideA11ySpoofBtn.setOnClickListener(v -> showHideAccessibilityAppsDialog(true));
        }
        if (hideA11yVisibleServicesLayout != null) {
            hideA11yVisibleServicesLayout.setOnClickListener(v -> showVisibleServicesDialog());
        }
        if (hideA11yVisibleServicesBtn != null) {
            hideA11yVisibleServicesBtn.setOnClickListener(v -> showVisibleServicesDialog());
        }
        if (hideA11ySelfTestLayout != null) {
            hideA11ySelfTestLayout.setOnClickListener(v -> runHideAccessibilitySelfTest());
        }
        if (hideA11ySelfTestBtn != null) {
            hideA11ySelfTestBtn.setOnClickListener(v -> runHideAccessibilitySelfTest());
        }

        if (switchPauseInPowerSave != null) {
            switchPauseInPowerSave.setOnCheckedChangeListener((btn, checked) -> {
                sp.edit().putBoolean("pause_in_power_save", checked).apply();
                ModuleConfig.setPauseInPowerSave(SettingsActivity.this, checked);
            });
        }
        if (pauseInPowerSaveRow != null && switchPauseInPowerSave != null) {
            pauseInPowerSaveRow.setOnClickListener(v -> switchPauseInPowerSave.toggle());
        }
        debugToolsRow.setOnClickListener(v -> showDebugToolsDialog());

        // 解锁检测
        final MaterialSwitch unlockCrashCheckRef = switchUnlockCrashCheck;
        final android.widget.CompoundButton.OnCheckedChangeListener[] unlockListenerHolder = new android.widget.CompoundButton.OnCheckedChangeListener[1];
        unlockListenerHolder[0] = (btn, checked) -> {
            if (checked && !sp.getBoolean("unlock_crash_dialog_dismissed", false)) {
                String ownServiceId = new ComponentName(SettingsActivity.this,
                        MyAccessibilityService.class).flattenToString();
                String sv = Settings.Secure.getString(getContentResolver(),
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
                if (sv == null)
                    sv = "";
                String daemon = sp.getString("daemon", "");
                if (isServiceEnabled(ownServiceId, sv) && containsService(daemon, ownServiceId)) {
                    sp.edit().putBoolean("unlock_crash_check", true).apply();
                    return;
                }

                final android.app.Dialog unlockDialog = new android.app.Dialog(this);
                unlockDialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
                View dv = getLayoutInflater().inflate(R.layout.dialog_unlock_check, null);
                unlockDialog.setContentView(dv);
                android.view.Window w = unlockDialog.getWindow();
                if (w != null) {
                    w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                            android.graphics.Color.TRANSPARENT));
                    android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                    int marginPx = (int) (16 * dm.density + 0.5f);
                    android.view.WindowManager.LayoutParams lp = w.getAttributes();
                    lp.width = dm.widthPixels - marginPx * 2;
                    lp.height = android.view.WindowManager.LayoutParams.WRAP_CONTENT;
                    w.setAttributes(lp);
                }

                // 构建带粗体的消息
                String rawMsg = "由于部分系统限制可能导致无法进行解锁检测，请进行以下操作查看是否能正常接收解锁广播:\n\n"
                        + "回到主界面后进行锁屏和解锁操作，打开管理器并点击日志，查看是否有\"收到USER_PRESENT广播\"的日志\n\n"
                        + "如果有则不需要额外操作，否则请使用以下方案其中之一：\n"
                        + "① 开启无障碍管理器的无障碍服务\n"
                        + "② 开启无障碍管理器的自启动权限\n\n"
                        + "现在是否要开启并保活管理器的无障碍服务？";
                SpannableString msg = new SpannableString(rawMsg);
                int idx1 = rawMsg.indexOf("回到主界面");
                int idx2 = rawMsg.indexOf("锁屏和解锁");
                int idx3 = rawMsg.indexOf("收到USER_PRESENT广播");
                if (idx1 >= 0)
                    msg.setSpan(new StyleSpan(Typeface.BOLD), idx1, idx1 + 5,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (idx2 >= 0)
                    msg.setSpan(new StyleSpan(Typeface.BOLD), idx2, idx2 + 5,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (idx3 >= 0)
                    msg.setSpan(new StyleSpan(Typeface.BOLD), idx3, idx3 + 17,
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);

                ((TextView) dv.findViewById(R.id.unlock_msg)).setText(msg);

                dv.findViewById(R.id.unlock_btn_negative).setOnClickListener(v -> {
                    sp.edit().putBoolean("unlock_crash_check", true).apply();
                    unlockCrashCheckRef.setOnCheckedChangeListener(null);
                    unlockCrashCheckRef.setChecked(true);
                    unlockCrashCheckRef.setOnCheckedChangeListener(unlockListenerHolder[0]);
                    unlockDialog.dismiss();
                });
                dv.findViewById(R.id.unlock_btn_neutral).setOnClickListener(v -> {
                    sp.edit().putBoolean("unlock_crash_dialog_dismissed", true).apply();
                    sp.edit().putBoolean("unlock_crash_check", true).apply();
                    unlockCrashCheckRef.setOnCheckedChangeListener(null);
                    unlockCrashCheckRef.setChecked(true);
                    unlockCrashCheckRef.setOnCheckedChangeListener(unlockListenerHolder[0]);
                    unlockDialog.dismiss();
                });
                dv.findViewById(R.id.unlock_btn_positive).setOnClickListener(v -> {
                    sp.edit().putBoolean("unlock_crash_check", true).apply();
                    unlockCrashCheckRef.setOnCheckedChangeListener(null);
                    unlockCrashCheckRef.setChecked(true);
                    unlockCrashCheckRef.setOnCheckedChangeListener(unlockListenerHolder[0]);
                    unlockDialog.dismiss();
                    if (checkWriteSecurePermission()) {
                        Toast.makeText(SettingsActivity.this,
                                "需要授予安全设置写入权限才能开启无障碍服务", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    String s = Settings.Secure.getString(getContentResolver(),
                            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
                    if (s == null)
                        s = "";
                    if (!isServiceEnabled(ownServiceId, s)) {
                        Settings.Secure.putString(getContentResolver(),
                                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                                ownServiceId + ":" + s);
                    }
                    if (!containsService(daemon, ownServiceId)) {
                        String newDaemon = ownServiceId + ":" + daemon;
                        sp.edit().putString("daemon", newDaemon).apply();
                        startDaemonService();
                    }
                });

                unlockDialog.show();
                return;
            }
            sp.edit().putBoolean("unlock_crash_check", checked).apply();
        };
        switchUnlockCrashCheck.setOnCheckedChangeListener(unlockListenerHolder[0]);
        if (switchUnlockCrashCheck.getParent() instanceof View) {
            ((View) switchUnlockCrashCheck.getParent()).setOnClickListener(v -> switchUnlockCrashCheck.toggle());
        }

        // 监听通知检测
        mNotifyCrashCheckListener = (btn, checked) -> {
            if (checked) {
                if (!NotificationMonitorService.isNotificationListenerEnabled(SettingsActivity.this)) {
                    setNotifyCrashCheckSilently(false);
                    showNotificationListenerPermissionDialog();
                    return;
                }
            }
            sp.edit().putBoolean(NotificationMonitorService.KEY_NOTIFY_CRASH_CHECK, checked).apply();
            refreshCrashFixDependent();
            if (checked && NotificationMonitorService.countWatchedPackages(
                    sp.getString(NotificationMonitorService.KEY_NOTIFY_WATCH_PACKAGES, "")) == 0) {
                showNotifyWatchAppsDialog();
            }
        };
        switchNotifyCrashCheck.setOnCheckedChangeListener(mNotifyCrashCheckListener);
        if (notifyCrashEnableLayout != null) {
            notifyCrashEnableLayout.setOnClickListener(v -> switchNotifyCrashCheck.toggle());
        }
        if (notifyCrashAppsLayout != null) {
            notifyCrashAppsLayout.setOnClickListener(v -> showNotifyWatchAppsDialog());
        }
        if (notifyCrashAppsBtn != null) {
            notifyCrashAppsBtn.setOnClickListener(v -> showNotifyWatchAppsDialog());
        }

        // 重启时强杀对应APP（普通模式下需要 Root/Shizuku 权限，LSPosed 模式下无需权限）
        final MaterialSwitch fixModeRef = switchFixMode;
        final android.widget.CompoundButton.OnCheckedChangeListener[] fixModeListenerHolder = new android.widget.CompoundButton.OnCheckedChangeListener[1];
        fixModeListenerHolder[0] = (btn, checked) -> {
            if (checked && !sp.getBoolean("lsposed_mode", false)) {
                ShellUtil.reset();
                ShellUtil.getPermissionState();
                if (!ShellUtil.hasAnyPermission()) {
                    fixModeRef.setOnCheckedChangeListener(null);
                    fixModeRef.setChecked(false);
                    fixModeRef.setOnCheckedChangeListener(fixModeListenerHolder[0]);
                    showFixModePermissionDialog();
                    return;
                }
            }
            sp.edit().putBoolean("fixmode", checked).apply();
            ModuleConfig.setFixMode(SettingsActivity.this, checked, sp.getString("fixmode_disabled_services", ""));
            refreshCrashFixDependent();
        };
        switchFixMode.setOnCheckedChangeListener(fixModeListenerHolder[0]);
        if (fixmodeRow != null) {
            fixmodeRow.setOnClickListener(v -> switchFixMode.toggle());
        }

        fixmodeServicesLayout.setOnClickListener(v -> showFixmodeServicesDialog());
        fixmodeServicesBtn.setOnClickListener(v -> showFixmodeServicesDialog());

        switchPeriodicCheck.setOnCheckedChangeListener((btn, checked) -> {
            sp.edit().putBoolean("periodic_check", checked).apply();
            if (checked) {
                TimerReceiver.scheduleNext(SettingsActivity.this);
            } else {
                TimerReceiver.cancel(SettingsActivity.this, "定时检测已关闭");
            }
            refreshCrashFixDependent();
            intervalLabel.setEnabled(checked);
        });
        if (switchPeriodicCheck.getParent() instanceof View) {
            ((View) switchPeriodicCheck.getParent()).setOnClickListener(v -> switchPeriodicCheck.toggle());
        }

        switchWakeIdle.setOnCheckedChangeListener((btn, checked) -> {
            sp.edit().putBoolean("periodic_check_wake_idle", checked).apply();
            if (switchPeriodicCheck.isChecked()) {
                TimerReceiver.scheduleNext(SettingsActivity.this);
            }
        });
        if (switchWakeIdle.getParent() instanceof View) {
            ((View) switchWakeIdle.getParent()).setOnClickListener(v -> switchWakeIdle.toggle());
        }

        switchIgnoreSystemCrash.setOnCheckedChangeListener(
                (btn, checked) -> {
                    sp.edit().putBoolean("ignore_system_crash_trigger", checked).apply();
                    ModuleConfig.setIgnoreSystem(SettingsActivity.this, checked);
                });
        if (ignoreSystemWrapper != null) {
            ignoreSystemWrapper.setOnClickListener(v -> {
                if (switchIgnoreSystemCrash.isEnabled()) {
                    switchIgnoreSystemCrash.toggle();
                }
            });
        }

        View.OnClickListener intervalClickListener = v -> {
            if (!switchPeriodicCheck.isChecked())
                return;
            showIntervalDialog(() -> intervalLabel.setText(sp.getInt("periodic_check_interval", 10) + "分钟"));
        };
        intervalLabel.setOnClickListener(intervalClickListener);
        if (intervalLabel.getParent() instanceof View) {
            ((View) intervalLabel.getParent()).setOnClickListener(intervalClickListener);
        }

        // 自定义通知栏文字 - 整行触发
        ((View) notifyCustomBtn.getParent()).setOnClickListener(v -> showNotifyCustomDialog());
        notifyCustomBtn.setOnClickListener(v -> showNotifyCustomDialog());

        crashTutorialBtn.setOnClickListener(v -> showCrashTutorialDialog());

        switchAutoUpdate
                .setOnCheckedChangeListener((btn, checked) -> sp.edit().putBoolean("auto_update", checked).apply());

        // 检测更新 - 整行触发
        ((View) checkUpdateBtn.getParent()).setOnClickListener(v -> checkForUpdate());
        checkUpdateBtn.setOnClickListener(v -> checkForUpdate());

        // 关于 - 整行触发
        ((View) aboutBtn.getParent()).setOnClickListener(v -> showAboutDialog());
        aboutBtn.setOnClickListener(v -> showAboutDialog());
    }

    // ========== 崩溃修复权限流程 ==========

    private void requestCrashFixPermission() {
        LogUtil.log(this, "[权限] 请求权限（来自崩溃修复开关）");
        ShellUtil.reset();
        if (ShellUtil.hasAnyPermission()) {
            LogUtil.log(this, "[权限] 已拥有权限，直接启用崩溃修复");
            enableCrashFix();
            return;
        }
        showNoPermissionDialog(true);
    }

    private void enableCrashFix() {
        enableCrashFix(true);
    }

    private void enableCrashFix(boolean showToast) {
        LogUtil.log(this, "[权限] 启用崩溃修复");
        sp.edit().putBoolean("crashfix", true)
                .putBoolean("crashfix_auto_disabled", false).apply();
        switchCrashFix.setChecked(true);
        refreshCrashFixDependent();
        boolean hasDump = ShellUtil.hasDumpPermission(this);
        boolean hasShell = ShellUtil.hasAnyPermission();
        StringBuilder permInfo = new StringBuilder();
        if (hasDump)
            permInfo.append("DUMP");
        if (hasDump && hasShell)
            permInfo.append("+");
        if (hasShell)
            permInfo.append(ShellUtil.hasRoot() ? "Root" : "Shizuku");
        LogUtil.log(this, "[权限] 当前权限: " + permInfo.toString());
        if (showToast) {
            Toast.makeText(this, "已获取" + permInfo.toString() + "权限，崩溃检测已开启", Toast.LENGTH_SHORT).show();
        }
        String daemon = sp.getString("daemon", "");
        if (!daemon.isEmpty()) {
            startDaemonService();
        }
    }

    private void showNoPermissionDialog(boolean closeCrashFixOnCancel) {
        boolean shizukuRunning = ShellUtil.isShizukuRunning();
        LogUtil.log(this, "[权限] 显示权限不足对话框 shizukuRunning=" + shizukuRunning);
        StringBuilder message = new StringBuilder();
        message.append("崩溃修复功能需要root或Shizuku权限。\n\n");
        if (shizukuRunning) {
            message.append("已检测到Shizuku正在运行，请授权本应用使用Shizuku。");
        } else {
            message.append("当前未检测到任何权限。\n请安装Shizuku并授权，或获取root权限后重试。");
        }

        final android.app.Dialog permDialog = new android.app.Dialog(this);
        permDialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        View dv = getLayoutInflater().inflate(R.layout.dialog_permission, null);
        permDialog.setContentView(dv);
        android.view.Window w = permDialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.TRANSPARENT));
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            int marginPx = (int) (16 * dm.density + 0.5f);
            android.view.WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = dm.widthPixels - marginPx * 2;
            lp.height = android.view.WindowManager.LayoutParams.WRAP_CONTENT;
            w.setAttributes(lp);
        }

        ((TextView) dv.findViewById(R.id.perm_msg)).setText(message.toString());

        if (shizukuRunning) {
            dv.findViewById(R.id.perm_btn_positive).setOnClickListener(v -> {
                LogUtil.log(SettingsActivity.this, "[权限] 对话框中点击申请Shizuku权限");
                mPendingCrashFixRequest = true;
                try {
                    ShellUtil.logShizukuState(SettingsActivity.this, "申请授权(崩溃修复)");
                    Shizuku.requestPermission(0);
                } catch (Exception e) {
                    LogUtil.log(SettingsActivity.this,
                            "[权限] 对话框申请异常: " + e.getClass().getSimpleName());
                    mPendingCrashFixRequest = false;
                    Toast.makeText(this, "Shizuku权限申请失败", Toast.LENGTH_SHORT).show();
                }
                permDialog.dismiss();
            });
            dv.findViewById(R.id.perm_btn_neutral).setOnClickListener(v -> {
                if (closeCrashFixOnCancel) {
                    sp.edit().putBoolean("crashfix", false)
                            .putBoolean("crashfix_auto_disabled", false).apply();
                    LogUtil.log(SettingsActivity.this, "[权限] 对话框取消，崩溃修复已关闭");
                    Toast.makeText(SettingsActivity.this, "崩溃修复已关闭", Toast.LENGTH_SHORT).show();
                }
                permDialog.dismiss();
            });
        } else {
            ((TextView) dv.findViewById(R.id.perm_btn_positive)).setText("知道了");
            dv.findViewById(R.id.perm_btn_neutral).setVisibility(View.GONE);
            dv.findViewById(R.id.perm_btn_positive).setOnClickListener(v -> permDialog.dismiss());
            if (closeCrashFixOnCancel) {
                permDialog.setOnDismissListener(d -> {
                    sp.edit().putBoolean("crashfix", false)
                            .putBoolean("crashfix_auto_disabled", false).apply();
                });
            }
        }
        permDialog.show();
    }

    /** 显示 DUMP 权限不足的对话框（卡片样式） */
    private void showDumpPermissionDialog() {
        final String pkgName = getPackageName();
        final String cmd = "pm grant " + pkgName + " android.permission.DUMP";

        final android.app.Dialog permDialog = new android.app.Dialog(this);
        permDialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        View dv = getLayoutInflater().inflate(R.layout.dialog_permission, null);
        permDialog.setContentView(dv);
        android.view.Window w = permDialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.TRANSPARENT));
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            int marginPx = (int) (16 * dm.density + 0.5f);
            android.view.WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = dm.widthPixels - marginPx * 2;
            lp.height = android.view.WindowManager.LayoutParams.WRAP_CONTENT;
            w.setAttributes(lp);
        }

        // 设置标题
        ((TextView) dv.findViewById(R.id.perm_title)).setText("需要授予 DUMP 权限");

        // 设置消息
        String msg = "在下面三个方法中任选一个即可：\n\n"
                + "1. 连接电脑USB调试后在电脑CMD执行以下命令：\n"
                + "adb shell " + cmd + "\n\n"
                + "2. Root 激活。\n\n"
                + "3. Shizuku 激活。";
        ((TextView) dv.findViewById(R.id.perm_msg)).setText(msg);

        // 复制命令按钮
        ((TextView) dv.findViewById(R.id.perm_btn_positive)).setText("复制命令");
        dv.findViewById(R.id.perm_btn_positive).setOnClickListener(v -> {
            ((android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE))
                    .setPrimaryClip(android.content.ClipData.newPlainText("c", "adb shell " + cmd));
            Toast.makeText(this, "命令已复制到剪切板", Toast.LENGTH_SHORT).show();
            permDialog.dismiss();
        });

        // Root 激活按钮
        dv.findViewById(R.id.perm_btn_root).setVisibility(View.VISIBLE);
        dv.findViewById(R.id.perm_btn_root).setOnClickListener(v -> {
            permDialog.dismiss();
            new Thread(() -> {
                try {
                    Process p = Runtime.getRuntime().exec("su");
                    java.io.DataOutputStream o = new java.io.DataOutputStream(p.getOutputStream());
                    o.writeBytes(cmd + "\nexit\n");
                    o.flush();
                    o.close();
                    p.waitFor();
                    runOnUiThread(() -> {
                        if (p.exitValue() == 0) {
                            Toast.makeText(SettingsActivity.this, "成功激活", Toast.LENGTH_SHORT).show();
                            ShellUtil.reset();
                            enableCrashFix(false);
                        } else {
                            Toast.makeText(this, "激活失败", Toast.LENGTH_SHORT).show();
                        }
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> Toast.makeText(this, "激活失败", Toast.LENGTH_SHORT).show());
                }
            }).start();
        });

        // Shizuku 激活按钮
        dv.findViewById(R.id.perm_btn_shizuku).setVisibility(View.VISIBLE);
        dv.findViewById(R.id.perm_btn_shizuku).setOnClickListener(v -> {
            permDialog.dismiss();
            mPendingCrashFixRequest = true;
            try {
                ShellUtil.logShizukuState(SettingsActivity.this, "申请授权(DUMP激活)");
                Shizuku.requestPermission(0);
            } catch (Exception e) {
                mPendingCrashFixRequest = false;
                Toast.makeText(this, "Shizuku权限申请失败", Toast.LENGTH_SHORT).show();
            }
        });

        // 取消按钮
        dv.findViewById(R.id.perm_btn_neutral).setOnClickListener(v -> {
            sp.edit().putBoolean("crashfix", false)
                    .putBoolean("crashfix_auto_disabled", false).apply();
            LogUtil.log(this, "[权限] 对话框取消，崩溃修复已关闭");
            Toast.makeText(this, "崩溃修复已关闭", Toast.LENGTH_SHORT).show();
            permDialog.dismiss();
        });

        permDialog.show();
    }

    /** 显示强杀模式需要 Root/Shizuku 权限的对话框（卡片样式） */
    private void showFixModePermissionDialog() {
        boolean shizukuRunning = ShellUtil.isShizukuRunning();
        boolean hasRoot = ShellUtil.hasRoot();
        LogUtil.log(this, "[权限] 显示强杀权限不足对话框 shizukuRunning=" + shizukuRunning + " hasRoot=" + hasRoot);

        final android.app.Dialog permDialog = new android.app.Dialog(this);
        permDialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        View dv = getLayoutInflater().inflate(R.layout.dialog_permission, null);
        permDialog.setContentView(dv);
        android.view.Window w = permDialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.TRANSPARENT));
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            int marginPx = (int) (16 * dm.density + 0.5f);
            android.view.WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = dm.widthPixels - marginPx * 2;
            lp.height = android.view.WindowManager.LayoutParams.WRAP_CONTENT;
            w.setAttributes(lp);
        }

        // 设置标题
        ((TextView) dv.findViewById(R.id.perm_title)).setText("权限不足");

        // 设置消息
        StringBuilder msg = new StringBuilder();
        msg.append("重启时强杀对应APP需要 Root 或 Shizuku 权限。\n\n");
        if (shizukuRunning) {
            msg.append("已检测到Shizuku正在运行，请授权本应用使用Shizuku。");
        } else {
            msg.append("当前未检测到任何权限。\n请安装Shizuku并授权，或获取root权限后重试。");
        }
        ((TextView) dv.findViewById(R.id.perm_msg)).setText(msg.toString());

        // 隐藏第二行的取消按钮（放在第一行与申请按钮同行）
        dv.findViewById(R.id.perm_btn_neutral).setVisibility(View.GONE);

        if (shizukuRunning) {
            // 第一行显示：取消 + 申请Shizuku权限
            dv.findViewById(R.id.perm_btn_root).setVisibility(View.VISIBLE);
            ((TextView) dv.findViewById(R.id.perm_btn_root)).setText("取消");
            dv.findViewById(R.id.perm_btn_root).setOnClickListener(v -> permDialog.dismiss());

            dv.findViewById(R.id.perm_btn_shizuku).setVisibility(View.GONE);
            ((TextView) dv.findViewById(R.id.perm_btn_positive)).setText("申请Shizuku权限");
            dv.findViewById(R.id.perm_btn_positive).setOnClickListener(v -> {
                LogUtil.log(SettingsActivity.this, "[权限] 对话框中点击申请Shizuku权限（强杀模式）");
                mPendingFixModeRequest = true;
                try {
                    ShellUtil.logShizukuState(SettingsActivity.this, "申请授权(强杀模式)");
                    Shizuku.requestPermission(0);
                } catch (Exception e) {
                    LogUtil.log(SettingsActivity.this,
                            "[权限] 对话框申请异常: " + e.getClass().getSimpleName());
                    mPendingFixModeRequest = false;
                    Toast.makeText(this, "Shizuku权限申请失败", Toast.LENGTH_SHORT).show();
                }
                permDialog.dismiss();
            });
        } else {
            // 无任何权限时，只显示"知道了"
            dv.findViewById(R.id.perm_btn_root).setVisibility(View.GONE);
            dv.findViewById(R.id.perm_btn_shizuku).setVisibility(View.GONE);
            ((TextView) dv.findViewById(R.id.perm_btn_positive)).setText("知道了");
            dv.findViewById(R.id.perm_btn_positive).setOnClickListener(v -> permDialog.dismiss());
        }

        permDialog.show();
    }

    private void enableFixMode() {
        LogUtil.log(this, "[权限] 启用强杀模式");
        sp.edit().putBoolean("fixmode", true).apply();
        switchFixMode.setChecked(true);
        ShellUtil.reset();
        ShellUtil.getPermissionState();
        String permName = ShellUtil.hasRoot() ? "root" : (ShellUtil.hasShizukuOnly() ? "shizuku" : "未知");
        Toast.makeText(this, "已获取" + permName + "权限，强杀模式已开启", Toast.LENGTH_SHORT).show();
    }

    // ========== 刷新子项状态 ==========

    private void refreshCrashFixDependent() {
        boolean lsposedMode = sp.getBoolean("lsposed_mode", false);
        boolean crashFixEnabled = !lsposedMode && switchCrashFix.isChecked();
        boolean periodicEnabled = crashFixEnabled && switchPeriodicCheck.isChecked();
        boolean showFixModeSection = lsposedMode || crashFixEnabled;
        switchCrashFix.setEnabled(!lsposedMode);

        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.KITKAT) {
            android.transition.TransitionManager.beginDelayedTransition((android.view.ViewGroup) rootView);
        }
        if (fixmodeWrapper != null) {
            LinearLayout targetSlot = lsposedMode ? workModeFixmodeSlot : normalModeFixmodeSlot;
            if (targetSlot != null && fixmodeWrapper.getParent() != targetSlot) {
                if (fixmodeWrapper.getParent() instanceof ViewGroup) {
                    ((ViewGroup) fixmodeWrapper.getParent()).removeView(fixmodeWrapper);
                }
                targetSlot.addView(fixmodeWrapper);
            }
            fixmodeWrapper.setVisibility(showFixModeSection ? View.VISIBLE : View.GONE);
        }
        if (lsposedFeaturesSectionContainer != null) {
            lsposedFeaturesSectionContainer.setVisibility(lsposedMode ? View.VISIBLE : View.GONE);
        }
        if (workModeFixmodeSlot != null) {
            workModeFixmodeSlot.setVisibility(lsposedMode ? View.VISIBLE : View.GONE);
        }
        if (crashFixSectionContainer != null) {
            crashFixSectionContainer.setVisibility(lsposedMode ? View.GONE : View.VISIBLE);
        }
        if (crashFixRow != null) {
            crashFixRow.setVisibility(lsposedMode ? View.GONE : View.VISIBLE);
        }
        if (crashFixFixmodeDivider != null) {
            crashFixFixmodeDivider.setVisibility(crashFixEnabled ? View.VISIBLE : View.GONE);
        }
        if (normalModeFixmodeSlot != null) {
            normalModeFixmodeSlot.setVisibility(crashFixEnabled ? View.VISIBLE : View.GONE);
        }
        if (fixmodeDesc != null) {
            fixmodeDesc.setText(lsposedMode
                    ? "由系统底层直接杀掉卡死应用进程后恢复，无需 Shizuku/Root"
                    : "需shizuku/root权限。若普通重启后仍失效，可尝试强杀App进程后再恢复服务");
        }
        boolean showIgnoreSystemSection = lsposedMode || crashFixEnabled;
        if (ignoreSystemWrapper != null) {
            LinearLayout targetSlot = lsposedMode ? workModeIgnoreSystemSlot : normalModeIgnoreSystemSlot;
            if (targetSlot != null && ignoreSystemWrapper.getParent() != targetSlot) {
                if (ignoreSystemWrapper.getParent() instanceof ViewGroup) {
                    ((ViewGroup) ignoreSystemWrapper.getParent()).removeView(ignoreSystemWrapper);
                }
                targetSlot.addView(ignoreSystemWrapper);
            }
            ignoreSystemWrapper.setVisibility(showIgnoreSystemSection ? View.VISIBLE : View.GONE);
        }
        if (workModeIgnoreSystemSlot != null) {
            workModeIgnoreSystemSlot.setVisibility(lsposedMode ? View.VISIBLE : View.GONE);
        }
        if (workModePowerSaveSlot != null) {
            workModePowerSaveSlot.setVisibility(lsposedMode ? View.VISIBLE : View.GONE);
        }
        if (normalModeIgnoreSystemSlot != null) {
            normalModeIgnoreSystemSlot.setVisibility(!lsposedMode ? View.VISIBLE : View.GONE);
        }
        if (ignoreSystemTitle != null) {
            ignoreSystemTitle.setText(lsposedMode ? "忽略系统应用" : "系统应用变化不触发检测");
        }
        if (ignoreSystemDesc != null) {
            ignoreSystemDesc.setText(lsposedMode
                    ? "忽略系统应用的无障碍服务变化、崩溃检测与旧连接清理"
                    : "系统应用的无障碍服务可能会频繁改变，引起多次崩溃检测，从而增加耗电");
        }
        if (crashDependentLayout != null) {
            crashDependentLayout.setVisibility(crashFixEnabled ? View.VISIBLE : View.GONE);
        }
        if (periodicSubLayout != null) {
            periodicSubLayout.setVisibility(periodicEnabled ? View.VISIBLE : View.GONE);
        }

        switchUnlockCrashCheck.setEnabled(crashFixEnabled);
        if (switchNotifyCrashCheck != null) {
            switchNotifyCrashCheck.setEnabled(crashFixEnabled);
        }
        switchFixMode.setEnabled(showFixModeSection);
        switchPeriodicCheck.setEnabled(crashFixEnabled);
        switchWakeIdle.setEnabled(periodicEnabled);
        switchIgnoreSystemCrash.setEnabled(showIgnoreSystemSection);
        intervalLabel.setEnabled(periodicEnabled);

        boolean notifyCrashEnabled = crashFixEnabled && switchNotifyCrashCheck != null && switchNotifyCrashCheck.isChecked();
        if (notifyCrashAppsLayout != null) {
            notifyCrashAppsLayout.setEnabled(notifyCrashEnabled);
            notifyCrashAppsLayout.setVisibility(notifyCrashEnabled ? View.VISIBLE : View.GONE);
        }
        if (notifyCrashAppsBtn != null) {
            notifyCrashAppsBtn.setEnabled(notifyCrashEnabled);
        }
        updateNotifyCrashAppsDesc();

        boolean fixModeEnabled = showFixModeSection && switchFixMode.isChecked();
        if (fixmodeServicesLayout != null) {
            fixmodeServicesLayout.setEnabled(fixModeEnabled);
            fixmodeServicesLayout.setVisibility(fixModeEnabled ? View.VISIBLE : View.GONE);
        }
        if (fixmodeServicesBtn != null)
            fixmodeServicesBtn.setEnabled(fixModeEnabled);
    }

    // ========== LSPosed 模块模式 ==========

    private void handleLsposedModeChanged(boolean checked) {
        if (checked) {
            boolean loaded = ModuleConfig.isModuleLoaded(this);
            if (!loaded) {
                ModuleConfig.requestModuleHeartbeat(this, this::refreshLsposedModeUi);
                ModuleConfig.showLsposedNotActivatedDialog(this, null);
                return;
            }

            boolean prevCrashFix = sp.getBoolean("crashfix", false);
            boolean prevFixMode = sp.getBoolean("fixmode", false);
            sp.edit().putBoolean("lsposed_mode", true)
                    .putBoolean("mode_chosen", true)
                    .putBoolean("crashfix_before_lsposed", prevCrashFix)
                    .putBoolean("fixmode_before_lsposed", prevFixMode)
                    .putBoolean("crashfix", false)
                    .putBoolean("crashfix_auto_disabled", false)
                    .apply();
            setCrashFixCheckedSilently(false);

            boolean written = ModuleConfig.syncAllConfigsForLsposedMode(this, sp, "开启模块模式");
            TimerReceiver.cancel(this, "LSPosed 模块模式");
            // 普通模式的前台保活服务在模块模式下没有职责，停掉以减少常驻通知/前台服务耗电。
            stopService(new Intent(this, daemonService.class));

            LogUtil.log(this, "[模块] 开启 LSPosed 模式 loaded=" + loaded
                    + " enableWritten=" + written
                    + " managed=" + ModuleConfig.getManagedServices(this));
            Toast.makeText(this, "已切换为 LSPosed 模块模式，由系统底层接管", Toast.LENGTH_SHORT).show();
        } else {
            ShellUtil.reset();
            boolean restoreCrashFix = sp.getBoolean("crashfix_before_lsposed", false)
                    && ShellUtil.hasDumpPermission(this);
            boolean currentFixMode = sp.getBoolean("fixmode", false);
            if (currentFixMode && !ShellUtil.hasAnyPermission()) {
                currentFixMode = sp.getBoolean("fixmode_before_lsposed", false) && ShellUtil.hasAnyPermission();
            }
            sp.edit().putBoolean("lsposed_mode", false)
                    .putBoolean("mode_chosen", true)
                    .putBoolean("crashfix", restoreCrashFix)
                    .putBoolean("fixmode", currentFixMode)
                    .apply();
            setCrashFixCheckedSilently(restoreCrashFix);
            if (switchFixMode != null && switchFixMode.isChecked() != currentFixMode) {
                switchFixMode.setChecked(currentFixMode);
            }
            if (restoreCrashFix && sp.getBoolean("periodic_check", false)) {
                TimerReceiver.scheduleNext(this);
            }
            ModuleConfig.setEnabled(this, false);
            ModuleConfig.drainLogs(this);
            // 切回普通模式后恢复应用层前台保活服务（锁定保活或按应用局部关闭任一启用时均需拉起）
            if (AppDisableRuleStore.shouldDaemonStayAlive(sp)) {
                try {
                    Intent daemonIntent = new Intent(this, daemonService.class);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(daemonIntent);
                    } else {
                        startService(daemonIntent);
                    }
                } catch (Throwable t) {
                    LogUtil.log(this, "[模块] 普通模式保活服务启动失败: " + t);
                }
            }
            LogUtil.log(this, "[模块] 关闭 LSPosed 模式, 恢复崩溃检测=" + restoreCrashFix);
            Toast.makeText(this, "已切回普通检测模式（应用层）", Toast.LENGTH_SHORT).show();
        }
        refreshLsposedModeUi();
        refreshHideA11yUi();
        refreshCrashFixDependent();
    }

    private void setCrashFixCheckedSilently(boolean checked) {
        if (mCrashFixListener == null) {
            switchCrashFix.setChecked(checked);
            return;
        }
        switchCrashFix.setOnCheckedChangeListener(null);
        switchCrashFix.setChecked(checked);
        switchCrashFix.setOnCheckedChangeListener(mCrashFixListener);
    }

    private void refreshLsposedModeUi() {
        boolean mode = sp.getBoolean("lsposed_mode", false);
        boolean loaded = ModuleConfig.isModuleLoaded(this);
        if (!loaded) {
            ModuleConfig.requestModuleHeartbeat(this, this::refreshLsposedModeUi);
        }

        android.util.TypedValue primaryTv = new android.util.TypedValue();
        getTheme().resolveAttribute(com.google.android.material.R.attr.colorPrimary, primaryTv, true);
        int colorPrimary = primaryTv.data;

        android.util.TypedValue onPrimaryContainerTv = new android.util.TypedValue();
        boolean hasOnPrimaryContainer = getTheme().resolveAttribute(
                com.google.android.material.R.attr.colorOnPrimaryContainer, onPrimaryContainerTv, true);
        int colorSelectedTitle = hasOnPrimaryContainer
                ? onPrimaryContainerTv.data : getResources().getColor(R.color.text_primary);
        int colorSelectedDesc = hasOnPrimaryContainer
                ? Color.argb(196, Color.red(onPrimaryContainerTv.data),
                        Color.green(onPrimaryContainerTv.data), Color.blue(onPrimaryContainerTv.data))
                : getResources().getColor(R.color.text_secondary);
        int colorNormalTitle = getResources().getColor(R.color.text_primary);
        int colorNormalDesc = getResources().getColor(R.color.text_secondary);

        if (lsposedModuleBadge != null) {
            if (loaded) {
                lsposedModuleBadge.setText("● 模块已激活");
                lsposedModuleBadge.setTextColor(colorPrimary);
            } else {
                lsposedModuleBadge.setText("○ 模块未激活");
                lsposedModuleBadge.setTextColor(colorNormalDesc);
            }
        }
        if (modeCardNormal != null) {
            modeCardNormal.setBackgroundResource(
                    mode ? R.drawable.bg_mode_card : R.drawable.bg_mode_card_selected);
        }
        if (modeCardLsposed != null) {
            modeCardLsposed.setBackgroundResource(
                    mode ? R.drawable.bg_mode_card_selected : R.drawable.bg_mode_card);
        }
        if (modeNormalRadio != null) {
            modeNormalRadio.setChecked(!mode);
        }
        if (modeLsposedRadio != null) {
            modeLsposedRadio.setChecked(mode);
        }
        if (modeNormalTitle != null) {
            modeNormalTitle.setTextColor(mode ? colorNormalTitle : colorSelectedTitle);
        }
        if (modeNormalDesc != null) {
            modeNormalDesc.setTextColor(mode ? colorNormalDesc : colorSelectedDesc);
        }
        if (modeLsposedTitle != null) {
            modeLsposedTitle.setTextColor(mode ? colorSelectedTitle : colorNormalTitle);
        }
        if (modeLsposedSelected != null) {
            modeLsposedSelected.setVisibility(mode && !loaded ? View.VISIBLE : View.GONE);
            modeLsposedSelected.setText("⚠ 未生效");
            modeLsposedSelected.setTextColor(Color.parseColor("#D84315"));
        }
        if (modeNormalSelected != null) {
            modeNormalSelected.setVisibility(View.GONE);
        }
        if (lsposedModuleStatus != null) {
            lsposedModuleStatus.setTextColor(mode ? colorSelectedDesc : colorNormalDesc);
            if (mode && !loaded) {
                lsposedModuleStatus.setText("本次开机未检测到模块加载，请在 LSPosed 勾选「系统框架」并重启生效");
            } else if (!mode && !loaded) {
                lsposedModuleStatus.setText("需在 LSPosed 启用并勾选「系统框架」后重启 · 支持 0 轮询保活与防无障碍检测");
            } else {
                lsposedModuleStatus.setText("系统底层实时接管 · 0 轮询省电 · 支持防无障碍检测与自动热重载");
            }
        }
        if (lsposedSwitchHint != null) {
            lsposedSwitchHint.setVisibility((!mode && loaded) ? View.VISIBLE : View.GONE);
        }

        if (debugToolsRow != null) {
            debugToolsRow.setVisibility((BuildConfig.DEBUG && mode) ? View.VISIBLE : View.GONE);
            if (debugToolsStatus != null) {
                if (!loaded) {
                    debugToolsStatus.setText("模块本次开机未加载，调试不可用");
                } else {
                    debugToolsStatus.setText("选择一个已启用服务，模拟一次真实崩溃");
                }
            }
        }
    }

    private void syncCurrentHideConfigToModule() {
        boolean hideEnable = sp.getBoolean(ModuleConfig.PREF_HIDE_ENABLE, false);
        String hidePackages = sp.getString(ModuleConfig.PREF_HIDE_PACKAGES, "");
        String spoofPackages = sp.getString(ModuleConfig.PREF_HIDE_SPOOF_PACKAGES, "");
        String visibleMode = ModuleConfig.normalizeVisibleMode(
                sp.getString(ModuleConfig.PREF_HIDE_VISIBLE_MODE, ModuleConfig.VISIBLE_MODE_AUTO));
        String visibleServices = sp.getString(ModuleConfig.PREF_HIDE_VISIBLE_SERVICES, "");
        ModuleConfig.setHideConfig(this, hideEnable, hidePackages, spoofPackages,
                visibleMode, visibleServices);
    }

    private void refreshHideA11yUi() {
        boolean hideEnable = sp.getBoolean(ModuleConfig.PREF_HIDE_ENABLE, false);
        String pkgs = sp.getString(ModuleConfig.PREF_HIDE_PACKAGES, "");
        String spoofPkgs = sp.getString(ModuleConfig.PREF_HIDE_SPOOF_PACKAGES, "");
        int hideCount = ModuleConfig.countHidePackages(pkgs);
        int spoofCount = ModuleConfig.countHidePackages(spoofPkgs);

        if (hideA11yDesc != null) {
            if (!hideEnable) {
                hideA11yDesc.setText("控制指定应用能看到哪些无障碍服务");
            } else if (hideCount == 0 && spoofCount == 0) {
                hideA11yDesc.setText("已开启 · 尚未选择目标应用");
            } else if (hideCount > 0 && spoofCount > 0) {
                hideA11yDesc.setText("已隐藏 " + hideCount + " 个应用，另有 " + spoofCount + " 个仅显示指定服务");
            } else if (hideCount > 0) {
                hideA11yDesc.setText("已对 " + hideCount + " 个应用隐藏全部无障碍服务");
            } else {
                hideA11yDesc.setText("已对 " + spoofCount + " 个应用仅显示指定服务");
            }
        }
        if (hideA11yAppsLayout != null) {
            hideA11yAppsLayout.setVisibility(hideEnable ? View.VISIBLE : View.GONE);
        }
        if (hideA11yAppsDesc != null) {
            if (hideCount > 0) {
                hideA11yAppsDesc.setText("已选 " + hideCount + " 个应用，均看不到无障碍服务");
            } else {
                hideA11yAppsDesc.setText("所选应用会认为无障碍已关闭，可能影响页面读取");
            }
        }
        if (hideA11ySpoofLayout != null) {
            hideA11ySpoofLayout.setVisibility(hideEnable ? View.VISIBLE : View.GONE);
        }
        if (hideA11ySpoofDesc != null) {
            if (spoofCount > 0) {
                hideA11ySpoofDesc.setText("已选 " + spoofCount + " 个应用，仅能看到下方服务");
            } else {
                hideA11ySpoofDesc.setText("解决微信等应用限制读取页面，仅展示下方服务");
            }
        }
        if (hideA11yVisibleServicesLayout != null) {
            hideA11yVisibleServicesLayout.setVisibility(hideEnable ? View.VISIBLE : View.GONE);
        }
        updateHideVisibleServicesDescText();
        requestHideStatsForUi();
    }

    private void updateHideVisibleServicesDescText() {
        if (hideA11yVisibleServicesDesc == null) {
            return;
        }
        String visibleMode = ModuleConfig.normalizeVisibleMode(
                sp.getString(ModuleConfig.PREF_HIDE_VISIBLE_MODE, ModuleConfig.VISIBLE_MODE_AUTO));
        List<String> manualConfigured = ModuleConfig.parseVisibleServices(
                sp.getString(ModuleConfig.PREF_HIDE_VISIBLE_SERVICES, ""));

        // 若尚未从 system_server 拉到回执，先用本机 AccessibilityManager 快速计算本地预览避免空白
        List<VisibleServiceOption> localOptions = null;
        String effectiveLabels = mCachedVisibleEffectiveLabels;
        String recommendedLabels = mCachedVisibleRecommendedLabels;
        int missingCount = mCachedVisibleMissingCount;
        int effectiveCount = effectiveLabels.isEmpty() ? 0 : effectiveLabels.split("、").length;

        if (!mHideStatsLoaded || (effectiveLabels.isEmpty() && recommendedLabels.isEmpty())) {
            localOptions = loadInstalledVisibleServiceOptions();
            List<String> localRec = new ArrayList<>();
            java.util.LinkedHashSet<String> seenRec = new java.util.LinkedHashSet<>();
            java.util.Map<String, VisibleServiceOption> byComp = new java.util.HashMap<>();
            VisibleServiceOption topAuto = null;
            for (VisibleServiceOption opt : localOptions) {
                byComp.put(opt.componentName, opt);
                if (opt.score >= 500 && seenRec.add(opt.label) && localRec.size() < 3) {
                    localRec.add(opt.label);
                }
                if (opt.score >= 0 && (topAuto == null || opt.score > topAuto.score)) {
                    topAuto = opt;
                }
            }
            if (recommendedLabels.isEmpty() && !localRec.isEmpty()) {
                recommendedLabels = joinStringList(localRec, "、");
            }
            if (ModuleConfig.VISIBLE_MODE_AUTO.equals(visibleMode)) {
                if (effectiveLabels.isEmpty() && topAuto != null) {
                    effectiveLabels = topAuto.label;
                    effectiveCount = 1;
                }
            } else {
                List<String> resolvedManualLabels = new ArrayList<>();
                int localMissing = 0;
                for (String comp : manualConfigured) {
                    VisibleServiceOption hit = byComp.get(comp);
                    if (hit != null) {
                        resolvedManualLabels.add(hit.label);
                    } else {
                        localMissing++;
                    }
                }
                effectiveLabels = joinStringList(resolvedManualLabels, "、");
                effectiveCount = resolvedManualLabels.size();
                missingCount = localMissing;
            }
        }

        if (ModuleConfig.VISIBLE_MODE_AUTO.equals(visibleMode)) {
            if (!effectiveLabels.isEmpty()) {
                String otherRec = buildOtherRecommendedSuffix(recommendedLabels, effectiveLabels);
                hideA11yVisibleServicesDesc.setText(otherRec.isEmpty()
                        ? "自动选择 " + effectiveLabels
                        : "自动选择 " + effectiveLabels + "。另推荐 " + otherRec);
            } else {
                hideA11yVisibleServicesDesc.setText("未找到推荐系统服务，可手动选择");
            }
            return;
        }

        // 手动模式
        int totalCfg = Math.max(manualConfigured.size(), mCachedVisibleConfiguredCount);
        if (totalCfg == 0) {
            hideA11yVisibleServicesDesc.setText(recommendedLabels.isEmpty()
                    ? "尚未选择服务，当前按隐藏全部服务处理"
                    : "尚未选择服务。推荐 " + recommendedLabels);
        } else if (effectiveCount == 0) {
            hideA11yVisibleServicesDesc.setText("所选服务均不可用，当前已隐藏全部服务");
        } else if (missingCount > 0) {
            hideA11yVisibleServicesDesc.setText("已选 " + totalCfg + " 项，其中 " + missingCount + " 项暂不可用");
        } else if (effectiveCount == 1) {
            String otherRec = buildOtherRecommendedSuffix(recommendedLabels, effectiveLabels);
            hideA11yVisibleServicesDesc.setText(otherRec.isEmpty()
                    ? "已选 " + effectiveLabels
                    : "已选 " + effectiveLabels + "。推荐 " + otherRec);
        } else {
            String firstLabel = effectiveLabels.split("、")[0];
            hideA11yVisibleServicesDesc.setText("已选 " + firstLabel + " 等 " + effectiveCount + " 项");
        }
    }

    private static String buildOtherRecommendedSuffix(String recommendedLabels, String selectedLabels) {
        if (recommendedLabels == null || recommendedLabels.isEmpty()) {
            return "";
        }
        java.util.Set<String> selectedSet = new java.util.HashSet<>();
        if (selectedLabels != null && !selectedLabels.isEmpty()) {
            for (String s : selectedLabels.split("、")) {
                if (s != null && !s.trim().isEmpty()) {
                    selectedSet.add(s.trim());
                }
            }
        }
        List<String> others = new ArrayList<>();
        for (String r : recommendedLabels.split("、")) {
            String trimmed = r == null ? "" : r.trim();
            if (!trimmed.isEmpty() && !selectedSet.contains(trimmed)) {
                others.add(trimmed);
                if (others.size() >= 2) {
                    break;
                }
            }
        }
        return joinStringList(others, "、");
    }

    private static String joinStringList(List<String> list, String sep) {
        if (list == null || list.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(sep);
            }
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    /** 向 system_server 异步拉取防检测累计拦截次数与可见服务快照状态并刷新副标题。 */
    private void requestHideStatsForUi() {
        if (hideA11ySelfTestDesc == null || sp == null || !sp.getBoolean("lsposed_mode", false)) {
            return;
        }
        if (!ModuleConfig.isModuleLoaded(this)) {
            return;
        }
        android.os.ResultReceiver rr = new android.os.ResultReceiver(new Handler(Looper.getMainLooper())) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle resultData) {
                if (isFinishing() || isDestroyed() || hideA11ySelfTestDesc == null || resultData == null) {
                    return;
                }
                long hits = resultData.getLong(HideSelfTestService.RES_HITS, 0L);
                hideA11ySelfTestDesc.setText("本次开机已拦截 " + hits + " 次检测");
                mHideStatsLoaded = true;
                mCachedVisibleEffectiveServices = resultData.getString(
                        HideSelfTestService.RES_VISIBLE_EFFECTIVE_SERVICES,
                        resultData.getString(HideSelfTestService.RES_SPOOF_TARGET, ""));
                mCachedVisibleEffectiveLabels = resultData.getString(
                        HideSelfTestService.RES_VISIBLE_EFFECTIVE_LABELS,
                        resultData.getString(HideSelfTestService.RES_SPOOF_TARGET_LABEL, ""));
                mCachedVisibleRecommendedLabels = resultData.getString(
                        HideSelfTestService.RES_VISIBLE_RECOMMENDED_LABELS, "");
                mCachedVisibleConfiguredCount = resultData.getInt(
                        HideSelfTestService.RES_VISIBLE_CONFIGURED_COUNT, 0);
                mCachedVisibleMissingCount = resultData.getInt(
                        HideSelfTestService.RES_VISIBLE_MISSING_COUNT, 0);
                updateHideVisibleServicesDescText();
            }
        };
        ModuleConfig.requestHideStats(this, rr);
    }

    private static final class VisibleServiceOption {
        final String componentName;
        final String packageName;
        final String label;
        final boolean isSystemApp;
        final int feedbackType;
        final int score;

        VisibleServiceOption(String componentName, String packageName, String label,
                boolean isSystemApp, int feedbackType, int score) {
            this.componentName = componentName;
            this.packageName = packageName;
            this.label = label;
            this.isSystemApp = isSystemApp;
            this.feedbackType = feedbackType;
            this.score = score;
        }
    }

    private List<VisibleServiceOption> loadInstalledVisibleServiceOptions() {
        List<VisibleServiceOption> out = new ArrayList<>();
        try {
            AccessibilityManager am = (AccessibilityManager) getSystemService(Context.ACCESSIBILITY_SERVICE);
            PackageManager pm = getPackageManager();
            if (am == null) {
                return out;
            }
            List<AccessibilityServiceInfo> installed = am.getInstalledAccessibilityServiceList();
            if (installed == null) {
                return out;
            }
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            for (AccessibilityServiceInfo info : installed) {
                if (info == null) {
                    continue;
                }
                android.content.pm.ResolveInfo ri = info.getResolveInfo();
                android.content.pm.ServiceInfo si = ri != null ? ri.serviceInfo : null;
                if (si == null || si.packageName == null || si.name == null) {
                    continue;
                }
                String comp = ModuleConfig.normalizeServiceComponent(si.packageName + "/" + si.name);
                if (comp == null || !seen.add(comp)) {
                    continue;
                }
                boolean isSystemApp = si.applicationInfo != null
                        && ((si.applicationInfo.flags & (android.content.pm.ApplicationInfo.FLAG_SYSTEM
                                | android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0);
                boolean isTool = false;
                try {
                    java.lang.reflect.Method m = info.getClass().getMethod("isAccessibilityTool");
                    isTool = Boolean.TRUE.equals(m.invoke(info));
                } catch (Throwable ignored) {
                }
                int score = ModuleConfig.scoreVisibleServiceCandidate(
                        si.packageName, si.name, isSystemApp, info.feedbackType, isTool);
                String label = "";
                try {
                    CharSequence cs = ri.loadLabel(pm);
                    if (cs != null) {
                        label = cs.toString().trim();
                    }
                } catch (Throwable ignored) {
                }
                if (label.isEmpty()) {
                    int dot = si.name.lastIndexOf('.');
                    label = dot >= 0 && dot + 1 < si.name.length()
                            ? si.name.substring(dot + 1) : si.name;
                }
                out.add(new VisibleServiceOption(
                        comp, si.packageName, label, isSystemApp, info.feedbackType, score));
            }
        } catch (Throwable ignored) {
        }
        Collections.sort(out, (a, b) -> {
            if (b.score != a.score) {
                return Integer.compare(b.score, a.score);
            }
            return a.label.compareToIgnoreCase(b.label);
        });
        return out;
    }

    /** 弹出「选择可见服务」对话框：支持自动选择与手动多选（三级分区 + 第三方服务默认折叠与防误选提示）。 */
    private void showVisibleServicesDialog() {
        View dialogView = getLayoutInflater().inflate(R.layout.dialog_visible_services, null);
        android.widget.ScrollView scrollView = dialogView.findViewById(R.id.scroll_visible_services);
        android.widget.RadioGroup rgMode = dialogView.findViewById(R.id.rg_visible_service_mode);
        android.widget.RadioButton rbAuto = dialogView.findViewById(R.id.rb_visible_mode_auto);
        android.widget.RadioButton rbManual = dialogView.findViewById(R.id.rb_visible_mode_manual);
        TextView tvSummary = dialogView.findViewById(R.id.tv_visible_services_selected_summary);
        LinearLayout container = dialogView.findViewById(R.id.container_visible_services);

        List<VisibleServiceOption> allOptions = loadInstalledVisibleServiceOptions();
        java.util.Map<String, VisibleServiceOption> byComp = new java.util.HashMap<>();
        List<VisibleServiceOption> recommended = new ArrayList<>();
        List<VisibleServiceOption> otherSystem = new ArrayList<>();
        List<VisibleServiceOption> thirdParty = new ArrayList<>();
        VisibleServiceOption autoPicked = null;
        for (VisibleServiceOption opt : allOptions) {
            byComp.put(opt.componentName, opt);
            if (opt.score >= 500) {
                recommended.add(opt);
            } else if (opt.score >= 0) {
                otherSystem.add(opt);
            } else {
                thirdParty.add(opt);
            }
            if (opt.score >= 0 && (autoPicked == null || opt.score > autoPicked.score)) {
                autoPicked = opt;
            }
        }
        final VisibleServiceOption finalAutoPicked = autoPicked;

        String savedMode = ModuleConfig.normalizeVisibleMode(
                sp.getString(ModuleConfig.PREF_HIDE_VISIBLE_MODE, ModuleConfig.VISIBLE_MODE_AUTO));
        final boolean[] isManualMode = { ModuleConfig.VISIBLE_MODE_MANUAL.equals(savedMode) };
        final java.util.Set<String> selectedServices = new java.util.LinkedHashSet<>(
                ModuleConfig.parseVisibleServices(
                        sp.getString(ModuleConfig.PREF_HIDE_VISIBLE_SERVICES, "")));
        final boolean[] thirdPartyExpanded = { false };
        final boolean[] thirdPartyWarnedOnce = { false };
        for (VisibleServiceOption tp : thirdParty) {
            if (selectedServices.contains(tp.componentName)) {
                thirdPartyExpanded[0] = true;
                break;
            }
        }

        List<String> missingManualComps = new ArrayList<>();
        for (String comp : selectedServices) {
            if (!byComp.containsKey(comp)) {
                missingManualComps.add(comp);
            }
        }

        if (isManualMode[0]) {
            rbManual.setChecked(true);
        } else {
            rbAuto.setChecked(true);
        }

        final Runnable[] renderHolder = new Runnable[1];
        final View[] currentFoldHeaderRef = new View[1];
        Runnable updateSummary = () -> {
            if (!isManualMode[0]) {
                tvSummary.setText(finalAutoPicked != null
                        ? "当前自动选择：" + finalAutoPicked.label + "（点击下方服务可切换为手动多选）"
                        : "未找到推荐系统服务，可切换手动选择或点击下方服务");
            } else if (selectedServices.isEmpty()) {
                tvSummary.setText("已选 0 项（未选服务时，目标应用将按隐藏全部服务处理）");
            } else {
                tvSummary.setText("已手动选择 " + selectedServices.size() + " 项服务");
            }
        };

        renderHolder[0] = () -> {
            container.removeAllViews();
            updateSummary.run();

            // 0. 暂不可用的已选服务（保留给用户取消勾选，不静默抹掉）
            List<String> currentMissing = new ArrayList<>();
            for (String comp : selectedServices) {
                if (!byComp.containsKey(comp)) {
                    currentMissing.add(comp);
                }
            }
            if (!currentMissing.isEmpty()) {
                addVisibleServiceSectionHeader(container, "已选但暂不可用（可取消勾选）");
                for (String comp : currentMissing) {
                    addVisibleServiceCheckboxRow(container, comp, "应用已卸载或停用", true,
                            isManualMode[0], false, (btn, checked) -> {
                                if (!checked) {
                                    selectedServices.remove(comp);
                                    renderHolder[0].run();
                                }
                            });
                }
            }

            // 1. 推荐系统服务
            if (!recommended.isEmpty()) {
                addVisibleServiceSectionHeader(container, "推荐系统服务");
                for (VisibleServiceOption opt : recommended) {
                    boolean checked = isManualMode[0]
                            ? selectedServices.contains(opt.componentName)
                            : (finalAutoPicked != null && finalAutoPicked.componentName.equals(opt.componentName));
                    String sub = opt.packageName + ((opt.feedbackType & 1) != 0 ? " · 语音读屏" : " · 系统服务");
                    addVisibleServiceCheckboxRow(container, opt.label, sub, checked,
                            isManualMode[0], false, (btn, isChecked) -> {
                                if (!isManualMode[0]) {
                                    isManualMode[0] = true;
                                    rbManual.setChecked(true);
                                    selectedServices.clear();
                                    if (isChecked) {
                                        selectedServices.add(opt.componentName);
                                    }
                                    renderHolder[0].run();
                                    return;
                                }
                                if (isChecked) {
                                    selectedServices.add(opt.componentName);
                                } else {
                                    selectedServices.remove(opt.componentName);
                                }
                                updateSummary.run();
                            });
                }
            }

            // 2. 其他系统服务
            if (!otherSystem.isEmpty()) {
                addVisibleServiceSectionHeader(container, "其他系统服务");
                for (VisibleServiceOption opt : otherSystem) {
                    boolean checked = isManualMode[0]
                            ? selectedServices.contains(opt.componentName)
                            : (finalAutoPicked != null && finalAutoPicked.componentName.equals(opt.componentName));
                    addVisibleServiceCheckboxRow(container, opt.label, opt.packageName, checked,
                            isManualMode[0], false, (btn, isChecked) -> {
                                if (!isManualMode[0]) {
                                    isManualMode[0] = true;
                                    rbManual.setChecked(true);
                                    selectedServices.clear();
                                    if (isChecked) {
                                        selectedServices.add(opt.componentName);
                                    }
                                    renderHolder[0].run();
                                    return;
                                }
                                if (isChecked) {
                                    selectedServices.add(opt.componentName);
                                } else {
                                    selectedServices.remove(opt.componentName);
                                }
                                updateSummary.run();
                            });
                }
            }

            // 3. 第三方服务（默认折叠 + 首次勾选弹防误选提醒 + 展开后自动滚动到可见区）
            if (!thirdParty.isEmpty()) {
                TextView foldHeader = new TextView(this);
                foldHeader.setText((thirdPartyExpanded[0] ? "▼ 第三方服务（谨慎勾选，共 " : "▶ 第三方服务（默认折叠，共 ")
                        + thirdParty.size() + " 项）");
                foldHeader.setTextSize(13f);
                foldHeader.setTextColor(getResources().getColor(R.color.text_primary));
                foldHeader.setGravity(android.view.Gravity.CENTER_VERTICAL);
                foldHeader.setMinHeight(dp(44));
                foldHeader.setPadding(dp(10), dp(10), dp(10), dp(10));
                android.util.TypedValue outVal = new android.util.TypedValue();
                if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, outVal, true)) {
                    foldHeader.setBackgroundResource(outVal.resourceId);
                }
                foldHeader.setOnClickListener(v -> {
                    thirdPartyExpanded[0] = !thirdPartyExpanded[0];
                    renderHolder[0].run();
                    if (thirdPartyExpanded[0] && scrollView != null) {
                        scrollView.post(() -> {
                            View latestHeader = currentFoldHeaderRef[0];
                            if (latestHeader != null) {
                                int targetY = Math.max(0, container.getTop() + latestHeader.getTop() - dp(8));
                                scrollView.smoothScrollTo(0, targetY);
                            }
                        });
                    }
                });
                currentFoldHeaderRef[0] = foldHeader;
                container.addView(foldHeader);

                if (thirdPartyExpanded[0]) {
                    for (VisibleServiceOption opt : thirdParty) {
                        boolean checked = isManualMode[0] && selectedServices.contains(opt.componentName);
                        addVisibleServiceCheckboxRow(container, opt.label,
                                opt.packageName + " · 第三方服务", checked,
                                isManualMode[0], true, (btn, isChecked) -> {
                                    if (!isChecked) {
                                        selectedServices.remove(opt.componentName);
                                        updateSummary.run();
                                        return;
                                    }
                                    Runnable applyCheck = () -> {
                                        if (!isManualMode[0]) {
                                            isManualMode[0] = true;
                                            rbManual.setChecked(true);
                                            selectedServices.clear();
                                        }
                                        selectedServices.add(opt.componentName);
                                        renderHolder[0].run();
                                    };
                                    if (!thirdPartyWarnedOnce[0]) {
                                        btn.setChecked(false);
                                        new MaterialAlertDialogBuilder(SettingsActivity.this)
                                                .setTitle("确认显示第三方服务")
                                                .setMessage("勾选后，目标应用将能够检测到「" + opt.label
                                                        + "」，可能会重新限制页面读取。希望隐藏的服务请勿勾选。")
                                                .setPositiveButton("仍要显示", (d2, w2) -> {
                                                    thirdPartyWarnedOnce[0] = true;
                                                    applyCheck.run();
                                                })
                                                .setNegativeButton("取消", null)
                                                .show();
                                    } else {
                                        applyCheck.run();
                                    }
                                });
                    }
                }
            }

            if (recommended.isEmpty() && otherSystem.isEmpty() && thirdParty.isEmpty() && currentMissing.isEmpty()) {
                TextView empty = new TextView(this);
                empty.setText("未在当前设备上发现已安装的无障碍服务。");
                empty.setTextColor(getResources().getColor(R.color.text_secondary));
                empty.setTextSize(13f);
                empty.setPadding(dp(10), dp(16), dp(10), dp(16));
                container.addView(empty);
            }
        };

        rgMode.setOnCheckedChangeListener((group, checkedId) -> {
            boolean manual = checkedId == R.id.rb_visible_mode_manual;
            if (isManualMode[0] != manual) {
                isManualMode[0] = manual;
                // 首次从自动切到手动且尚无手动记录时，预填当前自动选中的服务方便用户微调
                if (manual && selectedServices.isEmpty() && finalAutoPicked != null) {
                    selectedServices.add(finalAutoPicked.componentName);
                }
                renderHolder[0].run();
            }
        });

        renderHolder[0].run();

        new MaterialAlertDialogBuilder(this)
                .setTitle("选择可见服务")
                .setView(dialogView)
                .setPositiveButton("保存", (d, which) -> {
                    String newMode = isManualMode[0]
                            ? ModuleConfig.VISIBLE_MODE_MANUAL
                            : ModuleConfig.VISIBLE_MODE_AUTO;
                    String formattedServices = ModuleConfig.formatVisibleServices(selectedServices);
                    sp.edit()
                            .putString(ModuleConfig.PREF_HIDE_VISIBLE_MODE, newMode)
                            .putString(ModuleConfig.PREF_HIDE_VISIBLE_SERVICES, formattedServices)
                            .apply();
                    mHideStatsLoaded = false;
                    syncCurrentHideConfigToModule();
                    refreshHideA11yUi();
                    Toast.makeText(SettingsActivity.this,
                            isManualMode[0]
                                    ? (selectedServices.isEmpty()
                                            ? "已保存手动模式（当前未选服务，将降级为隐藏全部服务）"
                                            : "已保存 " + selectedServices.size() + " 项可见服务")
                                    : "已切换为自动选择推荐服务",
                            Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void addVisibleServiceSectionHeader(LinearLayout container, String title) {
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextSize(12f);
        tv.setTextColor(getResources().getColor(R.color.text_secondary));
        tv.setPadding(dp(8), dp(10), dp(8), dp(4));
        container.addView(tv);
    }

    private void addVisibleServiceCheckboxRow(LinearLayout container, String title, String subtitle,
            boolean checked, boolean manualMode, boolean isThirdParty,
            android.widget.CompoundButton.OnCheckedChangeListener listener) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(6), dp(8), dp(6));

        android.widget.CheckBox cb = new android.widget.CheckBox(this);
        cb.setChecked(checked);
        if (!manualMode && !isThirdParty) {
            cb.setAlpha(0.75f);
        }
        cb.setOnCheckedChangeListener(listener);

        LinearLayout textBox = new LinearLayout(this);
        textBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMarginStart(dp(6));
        textBox.setLayoutParams(lp);

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextSize(14f);
        tvTitle.setTextColor(getResources().getColor(R.color.text_primary));

        TextView tvSub = new TextView(this);
        tvSub.setText(subtitle);
        tvSub.setTextSize(11.5f);
        tvSub.setTextColor(getResources().getColor(R.color.text_secondary));

        textBox.addView(tvTitle);
        textBox.addView(tvSub);
        row.addView(cb);
        row.addView(textBox);
        row.setOnClickListener(v -> cb.toggle());
        container.addView(row);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /**
     * 拉起两个物理隔离的阅后即焚冷进程（{@code :hide_probe} 与 {@code :hide_probe_visible}），
     * 串行端到端验证「隐藏全部服务」与「仅显示指定服务」两套模式及 {@code system_server} 钩子命中证明。
     */
    private void runHideAccessibilitySelfTest() {
        if (!ModuleConfig.isModuleLoaded(this)) {
            Toast.makeText(this, "模块本次开机未加载，无法执行防检测自检", Toast.LENGTH_LONG).show();
            return;
        }

        // 读取主进程看到的真实系统状态作为对照基线（主进程 PID 不在自检范围内）
        int realEnabledCount = 0;
        boolean realAmEnabled = false;
        boolean realTouchExploration = false;
        int realSecureInt = -1;
        int realSecureServiceCount = -1;
        try {
            AccessibilityManager am = (AccessibilityManager) getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am != null) {
                realAmEnabled = am.isEnabled();
                realTouchExploration = am.isTouchExplorationEnabled();
                List<AccessibilityServiceInfo> en = am.getEnabledAccessibilityServiceList(
                        AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
                realEnabledCount = en == null ? 0 : en.size();
            }
        } catch (Throwable ignored) {
        }
        try {
            realSecureInt = Settings.Secure.getInt(
                    getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, -1);
            String rawSec = Settings.Secure.getString(
                    getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (rawSec == null || rawSec.trim().isEmpty()) {
                realSecureServiceCount = 0;
            } else {
                int cnt = 0;
                for (String s : rawSec.split(":")) {
                    if (s != null && !s.trim().isEmpty()) {
                        cnt++;
                    }
                }
                realSecureServiceCount = cnt;
            }
        } catch (Throwable ignored) {
        }
        final boolean baselineEnabled = realAmEnabled;
        final boolean baselineTouchExploration = realTouchExploration;
        final int baselineEnabledCount = realEnabledCount;
        final int baselineSecureInt = realSecureInt;
        final int baselineSecureServiceCount = realSecureServiceCount;
        final long selfTestStartElapsedMs = android.os.SystemClock.elapsedRealtime();

        final AlertDialog loadingDialog = new MaterialAlertDialogBuilder(this)
                .setTitle("一键自检")
                .setMessage("正在依次验证「隐藏全部服务」与「仅显示指定服务」...")
                .setCancelable(false)
                .show();

        final Handler mainHandler = new Handler(Looper.getMainLooper());
        final boolean[] completed = { false };
        final Runnable timeoutTask = () -> {
            if (completed[0]) {
                return;
            }
            completed[0] = true;
            if (loadingDialog.isShowing()) {
                loadingDialog.dismiss();
            }
            long waitedMs = Math.max(0L, android.os.SystemClock.elapsedRealtime() - selfTestStartElapsedMs);
            String msg = "未在 6 秒内收到完整自检结果，请确认 LSPosed 模块已激活且未限制本应用后台运行。";
            StringBuilder diag = new StringBuilder();
            diag.append("防检测自检超时\n").append(msg).append("\n\n--- 底层诊断信息 ---\n");
            diag.append("stage=timeout_6000ms (waitedMs=").append(waitedMs).append(")\n");
            appendHideSelfTestEnvDiag(diag, baselineEnabled, baselineEnabledCount,
                    baselineSecureInt, baselineSecureServiceCount);
            final String timeoutDiag = diag.toString();
            ModuleConfig.saveLastHideSelfTestDiag(SettingsActivity.this, "TIMEOUT", timeoutDiag);
            new MaterialAlertDialogBuilder(SettingsActivity.this)
                    .setTitle("自检超时")
                    .setMessage(msg)
                    .setPositiveButton("知道了", null)
                    .setNeutralButton("复制诊断", (d, w) -> copyHideSelfTestDiag(timeoutDiag))
                    .setNegativeButton("重新自检", (d, w) -> runHideAccessibilitySelfTest())
                    .show();
        };
        mainHandler.postDelayed(timeoutTask, 6000L);

        android.os.ResultReceiver hideReceiver = new android.os.ResultReceiver(mainHandler) {
            @Override
            protected void onReceiveResult(int resultCode, Bundle hideData) {
                if (completed[0]) {
                    return;
                }
                if (hideData == null || !hideData.getBoolean(HideSelfTestService.RES_ARMED, false)) {
                    completed[0] = true;
                    mainHandler.removeCallbacks(timeoutTask);
                    if (loadingDialog.isShowing()) {
                        loadingDialog.dismiss();
                    }
                    long totalMs = Math.max(0L,
                            android.os.SystemClock.elapsedRealtime() - selfTestStartElapsedMs);
                    showHideSelfTestReportDialog(hideData, null, baselineEnabled,
                            baselineTouchExploration, baselineEnabledCount,
                            baselineSecureInt, baselineSecureServiceCount, totalMs);
                    return;
                }

                // 第 1 轮完成，立刻启动物理隔离的第 2 轮冷进程验证“仅显示指定服务”
                android.os.ResultReceiver visibleReceiver = new android.os.ResultReceiver(mainHandler) {
                    @Override
                    protected void onReceiveResult(int rCode2, Bundle visibleData) {
                        if (completed[0]) {
                            return;
                        }
                        completed[0] = true;
                        mainHandler.removeCallbacks(timeoutTask);
                        if (loadingDialog.isShowing()) {
                            loadingDialog.dismiss();
                        }
                        long totalMs = Math.max(0L,
                                android.os.SystemClock.elapsedRealtime() - selfTestStartElapsedMs);
                        showHideSelfTestReportDialog(hideData, visibleData, baselineEnabled,
                                baselineTouchExploration, baselineEnabledCount,
                                baselineSecureInt, baselineSecureServiceCount, totalMs);
                    }
                };
                try {
                    Intent visibleIntent = new Intent(SettingsActivity.this,
                            HideSelfTestService.VisibleProbeService.class);
                    visibleIntent.putExtra(HideSelfTestService.EXTRA_MODE,
                            HideSelfTestService.MODE_VISIBLE);
                    visibleIntent.putExtra(HideSelfTestService.EXTRA_RECEIVER, visibleReceiver);
                    startService(visibleIntent);
                } catch (Throwable t) {
                    completed[0] = true;
                    mainHandler.removeCallbacks(timeoutTask);
                    if (loadingDialog.isShowing()) {
                        loadingDialog.dismiss();
                    }
                    long totalMs = Math.max(0L,
                            android.os.SystemClock.elapsedRealtime() - selfTestStartElapsedMs);
                    Bundle errVisible = new Bundle();
                    errVisible.putBoolean(HideSelfTestService.RES_ARMED, false);
                    errVisible.putString(HideSelfTestService.RES_ERROR,
                            "启动指定服务自检进程失败: " + t.getClass().getSimpleName());
                    showHideSelfTestReportDialog(hideData, errVisible, baselineEnabled,
                            baselineTouchExploration, baselineEnabledCount,
                            baselineSecureInt, baselineSecureServiceCount, totalMs);
                }
            }
        };

        try {
            Intent intent = new Intent(this, HideSelfTestService.class);
            intent.putExtra(HideSelfTestService.EXTRA_MODE, HideSelfTestService.MODE_HIDE);
            intent.putExtra(HideSelfTestService.EXTRA_RECEIVER, hideReceiver);
            startService(intent);
        } catch (Throwable t) {
            completed[0] = true;
            mainHandler.removeCallbacks(timeoutTask);
            if (loadingDialog.isShowing()) {
                loadingDialog.dismiss();
            }
            String errMsg = "启动自检子进程失败: " + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : ": " + t.getMessage());
            StringBuilder diag = new StringBuilder();
            diag.append("防检测自检启动失败\n").append(errMsg).append("\n\n--- 底层诊断信息 ---\n");
            diag.append("stage=start_service_failed\n");
            diag.append("exception=").append(t).append('\n');
            appendHideSelfTestEnvDiag(diag, baselineEnabled, baselineEnabledCount,
                    baselineSecureInt, baselineSecureServiceCount);
            final String startErrDiag = diag.toString();
            ModuleConfig.saveLastHideSelfTestDiag(this, "START_FAILED", startErrDiag);
            new MaterialAlertDialogBuilder(this)
                    .setTitle("防检测自检失败")
                    .setMessage(errMsg)
                    .setPositiveButton("知道了", null)
                    .setNeutralButton("复制诊断", (d, w) -> copyHideSelfTestDiag(startErrDiag))
                    .setNegativeButton("重新自检", (d, w) -> runHideAccessibilitySelfTest())
                    .show();
        }
    }

    private void showHideSelfTestReportDialog(Bundle hideData, Bundle visibleData,
            boolean baselineEnabled, boolean baselineTouchExploration,
            int baselineEnabledCount, int baselineSecureInt, int baselineSecureServiceCount,
            long totalMs) {
        if (hideData == null || !hideData.getBoolean(HideSelfTestService.RES_ARMED, false)) {
            String err = hideData == null ? "未返回有效数据"
                    : hideData.getString(HideSelfTestService.RES_ERROR, "模块未响应自检指令");
            StringBuilder diag = new StringBuilder();
            diag.append("防检测自检失败\n").append(err).append("\n\n--- 底层诊断信息 ---\n");
            diag.append("stage=arm_failed (totalMs=").append(totalMs).append(")\n");
            if (hideData != null) {
                diag.append("probePid=").append(hideData.getInt(HideSelfTestService.RES_PROBE_PID, -1))
                        .append(", procAgeMs=").append(hideData.getLong(HideSelfTestService.RES_PROC_AGE_MS, -1L))
                        .append(", armMs=").append(hideData.getLong(HideSelfTestService.RES_ARM_MS, -1L))
                        .append('\n');
                String serverFp = hideData.getString(HideSelfTestService.RES_SERVER_FP, "");
                if (!serverFp.isEmpty()) {
                    diag.append("server: ver=").append(hideData.getString(HideSelfTestService.RES_SERVER_VER, ""))
                            .append(", fp=").append(serverFp)
                            .append(", hotReload=").append(hideData.getInt(HideSelfTestService.RES_HOT_RELOAD_COUNT, -1))
                            .append(", fw=").append(hideData.getString(HideSelfTestService.RES_FRAMEWORK, ""))
                            .append('\n');
                }
            }
            appendHideSelfTestEnvDiag(diag, baselineEnabled, baselineEnabledCount,
                    baselineSecureInt, baselineSecureServiceCount);
            final String armFailDiag = diag.toString();
            ModuleConfig.saveLastHideSelfTestDiag(this, "ARM_FAILED", armFailDiag);
            new MaterialAlertDialogBuilder(this)
                    .setTitle("防检测自检失败")
                    .setMessage(err)
                    .setPositiveButton("知道了", null)
                    .setNeutralButton("复制诊断", (d, w) -> copyHideSelfTestDiag(armFailDiag))
                    .setNegativeButton("重新自检", (d, w) -> runHideAccessibilitySelfTest())
                    .show();
            return;
        }

        // ── 1. 隐藏全部服务（4 项实测 + 命中证明） ────────────────────────────
        boolean amEnabled = hideData.getBoolean(HideSelfTestService.RES_AM_ENABLED, true);
        int enabledCount = hideData.getInt(HideSelfTestService.RES_ENABLED_LIST_COUNT, -1);
        int secureInt = hideData.getInt(HideSelfTestService.RES_SECURE_ENABLED_INT, -1);
        String secureStr = hideData.getString(HideSelfTestService.RES_SECURE_SERVICES_STR, "");
        String pointHitsRaw = hideData.getString(HideSelfTestService.RES_SELF_TEST_HITS, "");
        boolean stopOk = hideData.getBoolean(HideSelfTestService.RES_STOP_OK, true);

        long hitAddClient = parseSelfTestPointHit(pointHitsRaw, "addClient");
        long hitEnabledList = parseSelfTestPointHit(pointHitsRaw, "getEnabledList");
        long hitSecureFlag = parseSelfTestPointHit(pointHitsRaw, "GET_secure(accessibility_enabled)");
        long hitSecureList = parseSelfTestPointHit(pointHitsRaw, "GET_secure(enabled_accessibility_services)");

        boolean okAddClient = !amEnabled && hitAddClient > 0;
        boolean okEnabledList = enabledCount == 0 && hitEnabledList > 0;
        boolean okSecureFlag = secureInt == 0 && hitSecureFlag > 0;
        boolean okSecureList = (secureStr == null || secureStr.isEmpty()) && hitSecureList > 0;
        int hidePassCount = (okAddClient ? 1 : 0) + (okEnabledList ? 1 : 0)
                + (okSecureFlag ? 1 : 0) + (okSecureList ? 1 : 0);
        boolean hidePass = stopOk && hidePassCount == 4;

        // ── 2. 仅显示指定服务（4 项实测 + 反馈筛选 + 未误开触摸探索） ─────────────
        Bundle metaSrc = (visibleData != null && visibleData.getBoolean(HideSelfTestService.RES_ARMED, false))
                ? visibleData : hideData;
        String expectedServices = ModuleConfig.formatVisibleServices(
                ModuleConfig.parseVisibleServices(
                        metaSrc.getString(HideSelfTestService.RES_VISIBLE_EFFECTIVE_SERVICES, "")));
        String expectedLabels = metaSrc.getString(HideSelfTestService.RES_VISIBLE_EFFECTIVE_LABELS, "");
        String visibleMode = metaSrc.getString(HideSelfTestService.RES_VISIBLE_MODE, ModuleConfig.VISIBLE_MODE_AUTO);
        int expectedFeedbackMask = metaSrc.getInt(HideSelfTestService.RES_VISIBLE_FEEDBACK_MASK, 0);
        boolean expectVisibleNonEmpty = !expectedServices.isEmpty();

        boolean visArmed = visibleData != null && visibleData.getBoolean(HideSelfTestService.RES_ARMED, false);
        boolean visStopOk = visibleData != null && visibleData.getBoolean(HideSelfTestService.RES_STOP_OK, true);
        boolean visAmEnabled = visibleData != null && visibleData.getBoolean(HideSelfTestService.RES_AM_ENABLED, false);
        boolean visTouchExploration = visibleData != null
                && visibleData.getBoolean(HideSelfTestService.RES_AM_TOUCH_EXPLORATION, false);
        String visEnabledComps = visibleData == null ? ""
                : ModuleConfig.formatVisibleServices(ModuleConfig.parseVisibleServices(
                        visibleData.getString(HideSelfTestService.RES_ENABLED_LIST_COMPONENTS, "")));
        int visSpokenCount = visibleData == null ? -1
                : visibleData.getInt(HideSelfTestService.RES_SPOKEN_LIST_COUNT, -1);
        int visZeroCount = visibleData == null ? -1
                : visibleData.getInt(HideSelfTestService.RES_ZERO_FEEDBACK_LIST_COUNT, -1);
        int visSecureInt = visibleData == null ? -1
                : visibleData.getInt(HideSelfTestService.RES_SECURE_ENABLED_INT, -1);
        String visSecureStr = visibleData == null ? ""
                : ModuleConfig.formatVisibleServices(ModuleConfig.parseVisibleServices(
                        visibleData.getString(HideSelfTestService.RES_SECURE_SERVICES_STR, "")));
        String visPointHits = visibleData == null ? ""
                : visibleData.getString(HideSelfTestService.RES_SELF_TEST_HITS, "");

        long visHitAddClient = parseSelfTestPointHit(visPointHits, "addClient");
        long visHitEnabledList = parseSelfTestPointHit(visPointHits, "getEnabledList");
        long visHitSecureFlag = parseSelfTestPointHit(visPointHits, "GET_secure(accessibility_enabled)");
        long visHitSecureList = parseSelfTestPointHit(visPointHits, "GET_secure(enabled_accessibility_services)");

        boolean okVisAmEnabled = visArmed && (visAmEnabled == expectVisibleNonEmpty) && visHitAddClient > 0;
        boolean okVisNoSpuriousTouch = visArmed && (baselineTouchExploration || !visTouchExploration);
        boolean okVisEnabledList = visArmed && expectedServices.equals(visEnabledComps) && visHitEnabledList > 0;
        boolean okVisSecureFlag = visArmed
                && (visSecureInt == (expectVisibleNonEmpty ? 1 : 0)) && visHitSecureFlag > 0;
        boolean okVisSecureList = visArmed && expectedServices.equals(visSecureStr) && visHitSecureList > 0;
        boolean expectSpokenNonEmpty = expectVisibleNonEmpty
                && (expectedFeedbackMask == -1 || (expectedFeedbackMask & 1) != 0);
        boolean okVisFeedbackFilter = visArmed && visZeroCount == 0
                && (expectSpokenNonEmpty ? visSpokenCount > 0 : visSpokenCount == 0);
        int visPassCount = (okVisAmEnabled ? 1 : 0) + (okVisEnabledList ? 1 : 0)
                + (okVisSecureFlag ? 1 : 0) + (okVisSecureList ? 1 : 0);
        boolean visPass = visArmed && visStopOk && visPassCount == 4
                && okVisNoSpuriousTouch && okVisFeedbackFilter;

        boolean allPass = hidePass && visPass;

        String hooks = metaSrc.getString(HideSelfTestService.RES_HOOKS, "未挂载");
        String mountIssues = metaSrc.getString(HideSelfTestService.RES_MOUNT_ISSUES, "");
        String lastError = metaSrc.getString(HideSelfTestService.RES_LAST_ERROR, "");
        String selfTestState = hideData.getString(HideSelfTestService.RES_SELF_TEST_STATE, "");
        String selfTestTrace = hideData.getString(HideSelfTestService.RES_SELF_TEST_TRACE, "");
        boolean pmBound = metaSrc.getBoolean(HideSelfTestService.RES_PM_BOUND, false);
        String moduleEnabledCached = metaSrc.getString(HideSelfTestService.RES_MODULE_ENABLED_CACHED, "");
        String serverFp = metaSrc.getString(HideSelfTestService.RES_SERVER_FP, "");
        String serverVer = metaSrc.getString(HideSelfTestService.RES_SERVER_VER, "");
        int hotReloadCount = metaSrc.getInt(HideSelfTestService.RES_HOT_RELOAD_COUNT, -1);
        String framework = metaSrc.getString(HideSelfTestService.RES_FRAMEWORK, "");
        boolean hideEnabled = metaSrc.getBoolean(HideSelfTestService.RES_HIDE_ENABLED, false);
        int blockedCount = metaSrc.getInt(HideSelfTestService.RES_BLOCKED_COUNT, 0);
        int spoofCount = metaSrc.getInt(HideSelfTestService.RES_SPOOF_COUNT, 0);
        long queries = metaSrc.getLong(HideSelfTestService.RES_QUERIES, 0L);
        long hits = metaSrc.getLong(HideSelfTestService.RES_HITS, 0L);
        String lastHit = metaSrc.getString(HideSelfTestService.RES_LAST_HIT, "");
        int probePid = hideData.getInt(HideSelfTestService.RES_PROBE_PID, -1);
        long procAgeMs = hideData.getLong(HideSelfTestService.RES_PROC_AGE_MS, -1L);
        long armMs = hideData.getLong(HideSelfTestService.RES_ARM_MS, -1L);
        long stopMs = hideData.getLong(HideSelfTestService.RES_STOP_MS, -1L);
        String probeError = hideData.getString(HideSelfTestService.RES_ERROR, "");

        // 面向用户的清晰中文结论
        StringBuilder userReport = new StringBuilder();
        if (allPass) {
            userReport.append("✅ 防无障碍检测两项模式均工作正常！");
        } else if (!stopOk || !visStopOk) {
            userReport.append("⚠️ 结束自检回执超时，建议点击「复制诊断」排查");
        } else {
            userReport.append("⚠️ 部分检测项未通过，建议点击「复制诊断」排查");
        }

        userReport.append("\n\n【隐藏全部服务】").append(hidePass ? "4/4 通过" : hidePassCount + "/4 异常").append('\n');
        userReport.append(okAddClient
                ? "✅ 无障碍状态：已关闭\n"
                : "❌ 无障碍状态：" + (amEnabled ? "仍显示已开启" : "未触发底层拦截") + "\n");
        userReport.append(okEnabledList
                ? "✅ 已开启服务：0 项\n"
                : "❌ 已开启服务：" + (enabledCount > 0 ? "仍可见 " + enabledCount + " 项" : "未触发底层拦截") + "\n");
        userReport.append(okSecureFlag
                ? "✅ 系统开关：已关闭\n"
                : "❌ 系统开关：" + (secureInt != 0 ? "未隐藏（值为 " + secureInt + "）" : "未触发底层拦截") + "\n");
        userReport.append(okSecureList
                ? "✅ 系统服务列表：空\n"
                : "❌ 系统服务列表：" + (secureStr != null && !secureStr.isEmpty() ? "未隐藏" : "未触发底层拦截") + "\n");

        userReport.append("\n【仅显示指定服务】");
        if (!expectVisibleNonEmpty) {
            userReport.append(visPass ? "已降级隐藏 · 4/4 通过" : "异常（当前无可用服务）").append('\n');
        } else {
            userReport.append(visPass ? "4/4 通过" : visPassCount + "/4 异常").append('\n');
        }
        String displayLabel = expectedLabels.isEmpty() ? "无可用服务（已降级隐藏）" : expectedLabels;
        userReport.append(okVisAmEnabled
                ? "✅ 无障碍状态：" + (expectVisibleNonEmpty ? "已开启" : "已降级关闭") + "\n"
                : "❌ 无障碍状态：与配置不符（实测 " + (visAmEnabled ? "已开启" : "已关闭") + "）\n");
        userReport.append(okVisEnabledList
                ? "✅ 已开启服务：" + displayLabel + "\n"
                : "❌ 已开启服务：与所选不一致\n");
        userReport.append(okVisSecureFlag
                ? "✅ 系统开关：" + (expectVisibleNonEmpty ? "已开启" : "已降级关闭") + "\n"
                : "❌ 系统开关：与配置不符（实测 " + visSecureInt + "）\n");
        userReport.append(okVisSecureList
                ? "✅ 系统服务列表：与所选一致\n"
                : "❌ 系统服务列表：与所选不一致\n");
        userReport.append(okVisFeedbackFilter
                ? "✅ 反馈类型筛选：正常\n"
                : "❌ 反馈类型筛选：异常（spoken=" + visSpokenCount + ", zero=" + visZeroCount + "）\n");
        if (!okVisNoSpuriousTouch) {
            userReport.append("❌ 触摸浏览状态：误开启（请升级重启后重试）\n");
        }

        userReport.append("\n");
        if (baselineEnabledCount > 0 || baselineEnabled) {
            userReport.append("系统对照：本机实际开启 ").append(baselineEnabledCount).append(" 项服务。\n");
        } else {
            userReport.append("系统对照：本机当前未开启无障碍服务。\n");
        }
        if (!hideEnabled) {
            userReport.append("当前保护：防检测总开关未开启（本次仅验证底层能力）。\n");
        } else if (blockedCount == 0 && spoofCount == 0) {
            userReport.append("当前保护：已开启，尚未选择目标应用。\n");
        } else {
            userReport.append("当前保护：隐藏全部 ").append(blockedCount)
                    .append(" 个应用 / 仅显示指定 ").append(spoofCount)
                    .append(" 个应用（本次开机累计拦截 ").append(hits).append(" 次）。\n");
        }
        userReport.append("自检通过表示模块返回结果符合配置，具体应用兼容性请以实际使用为准。");

        // 完整技术诊断文本仅放进「复制诊断」与日志持久化
        StringBuilder diagReport = new StringBuilder(userReport);
        diagReport.append("\n\n--- 底层诊断信息 ---\n");
        appendHideSelfTestEnvDiag(diagReport, baselineEnabled, baselineEnabledCount,
                baselineSecureInt, baselineSecureServiceCount);
        boolean fpMismatch = !serverFp.isEmpty() && !BuildConfig.PROBE_FINGERPRINT.equals(serverFp);
        diagReport.append("server: ver=").append(serverVer.isEmpty() ? "<legacy>" : serverVer)
                .append(", fp=").append(serverFp.isEmpty() ? "<legacy>" : serverFp)
                .append(fpMismatch ? " [MISMATCH! 升级后可能未重启/未热重载]" : "")
                .append(", hotReload=").append(hotReloadCount)
                .append(", fw=").append(framework.isEmpty() ? "<legacy>" : framework)
                .append('\n');
        diagReport.append("hideRound: totalMs=").append(totalMs)
                .append(", probePid=").append(probePid)
                .append(", procAgeMs=").append(procAgeMs)
                .append(", armMs=").append(armMs)
                .append(", stopOk=").append(stopOk)
                .append(", stopMs=").append(stopMs)
                .append(", hits={").append(pointHitsRaw).append("}\n");
        diagReport.append("hideValues: amEnabled=").append(amEnabled)
                .append(", enabledCount=").append(enabledCount)
                .append(", secureInt=").append(secureInt)
                .append(", secureServices=").append((secureStr == null || secureStr.isEmpty()) ? "<empty>" : secureStr)
                .append('\n');
        diagReport.append("visibleRound: armed=").append(visArmed)
                .append(", stopOk=").append(visStopOk)
                .append(", mode=").append(visibleMode)
                .append(", expected=").append(expectedServices.isEmpty() ? "<empty>" : expectedServices)
                .append(", expectedMask=").append(expectedFeedbackMask)
                .append(", hits={").append(visPointHits).append("}\n");
        diagReport.append("visibleValues: amEnabled=").append(visAmEnabled)
                .append(", touchExploration=").append(visTouchExploration)
                .append(", enabledComps=").append(visEnabledComps.isEmpty() ? "<empty>" : visEnabledComps)
                .append(", spokenCount=").append(visSpokenCount)
                .append(", zeroCount=").append(visZeroCount)
                .append(", secureInt=").append(visSecureInt)
                .append(", secureServices=").append(visSecureStr.isEmpty() ? "<empty>" : visSecureStr)
                .append('\n');
        diagReport.append("hooks=").append(hooks).append('\n');
        if (!mountIssues.isEmpty()) {
            diagReport.append("mountIssues=").append(mountIssues).append('\n');
        }
        if (!selfTestState.isEmpty() || !selfTestTrace.isEmpty()) {
            diagReport.append("selfTest: state=").append(selfTestState.isEmpty() ? "<none>" : selfTestState)
                    .append(", trace=").append(selfTestTrace.isEmpty() ? "<none>" : selfTestTrace)
                    .append('\n');
        }
        if (!probeError.isEmpty()) {
            diagReport.append("probeError=").append(probeError).append('\n');
        }
        if (!lastError.isEmpty()) {
            diagReport.append("serverLastError=").append(lastError).append('\n');
        }
        diagReport.append("runtime: pmBound=").append(pmBound)
                .append(", moduleEnabledCached=").append(moduleEnabledCached.isEmpty() ? "<legacy>" : moduleEnabledCached)
                .append('\n');
        diagReport.append("config: hideEnabled=").append(hideEnabled)
                .append(", hideAllCount=").append(blockedCount)
                .append(", visibleAppsCount=").append(spoofCount)
                .append(", visibleMode=").append(visibleMode)
                .append(", visibleServices=").append(expectedServices.isEmpty() ? "<none>" : expectedServices)
                .append(", queries=").append(queries)
                .append(", hits=").append(hits);
        if (lastHit != null && !lastHit.isEmpty()) {
            diagReport.append("\nlastHit=").append(lastHit);
        }

        final String finalUserReport = userReport.toString();
        final String finalDiagReport = diagReport.toString();
        final String savedStatus = allPass ? "PASS" : ((!stopOk || !visStopOk) ? "STOP_TIMEOUT" : "ABNORMAL");
        ModuleConfig.saveLastHideSelfTestDiag(this, savedStatus, finalDiagReport);
        if (hideA11ySelfTestDesc != null) {
            hideA11ySelfTestDesc.setText("本次开机已拦截 " + hits + " 次检测");
        }
        mHideStatsLoaded = true;
        mCachedVisibleEffectiveServices = expectedServices;
        mCachedVisibleEffectiveLabels = expectedLabels;
        mCachedVisibleRecommendedLabels = metaSrc.getString(
                HideSelfTestService.RES_VISIBLE_RECOMMENDED_LABELS, "");
        mCachedVisibleConfiguredCount = metaSrc.getInt(
                HideSelfTestService.RES_VISIBLE_CONFIGURED_COUNT, 0);
        mCachedVisibleMissingCount = metaSrc.getInt(
                HideSelfTestService.RES_VISIBLE_MISSING_COUNT, 0);
        updateHideVisibleServicesDescText();

        new MaterialAlertDialogBuilder(this)
                .setTitle(allPass ? "防检测自检通过" : "防检测自检异常")
                .setMessage(finalUserReport)
                .setPositiveButton("知道了", null)
                .setNeutralButton("复制诊断", (d, w) -> copyHideSelfTestDiag(finalDiagReport))
                .setNegativeButton("重新自检", (d, w) -> runHideAccessibilitySelfTest())
                .show();
    }

    private void copyHideSelfTestDiag(String diagText) {
        android.content.ClipboardManager cm =
                (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(android.content.ClipData.newPlainText("hide_self_test", diagText));
            Toast.makeText(SettingsActivity.this, "详细诊断报告已复制", Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * 拼接统一的设备/系统/版本/模块加载态/主进程对照基线，供全部自检分支（成功、异常、失败、超时）复用。
     */
    private void appendHideSelfTestEnvDiag(StringBuilder sb, boolean baselineEnabled,
            int baselineEnabledCount, int baselineSecureInt, int baselineSecureServiceCount) {
        int bootCount = -1;
        String loadedRaw = "";
        String remoteEnable = "";
        try {
            bootCount = Settings.Global.getInt(getContentResolver(), "boot_count", -1);
        } catch (Throwable ignored) {
        }
        try {
            String v = Settings.Secure.getString(getContentResolver(), ModuleConfig.KEY_LOADED);
            loadedRaw = v == null ? "<null>" : v;
        } catch (Throwable ignored) {
            loadedRaw = "<err>";
        }
        try {
            String v = Settings.Secure.getString(getContentResolver(), ModuleConfig.KEY_ENABLE);
            remoteEnable = v == null ? "<null>" : v;
        } catch (Throwable ignored) {
            remoteEnable = "<err>";
        }
        sb.append("device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" (Android ").append(Build.VERSION.RELEASE)
                .append(", SDK ").append(Build.VERSION.SDK_INT)
                .append(", display=").append(Build.DISPLAY).append(")\n");
        sb.append("app: ver=").append(BuildConfig.VERSION_NAME)
                .append('(').append(BuildConfig.VERSION_CODE).append(')')
                .append(", fp=").append(BuildConfig.PROBE_FINGERPRINT)
                .append(", lsposedMode=").append(sp != null && sp.getBoolean("lsposed_mode", false))
                .append('\n');
        sb.append("module: loaded=").append(ModuleConfig.isModuleLoaded(this))
                .append(", bootCount=").append(bootCount)
                .append(", keyLoaded=").append(loadedRaw)
                .append(", keyEnable=").append(remoteEnable)
                .append('\n');
        sb.append("baseline: isEnabled=").append(baselineEnabled)
                .append(", enabledCount=").append(baselineEnabledCount)
                .append(", secureInt=").append(baselineSecureInt)
                .append(", secureServicesCount=").append(baselineSecureServiceCount)
                .append('\n');
    }

    private static long parseSelfTestPointHit(String raw, String pointName) {
        if (raw == null || raw.isEmpty() || pointName == null || pointName.isEmpty()) {
            return 0L;
        }
        String prefix = pointName + "=";
        for (String item : raw.split(",")) {
            if (item != null && item.startsWith(prefix)) {
                try {
                    return Long.parseLong(item.substring(prefix.length()).trim());
                } catch (Throwable ignored) {
                    return 0L;
                }
            }
        }
        return 0L;
    }

    private void showHideAccessibilityAppsDialog(final boolean spoofMode) {
        View dialogView = getLayoutInflater().inflate(R.layout.dialog_hide_apps, null);
        TextView tvHint = dialogView.findViewById(R.id.tv_hide_dialog_hint);
        EditText editSearch = dialogView.findViewById(R.id.edit_search_hide_app);
        android.widget.CheckBox checkShowSystem = dialogView.findViewById(R.id.check_show_system_apps);
        TextView tvSelectedCount = dialogView.findViewById(R.id.tv_hide_selected_count);
        View progressView = dialogView.findViewById(R.id.progress_hide_apps);
        ListView listView = dialogView.findViewById(R.id.list_hide_apps);

        if (tvHint != null) {
            if (spoofMode) {
                tvHint.setText("勾选的应用只能看到你在「向应用显示的服务」中指定的服务（无需实际开启），其余第三方服务会被隐藏。与「隐藏全部服务」互斥，重开目标应用生效。");
            } else {
                tvHint.setText("勾选的应用将无法检测到无障碍服务，无障碍工具在其中也可能无法读取页面或生效；若仍需读取页面，请改用「仅显示指定服务」。重开目标应用生效。");
            }
        }

        final String currentPrefKey = spoofMode
                ? ModuleConfig.PREF_HIDE_SPOOF_PACKAGES
                : ModuleConfig.PREF_HIDE_PACKAGES;
        final String oppositePrefKey = spoofMode
                ? ModuleConfig.PREF_HIDE_PACKAGES
                : ModuleConfig.PREF_HIDE_SPOOF_PACKAGES;
        final java.util.Set<String> selectedSet = new java.util.LinkedHashSet<>(
                ModuleConfig.parseHidePackages(sp.getString(currentPrefKey, "")));
        tvSelectedCount.setText("已选 " + selectedSet.size() + " 个");

        final List<InstalledAppCache.Entry> allApps = new ArrayList<>();
        final PackageManager pm = getPackageManager();

        class HideAppsAdapter extends BaseAdapter {
            List<InstalledAppCache.Entry> displayed = new ArrayList<>();

            void refreshFilter() {
                String query = editSearch.getText() == null ? "" : editSearch.getText().toString().trim().toLowerCase();
                boolean showSys = checkShowSystem.isChecked();
                List<InstalledAppCache.Entry> filtered = new ArrayList<>();
                for (InstalledAppCache.Entry item : allApps) {
                    boolean isWeChatPinned = spoofMode && "com.tencent.mm".equals(item.packageName);
                    if (!showSys && InstalledAppCache.isSystemForHidePicker(item)
                            && !selectedSet.contains(item.packageName)
                            && !isWeChatPinned) {
                        continue;
                    }
                    if (!query.isEmpty()) {
                        boolean match = item.label.toLowerCase().contains(query)
                                || item.packageName.toLowerCase().contains(query)
                                || item.pinyin.toLowerCase().contains(query);
                        if (!match) {
                            continue;
                        }
                    }
                    filtered.add(item);
                }
                Collections.sort(filtered, (a, b) -> {
                    boolean aSel = selectedSet.contains(a.packageName);
                    boolean bSel = selectedSet.contains(b.packageName);
                    if (aSel != bSel) {
                        return aSel ? -1 : 1;
                    }
                    if (spoofMode) {
                        boolean aWeChat = "com.tencent.mm".equals(a.packageName);
                        boolean bWeChat = "com.tencent.mm".equals(b.packageName);
                        if (aWeChat != bWeChat) {
                            return aWeChat ? -1 : 1;
                        }
                    }
                    return a.pinyin.compareToIgnoreCase(b.pinyin);
                });
                displayed = filtered;
                notifyDataSetChanged();
            }

            @Override
            public int getCount() {
                return displayed.size();
            }

            @Override
            public InstalledAppCache.Entry getItem(int position) {
                return displayed.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                if (convertView == null) {
                    convertView = getLayoutInflater().inflate(R.layout.item_app_picker, parent, false);
                }
                android.widget.ImageView iconView = convertView.findViewById(R.id.app_icon);
                android.widget.CheckedTextView ctv = convertView.findViewById(R.id.app_name);
                InstalledAppCache.Entry item = getItem(position);

                SpannableString text = new SpannableString(item.label + "\n" + item.packageName);
                int nl = item.label.length();
                text.setSpan(new android.text.style.RelativeSizeSpan(0.75f),
                        nl + 1, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                text.setSpan(new ForegroundColorSpan(getResources().getColor(R.color.text_secondary)),
                        nl + 1, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                ctv.setText(text);
                ctv.setChecked(selectedSet.contains(item.packageName));

                android.graphics.drawable.Drawable icon = mIconCache.get(item.packageName);
                if (icon == null) {
                    try {
                        icon = pm.getApplicationIcon(item.packageName);
                        if (icon != null) {
                            mIconCache.put(item.packageName, icon);
                        }
                    } catch (Throwable ignored) {
                    }
                }
                iconView.setImageDrawable(icon);

                View.OnClickListener toggleListener = v -> {
                    if (selectedSet.contains(item.packageName)) {
                        selectedSet.remove(item.packageName);
                        ctv.setChecked(false);
                    } else {
                        selectedSet.add(item.packageName);
                        ctv.setChecked(true);
                    }
                    tvSelectedCount.setText("已选 " + selectedSet.size() + " 个");
                };
                convertView.setOnClickListener(toggleListener);
                ctv.setOnClickListener(toggleListener);
                return convertView;
            }
        }

        final HideAppsAdapter adapter = new HideAppsAdapter();
        listView.setAdapter(adapter);

        editSearch.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
                adapter.refreshFilter();
            }
        });
        checkShowSystem.setOnCheckedChangeListener((btn, checked) -> adapter.refreshFilter());

        // 优先同步读取前台共享缓存：命中时直接跳过 ProgressBar 同步渲染，消除二次打开的闪烁转圈；
        // 未命中（首次打开或退到后台已自动清理释放）再走后台异步扫描。
        List<InstalledAppCache.Entry> cached = InstalledAppCache.getCachedSnapshot();
        if (cached != null) {
            allApps.addAll(cached);
            progressView.setVisibility(View.GONE);
            listView.setVisibility(View.VISIBLE);
            adapter.refreshFilter();
        }

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("选择目标应用")
                .setView(dialogView)
                .setPositiveButton("确定", (d, which) -> {
                    String formattedCurrent = ModuleConfig.formatHidePackages(selectedSet);
                    String oppositeOld = sp.getString(oppositePrefKey, "");
                    int oppositeOldCount = ModuleConfig.countHidePackages(oppositeOld);
                    String oppositeNew = ModuleConfig.subtractHidePackages(oppositeOld, selectedSet);
                    int movedCount = Math.max(0, oppositeOldCount - ModuleConfig.countHidePackages(oppositeNew));

                    sp.edit()
                            .putString(currentPrefKey, formattedCurrent)
                            .putString(oppositePrefKey, oppositeNew)
                            .apply();
                    syncCurrentHideConfigToModule();
                    refreshHideA11yUi();
                    String baseMsg = selectedSet.isEmpty()
                            ? (spoofMode ? "已清空仅显示指定服务名单" : "已清空隐藏全部服务名单")
                            : "已保存 " + selectedSet.size() + " 个应用";
                    if (movedCount > 0) {
                        baseMsg += spoofMode
                                ? "（已从隐藏全部服务移出 " + movedCount + " 个）"
                                : "（已从仅显示指定服务移出 " + movedCount + " 个）";
                    }
                    Toast.makeText(SettingsActivity.this, baseMsg, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .setNeutralButton("清空已选", null)
                .create();

        dialog.show();

        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            selectedSet.clear();
            tvSelectedCount.setText("已选 0 个");
            adapter.refreshFilter();
        });

        if (cached == null) {
            InstalledAppCache.loadAsync(this, loaded -> runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !dialog.isShowing()) {
                    return;
                }
                allApps.clear();
                allApps.addAll(loaded);
                progressView.setVisibility(View.GONE);
                listView.setVisibility(View.VISIBLE);
                adapter.refreshFilter();
            }));
        }
    }

    private void showDebugToolsDialog() {
        if (!sp.getBoolean("lsposed_mode", false)) {
            Toast.makeText(this, "请先开启 LSPosed 模块模式", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ModuleConfig.isModuleLoaded(this)) {
            Toast.makeText(this, "模块本次开机未加载，请先在 LSPosed 启用并重启",
                    Toast.LENGTH_LONG).show();
            return;
        }

        AccessibilityManager manager =
                (AccessibilityManager) getSystemService(Context.ACCESSIBILITY_SERVICE);
        List<AccessibilityServiceInfo> services = manager == null ? null
                : manager.getEnabledAccessibilityServiceList(
                        AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
        if (services == null || services.isEmpty()) {
            Toast.makeText(this, "当前没有已启用的无障碍服务", Toast.LENGTH_SHORT).show();
            return;
        }

        PackageManager pm = getPackageManager();
        List<DebugServiceItem> items = new ArrayList<>();
        for (AccessibilityServiceInfo info : services) {
            if (info == null) {
                continue;
            }
            String id = info.getId();
            if (id == null || !id.contains("/")) {
                continue;
            }
            String label = id;
            try {
                if (info.getResolveInfo() != null) {
                    CharSequence text = info.getResolveInfo().loadLabel(pm);
                    if (text != null && text.length() > 0) {
                        label = text.toString();
                    }
                }
            } catch (Throwable ignored) {
            }
            items.add(new DebugServiceItem(label, id,
                    ModuleConfig.isServiceManaged(this, id), false));
        }
        if (items.isEmpty()) {
            Toast.makeText(this, "没有可调试的服务", Toast.LENGTH_SHORT).show();
            return;
        }
        Collections.sort(items, (a, b) -> a.label.compareToIgnoreCase(b.label));
        items.add(0, new DebugServiceItem("全部第三方服务（逐个杀进程）",
                "", false, true));

        String[] entries = new String[items.size()];
        for (int i = 0; i < items.size(); i++) {
            DebugServiceItem item = items.get(i);
            entries[i] = item.batch
                    ? "[批量] " + item.label
                    : (item.managed ? "[已锁定] " : "[未锁定] ")
                            + item.label + "\n" + item.component;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle("模拟服务崩溃（[已锁定] 会尝试修复）")
                .setItems(entries, (dialog, which) -> {
                    DebugServiceItem item = items.get(which);
                    if (item.batch) {
                        confirmDebugKillAll(items);
                    } else {
                        confirmDebugKill(item);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmDebugKillAll(List<DebugServiceItem> items) {
        List<String> packages = new ArrayList<>();
        for (DebugServiceItem item : items) {
            if (item.batch || item.component.isEmpty()) {
                continue;
            }
            ComponentName component = ComponentName.unflattenFromString(item.component);
            if (component == null) {
                continue;
            }
            String pkg = component.getPackageName();
            if (isSystemPackage(pkg) || packages.contains(pkg)) {
                continue;
            }
            packages.add(pkg);
        }
        if (packages.isEmpty()) {
            Toast.makeText(this, "没有可批量模拟的第三方服务", Toast.LENGTH_SHORT).show();
            return;
        }
        StringBuilder list = new StringBuilder();
        for (String pkg : packages) {
            if (list.length() > 0) {
                list.append("\n");
            }
            list.append(pkg);
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle("批量模拟崩溃")
                .setMessage("将依次杀掉 " + packages.size()
                        + " 个第三方应用的进程，间隔 1.5 秒。\n\n"
                        + list + "\n\n未锁定服务需要系统自己恢复。")
                .setPositiveButton("开始", (dialog, which) -> triggerDebugKillAll(packages))
                .setNegativeButton("取消", null)
                .show();
    }

    private void triggerDebugKillAll(List<String> packages) {
        ModuleConfig.setDebugEnabled(this, true);
        Handler handler = new Handler(Looper.getMainLooper());
        for (int i = 0; i < packages.size(); i++) {
            final String pkg = packages.get(i);
            final int index = i;
            handler.postDelayed(() -> {
                boolean written = ModuleConfig.triggerDebugKill(this, pkg);
                LogUtil.log(this, "[模块] 批量模拟崩溃 " + (index + 1) + "/"
                        + packages.size() + ": " + pkg + " written=" + written);
            }, i * 1500L);
        }
        Toast.makeText(this, "已开始逐个模拟崩溃，结果写入管理器日志",
                Toast.LENGTH_LONG).show();
    }

    /** 反复触发 kill，让目标服务在一段时间内保持崩溃，便于观察 */
    private void triggerDebugKillHold(String component, int seconds) {
        if (component == null || component.isEmpty()) {
            return;
        }
        ModuleConfig.setDebugEnabled(this, true);
        final int interval = 800;
        final int count = Math.max(1, seconds * 1000 / interval);
        Handler handler = new Handler(Looper.getMainLooper());
        for (int i = 0; i < count; i++) {
            final int index = i;
            handler.postDelayed(() -> {
                boolean written = ModuleConfig.triggerDebugKill(this, component);
                LogUtil.log(this, "[模块] 保持模拟崩溃 " + (index + 1) + "/"
                        + count + ": " + component + " written=" + written);
            }, i * (long) interval);
        }
        Toast.makeText(this, "已开始保持 " + seconds + " 秒，期间会反复杀掉目标进程",
                Toast.LENGTH_LONG).show();
    }

    private static boolean isSystemPackage(String pkg) {
        return pkg.equals("android")
                || pkg.startsWith("com.android")
                || pkg.startsWith("com.coloros")
                || pkg.startsWith("com.oplus");
    }

    private void confirmDebugKill(DebugServiceItem item) {
        new MaterialAlertDialogBuilder(this)
                .setTitle("确认模拟崩溃")
                .setMessage("将杀掉「" + item.label
                        + "」所属应用的整个进程，可能影响该应用的所有功能。\n\n"
                        + item.component + "\n\n当前状态："
                        + (item.managed ? "已锁定，模块会尝试修复" : "未锁定，模块只记录崩溃")
                        + "\n\n选择“保持 15 秒”会反复杀进程，方便观察崩溃状态。")
                .setPositiveButton("模拟崩溃", (dialog, which) -> {
                    ModuleConfig.setDebugEnabled(this, true);
                    boolean written = ModuleConfig.triggerDebugKill(this, item.component);
                    LogUtil.log(this, "[模块] 请求模拟崩溃: " + item.component
                            + " written=" + written);
                    Toast.makeText(this, written
                                    ? "已请求模块模拟崩溃，结果会写入管理器日志"
                                    : "写入失败：模块未连接，或未授予 WRITE_SECURE_SETTINGS",
                            Toast.LENGTH_LONG).show();
                })
                .setNeutralButton("保持 15 秒", (dialog, which) ->
                        triggerDebugKillHold(item.component, 15))
                .setNegativeButton("取消", null)
                .show();
    }

    private static class DebugServiceItem {
        final String label;
        final String component;
        final boolean managed;
        final boolean batch;

        DebugServiceItem(String label, String component, boolean managed, boolean batch) {
            this.label = label;
            this.component = component;
            this.managed = managed;
            this.batch = batch;
        }
    }

    // ========== 对话框 ==========

    class ServiceItem {
        String serviceId;
        String label;
        String packageLabelPinyin;
        String serviceLabelPinyin;
        boolean isChecked;
        ServiceItem(String id, String l, boolean c, String pkgPinyin, String svcPinyin) { 
            serviceId = id; label = l; isChecked = c; 
            packageLabelPinyin = pkgPinyin; serviceLabelPinyin = svcPinyin;
        }
    }

    private void showFixmodeServicesDialog() {
        if (!sp.getBoolean("fixmode", false))
            return;

        java.util.List<android.accessibilityservice.AccessibilityServiceInfo> list = new java.util.ArrayList<>(
                ((android.view.accessibility.AccessibilityManager) getApplicationContext()
                        .getSystemService(Context.ACCESSIBILITY_SERVICE)).getInstalledAccessibilityServiceList());

        final PackageManager pm = getPackageManager();
        String disabledStr = sp.getString("fixmode_disabled_services", "");

        List<ServiceItem> allItems = new ArrayList<>();

        for (android.accessibilityservice.AccessibilityServiceInfo info : list) {
            String id = info.getId();
            // 排除无障碍管理器自身
            if (id.startsWith(getPackageName() + "/"))
                continue;

            // 默认不显示系统应用
            if (info.getResolveInfo() != null && info.getResolveInfo().serviceInfo != null) {
                if ((info.getResolveInfo().serviceInfo.applicationInfo.flags
                        & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0) {
                    continue;
                }
            }

            CharSequence label = info.getResolveInfo().loadLabel(pm);
            String labelStr = label != null ? label.toString() : id;
            boolean isChecked = !disabledStr.contains(id);
            
            String[] parts = id.split("/");
            String appLabel = "";
            String svcLabel = "";
            if (parts.length >= 2) {
                try {
                    CharSequence pkgLabel = pm.getApplicationLabel(pm.getApplicationInfo(parts[0], PackageManager.GET_META_DATA));
                    appLabel = pkgLabel != null ? pkgLabel.toString() : parts[0];
                    svcLabel = pm.getServiceInfo(new ComponentName(parts[0], parts[1]), PackageManager.MATCH_DEFAULT_ONLY).loadLabel(pm).toString();
                } catch (Exception e) {}
            } else {
                appLabel = labelStr;
            }
            String pkgPinyin = PinyinUtils.getPinyin(appLabel);
            String svcPinyin = PinyinUtils.getPinyin(svcLabel);
            
            allItems.add(new ServiceItem(id, labelStr, isChecked, pkgPinyin, svcPinyin));
        }

        if (allItems.isEmpty()) {
            Toast.makeText(this, "未找到其他无障碍服务", Toast.LENGTH_SHORT).show();
            return;
        }

        java.util.Collections.sort(allItems, (o1, o2) -> {
            int compare = (o1.packageLabelPinyin != null ? o1.packageLabelPinyin : "").compareToIgnoreCase(
                          o2.packageLabelPinyin != null ? o2.packageLabelPinyin : "");
            if (compare == 0) {
                compare = (o1.serviceLabelPinyin != null ? o1.serviceLabelPinyin : "").compareToIgnoreCase(
                          o2.serviceLabelPinyin != null ? o2.serviceLabelPinyin : "");
            }
            return compare;
        });

        View dialogView = getLayoutInflater().inflate(R.layout.dialog_add_favorites, null);
        android.widget.EditText editSearch = dialogView.findViewById(R.id.edit_search);
        ListView listFavorites = dialogView.findViewById(R.id.list_favorites);

        class ServiceAdapter extends BaseAdapter {
            List<ServiceItem> displayedItems = new ArrayList<>(allItems);

            @Override public int getCount() { return displayedItems.size(); }
            @Override public ServiceItem getItem(int position) { return displayedItems.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                if (convertView == null) {
                    convertView = getLayoutInflater().inflate(android.R.layout.simple_list_item_multiple_choice, parent, false);
                }
                android.widget.CheckedTextView ctv = (android.widget.CheckedTextView) convertView;
                ServiceItem item = getItem(position);
                ctv.setText(item.label);
                ctv.setChecked(item.isChecked);
                
                android.graphics.drawable.Drawable icon = null;
                try {
                    String packageName = item.serviceId.split("/")[0];
                    icon = mIconCache.get(packageName);
                    if (icon == null) {
                        icon = pm.getApplicationIcon(packageName);
                        mIconCache.put(packageName, icon);
                    }
                } catch (Exception ignored) {}
                
                if (icon != null) {
                    icon = icon.getConstantState().newDrawable().mutate();
                    int size = (int) (32 * getResources().getDisplayMetrics().density + 0.5f);
                    icon.setBounds(0, 0, size, size);
                    ctv.setCompoundDrawables(icon, null, null, null);
                    ctv.setCompoundDrawablePadding((int) (12 * getResources().getDisplayMetrics().density + 0.5f));
                } else {
                    ctv.setCompoundDrawables(null, null, null, null);
                }
                
                ctv.setOnClickListener(v -> {
                    item.isChecked = !item.isChecked;
                    ctv.setChecked(item.isChecked);
                });
                return convertView;
            }

            public void filter(String text) {
                String filterString = text.toLowerCase();
                List<ServiceItem> filtered = new ArrayList<>();
                for (ServiceItem item : allItems) {
                    if (item.label.toLowerCase().contains(filterString)) {
                        filtered.add(item);
                    }
                }
                displayedItems = filtered;
                notifyDataSetChanged();
            }
        }

        ServiceAdapter adapter = new ServiceAdapter();
        listFavorites.setAdapter(adapter);

        editSearch.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                adapter.filter(s.toString());
            }
        });

        androidx.appcompat.app.AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("选择强杀重启的服务")
                .setView(dialogView)
                .setPositiveButton("确定", (d, which) -> {
                    StringBuilder sb = new StringBuilder();
                    for (ServiceItem item : allItems) {
                        if (!item.isChecked) {
                            if (sb.length() > 0)
                                sb.append(":");
                            sb.append(item.serviceId);
                        }
                    }
                    String disabledServices = sb.toString();
                    sp.edit().putString("fixmode_disabled_services", disabledServices).apply();
                    ModuleConfig.setFixMode(SettingsActivity.this, sp.getBoolean("fixmode", false), disabledServices);
                })
                .setNegativeButton("取消", null)
                .setNeutralButton("全选/全不选", null)
                .create();

        dialog.show();

        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            if (adapter.displayedItems.isEmpty()) return;
            boolean allChecked = true;
            for (ServiceItem item : adapter.displayedItems) {
                if (!item.isChecked) {
                    allChecked = false;
                    break;
                }
            }
            boolean targetState = !allChecked;
            for (ServiceItem item : adapter.displayedItems) {
                item.isChecked = targetState;
            }
            adapter.notifyDataSetChanged();
        });
    }

    private void setNotifyCrashCheckSilently(boolean checked) {
        if (switchNotifyCrashCheck == null) {
            return;
        }
        if (mNotifyCrashCheckListener == null) {
            switchNotifyCrashCheck.setChecked(checked);
            return;
        }
        switchNotifyCrashCheck.setOnCheckedChangeListener(null);
        switchNotifyCrashCheck.setChecked(checked);
        switchNotifyCrashCheck.setOnCheckedChangeListener(mNotifyCrashCheckListener);
    }

    private void updateNotifyCrashAppsDesc() {
        if (notifyCrashAppsDesc == null) {
            return;
        }
        String watchedStr = sp.getString(NotificationMonitorService.KEY_NOTIFY_WATCH_PACKAGES, "");
        int count = NotificationMonitorService.countWatchedPackages(watchedStr);
        if (count > 0) {
            notifyCrashAppsDesc.setText("已选择 " + count + " 个应用，通知清除时触发崩溃检测");
        } else {
            notifyCrashAppsDesc.setText("未选择应用，点击选择需监听通知的应用");
        }
    }

    private void showNotificationListenerPermissionDialog() {
        final android.app.Dialog permDialog = new android.app.Dialog(this);
        permDialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        View dv = getLayoutInflater().inflate(R.layout.dialog_permission, null);
        permDialog.setContentView(dv);
        android.view.Window w = permDialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.TRANSPARENT));
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            int marginPx = (int) (16 * dm.density + 0.5f);
            android.view.WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = dm.widthPixels - marginPx * 2;
            lp.height = android.view.WindowManager.LayoutParams.WRAP_CONTENT;
            w.setAttributes(lp);
        }

        ((TextView) dv.findViewById(R.id.perm_title)).setText("需要授予通知使用权");
        ((TextView) dv.findViewById(R.id.perm_msg)).setText(
                "监听应用通知被清除需要授予无障碍管理器「通知使用权」权限。\n\n"
                        + "点击「去开启」后，请在系统设置中找到「无障碍管理器」并打开开关。");

        dv.findViewById(R.id.perm_btn_neutral).setVisibility(View.GONE);
        dv.findViewById(R.id.perm_btn_shizuku).setVisibility(View.GONE);

        dv.findViewById(R.id.perm_btn_root).setVisibility(View.VISIBLE);
        ((TextView) dv.findViewById(R.id.perm_btn_root)).setText("取消");
        dv.findViewById(R.id.perm_btn_root).setOnClickListener(v -> permDialog.dismiss());

        ((TextView) dv.findViewById(R.id.perm_btn_positive)).setText("去开启");
        dv.findViewById(R.id.perm_btn_positive).setOnClickListener(v -> {
            permDialog.dismiss();
            mPendingNotifyListenerRequest = true;
            openNotificationListenerSettings();
        });

        permDialog.show();
    }

    private void openNotificationListenerSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent detailIntent = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS);
                detailIntent.putExtra(
                        Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                        new ComponentName(this, NotificationMonitorService.class).flattenToString());
                startActivity(detailIntent);
                return;
            } catch (Throwable ignored) {
            }
        }
        try {
            startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
        } catch (Throwable e) {
            Toast.makeText(this, "无法打开通知使用权设置页面", Toast.LENGTH_SHORT).show();
        }
    }

    private void showNotifyWatchAppsDialog() {
        List<AccessibilityServiceInfo> list = new ArrayList<>(
                ((AccessibilityManager) getApplicationContext()
                        .getSystemService(Context.ACCESSIBILITY_SERVICE)).getInstalledAccessibilityServiceList());

        final PackageManager pm = getPackageManager();
        String watchedStr = sp.getString(NotificationMonitorService.KEY_NOTIFY_WATCH_PACKAGES, "");

        List<ServiceItem> allItems = new ArrayList<>();
        java.util.Set<String> seenPackages = new java.util.HashSet<>();

        for (AccessibilityServiceInfo info : list) {
            String id = info.getId();
            if (id == null || !id.contains("/")) {
                continue;
            }
            String pkgName = id.split("/")[0];
            // 排除无障碍管理器自身及已处理过的同包名服务
            if (pkgName.equals(getPackageName()) || seenPackages.contains(pkgName)) {
                continue;
            }

            // 只展示用户应用（排除系统应用）
            if (info.getResolveInfo() != null && info.getResolveInfo().serviceInfo != null) {
                if ((info.getResolveInfo().serviceInfo.applicationInfo.flags
                        & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0) {
                    continue;
                }
            }

            seenPackages.add(pkgName);
            String appLabel = pkgName;
            try {
                CharSequence pkgLabel = pm.getApplicationLabel(
                        pm.getApplicationInfo(pkgName, PackageManager.GET_META_DATA));
                if (pkgLabel != null && pkgLabel.length() > 0) {
                    appLabel = pkgLabel.toString();
                }
            } catch (Exception ignored) {
            }

            boolean isChecked = NotificationMonitorService.isPackageWatched(watchedStr, pkgName);
            String pkgPinyin = PinyinUtils.getPinyin(appLabel);
            allItems.add(new ServiceItem(pkgName, appLabel, isChecked, pkgPinyin, ""));
        }

        if (allItems.isEmpty()) {
            Toast.makeText(this, "未找到其他含无障碍服务的应用", Toast.LENGTH_SHORT).show();
            return;
        }

        Collections.sort(allItems, (o1, o2) -> {
            String p1 = o1.packageLabelPinyin != null ? o1.packageLabelPinyin : "";
            String p2 = o2.packageLabelPinyin != null ? o2.packageLabelPinyin : "";
            return p1.compareToIgnoreCase(p2);
        });

        View dialogView = getLayoutInflater().inflate(R.layout.dialog_add_favorites, null);
        EditText editSearch = dialogView.findViewById(R.id.edit_search);
        ListView listFavorites = dialogView.findViewById(R.id.list_favorites);

        class AppWatchAdapter extends BaseAdapter {
            List<ServiceItem> displayedItems = new ArrayList<>(allItems);

            @Override
            public int getCount() {
                return displayedItems.size();
            }

            @Override
            public ServiceItem getItem(int position) {
                return displayedItems.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                if (convertView == null) {
                    convertView = getLayoutInflater().inflate(
                            android.R.layout.simple_list_item_multiple_choice, parent, false);
                }
                android.widget.CheckedTextView ctv = (android.widget.CheckedTextView) convertView;
                ServiceItem item = getItem(position);
                ctv.setText(item.label);
                ctv.setChecked(item.isChecked);

                android.graphics.drawable.Drawable icon = null;
                try {
                    String packageName = item.serviceId;
                    icon = mIconCache.get(packageName);
                    if (icon == null) {
                        icon = pm.getApplicationIcon(packageName);
                        mIconCache.put(packageName, icon);
                    }
                } catch (Exception ignored) {
                }

                if (icon != null && icon.getConstantState() != null) {
                    icon = icon.getConstantState().newDrawable().mutate();
                    int size = (int) (32 * getResources().getDisplayMetrics().density + 0.5f);
                    icon.setBounds(0, 0, size, size);
                    ctv.setCompoundDrawables(icon, null, null, null);
                    ctv.setCompoundDrawablePadding((int) (12 * getResources().getDisplayMetrics().density + 0.5f));
                } else {
                    ctv.setCompoundDrawables(null, null, null, null);
                }

                ctv.setOnClickListener(v -> {
                    item.isChecked = !item.isChecked;
                    ctv.setChecked(item.isChecked);
                });
                return convertView;
            }

            public void filter(String text) {
                String filterString = text.toLowerCase();
                List<ServiceItem> filtered = new ArrayList<>();
                for (ServiceItem item : allItems) {
                    if (item.label.toLowerCase().contains(filterString)
                            || item.serviceId.toLowerCase().contains(filterString)) {
                        filtered.add(item);
                    }
                }
                displayedItems = filtered;
                notifyDataSetChanged();
            }
        }

        AppWatchAdapter adapter = new AppWatchAdapter();
        listFavorites.setAdapter(adapter);

        editSearch.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
                adapter.filter(s.toString());
            }
        });

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("选择监听通知的应用")
                .setView(dialogView)
                .setPositiveButton("确定", (d, which) -> {
                    StringBuilder sb = new StringBuilder();
                    for (ServiceItem item : allItems) {
                        if (item.isChecked) {
                            if (sb.length() > 0) {
                                sb.append(":");
                            }
                            sb.append(item.serviceId);
                        }
                    }
                    sp.edit().putString(NotificationMonitorService.KEY_NOTIFY_WATCH_PACKAGES, sb.toString()).apply();
                    updateNotifyCrashAppsDesc();
                })
                .setNegativeButton("取消", null)
                .setNeutralButton("全选/全不选", null)
                .create();

        dialog.show();

        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            if (adapter.displayedItems.isEmpty()) {
                return;
            }
            boolean allChecked = true;
            for (ServiceItem item : adapter.displayedItems) {
                if (!item.isChecked) {
                    allChecked = false;
                    break;
                }
            }
            boolean targetState = !allChecked;
            for (ServiceItem item : adapter.displayedItems) {
                item.isChecked = targetState;
            }
            adapter.notifyDataSetChanged();
        });
    }

    private void showCrashTutorialDialog() {
        View dv = getLayoutInflater().inflate(R.layout.dialog_crash_tutorial, null);
        ((TextView) dv.findViewById(R.id.tutorial_msg)).setText(
                "1. 崩溃检测：检测无障碍服务是否假死（已开启但显示\"无法运行\"），检测到后关闭服务再打开\n\n"
                        + "2. 解锁检测：设备解锁时进行检测。如果解锁检测无效，即日志中看不到[解锁广播]相关的日志，请开启管理器的无障碍服务或自启动权限\n\n"
                        + "3. 监听通知检测：部分无障碍软件会挂常驻通知，若被系统杀后台通知会消失。勾选对应应用后，一旦其通知被清除即立刻触发一次崩溃检测（需授予通知使用权）\n\n"
                        + "4. 强杀应用重启：检测到崩溃的无障碍服务后，将会使服务重启，默认重启方式为直接重启服务。若普通重启仍失效，可尝试开启此功能强杀 App 进程后再恢复服务（需 Shizuku/Root 权限）\n\n"
                        + "5. 定时检测：定时检测服务状态，建议间隔≥10分钟\n");

        final android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        dialog.setContentView(dv);
        android.view.Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.TRANSPARENT));
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            int marginPx = (int) (16 * dm.density + 0.5f);
            android.view.WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = dm.widthPixels - marginPx * 2;
            lp.height = android.view.WindowManager.LayoutParams.WRAP_CONTENT;
            w.setAttributes(lp);
        }

        dv.findViewById(R.id.tutorial_ok_btn).setOnClickListener(v -> dialog.dismiss());
        dialog.show();
    }

    private void showNotifyCustomDialog() {
        String currentTitle = sp.getString("notify_title",
                "海绵宝宝，猜猜我有几颗糖");
        String currentText = sp.getString("notify_text",
                "猜对了两颗都给你！");

        View dialogView = getLayoutInflater().inflate(R.layout.dialog_notify_custom, null);
        final EditText titleInput = dialogView.findViewById(R.id.notify_title_input);
        final EditText textInput = dialogView.findViewById(R.id.notify_text_input);
        titleInput.setText(currentTitle);
        textInput.setText(currentText);

        final android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        dialog.setContentView(dialogView);
        android.view.Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.TRANSPARENT));
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            int marginPx = (int) (16 * dm.density + 0.5f);
            WindowManager.LayoutParams params = window.getAttributes();
            params.width = dm.widthPixels - marginPx * 2;
            params.height = android.view.WindowManager.LayoutParams.WRAP_CONTENT;
            window.setAttributes(params);
        }
        dialog.show();

        dialogView.findViewById(R.id.notify_save_btn).setOnClickListener(v -> {
            String newTitle = titleInput.getText().toString().trim();
            String newText = textInput.getText().toString().trim();
            if (newTitle.isEmpty())
                newTitle = "海绵宝宝，猜猜我有几颗糖";
            if (newText.isEmpty())
                newText = "猜对了两颗都给你！";
            sp.edit().putString("notify_title", newTitle).apply();
            sp.edit().putString("notify_text", newText).apply();
            Toast.makeText(SettingsActivity.this,
                    "已保存", Toast.LENGTH_SHORT).show();
            startService(new Intent(SettingsActivity.this, daemonService.class).setAction("UPDATE_NOTIFY"));
            dialog.dismiss();
        });

        dialogView.findViewById(R.id.notify_reset_btn).setOnClickListener(v -> {
            sp.edit().putString("notify_title", "海绵宝宝，猜猜我有几颗糖").apply();
            sp.edit().putString("notify_text", "猜对了两颗都给你！").apply();
            titleInput.setText("海绵宝宝，猜猜我有几颗糖");
            textInput.setText("猜对了两颗都给你！");
            Toast.makeText(SettingsActivity.this,
                    "已恢复默认", Toast.LENGTH_SHORT).show();
            startService(new Intent(SettingsActivity.this, daemonService.class).setAction("UPDATE_NOTIFY"));
            dialog.dismiss();
        });
    }

    private void showIntervalDialog(Runnable onSaved) {
        int currentInterval = sp.getInt("periodic_check_interval", 10);

        View layout = getLayoutInflater().inflate(R.layout.dialog_time_input, null);
        final com.google.android.material.textfield.TextInputEditText input = layout.findViewById(R.id.edit_text);
        final com.google.android.material.textfield.TextInputLayout inputLayout = layout.findViewById(R.id.text_input_layout);
        inputLayout.setHint("定时检测间隔");
        input.setText(String.valueOf(currentInterval));

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("设置定时检测间隔（非精确时间）")
                .setView(layout)
                .setPositiveButton("确定", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String inputStr = input.getText().toString().trim();
            int minutes;
            try {
                minutes = Integer.parseInt(inputStr);
            } catch (NumberFormatException e) {
                Toast.makeText(SettingsActivity.this,
                        "请输入有效数字", Toast.LENGTH_SHORT).show();
                return;
            }
            if (minutes < 1 || minutes > 1440) {
                Toast.makeText(SettingsActivity.this,
                        "请输入1-1440之间的数字", Toast.LENGTH_SHORT).show();
                return;
            }
            sp.edit().putInt("periodic_check_interval", minutes).apply();
            TimerReceiver.cancel(SettingsActivity.this, "检测间隔变更");
            LogUtil.log(SettingsActivity.this, "[定时检测] 已取消旧定时");
            TimerReceiver.scheduleNext(SettingsActivity.this);
            LogUtil.log(SettingsActivity.this,
                    "[定时检测] 已设置新间隔 = " + minutes + " 分钟");
            Toast.makeText(SettingsActivity.this,
                    "定时检测间隔已设为 " + minutes + " 分钟", Toast.LENGTH_SHORT).show();
            dialog.dismiss();
            if (onSaved != null)
                onSaved.run();
        });
    }

    private void showThemeDialog() {
        String[] themes = { "跟随系统 (莫奈取色)", "经典蓝", "护眼绿", "优雅紫" };
        String[] themeValues = { ThemeUtils.THEME_DYNAMIC, ThemeUtils.THEME_BLUE, ThemeUtils.THEME_GREEN,
                ThemeUtils.THEME_PURPLE };
        SharedPreferences mainSp = getSharedPreferences("Main", Context.MODE_PRIVATE);
        String currentTheme = mainSp.getString(ThemeUtils.PREF_THEME, ThemeUtils.THEME_BLUE);
        int checkedItem = 0;
        for (int i = 0; i < themeValues.length; i++) {
            if (themeValues[i].equals(currentTheme)) {
                checkedItem = i;
                break;
            }
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle("选择主题颜色")
                .setSingleChoiceItems(themes, checkedItem, (dialog, which) -> {
                    String selectedTheme = themeValues[which];
                    if (!selectedTheme.equals(currentTheme)) {
                        mainSp.edit().putString(ThemeUtils.PREF_THEME, selectedTheme).apply();
                        dialog.dismiss();
                        recreate();
                    } else {
                        dialog.dismiss();
                    }
                })
                .show();
    }

    private boolean isColorOsSuperPowerDevice() {
        String releaseProp = readSystemProperty("ro.build.version.release");
        boolean propsReadable = !releaseProp.isEmpty();
        String oplusRom = propsReadable ? readSystemProperty("ro.build.version.oplusrom") : "";
        String oppoRom = propsReadable ? readSystemProperty("ro.build.version.opporom") : "";
        return com.accessibilitymanager.probe.RepairPolicy.isColorOsSuperPowerDevice(
                Build.BRAND, Build.MANUFACTURER, oplusRom, oppoRom, propsReadable);
    }

    private static String readSystemProperty(String key) {
        if (key == null || key.isEmpty()) {
            return "";
        }
        try {
            Class<?> clazz = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = clazz.getMethod("get", String.class);
            Object value = get.invoke(null, key);
            return value instanceof String ? ((String) value).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private void openExternalUrl(String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            startActivity(intent);
        } catch (Exception e) {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(android.content.ClipData.newPlainText("url", url));
                Toast.makeText(this, "无法打开浏览器，已复制链接", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "无法打开链接：" + url, Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void showAboutDialog() {
        View dialogView = getLayoutInflater().inflate(R.layout.dialog_about, null);

        // 显示版本号
        try {
            String versionName = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
            ((TextView) dialogView.findViewById(R.id.about_version))
                    .setText("v" + versionName);
        } catch (Exception ignored) {
            dialogView.findViewById(R.id.about_version).setVisibility(View.GONE);
        }

        final android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        dialog.setContentView(dialogView);
        android.view.Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.TRANSPARENT));
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            int marginPx = (int) (16 * dm.density + 0.5f);
            WindowManager.LayoutParams params = window.getAttributes();
            params.width = dm.widthPixels - marginPx * 2;
            params.height = android.view.WindowManager.LayoutParams.WRAP_CONTENT;
            window.setAttributes(params);
        }
        dialog.show();

        dialogView.findViewById(R.id.about_repo_row).setOnClickListener(v ->
                openExternalUrl("https://github.com/luqijun9/AccessibilityManager"));
        dialogView.findViewById(R.id.about_thanks_origin).setOnClickListener(v ->
                openExternalUrl("https://github.com/WuDi-ZhanShen/AccessibilityManager"));
        dialogView.findViewById(R.id.about_thanks_gkd).setOnClickListener(v ->
                openExternalUrl("https://github.com/gkd-kit/gkd"));
        dialogView.findViewById(R.id.about_thanks_shizuku).setOnClickListener(v ->
                openExternalUrl("https://github.com/RikkaApps/Shizuku"));
        dialogView.findViewById(R.id.about_thanks_libxposed).setOnClickListener(v ->
                openExternalUrl("https://github.com/LibXposed"));

        dialogView.findViewById(R.id.about_copy_btn).setOnClickListener(v -> {
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setData(Uri.parse(
                        "mqqapi://card/show_pslcard?src_type=internal&card_type=group&uin=1079270847&version=1"));
                startActivity(intent);
            } catch (Exception e) {
                Toast.makeText(SettingsActivity.this, "未检测到QQ客户端", Toast.LENGTH_SHORT).show();
            }
        });

        dialogView.findViewById(R.id.about_close_btn).setOnClickListener(v -> dialog.dismiss());
    }

    // ========== 更新检测 ==========

    private void checkForUpdate() {
        Toast.makeText(this, "正在检查更新...", Toast.LENGTH_SHORT).show();
        UpdateChecker.checkForUpdate(this, new UpdateChecker.UpdateListener() {
            @Override
            public void onUpdateAvailable(String versionName, String downloadUrl,
                    String releaseNotes) {
                showUpdateDialog(versionName, downloadUrl, releaseNotes);
            }

            @Override
            public void onNoUpdate() {
                Toast.makeText(SettingsActivity.this,
                        "当前已是最新版本", Toast.LENGTH_SHORT).show();
            }

            @Override
            public void onError(String errorMessage) {
                Toast.makeText(SettingsActivity.this,
                        "检查更新失败: " + errorMessage, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void showUpdateDialog(String versionName, String downloadUrl, String releaseNotes) {
        View dialogView = getLayoutInflater().inflate(R.layout.dialog_update, null);

        TextView title = dialogView.findViewById(R.id.update_title);
        TextView version = dialogView.findViewById(R.id.update_version);
        TextView changelog = dialogView.findViewById(R.id.update_changelog);
        android.widget.Button updateLater = dialogView.findViewById(R.id.update_later);
        android.widget.Button updateNow = dialogView.findViewById(R.id.update_now);

        title.setText("发现新版本 " + versionName);
        version.setText("版本号: " + versionName);
        changelog.setText(releaseNotes.isEmpty() ? "暂无更新说明" : releaseNotes);

        AlertDialog updateDialog = new MaterialAlertDialogBuilder(this)
                .setView(dialogView)
                .create();
        updateDialog.show();

        updateLater.setText("暂不更新");
        updateLater.setOnClickListener(v -> updateDialog.dismiss());
        updateNow.setOnClickListener(v -> {
            updateDialog.dismiss();
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl));
            try {
                startActivity(intent);
            } catch (Exception e) {
                Toast.makeText(this, "无法打开下载链接", Toast.LENGTH_SHORT).show();
            }
        });
    }

    // ========== 工具方法 ==========

    private void startDaemonService() {
        if (!AppDisableRuleStore.shouldDaemonStayAlive(sp))
            return;
        if (checkWriteSecurePermission())
            return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && !((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE))
                        .areNotificationsEnabled()) {
            requestPermissions(new String[] { android.Manifest.permission.POST_NOTIFICATIONS }, 0);
            Toast.makeText(this, "请授予通知权限", Toast.LENGTH_SHORT).show();
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            startForegroundService(new Intent(this, daemonService.class));
        else
            startService(new Intent(this, daemonService.class));
    }

    private boolean checkWriteSecurePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
            return checkSelfPermission(
                    android.Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED;
        // 低于M时，系统应用才有权限
        try {
            android.content.pm.ApplicationInfo ai = getPackageManager()
                    .getPackageInfo(getPackageName(), PackageManager.GET_CONFIGURATIONS).applicationInfo;
            return (ai.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0;
        } catch (PackageManager.NameNotFoundException e) {
            return true;
        }
    }

    private int getColorCompat(int id) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return getResources().getColor(id, getTheme());
        }
        return getResources().getColor(id);
    }

    // 以下方法从MainActivity复制，因为它们是package-private级别的工具方法

    private boolean isServiceEnabled(String serviceName, String settingValue) {
        if (settingValue == null || settingValue.isEmpty())
            return false;
        String[] services = settingValue.split(":");
        for (String s : services) {
            if (s != null && s.equals(serviceName))
                return true;
        }
        return false;
    }

    private static boolean containsService(String daemon, String serviceName) {
        if (daemon == null || daemon.isEmpty())
            return false;
        String[] entries = daemon.split(":");
        for (String entry : entries) {
            if (entry != null && entry.equals(serviceName))
                return true;
        }
        return false;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == android.R.id.home) {
            finish();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
            int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 0 && grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startDaemonService();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (sp.getBoolean("lsposed_mode", false)) {
            ModuleConfig.startLogSync(this);
            ModuleConfig.drainLogs(this);
        }
        if (mPendingNotifyListenerRequest) {
            mPendingNotifyListenerRequest = false;
            if (NotificationMonitorService.isNotificationListenerEnabled(this)) {
                sp.edit().putBoolean(NotificationMonitorService.KEY_NOTIFY_CRASH_CHECK, true).apply();
                setNotifyCrashCheckSilently(true);
                refreshCrashFixDependent();
                Toast.makeText(this, "已授予通知使用权，监听通知检测已开启", Toast.LENGTH_SHORT).show();
                if (NotificationMonitorService.countWatchedPackages(
                        sp.getString(NotificationMonitorService.KEY_NOTIFY_WATCH_PACKAGES, "")) == 0) {
                    showNotifyWatchAppsDialog();
                }
            } else {
                Toast.makeText(this, "未授予通知使用权，功能未开启", Toast.LENGTH_SHORT).show();
            }
        }
        refreshLsposedModeUi();
    }

    @Override
    protected void onPause() {
        super.onPause();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            if (mIconCache != null) mIconCache.evictAll();
        }
    }

    @Override
    protected void onDestroy() {
        if (mIconCache != null) mIconCache.evictAll();
        super.onDestroy();
    }
}