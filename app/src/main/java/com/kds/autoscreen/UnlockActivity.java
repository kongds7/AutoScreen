package com.kds.autoscreen;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;

/**
 * 真正执行「解锁」的界面。它本身不可见（透明、无动画），只做五件事：
 *  1. 让窗口能显示在锁屏之上并点亮屏幕；
 *  2. 请求系统移除 Keyguard（无密码时会立即成功，不弹任何输入框）；
 *  3. 回桌面停留几秒，等 Wi-Fi 从休眠中重连上、并确认定位已开启
 *     （打卡同时依赖网络和定位，缺一个都会失败）；
 *  4. 启动用户指定的目标 App；
 *  5. 自行退出，把屏幕交给目标 App。
 */
public class UnlockActivity extends Activity {

    /** 解锁后在桌面停留的时长：给 Wi-Fi 重连留时间。 */
    private static final long DWELL_MS = 5000L;
    /** 停留 5 秒后若仍未就绪（没网或定位关着），最多再等这么久（每秒探一次），到点无论如何都继续。 */
    private static final long NET_WAIT_MAX_MS = 15000L;
    /** 收尾余量：拉起 App 之后的 delay + 点击 force-stop + 锁屏。 */
    private static final long TAIL_MS = 35000L;
    /**
     * 定位预热的最长等待。打卡既要求定位开关是开的，也要求系统里有一个可信的
     * 定位结果。手机静止几小时后系统会丢弃旧缓存，目标 App 此时自己发起冷定位，
     * 往往五六秒内收敛不了，拿到空结果就判定「不在打卡范围」。
     * 这里在拉起 App 之前主动要一次定位，把缓存填上，App 启动后即可瞬时命中。
     */
    private static final long LOC_WARM_MS = 8000L;
    /** 缓存定位超过这个年龄就认为不可信，需要重新获取。 */
    private static final long LOC_FRESH_MS = 180000L;
    /** 精度优于该值（米）即视为可用。 */
    private static final float LOC_GOOD_ACCURACY_M = 200f;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean proceeded = false;
    private long netWaitedMs = 0L;
    private int kgAttempt = 0;
    private long lastIntentAt = 0L;
    private Runnable screenHoldWatchdog;
    private PowerManager.WakeLock wakeLock;

    private LocationManager locManager;
    private LocationListener locListener;
    private long warmStartedAt = 0L;
    private boolean warmDone = false;
    private float lastAccuracy = 0f;

    private int action = Task.ACTION_UNLOCK_ONLY;
    private int delaySeconds = Task.DEFAULT_DELAY_SECONDS;
    private boolean killAfter = true;
    private String currentTaskId = null;
    private String currentTarget = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                        | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                        | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // 铺一层全屏透明 View。
        // 之前用 1x1 尺寸，会让窗口在 WindowManager 侧被判定为「几乎无内容」，
        // 影响 callingUidHasAnyVisibleWindow 的判定，进而导致后续 startActivity 被 BAL 拦掉。
        View filler = new View(this);
        setContentView(filler);

        currentTaskId = getIntent().getStringExtra(Scheduler.EXTRA_ID);
        action = getIntent().getIntExtra(Scheduler.EXTRA_ACTION, Task.ACTION_UNLOCK_ONLY);
        delaySeconds = getIntent().getIntExtra(Scheduler.EXTRA_DELAY, Task.DEFAULT_DELAY_SECONDS);
        killAfter = getIntent().getBooleanExtra(Scheduler.EXTRA_KILL, true);
        final String target = getIntent().getStringExtra(Scheduler.EXTRA_TARGET);
        currentTarget = target == null ? "" : target;
        Log.i(Scheduler.TAG, "UnlockActivity onCreate, target=" + target
                + " action=" + action + " delay=" + delaySeconds + " killAfter=" + killAfter
                + " task=" + currentTaskId);

        // 必须全程持锁，不能只在「屏幕本来关着」时持锁。
        // 实测（小米 10 / HyperOS 1.0）：唤醒屏幕后约 10.7 秒系统会以
        // 「Going to sleep due to timeout」熄屏，与设置里的 5 分钟熄屏无关
        // （锁屏窗口把超时覆盖成了 10 秒）；熄屏后无障碍拿不到窗口树
        // （AccessibilityWindowsPopulator 报 displayInfo is null），点不到「结束运行」。
        // 注意这里这个 WakeLock 保不住屏幕（SCREEN_BRIGHT 从 API 17 起按 PARTIAL 处理），
        // 真正钉住屏幕的是 startFlow() 里调用的 OverlayHolder.holdScreen()。
        lastIntentAt = System.currentTimeMillis();
        startFlow(target);
    }

    /**
     * 一次流程的统一入口：持锁 + 钉住屏幕 + 解除锁屏，三条路径（onCreate / onNewIntent）
     * 都必须走这里。
     *
     * 历史教训：onNewIntent 分支曾经漏掉解除锁屏，只做了「持锁 + 300ms 后继续」。
     * 由于本 Activity 常驻不销毁，实际绝大多数触发走的都是 onNewIntent，
     * 于是锁屏一直挂着，回桌面后锁屏重新占据前台，它的 10 秒熄屏覆盖值把屏幕弄黑，
     * 无障碍拿不到窗口树，08:46 那次就这样失败。
     */
    private void startFlow(final String target) {
        acquireFlowWakeLock(flowHoldMs());
        OverlayHolder.holdScreen(this);
        // 看门狗：只是异常情况的兜底，必须晚于整条流程。
        // 之前把时长设成 flowHoldMs，结果上一轮的延时消息在下一次流程中途才被唤醒执行，
        // 把当前这一轮的常亮窗提前撤掉了（日志里表现为「点击『结束运行』后 0.6 秒窗就没了」）。
        // 每轮先撤掉上一轮的看门狗，再以一个明显更长的时限重挂。
        if (screenHoldWatchdog != null) {
            handler.removeCallbacks(screenHoldWatchdog);
            screenHoldWatchdog = null;
        }
        screenHoldWatchdog = OverlayHolder::releaseScreenHold;
        handler.postDelayed(screenHoldWatchdog, flowHoldMs() + 60000L);
        // 本 Activity 会跨轮复用，定位预热状态必须每轮清空
        stopLocationWarmUp();
        warmStartedAt = 0L;
        warmDone = false;
        kgAttempt = 0;
        ensureUnlocked(target);
    }

    /**
     * 反复请求解除锁屏，直到系统确实报「已解锁」为止（最多 5 次，间隔 600ms）。
     * 以前只请求一次，回调没来就直接继续，锁屏还在时后续步骤全部白做。
     */
    private void ensureUnlocked(final String target) {
        if (proceeded) return;

        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        if (km == null || Build.VERSION.SDK_INT < 26) {
            handler.postDelayed(() -> proceed(target), 300L);
            return;
        }
        if (!km.isKeyguardLocked()) {
            if (kgAttempt == 0) {
                Log.i(Scheduler.TAG, "keyguard already unlocked");
                RunLog.write(this, "屏幕已解锁，直接执行");
            } else {
                Log.i(Scheduler.TAG, "keyguard unlocked after " + kgAttempt + " attempt(s)");
                RunLog.write(this, "解锁成功");
            }
            proceed(target);
            return;
        }
        if (kgAttempt >= 5) {
            Log.w(Scheduler.TAG, "keyguard STILL locked after " + kgAttempt + " attempts");
            RunLog.write(this, "解锁未成功（锁屏仍在前台），继续执行");
            proceed(target);
            return;
        }

        kgAttempt++;
        Log.i(Scheduler.TAG, "request dismiss keyguard, attempt " + kgAttempt);
        try {
            km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
                @Override
                public void onDismissSucceeded() {
                    Log.i(Scheduler.TAG, "keyguard dismiss callback SUCCESS");
                    handler.postDelayed(() -> ensureUnlocked(target), 200L);
                }

                @Override
                public void onDismissError() {
                    Log.w(Scheduler.TAG, "keyguard dismiss callback ERROR");
                }

                @Override
                public void onDismissCancelled() {
                    Log.w(Scheduler.TAG, "keyguard dismiss callback CANCELLED");
                }
            });
        } catch (Throwable e) {
            Log.e(Scheduler.TAG, "requestDismissKeyguard threw", e);
        }

        // 不依赖回调：600ms 后自己再检查一次状态，没解开就再来一轮
        handler.postDelayed(() -> {
            if (!proceeded) ensureUnlocked(target);
        }, 600L);
    }

    /** 持有屏幕常亮锁，保证「开应用 → 延时 → 结束应用」全程屏幕不灭。 */
    private void acquireFlowWakeLock(long holdMs) {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            wakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "autoscreen:flow");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(holdMs);
            Log.i(Scheduler.TAG, "flow wake lock held " + (holdMs / 1000) + "s, interactive="
                    + pm.isInteractive());
        } catch (Throwable e) {
            Log.w(Scheduler.TAG, "flow wake lock failed", e);
        }
    }

    private void proceed(final String target) {
        if (proceeded) return;
        proceeded = true;

        // 双保险：正常情况下 AlarmReceiver 在拉起本界面之前已经排好了下一天，
        // 这里再排一次做兜底。applyAll 现在是幂等的——已消费的基准会被
        // Task.lastBaseMillis 挡掉并顺延一天，不会造成重复触发。
        try {
            Scheduler.applyAll(this);
            Log.i(Scheduler.TAG, "reschedule (idempotent) done");
        } catch (Exception e) {
            Log.e(Scheduler.TAG, "reschedule failed", e);
        }

        netWaitedMs = 0L;
        if (target == null || target.isEmpty()) {
            // 只解锁的任务不需要等网络，直接收尾
            handler.postDelayed(() -> launch(target), 250L);
            return;
        }

        // 打卡除了要能上网，还要求系统定位处于开启状态。
        // 定位被关掉时先尝试直接打开（需要 WRITE_SECURE_SETTINGS，用 adb 授权一次即可）。
        ensureLocationOn(" before dwell");

        // 定位预热：趁「回桌面等 Wi-Fi」的 5 秒同步去要一次定位。
        // 这一步放在最前面，是因为它和目标 App 的启动无关，可以完全藏在等待期里。
        beginLocationWarmUp();

        // 解锁完成 → 先回桌面停 5 秒，等 Wi-Fi 从休眠里重连上来。
        // 夜间锁屏久了系统会断掉 Wi-Fi，此时直接拉起飞书等于让它在离线状态下
        // 冷启动，打卡请求发不出去。回桌面这一步只负责让屏幕亮着、等网络。
        OverlayHolder.ensure(this);
        AlarmReceiver.goHome(this);
        Log.i(Scheduler.TAG, "dwell on home " + (DWELL_MS / 1000) + "s, " + readyState());
        RunLog.write(this, "回到桌面等待 " + (DWELL_MS / 1000) + "s（网络 "
                + describeNetwork() + "，定位 " + locationText() + "）");
        handler.postDelayed(this::waitReadyThenLaunch, DWELL_MS);
    }

    /** 停留结束后：网络与定位都就绪就立刻拉起目标 App，否则每秒探一次，最多再等 15 秒。 */
    private void waitReadyThenLaunch() {
        boolean net = hasValidatedNetwork();
        boolean loc = isLocationReady();
        if (!loc) {
            // 有的机型在熄屏/省电时会临时撤掉定位，这里再补一次
            ensureLocationOn(" while waiting");
            loc = isLocationReady();
        }
        if (net && loc) {
            Log.i(Scheduler.TAG, "ready after " + (DWELL_MS + netWaitedMs) / 1000 + "s ("
                    + readyState() + ") -> warm location then launch " + currentTarget);
            RunLog.write(this, "网络与定位就绪（" + (DWELL_MS + netWaitedMs) / 1000 + "s）");
            waitWarmThenLaunch();
            return;
        }
        if (netWaitedMs >= NET_WAIT_MAX_MS) {
            Log.w(Scheduler.TAG, "not ready after " + (DWELL_MS + netWaitedMs) / 1000 + "s ("
                    + readyState() + "), launch anyway");
            RunLog.write(this, "等了 " + (DWELL_MS + netWaitedMs) / 1000
                    + "s 仍未就绪（网络 " + describeNetwork() + "，定位 " + locationText()
                    + "），仍启动 " + appName(currentTarget));
            launch(currentTarget);
            return;
        }
        netWaitedMs += 1000L;
        Log.i(Scheduler.TAG, "not ready (" + readyState() + "), wait +1s ["
                + netWaitedMs / 1000 + "/" + NET_WAIT_MAX_MS / 1000 + "]");
        handler.postDelayed(this::waitReadyThenLaunch, 1000L);
    }

    /**
     * 定位预热：把系统里的定位结果准备好。
     *
     * 背景：小米 10 静置两三小时后定位缓存会失效，此时目标 App 自己发起定位，
     * 实测只争取到 5 秒左右（GPS 冷启动远不够），拿到空结果就按「不在范围」处理，
     * 打卡因此失败。这里在拉起 App 之前主动要一次定位，把缓存填上。
     *
     * 判断顺序：
     *  1. 已有新鲜缓存（3 分钟内）→ 直接用，不浪费时间；
     *  2. 否则同时挂 NETWORK 与 GPS 两个 provider，等一个精度可接受的 fix；
     *  3. 最多等 LOC_WARM_MS，超时也照样往下走（宁可慢几秒，不能卡死流程）。
     */
    private void beginLocationWarmUp() {
        warmStartedAt = System.currentTimeMillis();
        warmDone = false;
        lastAccuracy = 0f;

        Location cached = bestLastKnown();
        if (cached != null && warmStartedAt - cached.getTime() <= LOC_FRESH_MS) {
            warmDone = true;
            long age = (warmStartedAt - cached.getTime()) / 1000L;
            Log.i(Scheduler.TAG, "location cache fresh, age=" + age + "s acc="
                    + cached.getAccuracy() + " from " + cached.getProvider());
            RunLog.write(this, "定位缓存新鲜（" + age + "s 前），无需预热");
            return;
        }

        try {
            locManager = (LocationManager) getSystemService(LOCATION_SERVICE);
            if (locManager == null) {
                warmDone = true;
                return;
            }
            locListener = new LocationListener() {
                @Override
                public void onLocationChanged(Location location) {
                    onLocationFix(location);
                }

                @Override
                public void onStatusChanged(String provider, int status, Bundle extras) {
                }

                @Override
                public void onProviderEnabled(String provider) {
                }

                @Override
                public void onProviderDisabled(String provider) {
                }
            };

            boolean any = false;
            if (providerEnabled(LocationManager.NETWORK_PROVIDER)) {
                locManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER,
                        0L, 0f, locListener, Looper.getMainLooper());
                any = true;
            }
            if (providerEnabled(LocationManager.GPS_PROVIDER)) {
                locManager.requestLocationUpdates(LocationManager.GPS_PROVIDER,
                        0L, 0f, locListener, Looper.getMainLooper());
                any = true;
            }
            if (!any) {
                warmDone = true;
                Log.w(Scheduler.TAG, "location warm-up skipped: no enabled provider");
                RunLog.write(this, "定位预热跳过：没有可用的定位来源");
                return;
            }
            Log.i(Scheduler.TAG, "location warm-up started, cacheAge="
                    + (cached == null ? "none" : (warmStartedAt - cached.getTime()) / 1000L + "s"));
            RunLog.write(this, "定位预热开始（最多 " + (LOC_WARM_MS / 1000) + "s）");
        } catch (SecurityException e) {
            warmDone = true;
            Log.w(Scheduler.TAG, "location warm-up denied (permission not granted): " + e);
            RunLog.write(this, "定位预热不可用：未授予定位权限（可用 adb pm grant 补上）");
        } catch (Throwable e) {
            warmDone = true;
            Log.w(Scheduler.TAG, "location warm-up failed: " + e, e);
            RunLog.write(this, "定位预热失败：" + e.getClass().getSimpleName());
        }
    }

    /** 收到定位回调：精度够用就立刻收工，否则继续等更好的结果。 */
    private void onLocationFix(Location loc) {
        if (warmDone || loc == null) return;
        float acc = loc.getAccuracy();
        long cost = (System.currentTimeMillis() - warmStartedAt) / 1000L;
        if (acc > 0f) lastAccuracy = acc;
        boolean good = acc > 0f && acc <= LOC_GOOD_ACCURACY_M;
        Log.i(Scheduler.TAG, "location fix from " + loc.getProvider()
                + " acc=" + acc + "m after " + cost + "s good=" + good);
        if (!good) return;
        warmDone = true;
        stopLocationWarmUp();
        RunLog.write(this, "定位预热完成（" + cost + "s，精度约 " + Math.round(acc) + "m）");
    }

    /** 预热窗口内的等待循环：完成或超时就往下走。 */
    private void waitWarmThenLaunch() {
        if (warmDone || warmStartedAt == 0L) {
            launch(currentTarget);
            return;
        }
        long left = LOC_WARM_MS - (System.currentTimeMillis() - warmStartedAt);
        if (left <= 0L) {
            warmDone = true;
            float acc = lastAccuracy;
            stopLocationWarmUp();
            Log.w(Scheduler.TAG, "location warm-up timeout after " + (LOC_WARM_MS / 1000)
                    + "s, lastAcc=" + acc);
            RunLog.write(this, "定位预热超时（" + (LOC_WARM_MS / 1000) + "s，精度约 "
                    + (acc > 0 ? Math.round(acc) + "m" : "未知") + "），仍启动 "
                    + appName(currentTarget));
            launch(currentTarget);
            return;
        }
        handler.postDelayed(this::waitWarmThenLaunch, Math.min(left, 400L));
    }

    private void stopLocationWarmUp() {
        if (locManager != null && locListener != null) {
            try {
                locManager.removeUpdates(locListener);
            } catch (Throwable ignored) {
            }
        }
        locListener = null;
    }

    private boolean providerEnabled(String provider) {
        try {
            return locManager != null && locManager.isProviderEnabled(provider);
        } catch (Throwable e) {
            return false;
        }
    }

    /** 取所有已启用 provider 里最新的一个已知位置。 */
    private Location bestLastKnown() {
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            if (lm == null) return null;
            Location best = null;
            for (String p : lm.getProviders(true)) {
                Location l;
                try {
                    l = lm.getLastKnownLocation(p);
                } catch (Throwable e) {
                    continue;
                }
                if (l == null) continue;
                if (best == null || l.getTime() > best.getTime()) best = l;
            }
            return best;
        } catch (Throwable e) {
            return null;
        }
    }

    /** 一行日志同时给出网络与定位状态。 */
    private String readyState() {
        return "net=" + describeNetwork() + " loc=" + describeLocation();
    }

    private int locationMode() {
        try {
            return Settings.Secure.getInt(getContentResolver(), Settings.Secure.LOCATION_MODE, 0);
        } catch (Throwable e) {
            return -1;
        }
    }

    /** 系统定位是否可用。0=关闭，1=仅设备，2=省电，3=高精度。 */
    private boolean isLocationReady() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
                if (lm != null && lm.isLocationEnabled()) return true;
            }
        } catch (Throwable ignored) {
        }
        return locationMode() > 0;
    }

    private String describeLocation() {
        int mode = locationMode();
        switch (mode) {
            case 0: return "off";
            case 1: return "device";
            case 2: return "battery";
            case 3: return "high";
            default: return "mode=" + mode;
        }
    }

    /** 定位模式的中文短描述，用于手机端运行记录。 */
    private String locationText() {
        int mode = locationMode();
        switch (mode) {
            case 0: return "关闭";
            case 1: return "仅设备";
            case 2: return "省电";
            case 3: return "高精度";
            default: return "未知";
        }
    }

    /** 包名转成应用名，让记录更好读。 */
    private String appName(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "（无）";
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            CharSequence l = pm.getApplicationLabel(
                    pm.getApplicationInfo(pkg, 0));
            if (l != null && l.length() > 0) return l.toString();
        } catch (Throwable ignored) {
        }
        return pkg;
    }

    /**
     * 定位关着时直接把它打开。
     *
     * 走 Settings.Secure.LOCATION_MODE 需要 WRITE_SECURE_SETTINGS（签名级权限），
     * 普通安装拿不到，但 debug 包可以用 adb 授权一次：
     *   adb shell pm grant com.kds.autoscreen android.permission.WRITE_SECURE_SETTINGS
     * 覆盖安装不会丢这个授权。没有授权时只记日志，不影响主流程。
     */
    private void ensureLocationOn(String where) {
        int mode = locationMode();
        if (mode != 0) {
            Log.i(Scheduler.TAG, "location ok (mode=" + mode + ")" + where);
            return;
        }
        Log.w(Scheduler.TAG, "location OFF" + where + " -> try enable");
        try {
            boolean ok = Settings.Secure.putInt(getContentResolver(),
                    Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_HIGH_ACCURACY);
            Log.i(Scheduler.TAG, "location enable putInt ok=" + ok
                    + " now mode=" + locationMode());
            if (locationMode() != 0) {
                RunLog.write(this, "定位原本关闭 → 已自动打开（高精度）");
            } else {
                RunLog.write(this, "定位关闭且无法自动打开（缺少系统设置写入权限）");
            }
        } catch (Throwable e) {
            Log.e(Scheduler.TAG, "location enable FAILED (need WRITE_SECURE_SETTINGS): " + e);
            RunLog.write(this, "定位关闭且无法自动打开：" + e.getClass().getSimpleName());
        }
    }

    /** 当前活动网络是否真能上网。只连上 Wi-Fi 但拿不到验证也算不可用。 */
    private boolean hasValidatedNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            return c != null
                    && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        } catch (Throwable e) {
            return false;
        }
    }

    private String describeNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return "unknown";
            Network n = cm.getActiveNetwork();
            if (n == null) return "none";
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            if (c == null) return "none";
            String type = c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "wifi"
                    : c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "cell" : "other";
            return type + (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    ? "/validated" : "/unvalidated");
        } catch (Throwable e) {
            return "err";
        }
    }

    /** 唤醒锁时长必须覆盖「桌面停留 + 等网络 + 定位预热 + delay + 收尾」。 */
    private long flowHoldMs() {
        return Math.max(1, delaySeconds) * 1000L + DWELL_MS + NET_WAIT_MAX_MS
                + LOC_WARM_MS + TAIL_MS;
    }

    private void launch(String target) {
        // 定位预热到此为止：fix 已经进系统缓存，继续挂着监听只会白耗电
        warmDone = true;
        stopLocationWarmUp();
        if (target == null || target.isEmpty()) {
            Log.i(Scheduler.TAG, "no target app, unlock only");
            RunLog.write(this, "仅解锁，未指定目标应用");
            handler.postDelayed(this::finishAndRemoveTask, 400L);
            return;
        }
        try {
            Intent li = getPackageManager().getLaunchIntentForPackage(target);
            Log.i(Scheduler.TAG, "launchIntent for " + target + " = " + li);
            if (li != null) {
                li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                startActivity(li);
                Log.i(Scheduler.TAG, "startActivity returned ok for " + target);
                RunLog.write(this, "已启动 " + appName(target));
            } else {
                Log.w(Scheduler.TAG, "no launch intent for " + target);
                RunLog.write(this, "启动失败：找不到 " + appName(target) + " 的启动入口");
            }
        } catch (Throwable e) {
            Log.e(Scheduler.TAG, "launch target FAILED: " + e, e);
            RunLog.write(this, "启动 " + appName(target) + " 失败：" + e);
        }

        if (action == Task.ACTION_LAUNCH_THEN_LOCK) {
            // 本 Activity 暂不退出：保持进程与 1x1 悬浮窗存活，
            // 延时到点后再执行「回桌面 → 结束应用 → 锁屏」。
            int ms = Math.max(1, delaySeconds) * 1000;
            Log.i(Scheduler.TAG, "will go home and lock in " + delaySeconds
                    + "s, killAfter=" + killAfter);
            handler.postDelayed(this::goHomeAndLock, ms);
        } else {
            handler.postDelayed(this::finishAndRemoveTask, 700L);
        }
    }

    /**
     * 延时结束：结束目标应用 → 回桌面 → 锁屏 → 自己退出。
     *
     * 两条路径：
     *  A. 无障碍服务可用：打开「应用信息」页，由 KillAccessibilityService 自动点
     *     「结束运行 → 确定」，这是真正的 forceStopPackage。完成后它会自己回桌面并锁屏，
     *     这里只挂一个 15 秒兜底，防止页面结构变化导致流程卡死。
     *  B. 无障碍不可用：退回原来的「回桌面 → killBackgroundProcesses → 锁屏」。
     *     注意这条路径在 MIUI 上多半杀不掉（进程有前台服务和 Activity 绑定），
     *     只是尽力而为。
     *
     * 关于路径 A 为何不先 goHome：force-stop 必须经过系统应用信息页，
     * 页面本身要占前台；先回桌面再打开设置页只会多一次跳转。
     */
    private void goHomeAndLock() {
        final boolean wantKill = killAfter && currentTarget != null && !currentTarget.isEmpty();
        RunLog.write(this, delaySeconds + "s 到 · " + (wantKill
                ? "结束 " + appName(currentTarget) : "回桌面并锁屏"));

        if (wantKill && KillAccessibilityService.isConnected()) {
            Log.i(Scheduler.TAG, "delay elapsed -> force stop via accessibility");
            OverlayHolder.ensure(this);
            // 再钉一次屏幕：万一常亮窗被上轮的看门狗提前撤掉，这里补回来
            OverlayHolder.holdScreen(this);
            KillAccessibilityService.arm(currentTarget);
            openAppDetails(currentTarget);
            handler.postDelayed(this::fallbackHomeLock, 20000L);
            return;
        }
        if (wantKill) {
            Log.w(Scheduler.TAG, "accessibility not connected -> fallback killBackgroundProcesses");
        }

        Log.i(Scheduler.TAG, "delay elapsed -> goHome");
        OverlayHolder.ensure(this);
        AlarmReceiver.goHome(this);

        handler.postDelayed(() -> {
            if (wantKill) {
                AlarmReceiver.killPackage(this, currentTarget);
            }
            handler.postDelayed(() -> {
                AlarmReceiver.doLock(this);
                OverlayHolder.releaseScreenHold();
                Log.i(Scheduler.TAG, "auto locked after delay");
                handler.postDelayed(this::finishAndRemoveTask, 300L);
            }, 400L);
        }, 1500L);
    }

    /** 打开系统「应用信息」页。MIUI 上由 com.miui.securitycenter 接管。 */
    private void openAppDetails(String pkg) {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(android.net.Uri.parse("package:" + pkg));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            Log.i(Scheduler.TAG, "app details opened for " + pkg);
        } catch (Throwable e) {
            Log.e(Scheduler.TAG, "open app details failed: " + e, e);
        }
    }

    /** 兜底：15 秒内无障碍没走完，强制收尾。 */
    private void fallbackHomeLock() {
        if (!KillAccessibilityService.claimFlowDone()) {
            Log.i(Scheduler.TAG, "fallback skipped (flow already finished)");
            return;
        }
        Log.w(Scheduler.TAG, "force-stop flow timeout -> fallback goHome+lock");
        RunLog.write(this, "结束应用流程超时 → 兜底回桌面并锁屏");
        try {
            OverlayHolder.ensure(this);
            AlarmReceiver.goHome(this);
        } catch (Throwable e) {
            Log.e(Scheduler.TAG, "fallback goHome failed", e);
        }
        handler.postDelayed(() -> {
            AlarmReceiver.doLock(this);
            OverlayHolder.releaseScreenHold();
            handler.postDelayed(this::finishAndRemoveTask, 300L);
        }, 900L);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);

        String newId = intent.getStringExtra(Scheduler.EXTRA_ID);
        long now = System.currentTimeMillis();
        // 去重必须带时间窗：全屏通知的兜底 PendingIntent 会在 1 秒内把同一个任务
        // 再拉起一次，那一次要忽略；但「同一个任务的明天那次」任务 ID 是一样的，
        // 如果只比 ID，常驻的 Activity 会把第二天的触发整条吞掉。
        if (newId != null && newId.equals(currentTaskId) && now - lastIntentAt < 20000L) {
            Log.i(Scheduler.TAG, "onNewIntent ignored (same task " + newId + ", "
                    + (now - lastIntentAt) + "ms ago)");
            return;
        }

        currentTaskId = newId;
        lastIntentAt = now;
        proceeded = false;
        action = intent.getIntExtra(Scheduler.EXTRA_ACTION, Task.ACTION_UNLOCK_ONLY);
        delaySeconds = intent.getIntExtra(Scheduler.EXTRA_DELAY, Task.DEFAULT_DELAY_SECONDS);
        killAfter = intent.getBooleanExtra(Scheduler.EXTRA_KILL, true);
        final String target = intent.getStringExtra(Scheduler.EXTRA_TARGET);
        currentTarget = target == null ? "" : target;
        Log.i(Scheduler.TAG, "onNewIntent NEW task=" + newId + " target=" + target
                + " action=" + action + " delay=" + delaySeconds + " killAfter=" + killAfter);
        // 走和 onCreate 完全一致的入口：持锁 + 钉住屏幕 + 解除锁屏。
        // 之前这里只排了 300ms 后 proceed，锁屏没解开，整条链路必然失败。
        startFlow(target);
    }

    @Override
    protected void onDestroy() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Exception ignored) {
            }
        }
        // 必须在销毁时撤掉常亮窗：它是 1x1 的系统级窗口，留着会让屏幕永不熄灭
        OverlayHolder.releaseScreenHold();
        stopLocationWarmUp();
        super.onDestroy();
    }
}
