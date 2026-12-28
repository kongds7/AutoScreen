package com.kds.autoscreen;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.app.TimePickerDialog;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class MainActivity extends Activity {

    private static final int REQ_NOTIF = 1001;
    private static final int REQ_LOC = 1002;

    private final List<Task> tasks = new ArrayList<>();
    private final Handler handler = new Handler(Looper.getMainLooper());

    /** 多选模式下被勾中的任务 id。 */
    private final Set<String> selected = new HashSet<>();

    private TaskAdapter adapter;
    private TextView banner;
    /** 定位权限缺失时的独立红色提示条，只在缺权限时显示。 */
    private TextView locWarn;
    /** 用户已经拒绝过一次定位授权，之后再点提示条就直接跳系统设置页。 */
    private boolean locDeniedOnce = false;
    private TextView hint;
    private Button selectBtn;
    private LinearLayout normalBar;
    private LinearLayout batchBar;

    private boolean selecting = false;
    /** 正在走「新建任务」向导。用于决定是否额外询问随机浮动。 */
    private boolean newTaskMode = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        askNotificationPermission();
        // 常驻 1x1 悬浮窗。作用是让本进程在退到后台后仍被系统判定为
        // 「持有可见窗口」，这是 Android 10+ 允许从后台 startActivity 的关键条件。
        OverlayHolder.ensure(this);
        // 冷启动无条件重排一次。
        //
        // force-stop、ROM 强力清理等场景会把 AlarmManager 里的闹钟一起清掉，
        // 但 prefs 里的 armedBase/armedAt 标记还留着，之后走 applyAll() 会命中
        // 「基准相同且触发时刻在未来」的分支直接 return —— 标记成了死数据，
        // 任务从此静默失效，直到重启手机由 BootReceiver 兜底。
        //
        // 只在 onCreate 做（进程新建说明之前的闹钟未必还在），
        // 切前后台仍走 onResume 的 applyAll()，避免每次回界面都重抽随机数。
        Scheduler.rearmAll(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 顺序不能反：先重排（会把「实际触发时刻」写进 prefs），再渲染列表，
        // 否则界面上显示的「下次执行」会是上一次的旧值。
        // 已排好且未到点的任务会被跳过，不会因为回到前台就重新抽随机数。
        Scheduler.applyAll(this);
        reload();
    }

    @Override
    public void onBackPressed() {
        if (selecting) {
            setSelecting(false);
            return;
        }
        super.onBackPressed();
    }

    // ============================ 界面 ============================

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFFF2F4F7);

        banner = new TextView(this);
        banner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        banner.setTypeface(Typeface.DEFAULT_BOLD);
        banner.setPadding(dp(16), dp(14), dp(16), dp(14));
        banner.setTextColor(Color.WHITE);
        banner.setOnClickListener(v -> showPermissionDialog());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.setMargins(dp(12), dp(12), dp(12), dp(6));
        root.addView(banner, blp);

        // 定位权限单独拎出来做强提示：它不在上面那套「去设置页」能修的清单里，
        // 而且缺失时打卡不会报错、只会静默退化成「碰缓存」，必须一眼能看到。
        locWarn = new TextView(this);
        locWarn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        locWarn.setTypeface(Typeface.DEFAULT_BOLD);
        locWarn.setTextColor(0xFF8A2B16);
        locWarn.setBackground(card(0xFFFFE2DA));
        locWarn.setPadding(dp(14), dp(10), dp(14), dp(10));
        locWarn.setText("⚠ 定位权限未授予：打卡前的定位预热不会工作，可能打卡失败。点此授权 →");
        locWarn.setOnClickListener(v -> requestLocationPermission());
        locWarn.setVisibility(View.GONE);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.setMargins(dp(12), 0, dp(12), dp(6));
        root.addView(locWarn, llp);

        // 提示行：左侧提示文字 + 右侧「多选」按钮
        LinearLayout hintRow = new LinearLayout(this);
        hintRow.setOrientation(LinearLayout.HORIZONTAL);
        hintRow.setGravity(Gravity.CENTER_VERTICAL);
        hintRow.setPadding(dp(18), dp(2), dp(12), dp(8));

        hint = new TextView(this);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hint.setTextColor(0xFF6B7686);
        hintRow.addView(hint, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button logBtn = makeButton("运行记录");
        logBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        logBtn.setPadding(dp(10), dp(4), dp(10), dp(4));
        logBtn.setOnClickListener(v ->
                startActivity(new Intent(MainActivity.this, LogActivity.class)));
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        logLp.rightMargin = dp(6);
        hintRow.addView(logBtn, logLp);

        selectBtn = makeButton("多选");
        selectBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        selectBtn.setPadding(dp(12), dp(4), dp(12), dp(4));
        selectBtn.setOnClickListener(v -> setSelecting(!selecting));
        hintRow.addView(selectBtn);

        root.addView(hintRow);

        ListView listView = new ListView(this);
        listView.setDivider(new ColorDrawable(Color.TRANSPARENT));
        listView.setDividerHeight(dp(8));
        listView.setPadding(dp(12), dp(2), dp(12), dp(2));
        listView.setClipToPadding(false);
        listView.setSelector(new ColorDrawable(Color.TRANSPARENT));
        listView.setVerticalScrollBarEnabled(false);
        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        adapter = new TaskAdapter();
        listView.setAdapter(adapter);

        normalBar = new LinearLayout(this);
        normalBar.setOrientation(LinearLayout.HORIZONTAL);
        normalBar.setGravity(Gravity.CENTER_VERTICAL);
        normalBar.setPadding(dp(10), dp(4), dp(10), dp(10));

        Button add = makeButton("＋ 添加任务");
        add.setOnClickListener(v -> addTask());
        normalBar.addView(add, weight(1.5f));

        Button testUnlock = makeButton("测试解锁");
        testUnlock.setOnClickListener(v -> runTest(true));
        normalBar.addView(testUnlock, weight(1f));

        Button testLock = makeButton("测试锁屏");
        testLock.setOnClickListener(v -> runTest(false));
        normalBar.addView(testLock, weight(1f));

        root.addView(normalBar);

        batchBar = new LinearLayout(this);
        batchBar.setOrientation(LinearLayout.HORIZONTAL);
        batchBar.setGravity(Gravity.CENTER_VERTICAL);
        batchBar.setPadding(dp(10), dp(4), dp(10), dp(10));

        Button selAll = makeButton("全选");
        selAll.setOnClickListener(v -> toggleSelectAll());
        batchBar.addView(selAll, weight(1f));

        Button bApp = makeButton("改应用");
        bApp.setOnClickListener(v -> batchPickApp());
        batchBar.addView(bApp, weight(1f));

        Button bDelay = makeButton("改延时");
        bDelay.setOnClickListener(v -> batchDelay());
        batchBar.addView(bDelay, weight(1f));

        Button bJitter = makeButton("改浮动");
        bJitter.setOnClickListener(v -> batchJitter());
        batchBar.addView(bJitter, weight(1f));

        batchBar.setVisibility(View.GONE);
        root.addView(batchBar);

        setContentView(root);
    }

    private LinearLayout.LayoutParams weight(float w) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
    }

    private Button makeButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(4), dp(6), dp(4), dp(6));
        return b;
    }

    // ============================ 多选 ============================

    private void setSelecting(boolean on) {
        selecting = on;
        selected.clear();
        selectBtn.setText(on ? "取消" : "多选");
        normalBar.setVisibility(on ? View.GONE : View.VISIBLE);
        batchBar.setVisibility(on ? View.VISIBLE : View.GONE);
        adapter.notifyDataSetChanged();
        updateHint();
    }

    private void toggleSelectAll() {
        if (tasks.isEmpty()) {
            toast("还没有任务");
            return;
        }
        if (selected.size() >= tasks.size()) {
            selected.clear();
        } else {
            selected.clear();
            for (Task t : tasks) {
                selected.add(t.id);
            }
        }
        adapter.notifyDataSetChanged();
        updateHint();
    }

    private List<Task> selectedTasks() {
        List<Task> out = new ArrayList<>();
        for (Task t : tasks) {
            if (selected.contains(t.id)) out.add(t);
        }
        return out;
    }

    private void reload() {
        tasks.clear();
        tasks.addAll(Store.load(this));
        sortTasks();

        // 任务被删除后，把已经不存在的 id 从选中集合里剔除
        List<String> live = new ArrayList<>();
        for (Task t : tasks) {
            live.add(t.id);
        }
        selected.retainAll(live);

        if (selecting && tasks.isEmpty()) {
            setSelecting(false);
        }

        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
        updateBanner();
        updateLocWarn();
        updateHint();
    }

    private void sortTasks() {
        Collections.sort(tasks, new Comparator<Task>() {
            @Override
            public int compare(Task a, Task b) {
                return Integer.compare(a.hour * 60 + a.minute, b.hour * 60 + b.minute);
            }
        });
    }

    private void updateHint() {
        if (selecting) {
            hint.setText("已选 " + selected.size() + " / " + tasks.size()
                    + " 条，点条目切换；底部四个按钮作用于所选任务");
            return;
        }
        if (tasks.isEmpty()) {
            hint.setText("还没有任务。点下方「添加任务」新建。到点会自动点亮并解锁屏幕。");
        } else {
            hint.setText("点击条目编辑，长按进入多选。右侧「±」表示随机浮动区间。");
        }
    }

    private void updateBanner() {
        boolean[] st = checkPermissions();
        int ok = 0;
        for (boolean b : st) {
            if (b) ok++;
        }
        banner.setTextColor(Color.WHITE);
        if (ok == st.length) {
            banner.setText("✔ 权限已就绪（" + ok + "/" + st.length + "）　点击查看");
            banner.setBackground(card(0xFF1E7A55));
        } else {
            banner.setText("⚠ 还有 " + (st.length - ok) + " 项未开启，点击逐项修复 →");
            banner.setBackground(card(0xFFB3452E));
        }
    }

    // ============================ 权限 ============================

    private boolean[] checkPermissions() {
        return new boolean[]{
                isAdminActive(),
                canDrawOverlays(),
                notificationsEnabled(),
                ignoringBattery(),
                canExactAlarm(),
                KillAccessibilityService.isEnabledInSettings(this),
                hasLocationPermission()
        };
    }

    /** 打卡前的定位预热依赖它；用 adb install -r 重装后会被系统清掉，必须复查。 */
    private boolean hasLocationPermission() {
        return checkSelfPermission("android.permission.ACCESS_FINE_LOCATION")
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 顶部独立红条的显示/隐藏，只跟定位权限走。 */
    private void updateLocWarn() {
        if (locWarn == null) return;
        locWarn.setVisibility(hasLocationPermission() ? View.GONE : View.VISIBLE);
    }

    private void requestLocationPermission() {
        if (hasLocationPermission()) {
            toast("定位权限已经开启");
            return;
        }
        if (locDeniedOnce) {
            // 已经拒绝过一次，系统不会再弹窗，只能去应用详情页手动开。
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
                toast("在「权限」里把「位置信息」改为始终允许或仅使用期间允许");
            } catch (Exception e) {
                toast("请到「设置 → 应用 → 定时解锁 → 权限」里打开位置信息");
            }
            return;
        }
        requestPermissions(new String[]{
                "android.permission.ACCESS_FINE_LOCATION",
                "android.permission.ACCESS_COARSE_LOCATION"}, REQ_LOC);
    }

    private boolean isAdminActive() {
        DevicePolicyManager dpm = (DevicePolicyManager) getSystemService(DEVICE_POLICY_SERVICE);
        return dpm != null && dpm.isAdminActive(new ComponentName(this, LockAdminReceiver.class));
    }

    private boolean canDrawOverlays() {
        return Settings.canDrawOverlays(this);
    }

    private boolean notificationsEnabled() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        return nm != null && nm.areNotificationsEnabled();
    }

    private boolean ignoringBattery() {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private boolean canExactAlarm() {
        if (Build.VERSION.SDK_INT >= 31) {
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            return am != null && am.canScheduleExactAlarms();
        }
        return true;
    }

    private void showPermissionDialog() {
        final String[] names = {
                "设备管理器　—　定时锁屏必需",
                "悬浮窗 / 后台弹出界面　—　到点拉起界面必需",
                "通知权限　—　锁屏点亮兜底必需",
                "电池优化白名单　—　防止后台被冻结",
                "精确闹钟　—　Android 12 以上必需",
                "无障碍服务　—　「结束后结束应用」必需（不开则只退到后台）",
                "定位权限　—　打卡前定位预热必需（缺失会导致打卡失败）"
        };
        final boolean[] st = checkPermissions();
        String[] rows = new String[names.length];
        for (int i = 0; i < names.length; i++) {
            rows[i] = (st[i] ? "✔   " : "✘   ") + names[i];
        }
        new AlertDialog.Builder(this)
                .setTitle("点击未开启的项去授权")
                .setItems(rows, (d, which) -> {
                    if (st[which]) {
                        toast("这一项已经开启了");
                    } else {
                        jumpToSetting(which);
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void jumpToSetting(int which) {
        try {
            switch (which) {
                case 0: {
                    Intent i = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
                    i.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                            new ComponentName(this, LockAdminReceiver.class));
                    i.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                            "仅用于执行「定时锁屏」，不会读取任何数据。");
                    startActivity(i);
                    break;
                }
                case 1: {
                    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName())));
                    break;
                }
                case 2: {
                    Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                    i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                    startActivity(i);
                    break;
                }
                case 3: {
                    startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName())));
                    break;
                }
                case 4: {
                    if (Build.VERSION.SDK_INT >= 31) {
                        startActivity(new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                Uri.parse("package:" + getPackageName())));
                    }
                    break;
                }
                case 5: {
                    toast("在列表里找到「定时解锁 · 结束应用」并打开");
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    break;
                }
                case 6: {
                    requestLocationPermission();
                    break;
                }
                default:
                    break;
            }
        } catch (Exception e) {
            toast("打不开该设置页，请到「设置 → 应用 → 定时解锁」手动开启");
        }
    }

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LOC && !hasLocationPermission()) {
            locDeniedOnce = true;
            toast("定位权限仍未开启，再点一次红条可去系统设置里打开");
        }
        updateBanner();
        updateLocWarn();
    }

    // ============================ 任务编辑 ============================

    private void addTask() {
        Task t = new Task();
        t.id = Store.newId();
        t.hour = 7;
        t.minute = 30;
        t.action = Task.ACTION_UNLOCK_ONLY;
        t.enabled = true;
        newTaskMode = true;
        pickTime(t, true);
    }

    private void pickTime(final Task t, final boolean isNew) {
        new TimePickerDialog(this, (view, h, m) -> {
            t.hour = h;
            t.minute = m;
            if (isNew) {
                pickAction(t);
            } else {
                commit(t);
            }
        }, t.hour, t.minute, true).show();
    }

    private void pickAction(final Task t) {
        final String[] acts = {
                "解锁并启动指定应用",
                "解锁 → 启动应用 → 延时后关闭应用并锁屏",
                "仅解锁（不启动应用）",
                "锁屏"
        };
        new AlertDialog.Builder(this)
                .setTitle(t.timeText() + " 执行什么动作？")
                .setItems(acts, (d, which) -> {
                    switch (which) {
                        case 0:
                            t.action = Task.ACTION_UNLOCK_LAUNCH;
                            pickApp(t, true);
                            break;
                        case 1:
                            t.action = Task.ACTION_LAUNCH_THEN_LOCK;
                            pickApp(t, true);
                            break;
                        case 2:
                            t.action = Task.ACTION_UNLOCK_ONLY;
                            t.targetPackage = "";
                            t.targetLabel = "";
                            finishEdit(t);
                            break;
                        case 3:
                            t.action = Task.ACTION_LOCK;
                            t.targetPackage = "";
                            t.targetLabel = "";
                            finishEdit(t);
                            break;
                        default:
                            break;
                    }
                })
                .setCancelable(false)
                .show();
    }

    /** 新建任务时多问一句随机浮动；编辑已有任务时直接保存。 */
    private void finishEdit(final Task t) {
        if (newTaskMode) {
            askJitter(t, () -> commit(t));
        } else {
            commit(t);
        }
    }

    private interface NumCb {
        void accept(int v);
    }

    /** 统一的整数输入框：带范围钳制与默认值兜底。 */
    private void askInt(String title, String msg, int initial, final int min, final int max,
                        final NumCb cb) {
        final EditText et = new EditText(this);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setText(String.valueOf(initial));
        et.setSelectAllOnFocus(true);
        et.setPadding(dp(24), dp(16), dp(24), dp(16));

        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg)
                .setView(et)
                .setPositiveButton("确定", (d, w) -> {
                    int v;
                    try {
                        v = Integer.parseInt(et.getText().toString().trim());
                    } catch (Exception e) {
                        v = initial;
                    }
                    if (v < min) v = min;
                    if (v > max) v = max;
                    cb.accept(v);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 让用户输入延时秒数（默认 5 秒）。 */
    private void askDelay(final Task t, final Runnable after) {
        askInt("延时多少秒后回桌面并锁屏",
                "默认 " + Task.DEFAULT_DELAY_SECONDS + " 秒，可填 1-" + Task.MAX_DELAY_SECONDS,
                t.delaySeconds, 1, Task.MAX_DELAY_SECONDS,
                v -> {
                    t.delaySeconds = v;
                    if (after != null) after.run();
                });
    }

    /** 让用户输入随机浮动分钟数（0 表示准点）。 */
    private void askJitter(final Task t, final Runnable after) {
        askInt("随机浮动（±分钟）",
                "0 = 准点执行。以 5 为例：这条 " + t.timeText() + " 的任务每天会在 "
                        + windowOf(t, 5) + " 之间随机触发，每次重排都重新抽一次。",
                t.jitterMinutes, 0, Task.MAX_JITTER_MINUTES,
                v -> {
                    t.jitterMinutes = v;
                    if (after != null) after.run();
                });
    }

    /**
     * 询问延时结束后如何处理目标应用。
     *
     * 「结束应用」调用 killBackgroundProcesses：进程被杀，后台同步、长连接、
     * 唤醒锁随之停止，是省电的选项。「退到后台」只回桌面，进程留在内存里，
     * 下次打开更快，但会继续消耗电量和内存。
     */
    private void askKill(final Task t, final Runnable after) {
        final String app = (t.targetLabel == null || t.targetLabel.isEmpty())
                ? "目标应用" : t.targetLabel;
        new AlertDialog.Builder(this)
                .setTitle("延时到了之后，怎么处理" + app + "？")
                .setMessage("结束应用：直接结束进程，停掉后台同步与网络连接，更省电。\n\n"
                        + "退到后台：只回到桌面，进程留在内存里，下次打开更快，但会继续耗电。")
                .setPositiveButton("结束应用（推荐）", (d, w) -> {
                    t.killAfter = true;
                    if (after != null) after.run();
                })
                .setNegativeButton("退到后台", (d, w) -> {
                    t.killAfter = false;
                    if (after != null) after.run();
                })
                .setCancelable(false)
                .show();
    }

    /** 算出「HH:mm–HH:mm」形式的浮动区间，越界自动回绕到前一天/后一天。 */
    private String windowOf(Task t, int jitter) {
        int base = t.hour * 60 + t.minute;
        int a = ((base - jitter) % 1440 + 1440) % 1440;
        int b = ((base + jitter) % 1440 + 1440) % 1440;
        return String.format(Locale.US, "%02d:%02d–%02d:%02d", a / 60, a % 60, b / 60, b % 60);
    }

    private void pickApp(final Task t, final boolean thenCommit) {
        final List<Map.Entry<String, String>> apps = listLaunchableApps();
        if (apps.isEmpty()) {
            toast("没有找到可启动的应用");
            return;
        }
        String[] names = new String[apps.size()];
        for (int i = 0; i < apps.size(); i++) {
            names[i] = apps.get(i).getValue();
        }
        new AlertDialog.Builder(this)
                .setTitle("选择到点后启动的应用")
                .setItems(names, (d, which) -> {
                    t.targetPackage = apps.get(which).getKey();
                    t.targetLabel = apps.get(which).getValue();
                    if (thenCommit) {
                        if (t.action == Task.ACTION_LAUNCH_THEN_LOCK) {
                            askDelay(t, () -> askKill(t, () -> finishEdit(t)));
                        } else {
                            finishEdit(t);
                        }
                    } else {
                        Store.save(MainActivity.this, tasks);
                        Scheduler.rearm(MainActivity.this, t);
                        reload();
                        toast("目标应用已改为 " + t.targetLabel);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void commit(Task t) {
        newTaskMode = false;
        boolean replaced = false;
        for (int i = 0; i < tasks.size(); i++) {
            if (tasks.get(i).id.equals(t.id)) {
                tasks.set(i, t);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            tasks.add(t);
        }
        sortTasks();
        Store.save(this, tasks);
        Scheduler.rearm(this, t);
        reload();
        toast("已保存　" + t.timeText() + (t.hasJitter() ? " " + t.jitterText() : "")
                + "　" + t.actionText());
    }

    private void confirmDelete(final Task t) {
        new AlertDialog.Builder(this)
                .setTitle("删除这个任务？")
                .setMessage(t.timeText() + "　" + t.actionText())
                .setPositiveButton("删除", (d, w) -> {
                    for (int i = 0; i < tasks.size(); i++) {
                        if (tasks.get(i).id.equals(t.id)) {
                            tasks.remove(i);
                            break;
                        }
                    }
                    selected.remove(t.id);
                    Store.save(this, tasks);
                    Scheduler.cancel(this, t);
                    reload();
                    toast("已删除");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showTaskMenu(final Task t) {
        final String[] items = {
                "修改时间",
                "修改动作类型",
                "选择启动的应用",
                "修改延时秒数",
                "修改随机浮动（±分钟）",
                t.killAfter ? "结束后处理：结束应用 ✓（点此改为退到后台）"
                        : "结束后处理：退到后台 ✓（点此改为结束应用）",
                "删除"
        };
        new AlertDialog.Builder(this)
                .setTitle(t.timeText() + (t.hasJitter() ? " " + t.jitterText() : "")
                        + "　" + t.actionText())
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0:
                            pickTime(t, false);
                            break;
                        case 1:
                            pickActionForEdit(t);
                            break;
                        case 2:
                            if (t.action == Task.ACTION_LOCK) {
                                toast("锁屏任务不需要指定应用");
                            } else {
                                pickApp(t, false);
                            }
                            break;
                        case 3:
                            if (t.action != Task.ACTION_LAUNCH_THEN_LOCK) {
                                toast("只有「延时后回桌面锁屏」这一动作需要设置延时");
                            } else {
                                askDelay(t, () -> commit(t));
                            }
                            break;
                        case 4:
                            askJitter(t, () -> commit(t));
                            break;
                        case 5:
                            if (t.action != Task.ACTION_LAUNCH_THEN_LOCK) {
                                toast("只有「延时后回桌面锁屏」这一动作才会结束应用");
                            } else {
                                t.killAfter = !t.killAfter;
                                // 已挂起的闹钟里存的是旧的 EXTRA_KILL，
                                // 必须重排一次新配置才会在下次触发时生效。
                                commit(t);
                            }
                            break;
                        case 6:
                            confirmDelete(t);
                            break;
                        default:
                            break;
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void pickActionForEdit(final Task t) {
        final String[] acts = {
                "解锁并启动指定应用",
                "解锁 → 启动应用 → 延时后关闭应用并锁屏",
                "仅解锁（不启动应用）",
                "锁屏"
        };
        new AlertDialog.Builder(this)
                .setTitle("改成什么动作？")
                .setItems(acts, (d, which) -> {
                    switch (which) {
                        case 0:
                            t.action = Task.ACTION_UNLOCK_LAUNCH;
                            commit(t);
                            break;
                        case 1:
                            t.action = Task.ACTION_LAUNCH_THEN_LOCK;
                            if (t.targetPackage == null || t.targetPackage.isEmpty()) {
                                pickApp(t, true);
                            } else {
                                askDelay(t, () -> commit(t));
                            }
                            break;
                        case 2:
                            t.action = Task.ACTION_UNLOCK_ONLY;
                            t.targetPackage = "";
                            t.targetLabel = "";
                            commit(t);
                            break;
                        case 3:
                            t.action = Task.ACTION_LOCK;
                            t.targetPackage = "";
                            t.targetLabel = "";
                            commit(t);
                            break;
                        default:
                            break;
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ============================ 批量操作 ============================

    private void batchPickApp() {
        final List<Task> sel = selectedTasks();
        if (sel.isEmpty()) {
            toast("请先选择任务");
            return;
        }

        int lockCount = 0;
        for (Task t : sel) {
            if (t.action == Task.ACTION_LOCK) lockCount++;
        }

        final List<Map.Entry<String, String>> apps = listLaunchableApps();
        if (apps.isEmpty()) {
            toast("没有找到可启动的应用");
            return;
        }
        String[] names = new String[apps.size()];
        for (int i = 0; i < apps.size(); i++) {
            names[i] = apps.get(i).getValue();
        }

        // 注意：这里不能同时用 setMessage + setItems。
        // MIUI 的 AlertDialog 在两者并存时会只显示 message，把应用列表整个吞掉，
        // 所以说明文字并进标题。
        String title = "为 " + sel.size() + " 条任务选择应用";
        if (lockCount > 0) {
            title += "（" + lockCount + " 条锁屏任务会跳过）";
        }

        new AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(names, (d, which) -> {
                    String pkg = apps.get(which).getKey();
                    String label = apps.get(which).getValue();
                    int changed = 0, skipped = 0;
                    for (Task t : sel) {
                        if (t.action == Task.ACTION_LOCK) {
                            skipped++;
                            continue;
                        }
                        t.targetPackage = pkg;
                        t.targetLabel = label;
                        if (t.action == Task.ACTION_UNLOCK_ONLY) {
                            t.action = Task.ACTION_UNLOCK_LAUNCH;
                        }
                        Scheduler.rearm(this, t);
                        changed++;
                    }
                    Store.save(this, tasks);
                    reload();
                    toast("已更新 " + changed + " 条"
                            + (skipped > 0 ? "，跳过 " + skipped + " 条锁屏任务" : "")
                            + " → " + label);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void batchDelay() {
        final List<Task> sel = selectedTasks();
        if (sel.isEmpty()) {
            toast("请先选择任务");
            return;
        }
        int n = 0;
        for (Task t : sel) {
            if (t.action == Task.ACTION_LAUNCH_THEN_LOCK) n++;
        }
        if (n == 0) {
            toast("所选任务都不是「延时后回桌面锁屏」动作，无需设置延时");
            return;
        }

        askInt("批量修改延时（秒）",
                "将对 " + n + " 条「延时后回桌面锁屏」任务生效，范围 1-"
                        + Task.MAX_DELAY_SECONDS + "。",
                Task.DEFAULT_DELAY_SECONDS, 1, Task.MAX_DELAY_SECONDS,
                v -> {
                    int c = 0;
                    for (Task t : sel) {
                        if (t.action != Task.ACTION_LAUNCH_THEN_LOCK) continue;
                        t.delaySeconds = v;
                        Scheduler.rearm(this, t);
                        c++;
                    }
                    Store.save(this, tasks);
                    reload();
                    toast("已把 " + c + " 条任务的延时改为 " + v + " 秒");
                });
    }

    private void batchJitter() {
        final List<Task> sel = selectedTasks();
        if (sel.isEmpty()) {
            toast("请先选择任务");
            return;
        }

        askInt("批量设置随机浮动（±分钟）",
                "0 = 全部恢复准点。以 5 为例：这 " + sel.size()
                        + " 条任务分别在自己的时间点前后 5 分钟内随机触发，每天重新随机。",
                0, 0, Task.MAX_JITTER_MINUTES,
                v -> {
                    for (Task t : sel) {
                        t.jitterMinutes = v;
                        Scheduler.rearm(this, t);
                    }
                    Store.save(this, tasks);
                    reload();
                    toast(v == 0
                            ? ("已取消 " + sel.size() + " 条任务的随机浮动")
                            : ("已为 " + sel.size() + " 条任务设置 ±" + v + " 分钟浮动"));
                });
    }

    private List<Map.Entry<String, String>> listLaunchableApps() {
        Map<String, String> uniq = new LinkedHashMap<>();
        try {
            PackageManager pm = getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
            for (ResolveInfo ri : ris) {
                if (ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                if (getPackageName().equals(pkg)) continue;
                if (uniq.containsKey(pkg)) continue;
                CharSequence lbl = ri.loadLabel(pm);
                String name = (lbl == null || lbl.length() == 0) ? pkg : lbl.toString().trim();
                uniq.put(pkg, name);
            }
        } catch (Exception ignored) {
        }
        List<Map.Entry<String, String>> out = new ArrayList<>(uniq.entrySet());
        Collections.sort(out, new Comparator<Map.Entry<String, String>>() {
            @Override
            public int compare(Map.Entry<String, String> a, Map.Entry<String, String> b) {
                return a.getValue().compareToIgnoreCase(b.getValue());
            }
        });
        return out;
    }

    // ============================ 立即测试 ============================

    private void runTest(final boolean unlock) {
        if (unlock) {
            toast("5 秒后执行解锁。请现在按电源键息屏，观察屏幕能否自动点亮解锁");
        } else {
            toast("5 秒后执行锁屏");
        }
        RunLog.write(this, "手动测试：" + (unlock ? "解锁" : "锁屏"));
        handler.postDelayed(() -> {
            if (unlock) {
                AlarmReceiver.doUnlock(this, "", Task.ACTION_UNLOCK_ONLY, 0, false, null);
            } else {
                AlarmReceiver.doLock(this);
            }
        }, 5000L);
    }

    // ============================ 工具 ============================

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private String hhmmss(long millis) {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(millis));
    }

    private GradientDrawable card(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(12));
        return d;
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ============================ 列表适配器 ============================

    private class TaskAdapter extends BaseAdapter {

        @Override
        public int getCount() {
            return tasks.size();
        }

        @Override
        public Object getItem(int position) {
            return tasks.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            final Task t = tasks.get(position);

            LinearLayout row = new LinearLayout(MainActivity.this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(16), dp(14), dp(12), dp(14));
            row.setMinimumHeight(dp(74));
            row.setBackground(card(t.enabled ? Color.WHITE : 0xFFE9ECF1));

            if (selecting) {
                CheckBox cb = new CheckBox(MainActivity.this);
                cb.setChecked(selected.contains(t.id));
                cb.setClickable(false);
                cb.setFocusable(false);
                row.addView(cb, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }

            LinearLayout col = new LinearLayout(MainActivity.this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setLayoutParams(new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            LinearLayout timeRow = new LinearLayout(MainActivity.this);
            timeRow.setOrientation(LinearLayout.HORIZONTAL);
            timeRow.setGravity(Gravity.CENTER_VERTICAL);

            TextView time = new TextView(MainActivity.this);
            time.setText(t.timeText());
            time.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
            time.setTypeface(Typeface.DEFAULT_BOLD);
            time.setTextColor(t.enabled ? 0xFF1B2436 : 0xFF9AA3B2);
            time.setIncludeFontPadding(false);
            timeRow.addView(time);

            if (t.hasJitter()) {
                TextView badge = new TextView(MainActivity.this);
                badge.setText(t.jitterText());
                badge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                badge.setTextColor(t.enabled ? 0xFF8A5A00 : 0xFFB4A894);
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(t.enabled ? 0xFFFFF0D2 : 0xFFEDEAE2);
                bg.setCornerRadius(dp(6));
                badge.setBackground(bg);
                badge.setPadding(dp(6), dp(2), dp(6), dp(2));
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                blp.leftMargin = dp(8);
                timeRow.addView(badge, blp);
            }

            TextView desc = new TextView(MainActivity.this);
            desc.setText(t.actionText());
            desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            desc.setTextColor(t.enabled ? 0xFF5B6577 : 0xFFA8B0BC);
            desc.setPadding(0, dp(4), 0, 0);

            col.addView(timeRow);
            col.addView(desc);

            // 「下次执行」显示的是已经落到 AlarmManager 上的真实触发时刻，
            // 随机浮动已经算进去了，所以它和实际执行时间完全一致。
            if (t.enabled) {
                TextView next = new TextView(MainActivity.this);
                next.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
                next.setPadding(0, dp(3), 0, 0);
                long now = System.currentTimeMillis();
                if (t.armedFireAt > now) {
                    String s = "下次 " + hhmmss(t.armedFireAt);
                    if (t.hasJitter()) {
                        s += "　浮动 " + t.windowText();
                    }
                    next.setText(s);
                    next.setTextColor(0xFF2C6BAA);
                } else {
                    next.setText("下次 待排期");
                    next.setTextColor(0xFF9AA3B2);
                }
                col.addView(next);
            }

            Switch sw = new Switch(MainActivity.this);
            sw.setChecked(t.enabled);
            sw.setVisibility(selecting ? View.GONE : View.VISIBLE);
            sw.setOnCheckedChangeListener((buttonView, isChecked) -> {
                t.enabled = isChecked;
                Store.save(MainActivity.this, tasks);
                Scheduler.rearm(MainActivity.this, t);
                // 用 reload 而不是 notifyDataSetChanged：开关会改变「下次执行」那一行，
                // 必须重新从 prefs 读回刚写入的排期结果。
                reload();
            });

            row.addView(col);
            row.addView(sw);

            row.setOnClickListener(v -> {
                if (selecting) {
                    if (!selected.remove(t.id)) {
                        selected.add(t.id);
                    }
                    notifyDataSetChanged();
                    updateHint();
                } else {
                    showTaskMenu(t);
                }
            });
            row.setOnLongClickListener(v -> {
                if (!selecting) {
                    setSelecting(true);
                    selected.add(t.id);
                    notifyDataSetChanged();
                    updateHint();
                    return true;
                }
                return false;
            });

            return row;
        }
    }
}
