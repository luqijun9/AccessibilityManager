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
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.button.MaterialButtonToggleGroup;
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
 * 按应用关闭配置页（普通模式专属，强依赖 Shizuku 前台监测，彻底放弃自身无障碍服务）。
 *
 * <p>核心交互：
 * <ol>
 *   <li>以“目标应用”为主列表，点击右下角「添加应用」勾选进入时需要关闭无障碍的应用；</li>
 *   <li>新添加的应用采用 {@link AppDisablePolicy.Mode#ALL}（关闭全部无障碍，真正归零）；</li>
 *   <li>点击列表中任意应用卡片即时弹出紧凑策略弹窗，可一键切换「关闭全部」或「仅关指定」；</li>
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

    // 规则与后台异步缓存（避免点击卡片时在主线程同步查询全部无障碍服务造成弹窗卡顿）
    private Map<String, AppDisablePolicy.Rule> mRules = new LinkedHashMap<>();
    private final List<ConfiguredAppItem> mAllConfiguredItems = new ArrayList<>();
    private List<AppPickerItem> mCachedInstalledApps;
    private volatile List<ServiceChoiceItem> mCachedServiceChoices;
    private volatile boolean mLoadingServiceChoices = false;
    private final List<Runnable> mServiceChoicesReadyCallbacks = new ArrayList<>();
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

        // 先展示列表，同时在后台异步预热第三方无障碍服务名称与选择列表，确保点击任意应用卡片 0 延迟弹窗
        reloadRulesAndDisplay();
        preloadServiceChoicesAsync(null);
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
        mServiceChoicesReadyCallbacks.clear();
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

    /**
     * 在后台线程异步加载已安装第三方无障碍服务列表与名称缓存。
     * 解决此前点击应用卡片时在主线程遍历 AccessibilityManager / PackageManager / PinyinUtils
     * 导致的弹窗明显延迟。
     */
    private void preloadServiceChoicesAsync(Runnable onReady) {
        if (mCachedServiceChoices != null) {
            if (onReady != null) {
                onReady.run();
            }
            return;
        }
        if (onReady != null) {
            mServiceChoicesReadyCallbacks.add(onReady);
        }
        if (mLoadingServiceChoices) {
            return;
        }
        mLoadingServiceChoices = true;
        final String selfPkg = getPackageName();
        new Thread(() -> {
            PackageManager pm = getPackageManager();
            AccessibilityManager am = (AccessibilityManager) getSystemService(Context.ACCESSIBILITY_SERVICE);
            List<ServiceChoiceItem> choices = new ArrayList<>();
            Map<String, String> labels = new HashMap<>();
            if (am != null) {
                try {
                    for (AccessibilityServiceInfo info : am.getInstalledAccessibilityServiceList()) {
                        String comp = AppDisablePolicy.normalizeComponent(info.getId());
                        if (comp.isEmpty()) {
                            continue;
                        }
                        String svcPkg = AppDisablePolicy.packageOfComponent(comp);
                        String display = resolveServiceDisplayLabel(pm, comp, info);
                        labels.put(comp, display);
                        if (!selfPkg.equals(svcPkg)) {
                            choices.add(new ServiceChoiceItem(comp, svcPkg, display));
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            Collections.sort(choices, (a, b) ->
                    PinyinUtils.getPinyin(a.displayLabel).compareToIgnoreCase(PinyinUtils.getPinyin(b.displayLabel)));

            runOnUiThread(() -> {
                mLoadingServiceChoices = false;
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                mServiceLabelCache.clear();
                mServiceLabelCache.putAll(labels);
                mCachedServiceChoices = choices;
                mAdapter.notifyDataSetChanged();
                List<Runnable> pending = new ArrayList<>(mServiceChoicesReadyCallbacks);
                mServiceChoicesReadyCallbacks.clear();
                for (Runnable r : pending) {
                    r.run();
                }
            });
        }).start();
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
        mAdapter.setData(new ArrayList<>(mAllConfiguredItems));
        refreshStatusUi();
    }

    private void updateSummaryAndEmptyView() {
        int total = mAllConfiguredItems.size();
        if (total > 0) {
            mRuleSummaryText.setVisibility(View.VISIBLE);
            mRuleSummaryText.setText("已配置 " + total + " 个应用 · 点击应用可切换关闭全部或指定服务");
            mEmptyView.setVisibility(View.GONE);
        } else {
            mRuleSummaryText.setVisibility(View.GONE);
            mEmptyView.setVisibility(View.VISIBLE);
            mEmptyTitle.setText("尚未添加应用");
            mEmptyDesc.setText("点击右下角「添加应用」，进入所选应用时将自动关闭全部无障碍服务；点击已添加应用可切换为仅关闭指定服务。");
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

    // ── 添加应用多选弹窗（保留弹窗内搜索，方便从全机应用快速定位） ──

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
                            updated.put(pkg, existing);
                        } else {
                            updated.put(pkg, AppDisablePolicy.Rule.disableAll(pkg));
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
                        continue;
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

    // ── 单应用关闭策略弹窗：零延迟弹出 + 顶部紧凑分段切换 + 宽敞服务列表 ──

    private void showAppStrategyDialog(ConfiguredAppItem appItem) {
        View view = LayoutInflater.from(this).inflate(R.layout.dialog_app_rule_strategy, null);
        MaterialButtonToggleGroup toggleGroup = view.findViewById(R.id.toggle_strategy_mode);
        TextView tvHint = view.findViewById(R.id.tv_strategy_hint);
        View specificContainer = view.findViewById(R.id.specific_services_container);
        ProgressBar progressServices = view.findViewById(R.id.progress_specific_services);
        ListView listServices = view.findViewById(R.id.list_specific_services);
        TextView tvNoServices = view.findViewById(R.id.tv_no_services);

        final Set<String> checkedServices = new LinkedHashSet<>(appItem.rule.specificServices);
        final boolean[] listBound = {false};
        final PackageManager pm = getPackageManager();

        Runnable updateHint = () -> {
            if (toggleGroup.getCheckedButtonId() == R.id.btn_mode_specific) {
                tvHint.setText("勾选要关闭的服务，其余服务保持运行（已选 " + checkedServices.size() + " 项）");
            } else {
                tvHint.setText("进入此应用时关闭全部无障碍，离开后自动恢复");
            }
        };

        Runnable bindServicesList = () -> {
            if (listBound[0]) {
                return;
            }
            List<ServiceChoiceItem> choices = mCachedServiceChoices;
            if (choices == null) {
                progressServices.setVisibility(View.VISIBLE);
                listServices.setVisibility(View.GONE);
                tvNoServices.setVisibility(View.GONE);
                return;
            }
            listBound[0] = true;
            progressServices.setVisibility(View.GONE);
            if (choices.isEmpty()) {
                listServices.setVisibility(View.GONE);
                tvNoServices.setVisibility(View.VISIBLE);
                return;
            }
            tvNoServices.setVisibility(View.GONE);
            listServices.setVisibility(View.VISIBLE);
            listServices.setAdapter(new BaseAdapter() {
                @Override
                public int getCount() {
                    return choices.size();
                }

                @Override
                public ServiceChoiceItem getItem(int position) {
                    return choices.get(position);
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
                        updateHint.run();
                    });
                    return convertView;
                }
            });
        };

        boolean initialSpecific = appItem.rule.mode == AppDisablePolicy.Mode.SPECIFIC;
        toggleGroup.check(initialSpecific ? R.id.btn_mode_specific : R.id.btn_mode_all);
        specificContainer.setVisibility(initialSpecific ? View.VISIBLE : View.GONE);
        updateHint.run();

        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(appItem.label)
                .setView(view)
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .create();

        toggleGroup.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked) {
                return;
            }
            boolean isSpec = checkedId == R.id.btn_mode_specific;
            specificContainer.setVisibility(isSpec ? View.VISIBLE : View.GONE);
            updateHint.run();
            if (isSpec) {
                bindServicesList.run();
                if (mCachedServiceChoices == null) {
                    preloadServiceChoicesAsync(() -> {
                        if (dialog.isShowing() && toggleGroup.getCheckedButtonId() == R.id.btn_mode_specific) {
                            bindServicesList.run();
                        }
                    });
                }
            }
        });

        // 零阻塞立刻弹出，再按需绑定服务列表
        dialog.show();

        if (initialSpecific) {
            bindServicesList.run();
            if (mCachedServiceChoices == null) {
                preloadServiceChoicesAsync(() -> {
                    if (dialog.isShowing() && toggleGroup.getCheckedButtonId() == R.id.btn_mode_specific) {
                        bindServicesList.run();
                    }
                });
            }
        }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (toggleGroup.getCheckedButtonId() == R.id.btn_mode_specific) {
                if (checkedServices.isEmpty()) {
                    Toast.makeText(this, "请至少勾选一项要关闭的无障碍服务，或切回「关闭全部」", Toast.LENGTH_SHORT).show();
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
                holder.modeDesc.setText("关闭全部无障碍");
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
