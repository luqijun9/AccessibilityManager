package com.accessibilitymanager;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CheckedTextView;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.io.DataOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import rikka.shizuku.Shizuku;

/**
 * 按应用局部关闭配置页（普通模式专属，强依赖 Shizuku 前台监测，彻底放弃自身无障碍服务）。
 *
 * <p>核心交互：
 * <ol>
 *   <li>以“目标应用”为主列表，点击右下角「添加应用」勾选进入时需要关闭无障碍的应用；</li>
 *   <li>每个新添加的应用默认策略为 {@link AppDisablePolicy.Mode#ALL}（关闭全部无障碍，真正归零）；</li>
 *   <li>点击列表中任意应用卡片，可切换为「关闭全部无障碍」或「仅关闭指定无障碍服务」；</li>
 *   <li>开启总开关前强校验 Android 10+、Shizuku 已运行并授权、以及 {@code WRITE_SECURE_SETTINGS}。</li>
 * </ol>
 */
public class WhitelistActivity extends AppCompatActivity {

    private static final int SHIZUKU_PERM_REQ_CODE = 10086;
    private static final String KEY_INTRO_CONFIRMED = "app_disable_intro_confirmed";

    private SharedPreferences sp;
    private Toolbar toolbar;
    private RecyclerView listView;
    private AppRuleAdapter mAdapter;
    private MaterialSwitch mGlobalSwitch;
    private CompoundButton.OnCheckedChangeListener mGlobalSwitchListener;

    private MaterialCardView mStatusBannerCard;
    private TextView mStatusBannerTitle;
    private TextView mStatusBannerDesc;
    private MaterialButton mStatusBannerAction;
    private TextView mRuleSummaryText;
    private View mEmptyView;
    private TextView mEmptyTitle;
    private TextView mEmptyDesc;
    private ExtendedFloatingActionButton mFabAddApps;

    private boolean night;
    private int mColorPrimary;

    // 搜索状态
    private View mSearchView;
    private EditText mSearchInput;
    private boolean mIsSearching = false;
    private String mSearchQuery = "";

    // 规则与缓存
    private Map<String, AppDisablePolicy.Rule> mRules = new LinkedHashMap<>();
    private final List<ConfiguredAppItem> mAllConfiguredItems = new ArrayList<>();
    private List<AppPickerItem> mCachedInstalledApps;
    private final Map<String, String> mServiceLabelCache = new HashMap<>();
    private final LruCache<String, Drawable> mIconCache = new LruCache<>(60);

    // Shizuku 状态弹窗实时刷新回调
    private Runnable mActiveEnableDialogRefresher;

    private final Shizuku.OnRequestPermissionResultListener mShizukuPermListener =
            (requestCode, grantResult) -> runOnUiThread(() -> {
                ShellUtil.reset();
                if (requestCode == SHIZUKU_PERM_REQ_CODE && grantResult == PackageManager.PERMISSION_GRANTED) {
                    Toast.makeText(this, "Shizuku 授权成功", Toast.LENGTH_SHORT).show();
                }
                refreshStatusUi();
                if (mActiveEnableDialogRefresher != null) {
                    mActiveEnableDialogRefresher.run();
                }
            });

    private final Shizuku.OnBinderReceivedListener mShizukuBinderReceivedListener =
            () -> runOnUiThread(() -> {
                ShellUtil.reset();
                refreshStatusUi();
                if (mActiveEnableDialogRefresher != null) {
                    mActiveEnableDialogRefresher.run();
                }
            });

    private final Shizuku.OnBinderDeadListener mShizukuBinderDeadListener =
            () -> runOnUiThread(() -> {
                ShellUtil.reset();
                refreshStatusUi();
                if (mActiveEnableDialogRefresher != null) {
                    mActiveEnableDialogRefresher.run();
                }
            });

    static final class ConfiguredAppItem {
        final String packageName;
        final String label;
        final String labelPinyin;
        final AppDisablePolicy.Rule rule;

        ConfiguredAppItem(String packageName, String label, AppDisablePolicy.Rule rule) {
            this.packageName = packageName;
            this.label = label;
            this.labelPinyin = PinyinUtils.getPinyin(label);
            this.rule = rule;
        }
    }

    static final class AppPickerItem {
        final ApplicationInfo info;
        final String label;
        final String labelPinyin;
        final boolean isSystem;

        AppPickerItem(ApplicationInfo info, String label, boolean isSystem) {
            this.info = info;
            this.label = label;
            this.labelPinyin = PinyinUtils.getPinyin(label);
            this.isSystem = isSystem;
        }
    }

    static final class ServiceChoiceItem {
        final String componentId;
        final String packageName;
        final String displayLabel;

        ServiceChoiceItem(String componentId, String packageName, String displayLabel) {
            this.componentId = componentId;
            this.packageName = packageName;
            this.displayLabel = displayLabel;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        ThemeUtils.applyTheme(this);
        super.onCreate(savedInstanceState);

        TypedValue typedValue = new TypedValue();
        getTheme().resolveAttribute(com.google.android.material.R.attr.colorPrimary, typedValue, true);
        mColorPrimary = typedValue.data;
        night = (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;

        setContentView(R.layout.activity_whitelist);
        sp = getSharedPreferences("data", 0);

        setupSystemBars();

        toolbar = findViewById(R.id.toolbar);
        mStatusBannerCard = findViewById(R.id.status_banner_card);
        mStatusBannerTitle = findViewById(R.id.status_banner_title);
        mStatusBannerDesc = findViewById(R.id.status_banner_desc);
        mStatusBannerAction = findViewById(R.id.status_banner_action);
        mRuleSummaryText = findViewById(R.id.tv_rule_summary);
        mEmptyView = findViewById(R.id.empty_view);
        mEmptyTitle = findViewById(R.id.empty_title);
        mEmptyDesc = findViewById(R.id.empty_desc);
        mFabAddApps = findViewById(R.id.fab_add_apps);

        listView = findViewById(R.id.list);
        listView.setLayoutManager(new LinearLayoutManager(this));
        mAdapter = new AppRuleAdapter();
        listView.setAdapter(mAdapter);

        setupToolbarTitle();

        mFabAddApps.setOnClickListener(v -> {
            if (isLsposedMode()) {
                return;
            }
            showAddAppsPickerDialog();
        });

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                Shizuku.addRequestPermissionResultListener(mShizukuPermListener);
                Shizuku.addBinderReceivedListenerSticky(mShizukuBinderReceivedListener);
                Shizuku.addBinderDeadListener(mShizukuBinderDeadListener);
            } catch (Throwable ignored) {
            }
        }

        buildServiceLabelCache();
        reloadRulesAndDisplay();
    }

    @Override
    protected void onResume() {
        super.onResume();
        ShellUtil.reset();
        refreshStatusUi();
        if (mActiveEnableDialogRefresher != null) {
            mActiveEnableDialogRefresher.run();
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            mIconCache.evictAll();
        }
    }

    @Override
    protected void onDestroy() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                Shizuku.removeRequestPermissionResultListener(mShizukuPermListener);
                Shizuku.removeBinderReceivedListener(mShizukuBinderReceivedListener);
                Shizuku.removeBinderDeadListener(mShizukuBinderDeadListener);
            } catch (Throwable ignored) {
            }
        }
        mActiveEnableDialogRefresher = null;
        mIconCache.evictAll();
        if (mCachedInstalledApps != null) {
            mCachedInstalledApps.clear();
        }
        super.onDestroy();
    }

    private void setupSystemBars() {
        if (!night) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.view.WindowInsetsController controller = getWindow().getInsetsController();
                if (controller != null) {
                    controller.setSystemBarsAppearance(
                            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                            android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS);
                    controller.setSystemBarsAppearance(
                            android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                            android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
                }
            } else {
                getWindow().getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            }
        }
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setNavigationBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.setStatusBarColor(Color.TRANSPARENT);
            window.setNavigationBarColor(Color.TRANSPARENT);
        }
    }

    private boolean isLsposedMode() {
        return sp != null && sp.getBoolean("lsposed_mode", false);
    }

    private boolean isEnvironmentReady() {
        return TaskStackMonitor.isApiSupported()
                && TaskStackMonitor.isShizukuReady()
                && ShellUtil.hasWriteSecurePermission(this);
    }

    private void setupToolbarTitle() {
        toolbar.setNavigationIcon(R.drawable.ic_back_arrow);
        int textColor = night ? Color.WHITE : Color.BLACK;
        if (toolbar.getNavigationIcon() != null) {
            toolbar.getNavigationIcon().setColorFilter(textColor, android.graphics.PorterDuff.Mode.SRC_IN);
        }
        toolbar.setNavigationOnClickListener(v -> finish());

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleText = new TextView(this);
        titleText.setText("按应用关闭");
        titleText.setTextColor(textColor);
        titleText.setTextSize(20);
        titleText.setTypeface(null, android.graphics.Typeface.BOLD);
        titleText.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        ImageView searchBtn = new ImageView(this);
        searchBtn.setImageResource(R.drawable.ic_search);
        searchBtn.setColorFilter(textColor, android.graphics.PorterDuff.Mode.SRC_IN);
        TypedValue outValue = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, outValue, true);
        searchBtn.setBackgroundResource(outValue.resourceId);
        int padding = (int) (12 * getResources().getDisplayMetrics().density);
        searchBtn.setPadding(padding, padding, padding, padding);
        LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        searchParams.setMarginEnd((int) (8 * getResources().getDisplayMetrics().density));
        searchBtn.setLayoutParams(searchParams);
        searchBtn.setOnClickListener(v -> enterSearchMode());

        mGlobalSwitch = new MaterialSwitch(this);
        LinearLayout.LayoutParams switchParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        switchParams.setMarginEnd((int) (16 * getResources().getDisplayMetrics().density));
        mGlobalSwitch.setLayoutParams(switchParams);

        mGlobalSwitchListener = (buttonView, isChecked) -> {
            if (isLsposedMode()) {
                setGlobalSwitchSilently(false);
                Toast.makeText(this, "LSPosed 模式请使用设置中的「防无障碍检测」", Toast.LENGTH_SHORT).show();
                return;
            }
            if (isChecked) {
                if (!isEnvironmentReady() || !sp.getBoolean(KEY_INTRO_CONFIRMED, false)) {
                    setGlobalSwitchSilently(false);
                    showShizukuRequireDialog();
                    return;
                }
                enableAppDisableNow();
            } else {
                AppDisableRuleStore.setEnabled(sp, false);
                notifyDaemonConfigChanged();
                refreshStatusUi();
                mAdapter.notifyDataSetChanged();
            }
        };
        mGlobalSwitch.setOnCheckedChangeListener(mGlobalSwitchListener);

        layout.addView(titleText);
        layout.addView(searchBtn);
        layout.addView(mGlobalSwitch);

        toolbar.addView(layout, new Toolbar.LayoutParams(
                Toolbar.LayoutParams.MATCH_PARENT,
                Toolbar.LayoutParams.MATCH_PARENT,
                Gravity.START));
    }

    private void setGlobalSwitchSilently(boolean checked) {
        if (mGlobalSwitch == null) {
            return;
        }
        mGlobalSwitch.setOnCheckedChangeListener(null);
        mGlobalSwitch.setChecked(checked);
        mGlobalSwitch.setOnCheckedChangeListener(mGlobalSwitchListener);
    }

    private void enableAppDisableNow() {
        AppDisableRuleStore.setEnabled(sp, true);
        sp.edit().putBoolean(KEY_INTRO_CONFIRMED, true).apply();
        setGlobalSwitchSilently(true);
        notifyDaemonConfigChanged();
        refreshStatusUi();
        mAdapter.notifyDataSetChanged();
        Toast.makeText(this, "已开启按应用关闭（Shizuku 前台监测）", Toast.LENGTH_SHORT).show();
    }

    private void refreshStatusUi() {
        boolean lsposed = isLsposedMode();
        boolean enabled = AppDisableRuleStore.isEnabled(sp);

        if (lsposed) {
            setGlobalSwitchSilently(false);
            mGlobalSwitch.setEnabled(false);
            mFabAddApps.setVisibility(View.GONE);
            mStatusBannerCard.setVisibility(View.VISIBLE);
            mStatusBannerTitle.setText("当前为 LSPosed 模块模式");
            mStatusBannerDesc.setText("按应用关闭基于 Shizuku，仅适用于普通模式。LSPosed 模式下请使用「设置 → 防无障碍检测」，无需开关服务即可直接隐藏无障碍状态。");
            mStatusBannerAction.setVisibility(View.VISIBLE);
            mStatusBannerAction.setText("前往设置");
            mStatusBannerAction.setOnClickListener(v -> {
                startActivity(new Intent(this, SettingsActivity.class));
                finish();
            });
            updateSummaryAndEmptyView();
            return;
        }

        mGlobalSwitch.setEnabled(true);
        setGlobalSwitchSilently(enabled);
        mFabAddApps.setVisibility(View.VISIBLE);

        if (!TaskStackMonitor.isApiSupported()) {
            mStatusBannerCard.setVisibility(View.VISIBLE);
            mStatusBannerTitle.setText("系统版本不支持");
            mStatusBannerDesc.setText("Shizuku 前台任务栈监测需要 Android 10 及以上系统，当前设备无法使用此功能。");
            mStatusBannerAction.setVisibility(View.GONE);
        } else if (!TaskStackMonitor.isShizukuRunning() && !TaskStackMonitor.isShizukuInstalled(this)) {
            mStatusBannerCard.setVisibility(View.VISIBLE);
            mStatusBannerTitle.setText(enabled ? "未安装 Shizuku，按应用关闭已暂停" : "本功能强依赖 Shizuku");
            mStatusBannerDesc.setText("当前设备未检测到 Shizuku。此功能已脱离自身无障碍服务，请先安装并激活 Shizuku 后再使用。");
            mStatusBannerAction.setVisibility(View.GONE);
        } else if (!TaskStackMonitor.isShizukuRunning()) {
            mStatusBannerCard.setVisibility(View.VISIBLE);
            mStatusBannerTitle.setText(enabled ? "Shizuku 未运行，按应用关闭已暂停" : "本功能强依赖 Shizuku");
            mStatusBannerDesc.setText("已放弃对自身无障碍服务的依赖，进入目标应用时可彻底清空系统全部无障碍。请先启动 Shizuku 服务。");
            mStatusBannerAction.setVisibility(View.VISIBLE);
            mStatusBannerAction.setText("打开 Shizuku");
            mStatusBannerAction.setOnClickListener(v -> openShizukuApp());
        } else if (!TaskStackMonitor.isShizukuReady()) {
            mStatusBannerCard.setVisibility(View.VISIBLE);
            mStatusBannerTitle.setText(enabled ? "Shizuku 未授权，按应用关闭已暂停" : "需要授予 Shizuku 权限");
            mStatusBannerDesc.setText("Shizuku 正在运行，授权后即可无感监听前台应用切换，无需开启管理器自身无障碍。");
            mStatusBannerAction.setVisibility(View.VISIBLE);
            mStatusBannerAction.setText("立即授权");
            mStatusBannerAction.setOnClickListener(v -> requestShizukuPermission());
        } else if (!ShellUtil.hasWriteSecurePermission(this)) {
            mStatusBannerCard.setVisibility(View.VISIBLE);
            mStatusBannerTitle.setText("缺少安全设置写入权限");
            mStatusBannerDesc.setText("Shizuku 已就绪，需授予 WRITE_SECURE_SETTINGS 才能自动关闭与恢复无障碍服务。");
            mStatusBannerAction.setVisibility(View.VISIBLE);
            mStatusBannerAction.setText("一键授予");
            mStatusBannerAction.setOnClickListener(v -> grantWriteSecureViaShizuku(null));
        } else {
            mStatusBannerCard.setVisibility(View.GONE);
        }

        updateSummaryAndEmptyView();
    }

    private void showShizukuRequireDialog() {
        final android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View view = getLayoutInflater().inflate(R.layout.dialog_whitelist_enable, null);
        dialog.setContentView(view);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            DisplayMetrics dm = getResources().getDisplayMetrics();
            int marginPx = (int) (16 * dm.density + 0.5f);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.width = dm.widthPixels - marginPx * 2;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            w.setAttributes(lp);
        }

        TextView tvShizukuStatus = view.findViewById(R.id.shizuku_status_text);
        MaterialButton btnGrantShizuku = view.findViewById(R.id.btn_grant_shizuku);
        TextView tvSecureStatus = view.findViewById(R.id.secure_status_text);
        MaterialButton btnGrantSecure = view.findViewById(R.id.btn_grant_secure);
        Button btnCancel = view.findViewById(R.id.btn_cancel);
        Button btnConfirm = view.findViewById(R.id.btn_continue);

        final Runnable refreshDialog = () -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            boolean apiOk = TaskStackMonitor.isApiSupported();
            boolean shizukuRunning = TaskStackMonitor.isShizukuRunning();
            boolean shizukuReady = TaskStackMonitor.isShizukuReady();
            boolean secureOk = ShellUtil.hasWriteSecurePermission(this);

            if (!apiOk) {
                tvShizukuStatus.setText("系统低于 Android 10，不支持 ✗");
                tvShizukuStatus.setTextColor(Color.parseColor("#F44336"));
                btnGrantShizuku.setVisibility(View.GONE);
            } else if (shizukuReady) {
                tvShizukuStatus.setText("已授权 ✓");
                tvShizukuStatus.setTextColor(Color.parseColor("#4CAF50"));
                btnGrantShizuku.setVisibility(View.GONE);
            } else if (shizukuRunning) {
                tvShizukuStatus.setText("Shizuku 运行中，待授权 ✗");
                tvShizukuStatus.setTextColor(Color.parseColor("#F44336"));
                btnGrantShizuku.setVisibility(View.VISIBLE);
                btnGrantShizuku.setText("立即授权");
                btnGrantShizuku.setOnClickListener(v -> requestShizukuPermission());
            } else if (!TaskStackMonitor.isShizukuInstalled(this)) {
                tvShizukuStatus.setText("未安装 Shizuku ✗");
                tvShizukuStatus.setTextColor(Color.parseColor("#F44336"));
                btnGrantShizuku.setVisibility(View.GONE);
            } else {
                tvShizukuStatus.setText("Shizuku 未运行 ✗");
                tvShizukuStatus.setTextColor(Color.parseColor("#F44336"));
                btnGrantShizuku.setVisibility(View.VISIBLE);
                btnGrantShizuku.setText("打开 Shizuku");
                btnGrantShizuku.setOnClickListener(v -> openShizukuApp());
            }

            if (secureOk) {
                tvSecureStatus.setText("已授予 ✓");
                tvSecureStatus.setTextColor(Color.parseColor("#4CAF50"));
                btnGrantSecure.setVisibility(View.GONE);
            } else {
                tvSecureStatus.setText("未授予 ✗");
                tvSecureStatus.setTextColor(Color.parseColor("#F44336"));
                btnGrantSecure.setVisibility(View.VISIBLE);
                btnGrantSecure.setEnabled(shizukuReady);
                btnGrantSecure.setAlpha(shizukuReady ? 1.0f : 0.45f);
                btnGrantSecure.setText("一键授予");
                btnGrantSecure.setOnClickListener(v -> grantWriteSecureViaShizuku(mActiveEnableDialogRefresher));
            }

            boolean allReady = apiOk && shizukuReady && secureOk;
            btnConfirm.setEnabled(allReady);
            btnConfirm.setAlpha(allReady ? 1.0f : 0.45f);
        };

        mActiveEnableDialogRefresher = refreshDialog;
        refreshDialog.run();

        btnCancel.setOnClickListener(v -> dialog.dismiss());
        btnConfirm.setOnClickListener(v -> {
            if (!isEnvironmentReady()) {
                refreshDialog.run();
                return;
            }
            dialog.dismiss();
            enableAppDisableNow();
        });
        dialog.setOnDismissListener(d -> {
            mActiveEnableDialogRefresher = null;
            refreshStatusUi();
        });
        dialog.show();
    }

    private void requestShizukuPermission() {
        if (!TaskStackMonitor.isApiSupported()) {
            Toast.makeText(this, "需要 Android 10 及以上系统", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!TaskStackMonitor.isShizukuRunning()) {
            Toast.makeText(this, "请先启动 Shizuku 服务", Toast.LENGTH_SHORT).show();
            openShizukuApp();
            return;
        }
        try {
            if (Shizuku.isPreV11()) {
                Toast.makeText(this, "Shizuku 版本过旧，请升级 Shizuku", Toast.LENGTH_SHORT).show();
                return;
            }
            Shizuku.requestPermission(SHIZUKU_PERM_REQ_CODE);
        } catch (Throwable t) {
            Toast.makeText(this, "发起 Shizuku 授权失败: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void openShizukuApp() {
        Intent launch = getPackageManager().getLaunchIntentForPackage("moe.shizuku.manager");
        if (launch != null) {
            startActivity(launch);
        } else {
            Toast.makeText(this, "未安装 Shizuku，请先安装并激活 Shizuku", Toast.LENGTH_LONG).show();
        }
    }

    private void grantWriteSecureViaShizuku(Runnable onDone) {
        if (!TaskStackMonitor.isShizukuReady()) {
            Toast.makeText(this, "请先完成 Shizuku 授权", Toast.LENGTH_SHORT).show();
            return;
        }
        new Thread(() -> {
            boolean ok = false;
            String errMsg = "";
            try {
                Process p = Shizuku.newProcess(new String[]{"sh"}, null, null);
                DataOutputStream os = new DataOutputStream(p.getOutputStream());
                os.writeBytes("pm grant " + getPackageName() + " android.permission.WRITE_SECURE_SETTINGS\nexit\n");
                os.flush();
                os.close();
                errMsg = ShellUtil.readProcessError(p);
                p.waitFor();
                ok = ShellUtil.hasWriteSecurePermission(WhitelistActivity.this);
            } catch (Throwable t) {
                errMsg = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            }
            final boolean granted = ok;
            final String finalErr = errMsg;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (granted) {
                    Toast.makeText(this, "已通过 Shizuku 授予安全设置写权限", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "授予失败" + (finalErr.isEmpty() ? "" : "：" + finalErr), Toast.LENGTH_LONG).show();
                }
                refreshStatusUi();
                if (onDone != null) {
                    onDone.run();
                }
            });
        }).start();
    }

    private void buildServiceLabelCache() {
        mServiceLabelCache.clear();
        AccessibilityManager am = (AccessibilityManager) getSystemService(Context.ACCESSIBILITY_SERVICE);
        if (am == null) {
            return;
        }
        PackageManager pm = getPackageManager();
        try {
            for (AccessibilityServiceInfo info : am.getInstalledAccessibilityServiceList()) {
                String comp = AppDisablePolicy.normalizeComponent(info.getId());
                if (comp.isEmpty()) {
                    continue;
                }
                mServiceLabelCache.put(comp, resolveServiceDisplayLabel(pm, comp, info));
            }
        } catch (Throwable ignored) {
        }
    }

    private String resolveServiceDisplayLabel(PackageManager pm, String componentId, AccessibilityServiceInfo info) {
        String pkg = AppDisablePolicy.packageOfComponent(componentId);
        String appLabel = pkg;
        String svcLabel = null;
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence l = pm.getApplicationLabel(ai);
            if (l != null && l.length() > 0) {
                appLabel = l.toString();
            }
        } catch (Throwable ignored) {
        }
        try {
            ComponentName cn = ComponentName.unflattenFromString(componentId);
            if (cn != null) {
                CharSequence sl = pm.getServiceInfo(cn, PackageManager.MATCH_DEFAULT_ONLY).loadLabel(pm);
                if (sl != null && sl.length() > 0) {
                    svcLabel = sl.toString();
                }
            }
        } catch (Throwable ignored) {
        }
        if (svcLabel == null && info != null) {
            try {
                CharSequence rl = info.getResolveInfo().loadLabel(pm);
                if (rl != null && rl.length() > 0) {
                    svcLabel = rl.toString();
                }
            } catch (Throwable ignored) {
            }
        }
        if (svcLabel == null || svcLabel.equals(appLabel)) {
            return appLabel;
        }
        return appLabel + " / " + svcLabel;
    }

    private void reloadRulesAndDisplay() {
        mRules = new LinkedHashMap<>(AppDisableRuleStore.loadRules(sp));
        mAllConfiguredItems.clear();
        PackageManager pm = getPackageManager();
        for (AppDisablePolicy.Rule rule : mRules.values()) {
            String label = rule.packageName;
            try {
                ApplicationInfo ai = pm.getApplicationInfo(rule.packageName, 0);
                CharSequence cs = pm.getApplicationLabel(ai);
                if (cs != null && cs.length() > 0) {
                    label = cs.toString();
                }
            } catch (Throwable ignored) {
            }
            mAllConfiguredItems.add(new ConfiguredAppItem(rule.packageName, label, rule));
        }
        Collections.sort(mAllConfiguredItems, (a, b) -> {
            String pa = a.labelPinyin != null ? a.labelPinyin : "";
            String pb = b.labelPinyin != null ? b.labelPinyin : "";
            int c = pa.compareToIgnoreCase(pb);
            return c != 0 ? c : a.packageName.compareToIgnoreCase(b.packageName);
        });
        applyFilterAndRefreshList();
        refreshStatusUi();
    }

    private void applyFilterAndRefreshList() {
        List<ConfiguredAppItem> shown;
        if (mSearchQuery == null || mSearchQuery.isEmpty()) {
            shown = new ArrayList<>(mAllConfiguredItems);
        } else {
            String q = mSearchQuery.toLowerCase();
            shown = new ArrayList<>();
            for (ConfiguredAppItem item : mAllConfiguredItems) {
                if (item.label.toLowerCase().contains(q)
                        || item.packageName.toLowerCase().contains(q)
                        || (item.labelPinyin != null && item.labelPinyin.toLowerCase().contains(q))) {
                    shown.add(item);
                }
            }
        }
        mAdapter.setData(shown);
        updateSummaryAndEmptyView();
    }

    private void updateSummaryAndEmptyView() {
        int total = mAllConfiguredItems.size();
        int shownCount = mAdapter.getItemCount();

        if (total > 0) {
            mRuleSummaryText.setVisibility(View.VISIBLE);
            mRuleSummaryText.setText("已配置 " + total + " 个应用 · 点击应用可切换关闭全部或指定服务");
        } else {
            mRuleSummaryText.setVisibility(View.GONE);
        }

        if (shownCount == 0) {
            mEmptyView.setVisibility(View.VISIBLE);
            if (mIsSearching && !TextUtils.isEmpty(mSearchQuery)) {
                mEmptyTitle.setText("未找到匹配应用");
                mEmptyDesc.setText("试试其他应用名称、包名或拼音关键字");
            } else {
                mEmptyTitle.setText("尚未添加应用");
                mEmptyDesc.setText("点击右下角「添加应用」，进入所选应用时将自动关闭全部无障碍服务；点击已添加应用可切换为仅关闭指定服务。");
            }
        } else {
            mEmptyView.setVisibility(View.GONE);
        }
    }

    /** 持久化规则并通知守护服务立即按新规则重算前台状态。 */
    private void commitRulesAndNotify() {
        AppDisableRuleStore.saveRules(sp, mRules);
        reloadRulesAndDisplay();
        notifyDaemonConfigChanged();
    }

    private void notifyDaemonConfigChanged() {
        if (isLsposedMode()) {
            return;
        }
        boolean shouldRun = AppDisableRuleStore.shouldDaemonStayAlive(sp);
        boolean hasSnapshot = AppDisableRuleStore.loadPausedSnapshot(sp) != null;
        if (!shouldRun && !hasSnapshot) {
            // 既没有保活服务也没有规则和快照，直接停止可能运行中的守护服务
            stopService(new Intent(this, daemonService.class));
            return;
        }
        if (!ShellUtil.hasWriteSecurePermission(this)) {
            return;
        }
        Intent intent = new Intent(this, daemonService.class);
        intent.putExtra("source", "AppDisableConfigChanged");
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
        } catch (Throwable ignored) {
        }
    }

    // ── 添加应用多选弹窗（新选应用默认关闭全部无障碍，已选应用保留原策略） ──

    private void showAddAppsPickerDialog() {
        View dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_whitelist_apps, null);
        EditText searchEdit = dialogView.findViewById(R.id.edit_search_app);
        CheckBox checkSystem = dialogView.findViewById(R.id.check_show_system_apps);
        TextView tvSelectedCount = dialogView.findViewById(R.id.tv_selected_count);
        ProgressBar progressBar = dialogView.findViewById(R.id.progress_apps);
        ListView listViewDialog = dialogView.findViewById(R.id.list_apps);

        final Set<String> selectedPkgs = new LinkedHashSet<>(mRules.keySet());
        tvSelectedCount.setText("已选 " + selectedPkgs.size() + " 个");

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("选择自动关闭无障碍的应用")
                .setView(dialogView)
                .setPositiveButton("保存", (d, which) -> {
                    LinkedHashMap<String, AppDisablePolicy.Rule> updated = new LinkedHashMap<>();
                    for (String pkg : selectedPkgs) {
                        AppDisablePolicy.Rule existing = mRules.get(pkg);
                        if (existing != null) {
                            updated.put(pkg, existing); // 保留用户已为该应用定制的策略（ALL 或 SPECIFIC）
                        } else {
                            updated.put(pkg, AppDisablePolicy.Rule.disableAll(pkg)); // 新添应用默认全关
                        }
                    }
                    mRules = updated;
                    commitRulesAndNotify();
                    Toast.makeText(this, "已保存 " + mRules.size() + " 个应用规则", Toast.LENGTH_SHORT).show();
                    if (!mRules.isEmpty() && !AppDisableRuleStore.isEnabled(sp)) {
                        showShizukuRequireDialog();
                    }
                })
                .setNegativeButton("取消", null)
                .create();
        dialog.show();

        new Thread(() -> {
            PackageManager pm = getPackageManager();
            if (mCachedInstalledApps == null) {
                List<ApplicationInfo> all = pm.getInstalledApplications(0);
                List<AppPickerItem> loaded = new ArrayList<>();
                String selfPkg = getPackageName();
                for (ApplicationInfo info : all) {
                    if (selfPkg.equals(info.packageName)) {
                        continue;
                    }
                    boolean isSystem = (info.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                            && (info.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0;
                    if (isSystem && pm.getLaunchIntentForPackage(info.packageName) == null
                            && !selectedPkgs.contains(info.packageName)) {
                        continue; // 过滤无桌面的纯后台系统组件，但保留已被选中的项
                    }
                    String label = info.loadLabel(pm).toString();
                    loaded.add(new AppPickerItem(info, label, isSystem));
                }
                mCachedInstalledApps = loaded;
            }
            final List<AppPickerItem> allApps = new ArrayList<>(mCachedInstalledApps);

            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !dialog.isShowing()) {
                    return;
                }
                progressBar.setVisibility(View.GONE);
                listViewDialog.setVisibility(View.VISIBLE);

                class PickerAdapter extends BaseAdapter {
                    private final List<AppPickerItem> visible = new ArrayList<>();

                    void rebuild(String query, boolean showSystem) {
                        String q = query == null ? "" : query.trim().toLowerCase();
                        visible.clear();
                        for (AppPickerItem item : allApps) {
                            if (!showSystem && item.isSystem && !selectedPkgs.contains(item.info.packageName)) {
                                continue;
                            }
                            if (!q.isEmpty()) {
                                boolean match = item.label.toLowerCase().contains(q)
                                        || item.info.packageName.toLowerCase().contains(q)
                                        || (item.labelPinyin != null && item.labelPinyin.toLowerCase().contains(q));
                                if (!match) {
                                    continue;
                                }
                            }
                            visible.add(item);
                        }
                        Collections.sort(visible, (a, b) -> {
                            boolean ac = selectedPkgs.contains(a.info.packageName);
                            boolean bc = selectedPkgs.contains(b.info.packageName);
                            if (ac != bc) {
                                return ac ? -1 : 1;
                            }
                            String pa = a.labelPinyin != null ? a.labelPinyin : "";
                            String pb = b.labelPinyin != null ? b.labelPinyin : "";
                            return pa.compareToIgnoreCase(pb);
                        });
                        notifyDataSetChanged();
                    }

                    @Override
                    public int getCount() {
                        return visible.size();
                    }

                    @Override
                    public AppPickerItem getItem(int position) {
                        return visible.get(position);
                    }

                    @Override
                    public long getItemId(int position) {
                        return position;
                    }

                    @Override
                    public View getView(int position, View convertView, ViewGroup parent) {
                        if (convertView == null) {
                            convertView = LayoutInflater.from(WhitelistActivity.this)
                                    .inflate(R.layout.item_app_picker, parent, false);
                        }
                        ImageView iconView = convertView.findViewById(R.id.app_icon);
                        CheckedTextView nameView = convertView.findViewById(R.id.app_name);
                        AppPickerItem item = getItem(position);

                        Drawable icon = mIconCache.get(item.info.packageName);
                        if (icon == null) {
                            icon = item.info.loadIcon(pm);
                            if (icon != null) {
                                mIconCache.put(item.info.packageName, icon);
                            }
                        }
                        iconView.setImageDrawable(icon);
                        nameView.setText(item.label);
                        nameView.setChecked(selectedPkgs.contains(item.info.packageName));

                        convertView.setOnClickListener(v -> {
                            boolean checked = !nameView.isChecked();
                            nameView.setChecked(checked);
                            if (checked) {
                                selectedPkgs.add(item.info.packageName);
                            } else {
                                selectedPkgs.remove(item.info.packageName);
                            }
                            tvSelectedCount.setText("已选 " + selectedPkgs.size() + " 个");
                        });
                        return convertView;
                    }
                }

                PickerAdapter pickerAdapter = new PickerAdapter();
                listViewDialog.setAdapter(pickerAdapter);
                pickerAdapter.rebuild("", false);

                checkSystem.setOnCheckedChangeListener((btn, isChecked) ->
                        pickerAdapter.rebuild(searchEdit.getText().toString(), isChecked));

                searchEdit.addTextChangedListener(new TextWatcher() {
                    @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                    @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                    @Override
                    public void afterTextChanged(Editable s) {
                        pickerAdapter.rebuild(s.toString(), checkSystem.isChecked());
                    }
                });
            });
        }).start();
    }

    // ── 单应用关闭策略弹窗：默认关闭全部无障碍 / 可选仅关闭指定服务 ──

    private void showAppStrategyDialog(ConfiguredAppItem appItem) {
        View view = LayoutInflater.from(this).inflate(R.layout.dialog_app_rule_strategy, null);
        TextView tvPkg = view.findViewById(R.id.tv_strategy_pkg);
        RadioGroup radioGroup = view.findViewById(R.id.radio_group_strategy);
        RadioButton radioAll = view.findViewById(R.id.radio_mode_all);
        RadioButton radioSpecific = view.findViewById(R.id.radio_mode_specific);
        View specificContainer = view.findViewById(R.id.specific_services_container);
        ListView listServices = view.findViewById(R.id.list_specific_services);
        TextView tvNoServices = view.findViewById(R.id.tv_no_services);

        tvPkg.setText(appItem.packageName);

        // 收集已安装的无障碍服务（排除管理器自身无障碍服务）
        PackageManager pm = getPackageManager();
        AccessibilityManager am = (AccessibilityManager) getSystemService(Context.ACCESSIBILITY_SERVICE);
        List<ServiceChoiceItem> serviceChoices = new ArrayList<>();
        String selfPkg = getPackageName();
        if (am != null) {
            try {
                for (AccessibilityServiceInfo info : am.getInstalledAccessibilityServiceList()) {
                    String comp = AppDisablePolicy.normalizeComponent(info.getId());
                    if (comp.isEmpty()) {
                        continue;
                    }
                    String svcPkg = AppDisablePolicy.packageOfComponent(comp);
                    if (selfPkg.equals(svcPkg)) {
                        continue;
                    }
                    String display = resolveServiceDisplayLabel(pm, comp, info);
                    mServiceLabelCache.put(comp, display);
                    serviceChoices.add(new ServiceChoiceItem(comp, svcPkg, display));
                }
            } catch (Throwable ignored) {
            }
        }
        Collections.sort(serviceChoices, (a, b) ->
                PinyinUtils.getPinyin(a.displayLabel).compareToIgnoreCase(PinyinUtils.getPinyin(b.displayLabel)));

        final Set<String> checkedServices = new LinkedHashSet<>(appItem.rule.specificServices);

        if (serviceChoices.isEmpty()) {
            listServices.setVisibility(View.GONE);
            tvNoServices.setVisibility(View.VISIBLE);
        } else {
            listServices.setVisibility(View.VISIBLE);
            tvNoServices.setVisibility(View.GONE);
            listServices.setAdapter(new BaseAdapter() {
                @Override
                public int getCount() {
                    return serviceChoices.size();
                }

                @Override
                public ServiceChoiceItem getItem(int position) {
                    return serviceChoices.get(position);
                }

                @Override
                public long getItemId(int position) {
                    return position;
                }

                @Override
                public View getView(int position, View convertView, ViewGroup parent) {
                    if (convertView == null) {
                        convertView = LayoutInflater.from(WhitelistActivity.this)
                                .inflate(R.layout.item_app_picker, parent, false);
                    }
                    ImageView iconView = convertView.findViewById(R.id.app_icon);
                    CheckedTextView nameView = convertView.findViewById(R.id.app_name);
                    ServiceChoiceItem item = getItem(position);

                    Drawable icon = mIconCache.get(item.packageName);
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
                    nameView.setText(item.displayLabel);
                    nameView.setTextSize(14f);
                    nameView.setChecked(checkedServices.contains(item.componentId));

                    convertView.setOnClickListener(v -> {
                        boolean checked = !nameView.isChecked();
                        nameView.setChecked(checked);
                        if (checked) {
                            checkedServices.add(item.componentId);
                        } else {
                            checkedServices.remove(item.componentId);
                        }
                    });
                    return convertView;
                }
            });
        }

        boolean isSpecific = appItem.rule.mode == AppDisablePolicy.Mode.SPECIFIC;
        radioAll.setChecked(!isSpecific);
        radioSpecific.setChecked(isSpecific);
        specificContainer.setVisibility(isSpecific ? View.VISIBLE : View.GONE);

        radioGroup.setOnCheckedChangeListener((group, checkedId) ->
                specificContainer.setVisibility(checkedId == R.id.radio_mode_specific ? View.VISIBLE : View.GONE));

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(appItem.label)
                .setView(view)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.show();

        // 自定义点击校验：选择“仅关闭指定服务”时不允许保存空列表
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (radioSpecific.isChecked()) {
                if (checkedServices.isEmpty()) {
                    Toast.makeText(this, "请至少勾选一项要关闭的无障碍服务，或切回「关闭全部无障碍」", Toast.LENGTH_SHORT).show();
                    return;
                }
                mRules.put(appItem.packageName,
                        AppDisablePolicy.Rule.disableSpecific(appItem.packageName, checkedServices));
            } else {
                mRules.put(appItem.packageName, AppDisablePolicy.Rule.disableAll(appItem.packageName));
            }
            dialog.dismiss();
            commitRulesAndNotify();
            Toast.makeText(this, "已更新 " + appItem.label + " 的关闭策略", Toast.LENGTH_SHORT).show();
        });
    }

    // ── 工具栏搜索模式 ──

    private void enterSearchMode() {
        if (mIsSearching) {
            return;
        }
        mIsSearching = true;
        for (int i = 0; i < toolbar.getChildCount(); i++) {
            View child = toolbar.getChildAt(i);
            if (child instanceof LinearLayout) {
                child.setVisibility(View.GONE);
            }
        }
        mSearchView = getLayoutInflater().inflate(R.layout.toolbar_search, null);
        toolbar.addView(mSearchView, new Toolbar.LayoutParams(
                Toolbar.LayoutParams.MATCH_PARENT, Toolbar.LayoutParams.MATCH_PARENT));

        mSearchInput = mSearchView.findViewById(R.id.search_input);
        ImageButton closeBtn = mSearchView.findViewById(R.id.search_close);
        mSearchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override
            public void afterTextChanged(Editable s) {
                mSearchQuery = s.toString().trim();
                applyFilterAndRefreshList();
            }
        });
        closeBtn.setOnClickListener(v -> exitSearchMode());

        mSearchInput.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.showSoftInput(mSearchInput, 0);
        }
    }

    private void exitSearchMode() {
        if (!mIsSearching) {
            return;
        }
        mIsSearching = false;
        mSearchQuery = "";
        if (mSearchView != null) {
            toolbar.removeView(mSearchView);
            mSearchView = null;
            mSearchInput = null;
        }
        for (int i = 0; i < toolbar.getChildCount(); i++) {
            View child = toolbar.getChildAt(i);
            if (child instanceof LinearLayout) {
                child.setVisibility(View.VISIBLE);
            }
        }
        applyFilterAndRefreshList();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(toolbar.getWindowToken(), 0);
        }
    }

    private String formatSpecificRuleSummary(AppDisablePolicy.Rule rule) {
        if (rule.specificServices.isEmpty()) {
            return "未勾选指定服务（暂不生效）";
        }
        StringBuilder names = new StringBuilder();
        int count = 0;
        for (String svc : rule.specificServices) {
            if (count > 0) {
                names.append("、");
            }
            if (count == 3) {
                names.append("等");
                break;
            }
            String label = mServiceLabelCache.get(svc);
            if (label == null || label.isEmpty()) {
                label = AppDisablePolicy.packageOfComponent(svc);
            }
            names.append(label);
            count++;
        }
        return "仅关闭 " + rule.specificServices.size() + " 项：" + names;
    }

    // ── 主列表适配器 ──

    private final class AppRuleAdapter extends RecyclerView.Adapter<AppRuleAdapter.ViewHolder> {

        private final List<ConfiguredAppItem> mItems = new ArrayList<>();
        private final PackageManager pm = getPackageManager();

        void setData(List<ConfiguredAppItem> items) {
            mItems.clear();
            mItems.addAll(items);
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_whitelist, parent, false);
            return new ViewHolder(v);
        }

        @Override
        public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
            ConfiguredAppItem item = mItems.get(position);
            Drawable icon = mIconCache.get(item.packageName);
            if (icon == null) {
                try {
                    icon = pm.getApplicationIcon(item.packageName);
                    if (icon != null) {
                        mIconCache.put(item.packageName, icon);
                    }
                } catch (Throwable ignored) {
                }
            }
            holder.appIcon.setImageDrawable(icon);
            holder.appName.setText(item.label);

            if (item.rule.mode == AppDisablePolicy.Mode.ALL) {
                holder.modeDesc.setText("关闭全部无障碍（默认）");
                holder.modeDesc.setTextColor(mColorPrimary);
            } else {
                holder.modeDesc.setText(formatSpecificRuleSummary(item.rule));
                holder.modeDesc.setTextColor(getResources().getColor(R.color.text_secondary));
            }

            boolean enabledVisual = !isLsposedMode();
            holder.card.setAlpha(enabledVisual ? 1.0f : 0.6f);
            holder.card.setOnClickListener(v -> {
                if (!isLsposedMode()) {
                    showAppStrategyDialog(item);
                }
            });
            holder.btnRemove.setVisibility(enabledVisual ? View.VISIBLE : View.GONE);
            holder.btnRemove.setOnClickListener(v -> {
                mRules.remove(item.packageName);
                commitRulesAndNotify();
                Toast.makeText(WhitelistActivity.this, "已移除 " + item.label, Toast.LENGTH_SHORT).show();
            });
        }

        @Override
        public int getItemCount() {
            return mItems.size();
        }

        final class ViewHolder extends RecyclerView.ViewHolder {
            final MaterialCardView card;
            final ImageView appIcon;
            final TextView appName;
            final TextView modeDesc;
            final ImageButton btnRemove;

            ViewHolder(@NonNull View itemView) {
                super(itemView);
                card = itemView.findViewById(R.id.card_layout);
                appIcon = itemView.findViewById(R.id.app_icon);
                appName = itemView.findViewById(R.id.app_name);
                modeDesc = itemView.findViewById(R.id.rule_mode_desc);
                btnRemove = itemView.findViewById(R.id.btn_remove);
            }
        }
    }
}
