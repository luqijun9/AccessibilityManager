package com.accessibilitymanager;

import android.Manifest;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.DisplayMetrics;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuItem;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.AbsListView;
import android.widget.PopupWindow;
import android.widget.CompoundButton;
import android.widget.ScrollView;
import android.widget.Button;
import android.widget.Switch;
import android.widget.TextView;
import androidx.appcompat.widget.Toolbar;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.inputmethod.InputMethodManager;
import android.widget.Toast;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.accessibilitymanager.probe.RepairPolicy;

import android.util.Log;
import rikka.shizuku.Shizuku;

public class MainActivity extends Activity {

    /** 标记管理器是否在前台，供 daemonService 判断 */
    public static volatile boolean sIsForeground = false;

    private SettingsValueChangeContentObserver mContentOb;  //自定义的内容监视器
    List<AccessibilityServiceInfo> l, tmp;//所有AccessibilityServiceInfo列表，临时列表
    androidx.recyclerview.widget.RecyclerView listView;//列表视图
    ServiceListAdapter mAdapter;
    SharedPreferences sp;//共享偏好设置
    String settingValue, tmpSettingValue, daemon, top;  //当前设置项值，临时设置项值，守护进程名称，顶部进程名称
    boolean night = true;//是否为夜间模式
    PackageManager pm;//包管理器
    boolean perm = false;//是否获取了权限
    private boolean listenerAdded = false;//是否添加了内容监视器
    private boolean mPendingCrashFixRequest = false;//是否有待处理的崩溃修复请求
    private boolean mPendingFixModeRequest = false;//是否有待处理的强杀模式权限请求
    private boolean mPendingNotifyListenerRequest = false;//是否有待处理的通知使用权请求
    private static final int REQUEST_SETTINGS = 1001;
    public static final String KEY_COMPACT_LIST = "compact_list";
    static final int TYPE_ITEM = 0;
    static final int TYPE_FOOTER = 1;
    static final int TYPE_ITEM_COMPACT = 2;
    private long mLastAutoUpdateCheckTime = 0;
    private boolean mIsCompactList = false;

    // 收藏相关
    private ImageButton fabAdd;
    private boolean mIsFavoritesTab = false;
    private boolean mFabHidden = false;
    private String favorites = "";
    private List<AccessibilityServiceInfo> mFavoritesList;
    private TextView mPinHint;
    private final Map<String, ServiceCache> mServiceCache = new HashMap<>();
    private final android.util.LruCache<String, Drawable> mIconCache = new android.util.LruCache<>(30);
    
    private SideBar sidebar;
    private TextView sidebarBubble;
    private int mFirstNormalItemIndex = 0;

    static class AppCacheItem {
        ApplicationInfo info;
        String label;
        android.graphics.drawable.Drawable icon;
        AppCacheItem(ApplicationInfo i, String l, android.graphics.drawable.Drawable d) {
            info = i; label = l; icon = d;
        }
    }
    private List<AppCacheItem> mCachedAppList = null;
    private View mTitleView;
    private TextView mTitleText;

    LinearLayout batteryWarning;//电池警告布局
    TextView batteryWarningText;//电池警告文本
    TextView batteryWarningGo;//电池警告“去设置”按钮
    TextView batteryWarningDismiss;//电池警告“关闭”按钮
    private View oneKeyPauseBanner;
    private TextView oneKeyPauseText;
    private TextView oneKeyResumeBtn;
    private Toolbar toolbar;

    //搜索相关
    private View mSearchView;
    private EditText mSearchInput;
    private boolean mIsSearching = false;
    private Menu mMenu;
    private List<AccessibilityServiceInfo> mFilteredList;

    // 白名单模式相关
    private ImageView mArrowDown;

    //自定义一个内容监视器
    class SettingsValueChangeContentObserver extends ContentObserver {
        public SettingsValueChangeContentObserver() {
            super(new Handler());
        }

        @Override
        public void onChange(boolean selfChange) {
            super.onChange(selfChange);
            settingValue = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (settingValue == null) settingValue = "";
            tmpSettingValue = settingValue;
            // 即使最终值与之前相同（例如模块先移除又补回），也要刷新开关状态
            runOnUiThread(() -> {
                refreshVisibleServiceSwitches();
                refreshOneKeyPauseUi();
                QuickToggleTileService.requestSync(MainActivity.this);
            });
        }
    }

    /** 只刷新当前可见列表项的开关/锁图标，避免整表重建 */
    private void refreshVisibleServiceSwitches() {
        checkAndCancelConfirmedPendingChecks(settingValue);
        if (mAdapter == null || listView == null) {
            return;
        }
        androidx.recyclerview.widget.LinearLayoutManager layoutManager =
                (androidx.recyclerview.widget.LinearLayoutManager) listView.getLayoutManager();
        if (layoutManager == null) {
            return;
        }
        int first = layoutManager.findFirstVisibleItemPosition();
        int last = layoutManager.findLastVisibleItemPosition();
        if (first < 0 || last < 0) {
            return;
        }
        for (int i = first; i <= last; i++) {
            AccessibilityServiceInfo info = mAdapter.getItem(i);
            if (info == null) {
                continue;
            }
            String serviceId = normalizeServiceId(info.getId());
            boolean isChecked = isServiceEnabled(serviceId, settingValue);
            View view = layoutManager.findViewByPosition(i);
            if (view == null) {
                continue;
            }
            android.widget.ImageButton ib = view.findViewById(R.id.ib);
            if (ib != null) {
                ib.setVisibility(resolveLockVisibility(isChecked, isCompactListMode()));
                ib.setImageResource(containsService(daemon, serviceId)
                        ? R.drawable.lock1 : R.drawable.lock);
            }
            com.google.android.material.materialswitch.MaterialSwitch sw =
                    view.findViewById(R.id.s);
            if (sw != null && sw.isChecked() != isChecked) {
                sw.setChecked(isChecked);
            }
        }
    }

    /** 检查并取消已被系统回调确认生效的待检查任务，避免假阳性超时误报 */
    private void checkAndCancelConfirmedPendingChecks(String currentSetting) {
        if (mPendingTargetStates.isEmpty()) {
            return;
        }
        java.util.Iterator<java.util.Map.Entry<String, Boolean>> it = mPendingTargetStates.entrySet().iterator();
        while (it.hasNext()) {
            java.util.Map.Entry<String, Boolean> entry = it.next();
            String service = entry.getKey();
            boolean expected = entry.getValue();
            if (isServiceEnabled(service, currentSetting) == expected) {
                it.remove();
                Runnable r = mPendingServiceTimeoutRunnables.remove(service);
                if (r != null && listView != null) {
                    listView.removeCallbacks(r);
                }
            }
        }
    }

    /** 重新读取启用列表并刷新开关，用于模块异步写入后的状态纠正 */
    private void refreshEnabledServiceStates() {
        if (isFinishing()) {
            return;
        }
        String s = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (s == null) {
            s = "";
        }
        settingValue = s;
        tmpSettingValue = s;
        runOnUiThread(this::refreshVisibleServiceSwitches);
    }


    private String mCurrentTheme;
    private int mColorPrimary;
    private static final int REQ_CODE_APP_DISABLE_SHIZUKU = 2001;
    private boolean mLsposedInactiveWarned;
    private final java.util.Set<String> mLockedDisableToastShown = new java.util.HashSet<>();
    // LSPosed 模式下开关服务待确认的目标状态与 3 秒超时兜底任务
    private final java.util.Map<String, Boolean> mPendingTargetStates = new java.util.HashMap<>();
    private final java.util.Map<String, Runnable> mPendingServiceTimeoutRunnables = new java.util.HashMap<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        ThemeUtils.applyTheme(this);
        mCurrentTheme = getSharedPreferences("Main", Context.MODE_PRIVATE).getString(ThemeUtils.PREF_THEME, ThemeUtils.THEME_BLUE);
        super.onCreate(savedInstanceState);

        android.util.TypedValue typedValue = new android.util.TypedValue();
        getTheme().resolveAttribute(com.google.android.material.R.attr.colorPrimary, typedValue, true);
        mColorPrimary = typedValue.data;

        int nightMode = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        night = nightMode == Configuration.UI_MODE_NIGHT_YES;

        setContentView(R.layout.activity_main);
        
        sp = getSharedPreferences("data", 0);
        mIsCompactList = sp.getBoolean(KEY_COMPACT_LIST, false);

        toolbar = findViewById(R.id.toolbar);
        setupToolbarTitle();
        toolbar.setPaddingRelative(
                toolbar.getPaddingStart(),
                toolbar.getPaddingTop(),
                (int) (8 * getResources().getDisplayMetrics().density + 0.5f),
                toolbar.getPaddingBottom()
        );
        toolbar.inflateMenu(R.menu.arrange);
        mMenu = toolbar.getMenu();
        toolbar.setOnMenuItemClickListener(item -> {
            int itemId = item.getItemId();
            if (itemId == R.id.whitelist_mode) {
                startActivityForResult(new Intent(MainActivity.this, WhitelistActivity.class), REQUEST_SETTINGS);
                return true;
            }
            if (itemId == R.id.one_key_toggle) {
                if (!sp.getBoolean("lsposed_mode", false)) {
                    Toast.makeText(MainActivity.this, "请先开启 LSPosed 模块模式", Toast.LENGTH_SHORT).show();
                    return true;
                }
                if (!ModuleConfig.isModuleLoaded(MainActivity.this)) {
                    ModuleConfig.showLsposedInactiveFallbackDialog(
                            MainActivity.this, () -> chooseNormalMode(MainActivity.this::StartForeGroundDaemon));
                    return true;
                }
                performOneKeyToggle(ModuleConfig.isOneKeyPaused(MainActivity.this));
                return true;
            }
            if (itemId == R.id.search) {
                enterSearchMode();
                return true;
            }
            if (itemId == R.id.perm_status) {
                boolean lsposedMode = sp.getBoolean("lsposed_mode", false);
                boolean crashFix = sp.getBoolean("crashfix", false);
                if (!lsposedMode && crashFix && !ShellUtil.hasDumpPermission(this)) {
                    showDumpPermissionDialog();
                    return true;
                }
                if (!lsposedMode && crashFix && sp.getBoolean("fixmode", false) && !ShellUtil.hasAnyPermission()) {
                    showFixModePermissionDialog();
                    return true;
                }
                if (NotificationMonitorService.isNotifyMonitorWarningNeeded(
                        lsposedMode, crashFix,
                        sp.getBoolean(NotificationMonitorService.KEY_NOTIFY_CRASH_CHECK, false),
                        NotificationMonitorService.isNotificationListenerEnabled(this))) {
                    showNotificationListenerPermissionDialog();
                    return true;
                }
                AppDisablePolicy.ShizukuAlertType appDisableAlert = getAppDisableShizukuAlert();
                if (appDisableAlert != AppDisablePolicy.ShizukuAlertType.NONE) {
                    showAppDisableShizukuFixDialog(appDisableAlert);
                    return true;
                }
                boolean hasDump = ShellUtil.hasDumpPermission(this);
                int state = ShellUtil.getPermissionState();
                StringBuilder permToast = new StringBuilder();
                if (hasDump) permToast.append("DUMP");
                if (hasDump && state != ShellUtil.PERM_NONE) permToast.append("+");
                if (state == ShellUtil.PERM_ROOT) permToast.append("Root");
                else if (state == ShellUtil.PERM_SHIZUKU) permToast.append("Shizuku");
                if (permToast.length() > 0) {
                    Toast.makeText(this, "已获取" + permToast.toString() + "权限", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "未获取任何权限", Toast.LENGTH_SHORT).show();
                }
                return true;
            }
            if (itemId == R.id.settings) {
                startActivityForResult(new Intent(this, SettingsActivity.class), REQUEST_SETTINGS);
                overridePendingTransition(R.anim.slide_in_right, R.anim.slide_out_left);
                return true;
            }

            return false;
        });
        updateToolbarMenu();
        setTitle("无障碍管理");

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
                        View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            }
        }

        //设置导航栏透明，UI会好看些
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            window.setNavigationBarContrastEnforced(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.setStatusBarColor(Color.TRANSPARENT);
            window.setNavigationBarColor(Color.TRANSPARENT);
        }
        setTitle("无障碍管理");
        
        //注册shizuku授权结果监听器，始终注册以支持崩溃修复权限回调
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            listenerAdded = true;
            Shizuku.addRequestPermissionResultListener(RL);
        }


        pm = getPackageManager();
        //注册设置项改变的监听器，用于实时更新APP内显示的各个无障碍服务的状态
        mContentOb = new SettingsValueChangeContentObserver();
        getContentResolver().registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), true, mContentOb);
        // 模块处理完命令后写回执，用它精确刷新开关状态，替代固定延迟猜测
        getContentResolver().registerContentObserver(Settings.Secure.getUriFor(ModuleConfig.KEY_CMD_ACK), false, mContentOb);
        getContentResolver().registerContentObserver(Settings.Secure.getUriFor(ModuleConfig.KEY_ONE_KEY_SNAPSHOT), false, mContentOb);

        //获取本机安装的无障碍服务列表，包括开启的和未开启的都有
        l = ((AccessibilityManager) getSystemService(Context.ACCESSIBILITY_SERVICE)).getInstalledAccessibilityServiceList();

        //读取用户设置“是否隐藏后台”，并进行隐藏后台
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            List<ActivityManager.AppTask> tasks = ((ActivityManager) getSystemService(Service.ACTIVITY_SERVICE)).getAppTasks();
            if (!tasks.isEmpty())
                tasks.get(0).setExcludeFromRecents(sp.getBoolean("hide", false));
        }

        daemon = sp.getString("daemon", "");
        // getInstalledAccessibilityServiceList() 会剔除被冻结的应用：把“锁定中但已冻结”的服务
        // 补回列表并置灰显示，否则用户既看不到条目也无法解锁（解冻后也无法重新开启）。
        l = new ArrayList<>(l == null ? Collections.<AccessibilityServiceInfo>emptyList() : l);
        appendFrozenLockedServices(l);
        top = sp.getString("top", "");
        Sort();


        listView = findViewById(R.id.list);
        listView.setLayoutManager(new androidx.recyclerview.widget.LinearLayoutManager(this));

        sidebar = findViewById(R.id.sidebar);
        sidebarBubble = findViewById(R.id.sidebar_bubble);

        sidebar.setOnTouchingLetterChangedListener(new SideBar.OnTouchingLetterChangedListener() {
            @Override
            public void onTouchingLetterChanged(String s, float touchY) {
                sidebarBubble.setText(s);
                sidebarBubble.setVisibility(View.VISIBLE);
                // touchY 是相对于 sidebar 的内部坐标，需要加上 sidebar.getTop() 转换为父容器坐标
                sidebarBubble.setTranslationY(sidebar.getTop() + touchY - sidebarBubble.getHeight() / 2f);

                if (mAdapter != null && mAdapter.mList != null) {
                    List<AccessibilityServiceInfo> list = mAdapter.mList;
                    if ("⤒".equals(s)) {
                        androidx.recyclerview.widget.LinearLayoutManager llm = (androidx.recyclerview.widget.LinearLayoutManager) listView.getLayoutManager();
                        if (llm != null) {
                            llm.scrollToPositionWithOffset(0, 0);
                        }
                        return;
                    }
                    if ("#".equals(s)) {
                        boolean found = false;
                        for (int i = mFirstNormalItemIndex; i < list.size(); i++) {
                            AccessibilityServiceInfo info = list.get(i);
                            ServiceCache cache = mServiceCache.get(normalizeServiceId(info.getId()));
                            String pinyin = cache != null && cache.packageLabelPinyin != null ? cache.packageLabelPinyin : "";
                            if (pinyin.length() > 0) {
                                char c = pinyin.toUpperCase().charAt(0);
                                if (c < 'A' || c > 'Z') {
                                    androidx.recyclerview.widget.LinearLayoutManager llm = (androidx.recyclerview.widget.LinearLayoutManager) listView.getLayoutManager();
                                    if (llm != null) {
                                        llm.scrollToPositionWithOffset(i, 0);
                                    }
                                    found = true;
                                    break;
                                }
                            }
                        }
                        if (!found && list.size() > 0) {
                            androidx.recyclerview.widget.LinearLayoutManager llm = (androidx.recyclerview.widget.LinearLayoutManager) listView.getLayoutManager();
                            if (llm != null) {
                                llm.scrollToPositionWithOffset(list.size() - 1, 0);
                            }
                        }
                        return;
                    }

                    for (int i = mFirstNormalItemIndex; i < list.size(); i++) {
                        AccessibilityServiceInfo info = list.get(i);
                        String id = info.getId();

                        ServiceCache cache = mServiceCache.get(normalizeServiceId(id));
                        String pinyin = cache != null && cache.packageLabelPinyin != null ? cache.packageLabelPinyin : "";
                        if (pinyin.length() > 0) {
                            String firstLetter = pinyin.substring(0, 1);
                            if (firstLetter.compareToIgnoreCase(s) >= 0) {
                                androidx.recyclerview.widget.LinearLayoutManager llm = (androidx.recyclerview.widget.LinearLayoutManager) listView.getLayoutManager();
                                if (llm != null) {
                                    llm.scrollToPositionWithOffset(i, 0);
                                }
                                break;
                            }
                        }
                    }
                }
            }

            @Override
            public void onTouchEnd() {
                sidebarBubble.setVisibility(View.GONE);
            }
        });

        // 列表底部提示
        mPinHint = new TextView(this);
        mPinHint.setText("长按服务项可将其置顶");
        mPinHint.setTextColor(getResources().getColor(R.color.text_hint));
        mPinHint.setTextSize(12f);
        mPinHint.setGravity(Gravity.CENTER);
        mPinHint.setPadding(0, 6, 0, 6);
        // mPinHint is handled in adapter

        // ListView 滚动监听：FAB 显示/隐藏动画
        listView.addOnScrollListener(new androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            private int mLastFirstVisibleItem = 0;

            @Override
            public void onScrolled(androidx.recyclerview.widget.RecyclerView recyclerView, int dx, int dy) {
                if (!mIsFavoritesTab || fabAdd.getVisibility() != View.VISIBLE) return;
                androidx.recyclerview.widget.LinearLayoutManager layoutManager = (androidx.recyclerview.widget.LinearLayoutManager) recyclerView.getLayoutManager();
                if (layoutManager == null) return;
                int firstVisibleItem = layoutManager.findFirstVisibleItemPosition();
                
                if (firstVisibleItem > mLastFirstVisibleItem && !mFabHidden) {
                    // 向下滑动 → 隐藏 FAB
                    fabAdd.animate().cancel();
                    fabAdd.animate().translationY(fabAdd.getHeight() + 32).alpha(0f).setDuration(200)
                            .withEndAction(() -> mFabHidden = true).start();
                } else if (firstVisibleItem < mLastFirstVisibleItem && mFabHidden) {
                    // 向上滑动 → 显示 FAB
                    fabAdd.animate().cancel();
                    fabAdd.animate().translationY(0).alpha(1f).setDuration(200)
                            .withEndAction(() -> mFabHidden = false).start();
                }
                mLastFirstVisibleItem = firstVisibleItem;
            }
        });

        batteryWarning = findViewById(R.id.battery_warning);
        batteryWarningText = findViewById(R.id.battery_warning_text);
        batteryWarningGo = findViewById(R.id.battery_warning_go);
        batteryWarningDismiss = findViewById(R.id.battery_warning_dismiss);

        batteryWarningGo.setOnClickListener(v -> openBatteryOptimizationSettings());

        batteryWarningDismiss.setOnClickListener(v -> {
            sp.edit().putBoolean("battery_warning_dismissed", true).apply();
            batteryWarning.setVisibility(View.GONE);
        });

        oneKeyPauseBanner = findViewById(R.id.one_key_pause_banner);
        oneKeyPauseText = findViewById(R.id.one_key_pause_text);
        oneKeyResumeBtn = findViewById(R.id.one_key_resume_btn);
        if (oneKeyResumeBtn != null) {
            oneKeyResumeBtn.setOnClickListener(v -> performOneKeyToggle(true));
        }
        if (oneKeyPauseBanner != null) {
            oneKeyPauseBanner.setOnClickListener(v -> showOneKeySnapshotDialog());
        }
        refreshOneKeyPauseUi();

        //获得当前开启的无障碍服务列表
        settingValue = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (settingValue == null) settingValue = "";
        tmpSettingValue = settingValue;


        //初次使用触发


        if (sp.getBoolean("first", true)) {
            AlertDialog privacyDialog = new AlertDialog.Builder(this)
                    .setTitle("隐私政策")
                    .setMessage("本应用不会收集或记录您的任何信息，也不包含任何联网功能。继续使用则代表您同意上述隐私政策。")
                    .setPositiveButton("OK", null).create();
            privacyDialog.setOnDismissListener(d -> showPinHintOnce());
            privacyDialog.show();
            sp.edit().putBoolean("first", false).apply();
        } else if (!sp.getBoolean("pin_hint_shown", false)) {
            showPinHintOnce();
        }


        //如果设备一次都没打开过无障碍设置界面，则下面这个设置项值不存在，同时本APP是无法获取到无障碍设置列表的。所以要在这里加个判断，如果从来没开启过，则需要本APP来给这个设置项写入1来开启。

        new Thread(() -> {
            ShellUtil.reset();
            ShellUtil.getPermissionState();
            runOnUiThread(() -> updateToolbarMenu());
        }).start();

        if (Settings.Secure.getString(getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED) != null) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    updateAdapter(tmp);
                }
            });
            // 只要有任意一个加锁服务，启动一次保活服务即可，不需要为每个加锁服务重复启动
            if (!daemon.isEmpty()) {
                StartForeGroundDaemon();
            }

        } else {
            String pkg = getPackageName();
            String grantCmd = "pm grant " + pkg + " android.permission.WRITE_SECURE_SETTINGS; pm grant " + pkg + " android.permission.DUMP";
            String adbCmd = "adb shell \"" + grantCmd + "\"";
            new AlertDialog.Builder(this).setMessage("您的设备尚未启用无障碍服务功能。您可以选择在系统设置-无障碍-打开或关闭任意服务项来激活系统的无障碍服务功能，也可以授权本APP所需权限以解决。\n\n如需授权，请选以下方式之一：\n1.连接电脑USB调试后在电脑CMD执行以下命令：\n" + adbCmd + "\n\n2.root激活。\n\n3.Shizuku激活。")
                    .setTitle("需要授予权限")
                    .setNegativeButton("root激活", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialogInterface, int i) {
                            Process p;
                            try {
                                p = Runtime.getRuntime().exec("su");
                                DataOutputStream o = new DataOutputStream(p.getOutputStream());
                                o.writeBytes(grantCmd + "\nexit\n");
                                o.flush();
                                o.close();
                                p.waitFor();
                                if (p.exitValue() == 0) {
                                    Toast.makeText(MainActivity.this, "成功激活", Toast.LENGTH_SHORT).show();
                                    runOnUiThread(() -> checkAndShowCrashFixIntroDialog());
                                }
                            } catch (IOException | InterruptedException ignored) {
                                Toast.makeText(MainActivity.this, "激活失败", Toast.LENGTH_SHORT).show();
                            }
                        }
                    })
                    .setPositiveButton("复制命令", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialogInterface, int i) {
                            ((ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("c", adbCmd));
                            Toast.makeText(MainActivity.this, "命令已复制到剪切板", Toast.LENGTH_SHORT).show();
                        }
                    })
                    .setNeutralButton("Shizuku激活", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface dialogInterface, int i) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) check();
                        }
                    })
                    .create().show();
            try {
                Settings.Secure.putString(getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, "1");
            } catch (Exception ignored) {
            }
        }

        checkBatteryOptimization();

        // ── FAB 初始化 ──
        fabAdd = findViewById(R.id.fab_add);
        fabAdd.setOnClickListener(v -> showAddFavoritesDialog());

        favorites = sp.getString("favorites", "");

        // 恢复上次的 Tab 状态
        mIsFavoritesTab = sp.getBoolean("favorites_tab_active", false);
        switchToTab(mIsFavoritesTab);
    }

    private void Sort() {
        tmp = new ArrayList<>();
        boolean userOnly = sp.getBoolean("useronly", false);
        final String ownServiceId = new ComponentName(MainActivity.this, MyAccessibilityService.class).flattenToString();
        for (AccessibilityServiceInfo info : l) {
            if (userOnly && !isUserApp(info)) continue;
            tmp.add(info);
            // 预加载应用信息到缓存
            String sid = normalizeServiceId(info.getId());
            if (!mServiceCache.containsKey(sid)) {
                String[] parts = Pattern.compile("/").split(sid);
                if (parts.length >= 2) {
                    try {
                        CharSequence pkgLabel = pm.getApplicationLabel(pm.getApplicationInfo(parts[0], PackageManager.GET_META_DATA));
                        String packagelabel = pkgLabel != null ? pkgLabel.toString() : parts[0];
                        String svcLabel = pm.getServiceInfo(new ComponentName(parts[0], parts[1]), PackageManager.MATCH_DEFAULT_ONLY).loadLabel(pm).toString();
                        String desc = info.loadDescription(pm);
                        mServiceCache.put(sid, new ServiceCache(packagelabel, svcLabel, desc));
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        final String currentSetting = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);

        final ComponentName ownCn = ComponentName.unflattenFromString(ownServiceId);
        
        Collections.sort(tmp, new Comparator<AccessibilityServiceInfo>() {
            @Override
            public int compare(AccessibilityServiceInfo info1, AccessibilityServiceInfo info2) {
                String id1 = info1.getId();
                String id2 = info2.getId();
                
                boolean top1 = containsService(top, id1);
                boolean top2 = containsService(top, id2);
                if (top1 && !top2) return -1;
                if (!top1 && top2) return 1;

                if (!top1 && !top2) {
                    // 已启用或已锁定的服务归入"活跃"分组，保证冻结后锁定条目的位置不因状态变化而跳动
                    boolean enabled1 = isServiceEnabled(id1, currentSetting) || containsService(daemon, id1);
                    boolean enabled2 = isServiceEnabled(id2, currentSetting) || containsService(daemon, id2);
                    if (enabled1 && !enabled2) return -1;
                    if (!enabled1 && enabled2) return 1;
                }

                ComponentName cn1 = ComponentName.unflattenFromString(id1);
                ComponentName cn2 = ComponentName.unflattenFromString(id2);
                boolean own1 = ownCn != null && ownCn.equals(cn1);
                boolean own2 = ownCn != null && ownCn.equals(cn2);
                if (own1 && !own2) return -1;
                if (!own1 && own2) return 1;

                ServiceCache cache1 = mServiceCache.get(normalizeServiceId(id1));
                ServiceCache cache2 = mServiceCache.get(normalizeServiceId(id2));
                String label1 = cache1 != null && cache1.packageLabelPinyin != null ? cache1.packageLabelPinyin : "";
                String label2 = cache2 != null && cache2.packageLabelPinyin != null ? cache2.packageLabelPinyin : "";
                int compareName = label1.compareToIgnoreCase(label2);
                if (compareName == 0) {
                    String svc1 = cache1 != null && cache1.serviceLabelPinyin != null ? cache1.serviceLabelPinyin : "";
                    String svc2 = cache2 != null && cache2.serviceLabelPinyin != null ? cache2.serviceLabelPinyin : "";
                    compareName = svc1.compareToIgnoreCase(svc2);
                }
                
                return compareName;
            }
        });

        mFirstNormalItemIndex = 0;
        for (int i = 0; i < tmp.size(); i++) {
            String id = tmp.get(i).getId();
            if (containsService(top, id) || isServiceEnabled(id, currentSetting)
                    || containsService(daemon, id) || id.equals(ownServiceId)) {
                mFirstNormalItemIndex = i + 1;
            } else {
                break;
            }
        }
    }

    private boolean isUserApp(AccessibilityServiceInfo info) {
        try {
            String[] parts = Pattern.compile("/").split(info.getId());
            if (parts.length < 1) return true;
            ApplicationInfo appInfo = pm.getApplicationInfo(parts[0], 0);
            return (appInfo.flags & ApplicationInfo.FLAG_SYSTEM) == 0;
        } catch (PackageManager.NameNotFoundException e) {
            return true;
        }
    }

    private boolean isServiceEnabled(String serviceId, String settingValue) {
        if (settingValue == null) return false;
        ComponentName target = ComponentName.unflattenFromString(serviceId);
        if (target == null) return false;
        for (String entry : settingValue.split(":")) {
            if (entry.isEmpty()) continue;
            ComponentName entryCn = ComponentName.unflattenFromString(entry);
            if (target.equals(entryCn)) return true;
        }
        return false;
    }


    /**
     * 读取包三态：未安装 / 冻结禁用 / 正常。
     * 冻结（DISABLED_USER=3）与禁用（2/4）都视为不可运行；读取异常按正常处理，保持旧行为。
     */
    private int getPackageState(String pkg) {
        if (pkg == null || pkg.isEmpty()) return RepairPolicy.PKG_STATE_UNINSTALLED;
        try {
            pm.getApplicationInfo(pkg, 0);
        } catch (PackageManager.NameNotFoundException e) {
            return RepairPolicy.PKG_STATE_UNINSTALLED;
        } catch (Throwable t) {
            return RepairPolicy.PKG_STATE_ENABLED;
        }
        try {
            return RepairPolicy.classifyPackageState(pm.getApplicationEnabledSetting(pkg));
        } catch (Throwable t) {
            return RepairPolicy.PKG_STATE_ENABLED;
        }
    }

    /**
     * 把“锁定中但被系统冻结/禁用”的服务补进界面列表。
     *
     * <p>场景：冻结后服务会从 getInstalledAccessibilityServiceList() 消失，已锁定条目在
     * 管理器里不可见也无法解锁。这里为这类组件生成只读占位项，排序仍沿用原有 label/置顶规则，
     * 条目回到它本来应该在的位置；未安装或“包正常但服务缺失”的条目不伪造，避免产生幽灵项。
     */
    private void appendFrozenLockedServices(List<AccessibilityServiceInfo> list) {
        if (list == null || daemon == null || daemon.isEmpty()) return;
        Set<String> existing = new HashSet<>();
        for (AccessibilityServiceInfo info : list) {
            existing.add(normalizeServiceId(info.getId()));
        }
        for (String entry : daemon.split(":")) {
            if (entry.isEmpty()) continue;
            ComponentName cn = ComponentName.unflattenFromString(entry);
            if (cn == null) continue;
            final String id = cn.flattenToString();
            if (existing.contains(id)) continue;
            if (getPackageState(cn.getPackageName()) != RepairPolicy.PKG_STATE_DISABLED) continue;
            // 只用于展示与解锁；开关在绑定阶段会被禁用，避免对冻结服务发起无效写入
            list.add(new AccessibilityServiceInfo() {
                @Override
                public String getId() {
                    return id;
                }

                @Override
                public String loadDescription(PackageManager packageManager) {
                    return "应用已冻结，解冻后将自动恢复保活";
                }
            });
            existing.add(id);
        }
    }

    /** 重新拉取已安装无障碍服务并补入冻结锁定项；用于 onResume 感知解冻/冻结后的列表变化。 */
    private void reloadInstalledServices() {
        List<AccessibilityServiceInfo> fresh = ((AccessibilityManager) getSystemService(
                Context.ACCESSIBILITY_SERVICE)).getInstalledAccessibilityServiceList();
        l = new ArrayList<>(fresh == null ? Collections.<AccessibilityServiceInfo>emptyList() : fresh);
        appendFrozenLockedServices(l);
        top = sp.getString("top", "");
        Sort();
    }

    private boolean isServiceFrozen(String normalizedServiceId) {
        ComponentName cn = ComponentName.unflattenFromString(normalizedServiceId);
        return cn != null && getPackageState(cn.getPackageName()) == RepairPolicy.PKG_STATE_DISABLED;
    }

    private boolean containsService(String list, String serviceId) {
        if (list == null || list.isEmpty()) return false;
        ComponentName target = ComponentName.unflattenFromString(serviceId);
        if (target == null) return false;
        for (String entry : list.split(":")) {
            if (entry.isEmpty()) continue;
            ComponentName entryCn = ComponentName.unflattenFromString(entry);
            if (target.equals(entryCn)) return true;
        }
        return false;
    }

    private String removeServiceFromList(String list, ComponentName serviceComponent) {
        if (list == null || list.isEmpty() || serviceComponent == null) return "";
        String[] entries = list.split(":");
        StringBuilder newList = new StringBuilder();
        for (String entry : entries) {
            if (entry.isEmpty() || serviceComponent.equals(ComponentName.unflattenFromString(entry))) continue;
            if (newList.length() > 0) newList.append(":");
            newList.append(entry);
        }
        return newList.toString();
    }

    private String normalizeServiceId(String serviceId) {
        ComponentName cn = ComponentName.unflattenFromString(serviceId);
        return cn != null ? cn.flattenToString() : serviceId;
    }

    // ==================== 底栏 Tab & 收藏 ====================


    private void switchToTab(boolean isFavorites) {
        boolean tabChanged = (mIsFavoritesTab != isFavorites);
        mIsFavoritesTab = isFavorites;
        updateTitleView();
        
        boolean effectivelyFavorites = isFavorites;

        // 重置 FAB 状态
        if (effectivelyFavorites) {
            fabAdd.setVisibility(View.VISIBLE);
            fabAdd.animate().cancel();
            fabAdd.setTranslationY(0);
            fabAdd.setAlpha(1f);
            mFabHidden = false;
            listView.setClipToPadding(false);
            int paddingBottom = (int) (64 * getResources().getDisplayMetrics().density + 0.5f);
            listView.setPaddingRelative(listView.getPaddingStart(), listView.getPaddingTop(), listView.getPaddingEnd(), paddingBottom);
        } else {
            fabAdd.setVisibility(View.GONE);
            listView.setClipToPadding(true);
            listView.setPaddingRelative(listView.getPaddingStart(), listView.getPaddingTop(), listView.getPaddingEnd(), 0);
        }

        if (mIsSearching) {
            exitSearchMode();
        }

        if (effectivelyFavorites) {
            // 切换到收藏 Tab
            List<AccessibilityServiceInfo> source = (mFilteredList != null) ? mFilteredList : tmp;
            mFavoritesList = new ArrayList<>();
            for (AccessibilityServiceInfo info : source) {
                if (isServiceFavorite(normalizeServiceId(info.getId()))) {
                    mFavoritesList.add(info);
                }
            }
            
            if (mFavoritesList.isEmpty()) {
                mPinHint.setVisibility(View.GONE);
                ((TextView) findViewById(R.id.empty_view)).setText("还没有收藏的服务\n点击右下角 + 添加");
            } else {
                mPinHint.setText("长按可取消收藏");
                mPinHint.setVisibility(View.VISIBLE);
                ((TextView) findViewById(R.id.empty_view)).setText("未找到结果");
            }
            updateAdapter(mFavoritesList);
        } else {
            // 切换到全部 Tab
            ((TextView) findViewById(R.id.empty_view)).setText("未找到结果");
            List<AccessibilityServiceInfo> source = (mFilteredList != null) ? mFilteredList : tmp;
            mPinHint.setText("长按服务项可将其置顶");
            mPinHint.setVisibility(View.VISIBLE);
            updateAdapter(source);
        }

        if (tabChanged && listView != null) {
            listView.scrollToPosition(0);
        }
        
        if (sidebar != null) {
            if (effectivelyFavorites || mIsSearching || (tmp != null && tmp.size() < 10)) {
                sidebar.setVisibility(View.GONE);
            } else {
                sidebar.setVisibility(View.VISIBLE);
            }
        }
    }

    private void updateTitleView() {
        int textColor = night ? android.graphics.Color.WHITE : android.graphics.Color.BLACK;
        mTitleText.setText(mIsFavoritesTab ? "收藏" : "全部");
        mTitleText.setTextColor(textColor);
        android.graphics.drawable.Drawable icon = getResources().getDrawable(mIsFavoritesTab ? R.drawable.ic_star : R.drawable.ic_grid).mutate();
        icon.setColorFilter(textColor, android.graphics.PorterDuff.Mode.SRC_IN);
        mTitleText.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null);
        if (mArrowDown != null) {
            mArrowDown.setVisibility(android.view.View.VISIBLE);
            int arrowColor = android.graphics.Color.argb(
                    102, // 40% alpha to make it look lighter/weaker
                    android.graphics.Color.red(textColor),
                    android.graphics.Color.green(textColor),
                    android.graphics.Color.blue(textColor)
            );
            mArrowDown.setColorFilter(arrowColor, android.graphics.PorterDuff.Mode.SRC_IN);
        }
        
        
        if (mMenu != null) {
            for (int i = 0; i < mMenu.size(); i++) {
                android.view.MenuItem item = mMenu.getItem(i);
                item.setVisible(true);
            }
        }

        if (mTitleView != null) {
            mTitleView.setClickable(true);
            androidx.appcompat.widget.Toolbar.LayoutParams layoutParams = (androidx.appcompat.widget.Toolbar.LayoutParams) mTitleView.getLayoutParams();
            if (layoutParams != null) {
                layoutParams.width = androidx.appcompat.widget.Toolbar.LayoutParams.WRAP_CONTENT;
                mTitleView.setLayoutParams(layoutParams);
            }
        }
        if (mTitleText != null) {
            android.widget.LinearLayout.LayoutParams textParams = (android.widget.LinearLayout.LayoutParams) mTitleText.getLayoutParams();
            if (textParams != null) {
                textParams.width = android.widget.LinearLayout.LayoutParams.WRAP_CONTENT;
                textParams.weight = 0;
                mTitleText.setLayoutParams(textParams);
            }
        }
        
        toolbar.setNavigationIcon(null);
        toolbar.setNavigationOnClickListener(null);
    }

    private void setupToolbarTitle() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(android.view.Gravity.CENTER_VERTICAL);
        layout.setClickable(true);
        layout.setFocusable(true);
        int paddingLeft = (int) (12 * getResources().getDisplayMetrics().density + 0.5f);
        int paddingRight = (int) (8 * getResources().getDisplayMetrics().density + 0.5f);
        int paddingVertical = (int) (6 * getResources().getDisplayMetrics().density + 0.5f);
        layout.setPadding(paddingLeft, paddingVertical, paddingRight, paddingVertical);

        android.util.TypedValue typedValue = new android.util.TypedValue();
        getTheme().resolveAttribute(R.attr.colorPrimary, typedValue, true);
        int primaryColor = typedValue.data;
        int rippleColor = android.graphics.Color.argb(
                51, // 20% 透明度
                android.graphics.Color.red(primaryColor),
                android.graphics.Color.green(primaryColor),
                android.graphics.Color.blue(primaryColor)
        );

        android.graphics.drawable.GradientDrawable mask = new android.graphics.drawable.GradientDrawable();
        mask.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        mask.setCornerRadius(1000); // 胶囊形状
        mask.setColor(android.graphics.Color.WHITE);

        
        android.graphics.drawable.GradientDrawable baseBg = new android.graphics.drawable.GradientDrawable();
        baseBg.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        baseBg.setCornerRadius(1000);
        baseBg.setColor(android.graphics.Color.TRANSPARENT);

        android.graphics.drawable.RippleDrawable bg = new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(rippleColor),
                baseBg,
                mask
        );
        layout.setBackground(bg);

        mTitleText = new TextView(this);
        mTitleText.setTextSize(18);
        mTitleText.setGravity(android.view.Gravity.CENTER_VERTICAL);
        mTitleText.setIncludeFontPadding(false);
        mTitleText.setCompoundDrawablePadding((int) (3 * getResources().getDisplayMetrics().density + 0.5f));
        mTitleText.setPaddingRelative(0, 0, (int) (3 * getResources().getDisplayMetrics().density + 0.5f), 0);

        mArrowDown = new ImageView(this);
        int arrowSize = (int) (16 * getResources().getDisplayMetrics().density + 0.5f);
        mArrowDown.setLayoutParams(new android.widget.LinearLayout.LayoutParams(arrowSize, arrowSize));
        mArrowDown.setImageResource(R.drawable.ic_unfold_more);
        mArrowDown.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int arrowMargin = 0; // Moved icon to the left as requested
        ((android.widget.LinearLayout.LayoutParams) mArrowDown.getLayoutParams()).setMarginStart(arrowMargin);
        
        updateTitleView();
        layout.addView(mTitleText);
        layout.addView(mArrowDown);

        layout.setOnClickListener(v -> {
            switchToTab(!mIsFavoritesTab);
        });

        toolbar.addView(layout, new Toolbar.LayoutParams(
                Toolbar.LayoutParams.WRAP_CONTENT,
                Toolbar.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.START
        ));

        mTitleView = layout;
    }



    private boolean isServiceFavorite(String serviceId) {
        return containsService(favorites, serviceId);
    }

    private void saveFavorites() {
        sp.edit().putString("favorites", favorites).apply();
    }

    private void addToFavorites(String serviceId) {
        if (!isServiceFavorite(serviceId)) {
            favorites = serviceId + ":" + favorites;
            saveFavorites();
        }
    }

    private void removeFromFavorites(String serviceId) {
        String[] entries = favorites.split(":");
        StringBuilder sb = new StringBuilder();
        ComponentName target = ComponentName.unflattenFromString(serviceId);
        for (String entry : entries) {
            if (entry.isEmpty()) continue;
            ComponentName cn = ComponentName.unflattenFromString(entry);
            if (target != null && target.equals(cn)) continue;
            if (sb.length() > 0) sb.append(":");
            sb.append(entry);
        }
        favorites = sb.toString();
        saveFavorites();
    }

    class FavItem {
        String serviceId;
        String label;
        boolean isChecked;
        FavItem(String id, String l, boolean c) { serviceId = id; label = l; isChecked = c; }
    }

    private void showAddFavoritesDialog() {
        if (tmp == null || tmp.isEmpty()) return;

        List<FavItem> allItems = new ArrayList<>();
        for (int i = 0; i < tmp.size(); i++) {
            AccessibilityServiceInfo info = tmp.get(i);
            String rawName = normalizeServiceId(info.getId());
            String[] parts = rawName.split("/");
            String label;
            try {
                String packageName = parts[0];
                String serviceName = parts.length > 1 ? parts[1] : "";
                String appLabel = String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)));
                if (!serviceName.isEmpty()) {
                    android.content.pm.ServiceInfo si = pm.getServiceInfo(
                            new ComponentName(packageName, serviceName),
                            PackageManager.MATCH_DEFAULT_ONLY);
                    String svcLabel = si.loadLabel(pm).toString();
                    label = appLabel.equals(svcLabel) ? appLabel : appLabel + "/" + svcLabel;
                } else {
                    label = appLabel;
                }
            } catch (Exception e) {
                label = parts.length > 1 ? parts[1] : parts[0];
            }
            allItems.add(new FavItem(rawName, label, isServiceFavorite(rawName)));
        }

        View dialogView = getLayoutInflater().inflate(R.layout.dialog_add_favorites, null);
        android.widget.EditText editSearch = dialogView.findViewById(R.id.edit_search);
        ListView listFavorites = dialogView.findViewById(R.id.list_favorites);

        class FavAdapter extends BaseAdapter {
            List<FavItem> displayedItems = new ArrayList<>(allItems);

            @Override public int getCount() { return displayedItems.size(); }
            @Override public FavItem getItem(int position) { return displayedItems.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                if (convertView == null) {
                    convertView = getLayoutInflater().inflate(android.R.layout.simple_list_item_multiple_choice, parent, false);
                }
                android.widget.CheckedTextView ctv = (android.widget.CheckedTextView) convertView;
                FavItem item = getItem(position);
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
                List<FavItem> filtered = new ArrayList<>();
                for (FavItem item : allItems) {
                    if (item.label.toLowerCase().contains(filterString)) {
                        filtered.add(item);
                    }
                }
                displayedItems = filtered;
                notifyDataSetChanged();
            }
        }

        FavAdapter adapter = new FavAdapter();
        listFavorites.setAdapter(adapter);

        editSearch.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                adapter.filter(s.toString());
            }
        });

        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("添加收藏")
                .setView(dialogView)
                .setPositiveButton("确定", (dialog, which) -> {
                    StringBuilder sb = new StringBuilder();
                    for (FavItem item : allItems) {
                        if (item.isChecked) {
                            if (sb.length() > 0) sb.append(":");
                            sb.append(item.serviceId);
                        }
                    }
                    favorites = sb.toString();
                    saveFavorites();

                    if (mIsFavoritesTab) {
                        switchToTab(true);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }


    //返回键退出APP，用于适配安卓12和高于12的系统上返回键默认仅把APP放后台的问题。
    @Override
    public void onBackPressed() {
        if (mIsSearching) {
            exitSearchMode();
            return;
        }
        finish();
        super.onBackPressed();
    }

    @Override
    protected void onPause() {
        super.onPause();
        sIsForeground = false;
        // 保存当前 Tab 状态
        sp.edit().putBoolean("favorites_tab_active", mIsFavoritesTab).apply();
    }

    static int resolveItemViewType(int position, int listSize, boolean hasFooter, boolean compactMode) {
        if (position == listSize && hasFooter) {
            return TYPE_FOOTER;
        }
        return compactMode ? TYPE_ITEM_COMPACT : TYPE_ITEM;
    }

    static int resolveLockVisibility(boolean isServiceEnabled, boolean compactMode) {
        return isServiceEnabled ? View.VISIBLE : View.INVISIBLE;
    }

    private boolean isCompactListMode() {
        return mIsCompactList;
    }

    private boolean refreshCompactListModeIfNeeded() {
        if (sp == null) {
            return false;
        }
        boolean currentCompact = sp.getBoolean(KEY_COMPACT_LIST, false);
        if (currentCompact != mIsCompactList) {
            mIsCompactList = currentCompact;
            if (listView != null && mAdapter != null) {
                listView.setAdapter(mAdapter);
            }
            return true;
        }
        return false;
    }

    @Override
    protected void onResume() {
        super.onResume();
        sIsForeground = true;
        
        settingValue = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (settingValue == null) settingValue = "";
        daemon = sp.getString("daemon", "");
        boolean compactChanged = refreshCompactListModeIfNeeded();
        if (!mIsSearching && mAdapter != null) {
            // 冻结/解冻会改变 getInstalledAccessibilityServiceList() 的内容：
            // 回到前台时重建列表，冻结锁定项出现并置灰，解冻后恢复为真实条目
            reloadInstalledServices();
            if (mIsFavoritesTab) {
                List<AccessibilityServiceInfo> favList = new ArrayList<>();
                for (AccessibilityServiceInfo info : tmp) {
                    if (isServiceFavorite(normalizeServiceId(info.getId()))) favList.add(info);
                }
                mFavoritesList = favList;
                updateAdapter(favList);
            } else {
                updateAdapter(tmp);
            }
        } else if (!compactChanged && mAdapter != null) {
            mAdapter.notifyDataSetChanged();
        }
        
        String savedTheme = getSharedPreferences("Main", Context.MODE_PRIVATE).getString(ThemeUtils.PREF_THEME, ThemeUtils.THEME_BLUE);
        if (mCurrentTheme != null && !mCurrentTheme.equals(savedTheme)) {
            recreate();
            return;
        }
        
        checkBatteryOptimization();
        if (mPendingNotifyListenerRequest) {
            mPendingNotifyListenerRequest = false;
            if (NotificationMonitorService.isNotificationListenerEnabled(this)) {
                Toast.makeText(this, "已获取通知使用权，通知监听已恢复", Toast.LENGTH_SHORT).show();
            }
        }
        updateToolbarMenu();
        QuickToggleTileService.requestSync(this);
        ModuleConfig.requestModuleHeartbeat(this);
        checkLsposedInactiveAfterPing();
        syncModuleLogsIfNeeded();
        syncModuleServicesIfNeeded();
        checkAndShowCrashFixIntroDialog();
        if (sp.getBoolean("auto_update", true)) {
            long now = System.currentTimeMillis();
            if (now - mLastAutoUpdateCheckTime < 10_000) {
                return; // 10秒内防重复
            }
            mLastAutoUpdateCheckTime = now;
            long lastCheckTime = sp.getLong("last_update_check_time", 0);
            long currentTime = System.currentTimeMillis();
            long minutesSinceLastCheck = (currentTime - lastCheckTime) / 1000 / 60;
            if (currentTime - lastCheckTime > 24 * 60 * 60 * 1000) {
                LogUtil.log(this, "[自动更新] 距上次检测超过24小时，开始检测更新");
                UpdateChecker.checkForUpdate(MainActivity.this, new UpdateChecker.UpdateListener() {
                    @Override
                    public void onUpdateAvailable(String versionName, String downloadUrl, String releaseNotes) {
                        String skippedVersion = sp.getString("skipped_update_version", "");
                        if (!versionName.equals(skippedVersion)) {
                            LogUtil.log(MainActivity.this, "[自动更新] 发现新版本: " + versionName);
                            showUpdateDialog(versionName, downloadUrl, releaseNotes);
                        } else {
                            LogUtil.log(MainActivity.this, "[自动更新] 发现新版本 " + versionName + " 但已被跳过，不显示弹窗");
                        }
                    }

                    @Override
                    public void onNoUpdate() {
                        LogUtil.log(MainActivity.this, "[自动更新] 当前已是最新版本");
                    }

                    @Override
                    public void onError(String errorMessage) {
                        LogUtil.log(MainActivity.this, "[自动更新] 检测失败: " + errorMessage);
                    }
                });
                sp.edit().putLong("last_update_check_time", currentTime).apply();
                LogUtil.log(this, "[自动更新] 已更新上次检测时间戳=" + currentTime);
            } else {
                // 距上次检测不足24小时，跳过本次检测（不输出日志）
            }
        }
        // ── 检查解锁检测重复触发提示 ──
        if (sp.getBoolean("unlock_duplicate_detected", false)
                && !sp.getBoolean("unlock_duplicate_dialog_dismissed", false)) {
            sp.edit().putBoolean("unlock_duplicate_detected", false).apply();
            showUnlockDuplicateDialog();
        }
    }

    /**
     * 若当前处于 LSPosed 模式，但重启后模块未激活（先等 ping 唤醒复核 600ms），
     * 主动弹窗提示用户切换回普通模式，避免无感知完全失去保活能力。
     */
    private void checkLsposedInactiveAfterPing() {
        if (!sp.getBoolean("lsposed_mode", false)) {
            mLsposedInactiveWarned = false;
            return;
        }
        if (ModuleConfig.isModuleLoaded(this)) {
            mLsposedInactiveWarned = false;
            return;
        }
        if (mLsposedInactiveWarned || listView == null) {
            return;
        }
        listView.postDelayed(() -> {
            if (isFinishing() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed())) {
                return;
            }
            if (!sp.getBoolean("lsposed_mode", false) || ModuleConfig.isModuleLoaded(this) || mLsposedInactiveWarned) {
                return;
            }
            mLsposedInactiveWarned = true;
            LogUtil.log(this, "[异常] 检测到已开启 LSPosed 模式但模块未激活，提示用户切换或重新激活");
            ModuleConfig.showLsposedInactiveFallbackDialog(this, () -> chooseNormalMode(this::StartForeGroundDaemon));
        }, 600L);
    }

    private void checkBatteryOptimization() {
        if (sp.getBoolean("battery_warning_dismissed", false)) {
            batteryWarning.setVisibility(View.GONE);
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PowerManager powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (powerManager != null && powerManager.isIgnoringBatteryOptimizations(getPackageName())) {
                batteryWarning.setVisibility(View.GONE);
            } else {
                batteryWarning.setVisibility(View.VISIBLE);
            }
        } else {
            batteryWarning.setVisibility(View.GONE);
        }
    }

    private void openBatteryOptimizationSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                intent.setData(Uri.parse("package:" + getPackageName()));
                startActivity(intent);
                return;
            } catch (Exception ignored) {
            }
        }
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        intent.setData(Uri.parse("package:" + getPackageName()));
        startActivity(intent);
    }

    private final Shizuku.OnRequestPermissionResultListener RL = (requestCode, grantResult) -> {
        LogUtil.log(MainActivity.this, "[权限] Shizuku回调, grantResult=" + grantResult
                + (grantResult == PackageManager.PERMISSION_GRANTED ? "(授权成功)" : "(拒绝)")
                + ", " + ShellUtil.shizukuDiag()
                + ", pendingCrashFix=" + mPendingCrashFixRequest + ", pendingFixMode=" + mPendingFixModeRequest);
        ShellUtil.logShizukuState(MainActivity.this, "授权回调");
        ShellUtil.reset();
        if (requestCode == REQ_CODE_APP_DISABLE_SHIZUKU) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                LogUtil.log(MainActivity.this, "[按应用关闭] 首页一键授权 Shizuku 成功，恢复前台监测");
                daemonService.notifyShizukuReconnected(MainActivity.this);
                runOnUiThread(() -> {
                    updateToolbarMenu();
                    Toast.makeText(MainActivity.this, "Shizuku 已授权，按应用关闭已恢复运行", Toast.LENGTH_SHORT).show();
                });
            } else {
                LogUtil.log(MainActivity.this, "[按应用关闭] 首页 Shizuku 授权被拒绝");
                runOnUiThread(() -> {
                    updateToolbarMenu();
                    Toast.makeText(MainActivity.this, "未授予 Shizuku 权限，按应用关闭仍处于暂停状态", Toast.LENGTH_SHORT).show();
                });
            }
            return;
        }
        if (mPendingCrashFixRequest) {
            mPendingCrashFixRequest = false;
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                LogUtil.log(MainActivity.this, "[权限] 用户已授权(grantResult=GRANTED)，通过 Shizuku 授予权限");
                // 先通过 check() 使用 Shizuku 授予 WRITE_SECURE_SETTINGS + DUMP，
                // 授予成功后才启用崩溃修复（check() 内部异步执行，失败时只提示不启用）
                check(() -> enableCrashFix(false));
            } else {
                LogUtil.log(MainActivity.this, "[权限] 用户拒绝授权(grantResult=" + grantResult + ")");
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "获取Shizuku权限失败", Toast.LENGTH_SHORT).show());
            }
        } else if (mPendingFixModeRequest) {
            mPendingFixModeRequest = false;
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                LogUtil.log(MainActivity.this, "[权限] Shizuku 已授权，启用强杀模式");
                ShellUtil.reset();
                updateToolbarMenu();
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "已获取Shizuku权限，强杀模式已开启", Toast.LENGTH_SHORT).show());
            } else {
                LogUtil.log(MainActivity.this, "[权限] Shizuku 授权被拒绝");
                runOnUiThread(() -> Toast.makeText(MainActivity.this, "获取Shizuku权限失败，强杀模式未开启", Toast.LENGTH_SHORT).show());
            }
        } else if (grantResult == PackageManager.PERMISSION_GRANTED) {
            // 权限被授予时执行 check() 尝试授予 WRITE_SECURE_SETTINGS
            // 注意：拒绝时不能调用 check()，否则 check() 内部会重新 requestPermission 导致无限循环
            check();
        } else {
            LogUtil.log(MainActivity.this, "[权限] 用户拒绝授权(grantResult=" + grantResult + ")");
            runOnUiThread(() -> Toast.makeText(MainActivity.this, "获取Shizuku权限失败", Toast.LENGTH_SHORT).show());
        }
    };

    //检查Shizuku权限，申请Shizuku权限的函数
    private void check() {
        check(null);
    }

    /**
     * 检查 Shizuku 权限，并通过 Shizuku 授予 WRITE_SECURE_SETTINGS + DUMP。
     *
     * @param onReady 权限真正就绪后在主线程执行的回调（用于启用崩溃修复等），失败时不会执行
     */
    private void check(Runnable onReady) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        if (checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission("android.permission.DUMP") == PackageManager.PERMISSION_GRANTED) {
            if (onReady != null) runOnUiThread(onReady);
            return;
        }
        String grantBoth = "pm grant " + getPackageName() + " android.permission.WRITE_SECURE_SETTINGS; pm grant " + getPackageName() + " android.permission.DUMP";
        boolean b = true, c = false;
        try {
            // checkSelfPermission() 命中 Shizuku 进程内缓存时不访问 binder，binder 断开后仍可能返回"已授权"，
            // 因此先用 pingBinder() 兜底，避免后续 newProcess 被服务端拒绝
            if (!Shizuku.pingBinder()) {
                b = false;
                Toast.makeText(this, "shizuku未运行", Toast.LENGTH_SHORT).show();
            } else if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                ShellUtil.logShizukuState(MainActivity.this, "申请授权(check自动检测)");
                Shizuku.requestPermission(0);
            } else {
                c = true;
            }
        } catch (Exception e) {
            if (checkSelfPermission("moe.shizuku.manager.permission.API_V23") == PackageManager.PERMISSION_GRANTED)
                c = true;
            if (e.getClass() == IllegalStateException.class) {
                b = false;
                Toast.makeText(this, "shizuku未运行", Toast.LENGTH_SHORT).show();
            }

        }
        if (!b || !c) return;

        // 授权命令放到工作线程：服务端拒绝时 newProcess 抛 SecurityException（RuntimeException，
        // 原先的 IOException|InterruptedException 捕获不到，会直接崩溃），且 waitFor() 不能阻塞主线程
        new Thread(() -> {
            boolean success = false;
            int code = -1;
            String error = "";
            try {
                Process p = Shizuku.newProcess(new String[]{"sh"}, null, null);
                OutputStream out = p.getOutputStream();
                out.write((grantBoth + "\nexit\n").getBytes());
                out.flush();
                out.close();
                // pm grant 的报错在 stderr，必须记下来才能判断"激活失败"的真实原因
                error = ShellUtil.readProcessError(p);
                p.waitFor();
                code = p.exitValue();
                success = code == 0;
            } catch (Throwable t) {
                LogUtil.log(MainActivity.this, "[权限] 激活异常: " + t);
            }
            final boolean ok = success;
            final int exitCode = code;
            final String stderr = error;
            runOnUiThread(() -> {
                if (ok) {
                    LogUtil.log(MainActivity.this, "[权限] Shizuku 激活成功，已授予 WRITE_SECURE_SETTINGS + DUMP");
                    Toast.makeText(MainActivity.this, "成功激活", Toast.LENGTH_SHORT).show();
                    if (onReady != null) onReady.run();
                    checkAndShowCrashFixIntroDialog();
                } else {
                    LogUtil.log(MainActivity.this, "[权限] Shizuku 激活失败, exitCode=" + exitCode
                            + ", stderr=" + (stderr.isEmpty() ? "无" : stderr)
                            + ", " + ShellUtil.shizukuDiag());
                    ShellUtil.logShizukuState(MainActivity.this, "激活结果(失败)");
                    Toast.makeText(MainActivity.this, "激活失败", Toast.LENGTH_SHORT).show();
                }
            });
        }).start();
    }

    private void requestCrashFixPermission() {
        LogUtil.log(this, "[权限] 请求权限（来自崩溃修复开关）");
        ShellUtil.reset();
        if (ShellUtil.hasAnyPermission()) {
            LogUtil.log(this, "[权限] 已拥有权限，直接启用崩溃修复");
            enableCrashFix();
            return;
        }

        if (ShellUtil.isShizukuRunning()) {
            LogUtil.log(this, "[权限] Shizuku运行中，显示权限不足对话框");
            showNoPermissionDialog(true);
        } else {
            LogUtil.log(this, "[权限] Shizuku未运行，显示权限不足对话框");
            showNoPermissionDialog(true);
        }
    }

    /** 引导开启崩溃检测的提示弹窗（遵循首次引导、尊重用户意图原则） */
    private void checkAndShowCrashFixIntroDialog() {
        if (isFinishing() || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && isDestroyed())) return;
        if (sp.getBoolean("crashfix_intro_shown", false)) return;
        // 如果 SharedPreferences 中已存在 crashfix 的配置记录（覆盖安装或已手动配置过），直接标记已展示并退出
        if (sp.contains("crashfix")) {
            sp.edit().putBoolean("crashfix_intro_shown", true).apply();
            return;
        }
        if (!ShellUtil.hasDumpPermission(this)) return;

        sp.edit().putBoolean("crashfix_intro_shown", true).apply();

        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("建议开启崩溃检测")
                .setMessage("如果是因为无障碍已开启却无法使用的问题而下载管理器，建议开启崩溃检测，以在检测到无障碍服务运行异常时能够自动重启服务。")
                .setPositiveButton("开启并配置", (dialog, which) -> {
                    enableCrashFix(true);
                    Intent intent = new Intent(MainActivity.this, SettingsActivity.class);
                    intent.putExtra("scroll_to_crash_fix", true);
                    startActivityForResult(intent, REQUEST_SETTINGS);
                    overridePendingTransition(R.anim.slide_in_right, R.anim.slide_out_left);
                })
                .setNegativeButton("暂不开启", null)
                .show();
    }

    private void enableCrashFix() {
        enableCrashFix(true);
    }

    private void enableCrashFix(boolean showToast) {
        LogUtil.log(this, "[权限] 启用崩溃修复");
        sp.edit().putBoolean("crashfix", true).putBoolean("crashfix_auto_disabled", false).apply();
        updateToolbarMenu();
        boolean hasDump = ShellUtil.hasDumpPermission(this);
        int state = ShellUtil.getPermissionState();
        StringBuilder permInfo = new StringBuilder();
        if (hasDump) permInfo.append("DUMP");
        if (hasDump && state != ShellUtil.PERM_NONE) permInfo.append("+");
        if (state == ShellUtil.PERM_ROOT) permInfo.append("Root");
        else if (state == ShellUtil.PERM_SHIZUKU) permInfo.append("Shizuku");
        LogUtil.log(this, "[权限] 当前权限: " + permInfo.toString());
        if (showToast) {
            Toast.makeText(this, "已获取" + permInfo.toString() + "权限，崩溃检测已开启", Toast.LENGTH_SHORT).show();
        }
        if (!daemon.isEmpty()) {
            StartForeGroundDaemon();
        }
    }

    /** 显示 DUMP 权限不足的对话框（与设置页打开崩溃检测总开关时一致） */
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
        String msg = "崩溃检测需要 DUMP 权限。\n在下面三个方法中任选一个即可：\n\n"
                + "1. 连接电脑USB调试后在电脑CMD执行以下命令：\n"
                + "adb shell " + cmd + "\n\n"
                + "2. Root 激活。\n\n"
                + "3. Shizuku 激活。";
        ((TextView) dv.findViewById(R.id.perm_msg)).setText(msg);

        // 复制命令按钮
        ((TextView) dv.findViewById(R.id.perm_btn_positive)).setText("复制命令");
        dv.findViewById(R.id.perm_btn_positive).setOnClickListener(v -> {
            ((ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE))
                    .setPrimaryClip(ClipData.newPlainText("c", "adb shell " + cmd));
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
                    DataOutputStream o = new DataOutputStream(p.getOutputStream());
                    o.writeBytes(cmd + "\nexit\n");
                    o.flush();
                    o.close();
                    p.waitFor();
                    runOnUiThread(() -> {
                        if (p.exitValue() == 0) {
                            Toast.makeText(this, "成功激活", Toast.LENGTH_SHORT).show();
                            ShellUtil.reset();
                            updateToolbarMenu();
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
                ShellUtil.logShizukuState(MainActivity.this, "申请授权(崩溃修复-DUMP激活)");
                Shizuku.requestPermission(0);
            } catch (Exception e) {
                mPendingCrashFixRequest = false;
                Toast.makeText(this, "Shizuku权限申请失败", Toast.LENGTH_SHORT).show();
            }
        });

        // 取消按钮 - 点击取消不会关闭崩溃修复（仅查看状态）
        dv.findViewById(R.id.perm_btn_neutral).setOnClickListener(v -> {
            LogUtil.log(this, "[权限] 对话框取消");
            permDialog.dismiss();
        });

        permDialog.show();
    }

    /** 显示强杀功能需要 Root/Shizuku 权限的对话框 */
    private void showFixModePermissionDialog() {
        boolean shizukuRunning = ShellUtil.isShizukuRunning();
        LogUtil.log(this, "[权限] 显示强杀权限不足对话框 shizukuRunning=" + shizukuRunning);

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

        // 隐藏取消按钮（第二行）
        dv.findViewById(R.id.perm_btn_neutral).setVisibility(View.GONE);

        if (shizukuRunning) {
            // 第一行：取消 + 申请Shizuku权限
            dv.findViewById(R.id.perm_btn_root).setVisibility(View.VISIBLE);
            ((TextView) dv.findViewById(R.id.perm_btn_root)).setText("取消");
            dv.findViewById(R.id.perm_btn_root).setOnClickListener(v -> permDialog.dismiss());

            dv.findViewById(R.id.perm_btn_shizuku).setVisibility(View.GONE);
            ((TextView) dv.findViewById(R.id.perm_btn_positive)).setText("申请Shizuku权限");
            dv.findViewById(R.id.perm_btn_positive).setOnClickListener(v -> {
                LogUtil.log(MainActivity.this, "[权限] 对话框中点击申请Shizuku权限（强杀模式）");
                mPendingFixModeRequest = true;
                try {
                    ShellUtil.logShizukuState(MainActivity.this, "申请授权(强杀模式)");
                    Shizuku.requestPermission(0);
                } catch (Exception e) {
                    LogUtil.log(MainActivity.this, "[权限] 对话框申请异常: " + e.getClass().getSimpleName());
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

    /** 显示监听通知检测需要通知使用权的对话框 */
    private void showNotificationListenerPermissionDialog() {
        LogUtil.log(this, "[权限] 显示通知使用权不足对话框");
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

        ((TextView) dv.findViewById(R.id.perm_title)).setText("通知使用权失效");
        ((TextView) dv.findViewById(R.id.perm_msg)).setText(
                "监听通知检测需要授予无障碍管理器「通知使用权」权限。\n\n"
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

    private void showNoPermissionDialog(boolean closeCrashFixOnCancel) {
        boolean shizukuRunning = ShellUtil.isShizukuRunning();
        boolean hasDump = ShellUtil.hasDumpPermission(this);
        LogUtil.log(this, "[权限] 显示权限不足对话框 shizukuRunning=" + shizukuRunning + " hasDump=" + hasDump + " closeCrashFixOnCancel=" + closeCrashFixOnCancel);
        StringBuilder message = new StringBuilder();
        if (!hasDump) {
            message.append("崩溃检测需要 DUMP 权限。\n请通过 ADB 授予：adb shell pm grant " + getPackageName() + " android.permission.DUMP\n\n");
        }
        if (!ShellUtil.hasAnyPermission()) {
            message.append("崩溃修复（force-stop）需要 Root 或 Shizuku 权限。\n");
            if (shizukuRunning) {
                message.append("已检测到Shizuku正在运行，请授权本应用使用Shizuku。");
            } else {
                message.append("当前未检测到任何权限。\n请安装Shizuku并授权，或获取root权限后重试。");
            }
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("权限不足")
                .setMessage(message.toString());

        if (shizukuRunning) {
            builder.setPositiveButton("申请Shizuku权限", (dialog, which) -> {
                LogUtil.log(MainActivity.this, "[权限] 对话框中点击申请Shizuku权限");
                mPendingCrashFixRequest = true;
                try {
                    ShellUtil.logShizukuState(MainActivity.this, "申请授权(崩溃修复)");
                    Shizuku.requestPermission(0);
                } catch (Exception e) {
                    LogUtil.log(MainActivity.this, "[权限] 对话框申请异常: " + e.getClass().getSimpleName());
                    mPendingCrashFixRequest = false;
                    Toast.makeText(this, "Shizuku权限申请失败", Toast.LENGTH_SHORT).show();
                }
            });
            builder.setNeutralButton("取消", (dialog, which) -> {
                if (closeCrashFixOnCancel) {
                    sp.edit().putBoolean("crashfix", false).putBoolean("crashfix_auto_disabled", false).apply();
                    LogUtil.log(MainActivity.this, "[权限] 对话框取消，崩溃修复已关闭");
                    Toast.makeText(MainActivity.this, "崩溃修复已关闭", Toast.LENGTH_SHORT).show();
                    updateToolbarMenu();
                } else {
                    LogUtil.log(MainActivity.this, "[权限] 对话框取消");
                }
            });
        } else {
            builder.setPositiveButton("确定", null);
        }

        AlertDialog dialog = builder.create();
        dialog.show();
        if (shizukuRunning) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTransformationMethod(null);
        }
        updateToolbarMenu();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            if (mIconCache != null) mIconCache.evictAll();
        }
    }

    //一些收尾工作，取消注册监听器什么的
    @Override
    protected void onDestroy() {
        if (listenerAdded) Shizuku.removeRequestPermissionResultListener(RL);

        getContentResolver().unregisterContentObserver(mContentOb);
        for (Runnable r : mPendingServiceTimeoutRunnables.values()) {
            if (listView != null) {
                listView.removeCallbacks(r);
            }
        }
        mPendingServiceTimeoutRunnables.clear();
        mPendingTargetStates.clear();
        if (mIconCache != null) mIconCache.evictAll();
        if (mServiceCache != null) mServiceCache.clear();
        super.onDestroy();
    }

    private void updateToolbarMenu() {
        Menu menu = toolbar.getMenu();
        if (menu == null) return;
        int menuColor = night ? Color.WHITE : Color.BLACK;



        // 权限显示按钮 - 每次更新菜单时重新检测权限状态，防止 Shizuku 停止后仍显示旧状态
        MenuItem permItem = menu.findItem(R.id.perm_status);
        if (permItem != null) {
            ShellUtil.reset();
            boolean lsposedMode = sp.getBoolean("lsposed_mode", false);
            boolean crashFixEnabled = sp.getBoolean("crashfix", false);
            boolean fixModeEnabled = sp.getBoolean("fixmode", false);
            boolean notifyCrashEnabled = sp.getBoolean(NotificationMonitorService.KEY_NOTIFY_CRASH_CHECK, false);
            boolean hasDump = ShellUtil.hasDumpPermission(this);
            String text;
            int color = menuColor;
            if (!lsposedMode && crashFixEnabled && !hasDump) {
                // 崩溃检测仅依赖 DUMP 权限，没有 DUMP 就显示失效
                text = "崩溃检测失效ⓘ";
                color = Color.rgb(0xFF, 0x00, 0x00);
            } else if (!lsposedMode && crashFixEnabled && fixModeEnabled && !ShellUtil.hasAnyPermission()) {
                // 普通模式下强杀功能需要 Root/Shizuku 权限（LSPosed 模式由 system_server 直接强杀，无需权限）
                text = "强杀功能失效ⓘ";
                color = Color.rgb(0xFF, 0x00, 0x00);
            } else if (NotificationMonitorService.isNotifyMonitorWarningNeeded(
                    lsposedMode, crashFixEnabled, notifyCrashEnabled,
                    NotificationMonitorService.isNotificationListenerEnabled(this))) {
                // 监听通知检测需要通知使用权
                text = "通知监听失效ⓘ";
                color = Color.rgb(0xFF, 0x00, 0x00);
            } else if (getAppDisableShizukuAlert() != AppDisablePolicy.ShizukuAlertType.NONE) {
                // 普通模式已开启按应用关闭但 Shizuku/写权限不可用：保留用户开关意图并醒目提醒修复
                text = "按应用关闭失效ⓘ";
                color = Color.rgb(0xFF, 0x00, 0x00);
            } else {
                text = null;
            }
            if (text != null) {
                SpannableStringBuilder ssb = new SpannableStringBuilder(text);
                ssb.setSpan(new ForegroundColorSpan(color),
                        0, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                permItem.setTitle(ssb);
                permItem.setVisible(true);
            } else {
                permItem.setVisible(false);
            }
        }
        refreshOneKeyPauseUi();
    }

    private AppDisablePolicy.ShizukuAlertType getAppDisableShizukuAlert() {
        if (sp == null) {
            return AppDisablePolicy.ShizukuAlertType.NONE;
        }
        boolean lsposedMode = sp.getBoolean("lsposed_mode", false);
        boolean enabled = AppDisableRuleStore.isEnabled(sp);
        int ruleCount = (!lsposedMode && enabled) ? AppDisableRuleStore.loadRules(sp).size() : 0;
        return AppDisablePolicy.resolveShizukuAlert(
                lsposedMode,
                enabled,
                ruleCount,
                TaskStackMonitor.isApiSupported(),
                TaskStackMonitor.isShizukuInstalled(this),
                TaskStackMonitor.isShizukuRunning(),
                TaskStackMonitor.isShizukuReady(),
                ShellUtil.hasWriteSecurePermission(this));
    }

    /** 首页顶栏「按应用关闭失效ⓘ」点击后的分场景一键修复弹窗（不自动清掉用户开关）。 */
    private void showAppDisableShizukuFixDialog(AppDisablePolicy.ShizukuAlertType alert) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder builder =
                new com.google.android.material.dialog.MaterialAlertDialogBuilder(this);

        Runnable disableFeatureAction = () -> {
            AppDisableRuleStore.setEnabled(sp, false);
            if (!AppDisableRuleStore.shouldDaemonStayAlive(sp)
                    && AppDisableRuleStore.loadPausedSnapshot(sp) == null) {
                stopService(new Intent(MainActivity.this, daemonService.class));
            } else if (ShellUtil.hasWriteSecurePermission(MainActivity.this)) {
                Intent intent = new Intent(MainActivity.this, daemonService.class);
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
            updateToolbarMenu();
            Toast.makeText(MainActivity.this, "已关闭按应用关闭功能", Toast.LENGTH_SHORT).show();
        };

        switch (alert) {
            case UNSUPPORTED_API:
                builder.setTitle("按应用关闭不受支持")
                        .setMessage("Shizuku 前台应用监测需要 Android 10 及以上系统，当前设备无法运行此功能。")
                        .setPositiveButton("关闭此功能", (d, w) -> disableFeatureAction.run())
                        .setNegativeButton("取消", null);
                break;
            case NOT_INSTALLED:
                builder.setTitle("按应用关闭已暂停")
                        .setMessage("当前设备未安装 Shizuku。本功能已脱离管理器自身无障碍，必须依赖 Shizuku 监听前台应用。\n\n原有无障碍服务已安全保留，不会停留在关闭状态。")
                        .setNeutralButton("暂时关闭此功能", (d, w) -> disableFeatureAction.run())
                        .setPositiveButton("知道了", null);
                break;
            case NOT_RUNNING:
                builder.setTitle("按应用关闭已暂停")
                        .setMessage("Shizuku 服务当前未运行，前台应用监测已自动暂停（如有被暂停的无障碍服务已安全恢复）。\n\n启动 Shizuku 后将自动恢复监测，无需重新配置。")
                        .setPositiveButton("打开 Shizuku", (d, w) -> {
                            Intent launch = getPackageManager().getLaunchIntentForPackage("moe.shizuku.manager");
                            if (launch != null) {
                                startActivity(launch);
                            } else {
                                Toast.makeText(MainActivity.this, "未找到 Shizuku 应用", Toast.LENGTH_SHORT).show();
                            }
                        })
                        .setNeutralButton("暂时关闭此功能", (d, w) -> disableFeatureAction.run())
                        .setNegativeButton("取消", null);
                break;
            case NOT_GRANTED:
                builder.setTitle("按应用关闭需要 Shizuku 授权")
                        .setMessage("检测到 Shizuku 正在运行，但尚未授予本应用权限。授权后将立即恢复按应用关闭监测。")
                        .setPositiveButton("立即授权", (d, w) -> {
                            try {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Shizuku.pingBinder()) {
                                    Shizuku.requestPermission(REQ_CODE_APP_DISABLE_SHIZUKU);
                                } else {
                                    Toast.makeText(MainActivity.this, "Shizuku 未运行，请先启动 Shizuku", Toast.LENGTH_SHORT).show();
                                }
                            } catch (Throwable t) {
                                Toast.makeText(MainActivity.this, "发起 Shizuku 授权失败: " + t.getMessage(), Toast.LENGTH_SHORT).show();
                            }
                        })
                        .setNeutralButton("暂时关闭此功能", (d, w) -> disableFeatureAction.run())
                        .setNegativeButton("取消", null);
                break;
            case NO_WRITE_SECURE:
                builder.setTitle("按应用关闭缺少写权限")
                        .setMessage("Shizuku 已就绪，但还缺少安全设置写入权限（WRITE_SECURE_SETTINGS），无法自动关闭与恢复无障碍服务。")
                        .setPositiveButton("通过 Shizuku 一键授予", (d, w) -> grantWriteSecureForAppDisableViaShizuku())
                        .setNeutralButton("暂时关闭此功能", (d, w) -> disableFeatureAction.run())
                        .setNegativeButton("取消", null);
                break;
            default:
                return;
        }
        builder.show();
    }

    private void grantWriteSecureForAppDisableViaShizuku() {
        if (!TaskStackMonitor.isShizukuReady()) {
            Toast.makeText(this, "请先完成 Shizuku 授权", Toast.LENGTH_SHORT).show();
            return;
        }
        new Thread(() -> {
            boolean ok = false;
            String err = "";
            try {
                Process p = Shizuku.newProcess(new String[]{"sh"}, null, null);
                java.io.DataOutputStream os = new java.io.DataOutputStream(p.getOutputStream());
                os.writeBytes("pm grant " + getPackageName() + " android.permission.WRITE_SECURE_SETTINGS\nexit\n");
                os.flush();
                os.close();
                err = ShellUtil.readProcessError(p);
                p.waitFor();
                ok = ShellUtil.hasWriteSecurePermission(MainActivity.this);
            } catch (Throwable t) {
                err = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            }
            final boolean granted = ok;
            final String finalErr = err;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) {
                    return;
                }
                if (granted) {
                    daemonService.notifyShizukuReconnected(MainActivity.this);
                    Toast.makeText(MainActivity.this, "已授予写权限，按应用关闭已恢复运行", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(MainActivity.this,
                            "授予失败" + (finalErr.isEmpty() ? "" : "：" + finalErr), Toast.LENGTH_LONG).show();
                }
                updateToolbarMenu();
            });
        }).start();
    }

    private void performOneKeyToggle(boolean resume) {
        if (!sp.getBoolean("lsposed_mode", false)) {
            Toast.makeText(this, "请先在设置中开启 LSPosed 模块模式", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ModuleConfig.isModuleLoaded(this)) {
            ModuleConfig.showLsposedInactiveFallbackDialog(
                    this, () -> chooseNormalMode(this::StartForeGroundDaemon));
            return;
        }
        if (resume) {
            ModuleConfig.triggerOneKeyResume(this);
        } else {
            ModuleConfig.triggerOneKeyPause(this);
        }
        QuickToggleTileService.requestSync(this);
    }

    private void refreshOneKeyPauseUi() {
        boolean lsposedMode = sp != null && sp.getBoolean("lsposed_mode", false);
        int pausedCount = lsposedMode ? ModuleConfig.getOneKeyPausedCount(this) : 0;
        boolean paused = pausedCount > 0;

        if (oneKeyPauseBanner != null) {
            if (paused) {
                oneKeyPauseBanner.setVisibility(View.VISIBLE);
                if (oneKeyPauseText != null) {
                    oneKeyPauseText.setText("已一键暂停 " + pausedCount + " 个无障碍服务");
                }
            } else {
                oneKeyPauseBanner.setVisibility(View.GONE);
            }
        }

        if (mMenu != null) {
            MenuItem toggleItem = mMenu.findItem(R.id.one_key_toggle);
            if (toggleItem != null) {
                if (!lsposedMode || mIsSearching) {
                    toggleItem.setVisible(false);
                } else {
                    toggleItem.setVisible(true);
                    toggleItem.setIcon(paused ? R.drawable.ic_play_restore : R.drawable.ic_power_toggle);
                    toggleItem.setTitle(paused ? "一键恢复" : "一键关闭");
                }
            }
            // 普通模式显示「按应用关闭」；LSPosed 模式改由设置内「防无障碍检测」承接，直接隐藏顶栏入口避免功能交叉
            MenuItem appDisableItem = mMenu.findItem(R.id.whitelist_mode);
            if (appDisableItem != null) {
                appDisableItem.setVisible(!lsposedMode && !mIsSearching);
            }
        }
    }

    private void showOneKeySnapshotDialog() {
        List<String> components = ModuleConfig.parseSnapshotList(ModuleConfig.getOneKeySnapshot(this));
        if (components.isEmpty()) {
            refreshOneKeyPauseUi();
            return;
        }
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < components.size(); i++) {
            if (i > 0) {
                body.append('\n');
            }
            body.append("• ").append(resolveComponentDisplayLabel(components.get(i)));
        }
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                .setTitle("已暂停的无障碍服务 (" + components.size() + ")")
                .setMessage(body.toString())
                .setNegativeButton("关闭", null)
                .setPositiveButton("一键恢复", (d, w) -> performOneKeyToggle(true))
                .show();
    }

    private String resolveComponentDisplayLabel(String componentStr) {
        ComponentName cn = ComponentName.unflattenFromString(componentStr);
        if (cn == null) {
            return componentStr;
        }
        String pkg = cn.getPackageName();
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence label = ai.loadLabel(pm);
            if (label != null && label.length() > 0) {
                return label + " (" + cn.getShortClassName() + ")";
            }
        } catch (Throwable ignored) {
        }
        return cn.flattenToShortString();
    }

    //==================== 搜索功能 ====================
    private void updateAdapter(List<AccessibilityServiceInfo> newData) {
        if (mAdapter == null) {
            mAdapter = new ServiceListAdapter(newData);
            listView.setAdapter(mAdapter);
        } else {
            mAdapter.updateData(newData);
        }
        findViewById(R.id.empty_view).setVisibility(newData.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void enterSearchMode() {
        if (mIsSearching) return;
        mIsSearching = true;
        if (sidebar != null) {
            sidebar.setVisibility(View.GONE);
        }

        //隐藏标题和菜单项
        toolbar.setTitle("");
        if (mMenu != null) {
            for (int i = 0; i < mMenu.size(); i++) {
                mMenu.getItem(i).setVisible(false);
            }
        }

        //添加搜索视图到Toolbar
        mSearchView = getLayoutInflater().inflate(R.layout.toolbar_search, null);
        Toolbar.LayoutParams params = new Toolbar.LayoutParams(
                Toolbar.LayoutParams.MATCH_PARENT,
                Toolbar.LayoutParams.MATCH_PARENT);
        // XML中的margin在inflate null parent时会失效，必须在这里通过代码设置！
        params.setMarginStart((int) (24 * getResources().getDisplayMetrics().density + 0.5f));
        toolbar.addView(mSearchView, params);

        mSearchInput = mSearchView.findViewById(R.id.search_input);
        ImageButton closeBtn = mSearchView.findViewById(R.id.search_close);

        mSearchInput.addTextChangedListener(searchWatcher);
        closeBtn.setOnClickListener(v -> exitSearchMode());

        mSearchInput.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(mSearchInput, 0);

        // Slide-in animation for search bar only (not the list)
        mSearchView.setAlpha(0f);
        mSearchView.setTranslationX(80f * getResources().getDisplayMetrics().density);
        mSearchView.animate().alpha(1f).translationX(0f).setDuration(220).start();
    }

    private void exitSearchMode() {
        if (!mIsSearching) return;
        mIsSearching = false;

        //移除搜索视图（先触发 Toolbar 过渡动画）
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.KITKAT) {
            android.transition.AutoTransition transition = new android.transition.AutoTransition();
            transition.setDuration(150);
            android.transition.TransitionManager.beginDelayedTransition(toolbar, transition);
        }
        toolbar.removeView(mSearchView);
        mSearchView = null;
        mSearchInput = null;

        //恢复菜单项
        updateTitleView();

        //刷新排序并恢复完整列表
        Sort();
        
        if (sidebar != null) {
            if (mIsFavoritesTab || (tmp != null && tmp.size() < 10)) {
                sidebar.setVisibility(View.GONE);
            } else {
                sidebar.setVisibility(View.VISIBLE);
            }
        }
        
        if (mIsFavoritesTab) {
            // 收藏 Tab → 恢复收藏列表
            List<AccessibilityServiceInfo> favList = new ArrayList<>();
            for (AccessibilityServiceInfo info : tmp) {
                if (isServiceFavorite(normalizeServiceId(info.getId()))) {
                    favList.add(info);
                }
            }
            mFavoritesList = favList;
            updateAdapter(mFavoritesList);
            if (mFavoritesList.isEmpty()) {
                ((TextView) findViewById(R.id.empty_view)).setText("还没有收藏的服务\n点击右下角 + 添加");
            } else {
                ((TextView) findViewById(R.id.empty_view)).setText("未找到结果");
            }
        } else {
            updateAdapter(tmp);
        }
        mFilteredList = null;

        // 刷新权限菜单显示（退出搜索时恢复的菜单项可能已过期）
        updateToolbarMenu();
        
        // 退出搜索时回到顶部
        if (listView != null) {
            listView.scrollToPosition(0);
        }

        //隐藏键盘
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(toolbar.getWindowToken(), 0);
    }

    private final TextWatcher searchWatcher = new TextWatcher() {
        @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
        @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
        @Override
        public void afterTextChanged(Editable s) {
            String query = s.toString().trim();
            filterServices(query);
        }
    };

    private void filterServices(String query) {
        // 根据当前 Tab 确定搜索源
        List<AccessibilityServiceInfo> source;
        if (mIsFavoritesTab) {
            // 收藏 Tab → 只在已收藏服务中搜索
            source = new ArrayList<>();
            for (AccessibilityServiceInfo info : tmp) {
                if (isServiceFavorite(normalizeServiceId(info.getId()))) {
                    source.add(info);
                }
            }
        } else {
            source = tmp;
        }

        if (query.isEmpty()) {
            mFilteredList = null;
            updateAdapter(source);
            if (listView != null) {
                listView.scrollToPosition(0);
            }
            return;
        }

        mFilteredList = new ArrayList<>();
        String lowerQuery = query.toLowerCase();

        for (AccessibilityServiceInfo info : source) {
            String rawName = info.getId();
            String[] parts = rawName.split("/");
            if (parts.length < 1) continue;

            String packageName = parts[0];
            String serviceName = parts.length > 1 ? parts[1] : "";

            //匹配包名
            if (packageName != null && packageName.toLowerCase().contains(lowerQuery)) {
                mFilteredList.add(info);
                continue;
            }
            //匹配服务名
            if (serviceName.toLowerCase().contains(lowerQuery)) {
                mFilteredList.add(info);
                continue;
            }
            //匹配应用名
            try {
                ApplicationInfo appInfo = pm.getApplicationInfo(packageName, 0);
                String appLabel = pm.getApplicationLabel(appInfo).toString();
                if (appLabel.toLowerCase().contains(lowerQuery)) {
                    mFilteredList.add(info);
                    continue;
                }
            } catch (Exception ignored) {}

            //匹配服务显示名称
            try {
                android.content.pm.ServiceInfo si = pm.getServiceInfo(
                        new ComponentName(packageName, serviceName),
                        PackageManager.MATCH_DEFAULT_ONLY);
                String svcLabel = si.loadLabel(pm).toString();
                if (svcLabel.toLowerCase().contains(lowerQuery)) {
                    mFilteredList.add(info);
                }
            } catch (Exception ignored) {}
        }

        updateAdapter(mFilteredList);
    }

    // 首次置顶提示（仅触发一次）
    private void showPinHintOnce() {
        if (sp.getBoolean("pin_hint_shown", false)) return;
        sp.edit().putBoolean("pin_hint_shown", true).apply();
        new Handler().postDelayed(() ->
                Toast.makeText(MainActivity.this, "长按服务项可将其置顶", Toast.LENGTH_LONG).show()
        , 500);
    }

    private void showUnlockDuplicateDialog() {
        final android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        View dv = getLayoutInflater().inflate(R.layout.dialog_unlock_duplicate, null);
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

        String msg = "检测到您的系统可以正常接收解锁广播，无需开启无障碍服务也能进行解锁检测。\n\n"
                + "当前解锁检测同时触发了「广播接收」和「无障碍服务」两种方式，"
                + "无障碍管理器的无障碍服务可以关闭以节省资源。\n\n"
                + "是否要取消保活并关闭管理器的无障碍服务？";
        ((TextView) dv.findViewById(R.id.unlock_dup_msg)).setText(msg);

        // "取消保活并关闭无障碍"
        dv.findViewById(R.id.unlock_dup_btn_positive).setOnClickListener(v -> {
            dialog.dismiss();
            String ownServiceId = new ComponentName(MainActivity.this,
                    MyAccessibilityService.class).flattenToString();

            // 从保活列表中移除
            String daemonStr = sp.getString("daemon", "");
            StringBuilder newDaemon = new StringBuilder();
            for (String entry : daemonStr.split(":")) {
                if (entry.isEmpty()) continue;
                ComponentName cn = ComponentName.unflattenFromString(entry);
                if (cn != null && ownServiceId.equals(cn.flattenToString())) {
                    continue; // 跳过管理器自己的无障碍服务
                }
                if (newDaemon.length() > 0) newDaemon.append(":");
                newDaemon.append(entry);
            }
            String resultDaemon = newDaemon.toString();
            sp.edit().putString("daemon", resultDaemon).apply();
            syncModuleServicesIfNeeded("服务加锁/解锁");

            // 从已开启的无障碍服务列表中移除
            String sv = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (sv != null) {
                StringBuilder newSv = new StringBuilder();
                for (String entry : sv.split(":")) {
                    if (entry.isEmpty()) continue;
                    ComponentName cn = ComponentName.unflattenFromString(entry);
                    if (cn != null && ownServiceId.equals(cn.flattenToString())) {
                        continue; // 跳过管理器自己的无障碍服务
                    }
                    if (newSv.length() > 0) newSv.append(":");
                    newSv.append(entry);
                }
                Settings.Secure.putString(getContentResolver(),
                        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, newSv.toString());
            }

            // 仅在既无保活锁定又无按应用局部关闭需求时才停止守护服务
            if (!AppDisableRuleStore.shouldDaemonStayAlive(sp)) {
                stopService(new Intent(MainActivity.this, daemonService.class));
            } else {
                // 否则刷新保活服务
                Intent intent = new Intent(MainActivity.this, daemonService.class);
                intent.putExtra("source", "服务刷新");
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        startForegroundService(intent);
                    } else {
                        startService(intent);
                    }
                } catch (Exception ignored) {}
            }

            // 刷新本地字段，确保界面使用最新数据
            settingValue = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (settingValue == null) settingValue = "";
            daemon = sp.getString("daemon", "");

            // 刷新列表显示
            runOnUiThread(() -> updateAdapter(tmp));

            Toast.makeText(MainActivity.this, "已取消保活并关闭无障碍服务", Toast.LENGTH_SHORT).show();
        });

        // "知道了"
        dv.findViewById(R.id.unlock_dup_btn_negative).setOnClickListener(v -> dialog.dismiss());

        // "不再提示"
        dv.findViewById(R.id.unlock_dup_btn_neutral).setOnClickListener(v -> {
            sp.edit().putBoolean("unlock_duplicate_dialog_dismissed", true).apply();
            dialog.dismiss();
        });

        dialog.show();
    }


    //这个是用于适配列表中的每一项设置项的显示
    public class ServiceListAdapter extends androidx.recyclerview.widget.RecyclerView.Adapter<androidx.recyclerview.widget.RecyclerView.ViewHolder> {

        private List<AccessibilityServiceInfo> mList = new java.util.ArrayList<>();

        public ServiceListAdapter(List<AccessibilityServiceInfo> list) {
            this.mList = new java.util.ArrayList<>(list);
        }

        public AccessibilityServiceInfo getItem(int position) {
            if (position >= 0 && position < mList.size()) {
                return mList.get(position);
            }
            return null;
        }

        public void updateData(List<AccessibilityServiceInfo> newList) {
            androidx.recyclerview.widget.DiffUtil.DiffResult diffResult = androidx.recyclerview.widget.DiffUtil.calculateDiff(new androidx.recyclerview.widget.DiffUtil.Callback() {
                @Override
                public int getOldListSize() { return mList.size(); }
                @Override
                public int getNewListSize() { return newList.size(); }
                @Override
                public boolean areItemsTheSame(int oldItemPosition, int newItemPosition) {
                    return mList.get(oldItemPosition).getId().equals(newList.get(newItemPosition).getId());
                }
                @Override
                public boolean areContentsTheSame(int oldItemPosition, int newItemPosition) {
                    return false; // Force rebind to update UI states (Switch/Lock) properly on mode switch
                }
            });
            mList = new java.util.ArrayList<>(newList);
            diffResult.dispatchUpdatesTo(this);
        }

        @Override
        public int getItemCount() { return mList.size() + (mPinHint != null ? 1 : 0); }

        @Override
        public int getItemViewType(int position) {
            return resolveItemViewType(position, mList.size(), mPinHint != null, isCompactListMode());
        }

        @Override
        public androidx.recyclerview.widget.RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            if (viewType == TYPE_FOOTER) {
                if (mPinHint.getParent() != null) ((ViewGroup) mPinHint.getParent()).removeView(mPinHint);
                mPinHint.setLayoutParams(new androidx.recyclerview.widget.RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return new androidx.recyclerview.widget.RecyclerView.ViewHolder(mPinHint) {};
            }
            int layoutId = viewType == TYPE_ITEM_COMPACT ? R.layout.item_compact : R.layout.item;
            View view = LayoutInflater.from(parent.getContext()).inflate(layoutId, parent, false);
            return new ItemViewHolder(view);
        }

        @Override
        public void onBindViewHolder(androidx.recyclerview.widget.RecyclerView.ViewHolder rawHolder, int position) {
            if (getItemViewType(position) == TYPE_FOOTER) return;

            ItemViewHolder holder = (ItemViewHolder) rawHolder;
            AccessibilityServiceInfo info = mList.get(position);
            String rawServiceName = info.getId();
            String serviceName = normalizeServiceId(rawServiceName);
            boolean frozen = isServiceFrozen(serviceName);
            ComponentName serviceComponent = ComponentName.unflattenFromString(serviceName);
            String[] packageName = Pattern.compile("/").split(serviceName);
            Drawable icon = mIconCache.get(packageName[0]);
            String Packagelabel = null;
            String ServiceLabel = null;
            String Description = null;
            ServiceCache cache = mServiceCache.get(serviceName);
            if (cache != null) {
                Packagelabel = cache.packageLabel;
                ServiceLabel = cache.serviceLabel;
                Description = cache.description;
            } else {
                try {
                    Packagelabel = String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(packageName[0], PackageManager.GET_META_DATA)));
                    ServiceLabel = pm.getServiceInfo(new ComponentName(packageName[0], packageName[1]), PackageManager.MATCH_DEFAULT_ONLY).loadLabel(pm).toString();
                    Description = info.loadDescription(pm);
                } catch (PackageManager.NameNotFoundException ignored) {}
            }
            if (icon == null) {
                try {
                    icon = pm.getApplicationIcon(packageName[0]);
                    mIconCache.put(packageName[0], icon);
                } catch (PackageManager.NameNotFoundException ignored) {}
            }
            if (ServiceLabel == null) ServiceLabel = Packagelabel;
            final String finalPackageLabel = Packagelabel;
            holder.imageView.setImageDrawable(icon);
            holder.textb.setText(Packagelabel.equals(ServiceLabel) ? ServiceLabel : String.format("%s/%s", Packagelabel, ServiceLabel));
            holder.texta.setText(Description == null || Description.length() == 0 ? "该服务没有描述" : Description);
            
            holder.sw.setOnCheckedChangeListener(null);
            holder.ib.setOnClickListener(null);
            holder.itemView.setOnClickListener(null);
            holder.itemView.setOnLongClickListener(null);

            // 冻结目标：开关禁用（置灰），但锁图标保持可见以允许手动解锁
            holder.sw.setEnabled(!frozen);
            holder.ib.setImageResource(containsService(daemon, serviceName) ? R.drawable.lock1 : R.drawable.lock);
            holder.ib.setOnClickListener(view -> {
                if (!isModeEstablished()) {
                    showModeSelectDialog(() -> performLockToggle(serviceName, serviceComponent, holder));
                    return;
                }
                performLockToggle(serviceName, serviceComponent, holder);
            });

            holder.sw.setChecked(isServiceEnabled(serviceName, settingValue));
            if (frozen) {
                // 应用已冻结：服务不可能处于启用列表，强制关闭并整体降透明度
                holder.sw.setChecked(false);
                holder.itemView.setAlpha(0.55f);
                holder.ib.setVisibility(View.VISIBLE);
                holder.texta.setText("应用已冻结，解冻后将自动恢复保活");
            } else {
                holder.itemView.setAlpha(1f);
                holder.ib.setVisibility(resolveLockVisibility(holder.sw.isChecked(), isCompactListMode()));
            }
            
            holder.sw.setOnClickListener(view -> {
                if (!isModeEstablished()) {
                    holder.sw.setChecked(!holder.sw.isChecked());
                    showModeSelectDialog(() -> updateAdapter(tmp));
                    return;
                }
                if (sp.getBoolean("lsposed_mode", false)) {
                    boolean enable = holder.sw.isChecked();
                    if (!ModuleConfig.isModuleLoaded(MainActivity.this)) {
                        holder.sw.setChecked(!enable);
                        ModuleConfig.showLsposedInactiveFallbackDialog(
                                MainActivity.this, () -> chooseNormalMode(MainActivity.this::StartForeGroundDaemon));
                        return;
                    }
                    if (!enable && sp.getBoolean("manual_close_daemon", false)
                            && containsService(daemon, serviceName)) {
                        daemon = removeServiceFromList(daemon, serviceComponent);
                        sp.edit().putString("daemon", daemon).apply();
                        syncModuleServicesIfNeeded();
                        holder.ib.setImageResource(R.drawable.lock);
                        holder.ib.setVisibility(resolveLockVisibility(false, isCompactListMode()));
                    }
                    boolean lockedAfter = containsService(daemon, serviceName);
                    if (!enable && lockedAfter) {
                        // 已锁定且不允许手动关闭：直接拦截，保持开启，不向模块发送关闭指令，避免开关反复闪烁与服务无意义重启
                        holder.sw.setChecked(true);
                        if (mLockedDisableToastShown.add(serviceName)) {
                            Toast.makeText(MainActivity.this, "该服务已锁定，模块会保持开启",
                                    Toast.LENGTH_SHORT).show();
                        }
                        return;
                    }
                    boolean sent = ModuleConfig.sendServiceCommand(
                            MainActivity.this, enable, serviceName);
                    if (!sent) {
                        holder.sw.setChecked(!enable);
                        Toast.makeText(MainActivity.this, ModuleConfig.isModuleLoaded(MainActivity.this)
                                        ? "命令发送失败，请重试"
                                        : "模块未激活，LSPosed 模式下无法手动开关服务",
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    holder.ib.setVisibility(resolveLockVisibility(enable, isCompactListMode()));
                    if (enable) {
                        holder.ib.setImageResource(containsService(daemon, serviceName) ? R.drawable.lock1 : R.drawable.lock);
                    }
                    // 正常由启用列表观察器 + 命令回执观察器在毫秒级内确认；3 秒兜底检查超时异常
                    final boolean targetEnable = enable;
                    final String targetService = serviceName;

                    // 取消该服务此前尚未触发的旧检查，防止快速连点或反向切换导致假阳性超时误报
                    Runnable oldCheck = mPendingServiceTimeoutRunnables.remove(targetService);
                    if (oldCheck != null && listView != null) {
                        listView.removeCallbacks(oldCheck);
                    }
                    mPendingTargetStates.put(targetService, targetEnable);

                    Runnable timeoutRunnable = () -> {
                        mPendingServiceTimeoutRunnables.remove(targetService);
                        Boolean expected = mPendingTargetStates.remove(targetService);
                        if (expected == null) {
                            return; // 已被成功确认或已被后续新操作覆盖
                        }
                        refreshEnabledServiceStates();
                        String current = Settings.Secure.getString(getContentResolver(),
                                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
                        boolean isNowEnabled = isServiceEnabled(targetService, current);
                        if (isNowEnabled != expected) {
                            boolean moduleLoaded = ModuleConfig.isModuleLoaded(MainActivity.this);
                            LogUtil.log(MainActivity.this, "[异常] 模块响应超时: 服务 [" + targetService
                                    + "] " + (expected ? "开启" : "关闭")
                                    + "未能生效，"
                                    + (moduleLoaded ? "模块已激活但启用列表未更新，请查看日志"
                                            : "请检查 LSPosed 模块是否在系统进程中激活"));
                            Toast.makeText(MainActivity.this,
                                    moduleLoaded ? "服务状态未在 3 秒内生效，请查看日志"
                                            : "模块响应超时，请检查模块激活状态",
                                    Toast.LENGTH_SHORT).show();
                        }
                    };
                    mPendingServiceTimeoutRunnables.put(targetService, timeoutRunnable);
                    listView.postDelayed(timeoutRunnable, 3000L);
                    return;
                }
                if (checkPermission()) {
                    createPermissionDialog();
                    holder.sw.setChecked(!holder.sw.isChecked());
                } else {
                    String s = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
                    if (s == null) s = "";

                    if (holder.sw.isChecked()) {
                        // === 用户在管理器中开启服务 ===
                        if (!isServiceEnabled(serviceName, s)) tmpSettingValue = serviceName + ":" + s;
                        else tmpSettingValue = s;
                        Settings.Secure.putString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, tmpSettingValue);
                        holder.ib.setVisibility(resolveLockVisibility(true, isCompactListMode()));
                        holder.ib.setImageResource(containsService(daemon, serviceName) ? R.drawable.lock1 : R.drawable.lock);
                    } else {
                        // === 用户在管理器中关闭服务 ===
                        // 如果开启了“可在管理器手动关闭保活服务”：处于保活列表中时同时解除保活，再次开启需重新手动加锁
                        if (sp.getBoolean("manual_close_daemon", false)) {
                            if (containsService(daemon, serviceName)) {
                                daemon = removeServiceFromList(daemon, serviceComponent);
                                sp.edit().putString("daemon", daemon).apply();
                syncModuleServicesIfNeeded();
                                holder.ib.setImageResource(R.drawable.lock);
                                StartForeGroundDaemon();
                            }
                        }

                        StringBuilder sb = new StringBuilder();
                        for (String entry : s.split(":")) {
                            if (entry.isEmpty() || serviceComponent.equals(ComponentName.unflattenFromString(entry))) continue;
                            if (sb.length() > 0) sb.append(":");
                            sb.append(entry);
                        }
                        tmpSettingValue = sb.toString();
                        Settings.Secure.putString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, tmpSettingValue);
                        holder.ib.setVisibility(resolveLockVisibility(false, isCompactListMode()));
                    }
                }
            });


            holder.cardView.setOnClickListener(view -> {
                if (isServiceFrozen(serviceName)) {
                    Toast.makeText(MainActivity.this, "应用已冻结，解冻后可查看并开启服务", Toast.LENGTH_SHORT).show();
                    return;
                }
                com.google.android.material.dialog.MaterialAlertDialogBuilder builder = new com.google.android.material.dialog.MaterialAlertDialogBuilder(MainActivity.this);
                int fb = info.feedbackType;
                String feedback = "";
                if ((fb & 32) != 0) feedback += "盲文反馈\n";
                if ((fb & 16) != 0) feedback += "通用反馈\n";
                if ((fb & 8) != 0) feedback += "视觉反馈\n";
                if ((fb & 4) != 0) feedback += "可听（未说出）反馈\n";
                if ((fb & 2) != 0) feedback += "触觉反馈\n";
                if ((fb & 1) != 0) feedback += "口头反馈\n";
                if (feedback.equals("")) feedback = "无\n";

                int cap = info.getCapabilities();
                String capa = "";
                if ((cap & 32) != 0) capa += "执行手势\n";
                if ((cap & 16) != 0) capa += "控制显示器放大率\n";
                if ((cap & 8) != 0) capa += "监听和拦截按键事件\n";
                if ((cap & 4) != 0) capa += "请求增强的Web辅助功能增强功能。 例如，安装脚本以使网页内容更易于访问\n";
                if ((cap & 2) != 0) capa += "请求触摸探索模式，使触屏操作变成鼠标操作\n";
                if ((cap & 1) != 0) capa += "读取屏幕内容\n";
                if (capa.equals("")) capa = "无\n";

                int eve = info.eventTypes;
                String event = "";
                if ((eve & 16777216) != 0) event += "当前正在阅读用户屏幕上下文的助理事件\n";
                if ((eve & 8388608) != 0) event += "点击控件上下文的事件\n";
                if ((eve & 4194304) != 0) event += "窗口更改的事件\n";
                if ((eve & 2097152) != 0) event += "用户结束触摸屏幕的事件\n";
                if ((eve & 1048576) != 0) event += "用户开始触摸屏幕的事件\n";
                if ((eve & 524288) != 0) event += "结束手势检测的事件\n";
                if ((eve & 262144) != 0) event += "开始手势检测事件\n";
                if ((eve & 131072) != 0) event += "遍历视图文本事件\n";
                if ((eve & 65536) != 0) event += "清除可访问性焦点事件\n";
                if ((eve & 32768) != 0) event += "获得可访问性焦点的事件\n";
                if ((eve & 16384) != 0) event += "发布公告的应用程序的事件\n";
                if ((eve & 8192) != 0) event += "更改选中文本的事件\n";
                if ((eve & 4096) != 0) event += "滚动视图的事件\n";
                if ((eve & 2048) != 0) event += "窗口内容更改的事件\n";
                if ((eve & 1024) != 0) event += "结束触摸探索手势的事件\n";
                if ((eve & 512) != 0) event += "开始触摸探索手势的事件\n";
                if ((eve & 256) != 0) event += "控件结束文字输入事件\n";
                if ((eve & 128) != 0) event += "控件接受文字输入事件\n";
                if ((eve & 64) != 0) event += "通知状态改变的事件\n";
                if ((eve & 32) != 0) event += "窗口状态更改的事件\n";
                if ((eve & 16) != 0) event += "文本框的文字改变事件\n";
                if ((eve & 8) != 0) event += "控件获得焦点的事件\n";
                if ((eve & 4) != 0) event += "控件被选取的事件\n";
                if ((eve & 2) != 0) event += "长按控件的事件\n";
                if ((eve & 1) != 0) event += "点击控件的事件\n";
                if (event.equals("")) event = "无\n";

                String range = info.packageNames == null ? "全局生效" : java.util.Arrays.toString(info.packageNames).replace("[", "").replace("]", "").replace(", ", "\n").replace(",", "\n");

                int fg = info.flags;
                String flag = "";
                if ((fg & 64) != 0) flag += "访问所有交互式窗口的内容\n";
                if ((fg & 32) != 0) flag += "监听和拦截按键事件\n";
                if ((fg & 16) != 0) flag += "获取屏幕视图上所有控件的ID\n";
                if ((fg & 8) != 0) flag += "启用Web可访问性增强扩展\n";
                if ((fg & 4) != 0) flag += "要求系统进入触摸探索模式\n";
                if ((fg & 2) != 0) flag += "查询窗口中的不重要内容\n";
                if ((fg & 1) != 0) flag += "默认\n";
                if (flag.equals("")) flag = "无\n";

                try {
                    final ScrollView scrollView = new ScrollView(MainActivity.this);
                    final TextView textView = new TextView(MainActivity.this);
                    textView.setTextIsSelectable(true);
                    textView.setPadding(40, 20, 40, 20);
                    textView.setTextSize(18f);
                    textView.setAlpha(0.8f);
                    boolean night = (getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES;
                    textView.setTextColor(night ? Color.WHITE : Color.BLACK);
                    textView.setText(String.format("服务类名：\n%s\n\n特殊能力：\n%s\n生效范围：\n%s\n\n反馈方式：\n%s\n捕获事件类型：\n%s\n特殊标志：\n%s", serviceName, capa, range, feedback, event, flag));
                    scrollView.addView(textView);
                    
                    if (info.getSettingsActivityName() != null && info.getSettingsActivityName().length() > 0) {
                        builder.setNegativeButton("设置", (dialogInterface, i) -> {
                            try {
                                startActivity(new Intent().setComponent(new ComponentName(packageName[0], info.getSettingsActivityName())));
                            } catch (Exception ignored) {
                            }
                        });
                    }

                    builder
                            .setIcon(pm.getApplicationIcon(packageName[0]))
                            .setView(scrollView).setTitle("服务详细信息")
                            .setPositiveButton("知道了", null)
                            .create().show();
                } catch (Exception ignored) {
                }
            });

            if (mIsFavoritesTab) {
                holder.pinIndicator.setVisibility(View.GONE);

                holder.cardView.setOnLongClickListener(v -> {
                    String currentFavs = sp.getString("favorites", "");
                    if (containsService(currentFavs, serviceName)) {
                        String[] favArray = currentFavs.split(":");
                        StringBuilder newFavs = new StringBuilder();
                        for (String entry : favArray) {
                            if (entry.isEmpty() || entry.equals(serviceName)) continue;
                            if (newFavs.length() > 0) newFavs.append(":");
                            newFavs.append(entry);
                        }
                        favorites = newFavs.toString();
                        Toast.makeText(MainActivity.this, "已取消收藏", Toast.LENGTH_SHORT).show();
                    } else {
                        if (!currentFavs.isEmpty()) favorites = serviceName + ":" + currentFavs;
                        else favorites = serviceName;
                        Toast.makeText(MainActivity.this, "已收藏", Toast.LENGTH_SHORT).show();
                    }
                    sp.edit().putString("favorites", favorites).apply();
                    
                    mFavoritesList = new java.util.ArrayList<>();
                    for (AccessibilityServiceInfo servInfo : l) {
                        if (isServiceFavorite(normalizeServiceId(servInfo.getId()))) mFavoritesList.add(servInfo);
                    }
                    switchToTab(true);
                    return true;
                });
            } else {
                if (containsService(top, serviceName)) holder.pinIndicator.setVisibility(View.VISIBLE);
                else holder.pinIndicator.setVisibility(View.GONE);

                holder.cardView.setOnLongClickListener(v -> {
                    androidx.recyclerview.widget.LinearLayoutManager layoutManager = (androidx.recyclerview.widget.LinearLayoutManager) listView.getLayoutManager();
                    int firstVisible = -1;
                    int offset = 0;
                    if (layoutManager != null) {
                        firstVisible = layoutManager.findFirstVisibleItemPosition();
                        View firstView = layoutManager.getChildAt(0);
                        if (firstView != null) {
                            offset = firstView.getTop();
                        }
                    }

                    String currentTop = sp.getString("top", "");
                    if (containsService(currentTop, serviceName)) {
                        String[] topArray = currentTop.split(":");
                        StringBuilder newTop = new StringBuilder();
                        for (String entry : topArray) {
                            if (entry.isEmpty() || entry.equals(serviceName)) continue;
                            if (newTop.length() > 0) newTop.append(":");
                            newTop.append(entry);
                        }
                        top = newTop.toString();
                        Toast.makeText(MainActivity.this, "已取消置顶", Toast.LENGTH_SHORT).show();
                    } else {
                        if (!currentTop.isEmpty()) top = serviceName + ":" + currentTop;
                        else top = serviceName;
                        Toast.makeText(MainActivity.this, "已置顶显示", Toast.LENGTH_SHORT).show();
                    }
                    sp.edit().putString("top", top).apply();
                    Sort();
                    switchToTab(false);
                    
                    if (layoutManager != null && firstVisible != -1) {
                        layoutManager.scrollToPositionWithOffset(firstVisible, offset);
                    }
                    return true;
                });
            }

            if (frozen) {
                // 冻结条目只保留解锁按钮：长按置顶/收藏与详情弹窗均不响应
                holder.cardView.setOnLongClickListener(null);
            }
        }

        class ItemViewHolder extends androidx.recyclerview.widget.RecyclerView.ViewHolder {
            TextView texta, textb;
            ImageView imageView;
            com.google.android.material.materialswitch.MaterialSwitch sw;
            ImageButton ib;
            View pinIndicator;
            View cardView;

            public ItemViewHolder(View itemView) {
                super(itemView);
                texta = itemView.findViewById(R.id.a);
                textb = itemView.findViewById(R.id.b);
                imageView = itemView.findViewById(R.id.c);
                sw = itemView.findViewById(R.id.s);
                ib = itemView.findViewById(R.id.ib);
                pinIndicator = itemView.findViewById(R.id.pin_indicator);
                cardView = itemView.findViewById(R.id.card_layout);
                ib.setColorFilter(mColorPrimary, android.graphics.PorterDuff.Mode.SRC_IN);
            }
        }

        private void performLockToggle(String serviceName, ComponentName serviceComponent, ItemViewHolder holder) {
            boolean lsposed = sp.getBoolean("lsposed_mode", false);
            if (!lsposed && checkPermission()) {
                createPermissionDialog();
                return;
            }
            if (containsService(daemon, serviceName)) {
                daemon = removeServiceFromList(daemon, serviceComponent);
            } else {
                daemon = serviceName + ":" + daemon;
                if (!lsposed) checkAndShowCrashFixIntroDialog();
            }
            sp.edit().putString("daemon", daemon).apply();
            syncModuleServicesIfNeeded();
            holder.ib.setImageResource(containsService(daemon, serviceName) ? R.drawable.lock1 : R.drawable.lock);
            if (lsposed && !ModuleConfig.isModuleLoaded(MainActivity.this)) {
                Toast.makeText(MainActivity.this, "模块未激活，锁定列表将在模块激活后同步生效",
                        Toast.LENGTH_SHORT).show();
            }
            if (!lsposed) StartForeGroundDaemon();
        }

        void createPermissionDialog() {
            MainActivity.this.createPermissionDialog();
        }
    }

    /** 判断是否已经确立了工作模式（用户已主动选择模式，或者已开启 LSPosed 模式，或者已拥有安全设置写入权限） */
    boolean isModeEstablished() {
        if (sp == null) sp = getSharedPreferences("data", 0);
        return sp.getBoolean("mode_chosen", false)
                || sp.getBoolean("lsposed_mode", false)
                || !checkPermission();
    }

    /** 弹出工作模式选择弹窗（全新安装点击保活锁时优先展示） */
    void showModeSelectDialog(Runnable onModeReady) {
        final Dialog dialog = new Dialog(this);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View dv = getLayoutInflater().inflate(R.layout.dialog_select_mode, null);
        dialog.setContentView(dv);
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

        TextView tvStatus = dv.findViewById(R.id.tv_lsposed_status);
        boolean loaded = ModuleConfig.isModuleLoaded(this);
        if (loaded) {
            tvStatus.setText("● 已激活");
            tvStatus.setTextColor(mColorPrimary);
        } else {
            tvStatus.setText("○ 未激活");
            tvStatus.setTextColor(Color.GRAY);
        }

        // 选择 LSPosed 模块模式
        dv.findViewById(R.id.card_lsposed).setOnClickListener(v -> {
            boolean isLoaded = ModuleConfig.isModuleLoaded(MainActivity.this);
            if (isLoaded) {
                dialog.dismiss();
                boolean prevCrashFix = sp.getBoolean("crashfix", false);
                boolean prevFixMode = sp.getBoolean("fixmode", false);
                sp.edit().putBoolean("lsposed_mode", true)
                        .putBoolean("crashfix_before_lsposed", prevCrashFix)
                        .putBoolean("fixmode_before_lsposed", prevFixMode)
                        .putBoolean("crashfix", false)
                        .putBoolean("mode_chosen", true)
                        .apply();
                stopService(new Intent(MainActivity.this, daemonService.class));
                ModuleConfig.syncAllConfigsForLsposedMode(MainActivity.this, sp, "选择LSPosed模式");
                TimerReceiver.cancel(MainActivity.this, "LSPosed 模块模式");
                Toast.makeText(MainActivity.this, "已开启 LSPosed 模块模式 (系统级被动实时监听)", Toast.LENGTH_SHORT).show();
                if (onModeReady != null) {
                    onModeReady.run();
                }
            } else {
                dialog.dismiss();
                ModuleConfig.showLsposedNotActivatedDialog(MainActivity.this, () -> {
                    chooseNormalMode(onModeReady);
                });
            }
        });

        // 选择普通检测模式
        dv.findViewById(R.id.card_normal).setOnClickListener(v -> {
            dialog.dismiss();
            chooseNormalMode(onModeReady);
        });

        dv.findViewById(R.id.btn_cancel).setOnClickListener(v -> dialog.dismiss());

        dialog.show();
    }

    void chooseNormalMode(Runnable onModeReady) {
        ShellUtil.reset();
        boolean restoreCrashFix = sp.getBoolean("crashfix_before_lsposed", false)
                && ShellUtil.hasDumpPermission(this);
        boolean currentFixMode = sp.getBoolean("fixmode", false);
        if (currentFixMode && !ShellUtil.hasAnyPermission()) {
            currentFixMode = sp.getBoolean("fixmode_before_lsposed", false) && ShellUtil.hasAnyPermission();
        }
        sp.edit().putBoolean("lsposed_mode", false)
                .putBoolean("crashfix", restoreCrashFix)
                .putBoolean("fixmode", currentFixMode)
                .putBoolean("mode_chosen", true)
                .apply();
        ModuleConfig.setEnabled(this, false);
        if (restoreCrashFix && sp.getBoolean("periodic_check", false)) {
            TimerReceiver.scheduleNext(this);
        }
        updateToolbarMenu();
        if (checkPermission()) {
            createPermissionDialog();
        } else {
            // 切回普通模式后立即恢复应用层保活；有锁定服务时才会真正启动。
            StartForeGroundDaemon();
            if (onModeReady != null) {
                onModeReady.run();
            }
        }
    }

    void createPermissionDialog() {
        String pkg = getPackageName();
        String cmd = "adb shell \"pm grant " + pkg + " android.permission.WRITE_SECURE_SETTINGS; pm grant " + pkg + " android.permission.DUMP\"";
        String rootCmd = "pm grant " + pkg + " android.permission.WRITE_SECURE_SETTINGS; pm grant " + pkg + " android.permission.DUMP";
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(MainActivity.this)
                .setMessage("安卓5.1和更低版本的设备，需将本APP转换为系统应用。\n\n安卓6.0及更高版本的设备，在下面三个方法中任选一个均可：\n1.连接电脑USB调试后在电脑CMD执行以下命令：\n" + cmd + "\n\n2.root激活。\n\n3.Shizuku激活。")
                .setTitle("需要授予权限")
                .setPositiveButton("复制命令", (dialogInterface, i) -> {
                    ((ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("c", cmd));
                    Toast.makeText(MainActivity.this, "命令已复制到剪切板", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("root激活", (dialoginterface, i) -> {
                    try {
                        Process p = Runtime.getRuntime().exec("su");
                        java.io.DataOutputStream o = new java.io.DataOutputStream(p.getOutputStream());
                        o.writeBytes(rootCmd + "\nexit\n");
                        o.flush();
                        o.close();
                        p.waitFor();
                        if (p.exitValue() == 0) {
                            Toast.makeText(MainActivity.this, "成功激活", Toast.LENGTH_SHORT).show();
                            runOnUiThread(this::checkAndShowCrashFixIntroDialog);
                        }
                    } catch (Exception ignored) {
                        Toast.makeText(MainActivity.this, "激活失败", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton("Shizuku激活", (dialogInterface, i) -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) check();
                })
                .create().show();
    }


    static class ServiceCache {
        String packageLabel;
        String packageLabelPinyin;
        String serviceLabel;
        String serviceLabelPinyin;
        String description;

        ServiceCache(String packageLabel, String serviceLabel, String description) {
            this.packageLabel = packageLabel;
            this.packageLabelPinyin = PinyinUtils.getPinyin(packageLabel);
            this.serviceLabel = serviceLabel;
            this.serviceLabelPinyin = PinyinUtils.getPinyin(serviceLabel);
            this.description = description;
        }
    }

    private void showNotifyCustomDialog() {
        String currentTitle = sp.getString("notify_title", "海绵宝宝，猜猜我有几颗糖");
        String currentText = sp.getString("notify_text", "猜对了两颗都给你！");

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(40, 20, 40, 20);

        final EditText titleInput = new EditText(this);
        titleInput.setHint("通知标题");
        titleInput.setText(currentTitle);
        titleInput.setSingleLine();
        layout.addView(titleInput);

        final EditText textInput = new EditText(this);
        textInput.setHint("通知内容");
        textInput.setText(currentText);
        textInput.setSingleLine();
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.topMargin = 20;
        textInput.setLayoutParams(params);
        layout.addView(textInput);

        new AlertDialog.Builder(this)
                .setTitle("自定义通知栏文字")
                .setView(layout)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String newTitle = titleInput.getText().toString().trim();
                        String newText = textInput.getText().toString().trim();
                        if (newTitle.isEmpty()) newTitle = "海绵宝宝，猜猜我有几颗糖";
                        if (newText.isEmpty()) newText = "猜对了两颗都给你！";
                        sp.edit().putString("notify_title", newTitle).apply();
                        sp.edit().putString("notify_text", newText).apply();
                        Toast.makeText(MainActivity.this, "已保存，保活服务重启后生效", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("恢复默认", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        sp.edit().putString("notify_title", "海绵宝宝，猜猜我有几颗糖").apply();
                        sp.edit().putString("notify_text", "猜对了两颗都给你！").apply();
                        Toast.makeText(MainActivity.this, "已恢复默认，保活服务重启后生效", Toast.LENGTH_SHORT).show();
                    }
                })
                .create().show();
    }

    private void showIntervalDialog(Runnable onSaved) {
        int currentInterval = sp.getInt("periodic_check_interval", 10);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setPadding(40, 20, 40, 20);

        final EditText input = new EditText(this);
        input.setHint("10");
        input.setText(String.valueOf(currentInterval));
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        LinearLayout.LayoutParams inputParams = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        input.setLayoutParams(inputParams);
        layout.addView(input);

        TextView unit = new TextView(this);
        unit.setText("分钟");
        unit.setTextSize(16f);
        if (night) unit.setTextColor(Color.WHITE);
        LinearLayout.LayoutParams unitParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        unitParams.leftMargin = 16;
        unit.setLayoutParams(unitParams);
        layout.addView(unit);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("设置定时检测间隔（非精确时间）")
                .setView(layout)
                .setPositiveButton("确定", null)
                .setNegativeButton("取消", null)
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String inputStr = input.getText().toString().trim();
                int minutes;
                try {
                    minutes = Integer.parseInt(inputStr);
                } catch (NumberFormatException e) {
                    Toast.makeText(MainActivity.this, "请输入有效数字", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (minutes < 1 || minutes > 1440) {
                    Toast.makeText(MainActivity.this, "请输入1-1440之间的数字", Toast.LENGTH_SHORT).show();
                    return;
                }
                sp.edit().putInt("periodic_check_interval", minutes).apply();
                TimerReceiver.cancel(MainActivity.this, "检测间隔变更");
                LogUtil.log(MainActivity.this, "[定时检测] 已取消旧定时");
                TimerReceiver.scheduleNext(MainActivity.this);
                LogUtil.log(MainActivity.this, "[定时检测] 已设置新间隔 = " + minutes + " 分钟");
                Toast.makeText(MainActivity.this, "定时检测间隔已设为 " + minutes + " 分钟", Toast.LENGTH_SHORT).show();
                dialog.dismiss();
                if (onSaved != null) onSaved.run();
            }
        });
    }

    //查看APP是否可以写入安全设置（同时检查 WRITE_SECURE_SETTINGS 和 DUMP）
    boolean checkPermission() {
        boolean writeSecureOk = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            writeSecureOk = checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
        } else {
            PackageInfo packageInfo = new PackageInfo();
            try {
                packageInfo = getPackageManager().getPackageInfo(getPackageName(), PackageManager.GET_CONFIGURATIONS);
            } catch (PackageManager.NameNotFoundException ignored) {
            }
            writeSecureOk = (packageInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        }
        perm = writeSecureOk;
        return !perm;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_SETTINGS) {
            // 从设置页面返回，刷新相关状态
            updateToolbarMenu();
            favorites = sp.getString("favorites", "");
            daemon = sp.getString("daemon", "");
            top = sp.getString("top", "");
            Sort();
            runOnUiThread(() -> {
                refreshCompactListModeIfNeeded();
                // 刷新当前 Tab
                if (mIsFavoritesTab) {
                    switchToTab(true);
                } else {
                    updateAdapter(tmp);
                }
                if (listView != null) {
                    listView.scrollToPosition(0);
                }
            });
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 0 && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            StartForeGroundDaemon();
        }
    }

    /** LSPosed 模块模式下把锁定列表同步给模块 */
    private void syncModuleServicesIfNeeded() {
        syncModuleServicesIfNeeded(null);
    }

    private void syncModuleServicesIfNeeded(String reason) {
        if (sp == null) {
            sp = getSharedPreferences("data", 0);
        }
        if (!sp.getBoolean("lsposed_mode", false)) {
            // 已切回普通模式：若模块侧仍处于启用状态，主动关闭，避免它继续恢复服务
            if (ModuleConfig.isRemoteModuleEnabled(this)) {
                ModuleConfig.setEnabled(this, false);
            }
            return;
        }
        if (!ModuleConfig.isRemoteModuleEnabled(this)) {
            ModuleConfig.setEnabled(this, true);
        }
        ModuleConfig.syncDryRunIfChanged(this, false);
        ModuleConfig.syncToastIfChanged(this, sp.getBoolean("toast", true));
        ModuleConfig.syncManagedServices(this,
                sp.getString("daemon", ""),
                sp.getString("whitelist_services", ""),
                sp.getBoolean("whitelist_global_enable", false),
                reason);
    }

    /** 打开管理器时补读模块事件，避免后台被冻结期间漏日志 */
    private void syncModuleLogsIfNeeded() {
        if (sp == null) {
            sp = getSharedPreferences("data", 0);
        }
        if (sp.getBoolean("lsposed_mode", false)) {
            ModuleConfig.startLogSync(this);
            ModuleConfig.drainLogs(this);
        }
    }

    //启动前台服务，进行保活!
    void StartForeGroundDaemon() {
        Log.d("AM_DIAG", "[MainActivity] StartForeGroundDaemon() 被调用");
        SharedPreferences prefs = sp != null ? sp : getSharedPreferences("data", 0);
        if (prefs.getBoolean("lsposed_mode", false)) {
            // LSPosed 模式由 system_server 模块接管保活/崩溃修复，普通模式前台服务不再需要。
            // 这里既阻止新启动，也顺手停掉切换模式后可能残留的旧服务。
            Log.d("AM_DIAG", "[MainActivity] LSPosed 模式，跳过并停止普通保活服务");
            stopService(new Intent(this, daemonService.class));
            return;
        }
        if (!AppDisableRuleStore.shouldDaemonStayAlive(prefs)) {
            Log.d("AM_DIAG", "[MainActivity] 无保活锁定且未开启局部关闭，跳过启动保活服务");
            return;
        }
        if (checkPermission()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !((NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE)).areNotificationsEnabled()) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 0);
            Toast.makeText(this, "请授予通知权限", Toast.LENGTH_SHORT).show();
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            startForegroundService(new Intent(this, daemonService.class));
        else
            startService(new Intent(this, daemonService.class));

    }

    private void checkForUpdate() {
        Toast.makeText(MainActivity.this, "正在检查更新...", Toast.LENGTH_SHORT).show();
        UpdateChecker.checkForUpdate(MainActivity.this, new UpdateChecker.UpdateListener() {
            @Override
            public void onUpdateAvailable(String versionName, String downloadUrl, String releaseNotes) {
                showUpdateDialog(versionName, downloadUrl, releaseNotes);
            }

            @Override
            public void onNoUpdate() {
                Toast.makeText(MainActivity.this, "当前已是最新版本", Toast.LENGTH_SHORT).show();
            }

            @Override
            public void onError(String errorMessage) {
                Toast.makeText(MainActivity.this, "检查更新失败: " + errorMessage, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void showUpdateDialog(String versionName, String downloadUrl, String releaseNotes) {
        View dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_update, null);

        TextView title = dialogView.findViewById(R.id.update_title);
        TextView version = dialogView.findViewById(R.id.update_version);
        TextView changelog = dialogView.findViewById(R.id.update_changelog);
        Button updateLater = dialogView.findViewById(R.id.update_later);
        Button updateNow = dialogView.findViewById(R.id.update_now);

        version.setText("版本 " + versionName);
        changelog.setText(releaseNotes.isEmpty() ? "暂无更新内容" : releaseNotes);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(dialogView)
                .setCancelable(false)
                .create();

        updateLater.setOnClickListener(v -> {
            sp.edit().putString("skipped_update_version", versionName).apply();
            dialog.dismiss();
        });

        updateNow.setOnClickListener(v -> {
            dialog.dismiss();
            sp.edit().remove("skipped_update_version").apply();
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(downloadUrl));
            startActivity(intent);
        });

        dialog.show();
    }

    private boolean isOwnAccessibilityServiceEnabled() {
        String expectedComponentName = new ComponentName(this, MyAccessibilityService.class).flattenToString();
        String enabledServicesSetting = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabledServicesSetting == null) return false;
        android.text.TextUtils.SimpleStringSplitter colonSplitter = new android.text.TextUtils.SimpleStringSplitter(':');
        colonSplitter.setString(enabledServicesSetting);
        while (colonSplitter.hasNext()) {
            String componentNameString = colonSplitter.next();
            if (componentNameString.equalsIgnoreCase(expectedComponentName)) {
                return true;
            }
        }
        return false;
    }

    private boolean checkWriteSecurePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED;
        }
        return false;
    }


}