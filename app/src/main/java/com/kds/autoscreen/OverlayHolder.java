package com.kds.autoscreen;

import android.content.Context;
import android.graphics.PixelFormat;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/**
 * 常驻一个 1x1 像素的悬浮窗。
 *
 * 为什么需要它：
 * Android 10+ 的后台启动限制（BAL）在判断「能否从后台拉起 Activity」时，核心条件之一是
 * 调用方当前是否持有可见窗口（callingUidHasAnyVisibleWindow）。
 * 系统闹钟 App 能弹界面，是因为它本身有前台窗口；普通 App 躺在后台时该字段为 false，
 * 于是 startActivity 会被 ActivityTaskManager 以
 * "Abort background activity starts" 直接中止 —— 无论有没有 SYSTEM_ALERT_WINDOW 权限。
 *
 * 这里挂一个 1x1 的透明悬浮窗，让系统认为本进程「有可见窗口」，
 * 从而满足 BAL 的豁免条件。窗口不可见、不可点、不抢焦点，对用户无感知。
 *
 * 注意：必须在检测到有实际绘制后再 startActivity，所以调用方需要留出几百毫秒。
 */
public final class OverlayHolder {

    private static View view;
    private static View holdView;

    private OverlayHolder() {
    }

    /**
     * 临时挂一个带 FLAG_KEEP_SCREEN_ON 的 1x1 窗口，用来在整条流程里「钉住」屏幕。
     *
     * 为什么不能靠 PowerManager 的 WakeLock：SCREEN_BRIGHT_WAKE_LOCK 从 API 17 起
     * 就被废弃了，新系统上按 PARTIAL_WAKE_LOCK 处理，只能保 CPU 不睡，保不住屏幕。
     * 实测（小米 10 / HyperOS 1.0）：锁屏界面会把熄屏超时强制覆盖成 10 秒
     * （dumpsys window 里 NotificationShade 的 userActivityTimeout=10000），
     * 所以我们唤醒屏幕后 10.7 秒屏幕必然又灭，而无障碍在熄屏时拿不到窗口树
     * （AccessibilityWindowsPopulator: displayInfo is null），点不到「结束运行」。
     * 带 KEEP_SCREEN_ON 的可见窗口会让 PowerManager 的 hold-screen 生效，
     * 它的优先级高于那个 10 秒覆盖值。
     *
     * 必须用完就撤：常驻会让屏幕永远不休眠，待机耗电会崩。
     */
    public static synchronized boolean holdScreen(Context ctx) {
        if (holdView != null) return true;
        if (!Settings.canDrawOverlays(ctx)) {
            Log.w(Scheduler.TAG, "holdScreen: no SYSTEM_ALERT_WINDOW permission");
            return false;
        }
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return false;

            View v = new View(ctx.getApplicationContext());
            int type = Build.VERSION.SDK_INT >= 26
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_SYSTEM_ALERT;

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    1, 1, type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = 0;
            lp.y = 0;
            lp.alpha = 0.01f;

            wm.addView(v, lp);
            holdView = v;
            Log.i(Scheduler.TAG, "holdScreen: keep-screen-on window added");
            return true;
        } catch (Throwable e) {
            Log.e(Scheduler.TAG, "holdScreen: addView failed", e);
            return false;
        }
    }

    public static synchronized void releaseScreenHold() {
        if (holdView == null) return;
        try {
            WindowManager wm = (WindowManager) holdView.getContext()
                    .getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                wm.removeViewImmediate(holdView);
            }
        } catch (Exception ignored) {
        }
        holdView = null;
        Log.i(Scheduler.TAG, "holdScreen: keep-screen-on window removed");
    }

    public static synchronized boolean isReady() {
        return view != null && view.isAttachedToWindow() && view.getWindowToken() != null;
    }

    public static synchronized boolean ensure(Context ctx) {
        if (isReady()) {
            return true;
        }
        if (!Settings.canDrawOverlays(ctx)) {
            Log.w(Scheduler.TAG, "overlay: no SYSTEM_ALERT_WINDOW permission");
            return false;
        }
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return false;

            View v = new View(ctx.getApplicationContext());
            int type = Build.VERSION.SDK_INT >= 26
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_SYSTEM_ALERT;

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    1, 1, type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = 0;
            lp.y = 0;
            // 系统级窗口不参与「应用不悬浮」判断需要非零 alpha 之外的处理，
            // 尺寸 1x1 已足够不可见，这里不设 alpha=0，避免被判定为不可见窗口。
            lp.alpha = 0.01f;

            wm.addView(v, lp);
            view = v;
            Log.i(Scheduler.TAG, "overlay: added 1x1 window");
            return true;
        } catch (Exception e) {
            Log.e(Scheduler.TAG, "overlay: addView failed", e);
            return false;
        }
    }

    public static synchronized void remove() {
        if (view == null) return;
        try {
            WindowManager wm = (WindowManager) view.getContext()
                    .getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                wm.removeViewImmediate(view);
            }
        } catch (Exception ignored) {
        }
        view = null;
        Log.i(Scheduler.TAG, "overlay: removed");
    }
}
