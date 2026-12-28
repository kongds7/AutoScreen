package com.kds.autoscreen;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * 闹钟到点后的入口。两条执行路径：
 *  - 解锁：直接 startActivity 拉起 UnlockActivity；万一被后台启动限制拦下，
 *          再用全屏 Intent 通知兜底（系统会点亮屏幕并直接展示该 Activity）。
 *  - 锁屏：调用 DevicePolicyManager.lockNow()，需要先激活设备管理器。
 */
public class AlarmReceiver extends BroadcastReceiver {

    private static final String CHANNEL = "autoscreen_do";
    private static final int NOTIF_ID = 900;

    @Override
    public void onReceive(Context context, Intent intent) {
        final String id = intent.getStringExtra(Scheduler.EXTRA_ID);
        final int action = intent.getIntExtra(Scheduler.EXTRA_ACTION, Task.ACTION_UNLOCK_ONLY);
        final int delay = intent.getIntExtra(Scheduler.EXTRA_DELAY, Task.DEFAULT_DELAY_SECONDS);
        final boolean killAfter = intent.getBooleanExtra(Scheduler.EXTRA_KILL, true);
        final long base = intent.getLongExtra(Scheduler.EXTRA_BASE, 0L);
        final boolean unlock = action != Task.ACTION_LOCK;

        Task t = Store.find(context, id);
        final String pkg = (t == null || t.targetPackage == null) ? "" : t.targetPackage;

        Log.i(Scheduler.TAG, "FIRE id=" + id + " action=" + action + " delay=" + delay
                + " killAfter=" + killAfter + " pkg=" + pkg + " base=" + hhmmss(base));

        if (t == null) {
            RunLog.write(context, "触发定时任务（配置已删除，按旧参数执行）");
        } else {
            String label = (t.targetLabel == null || t.targetLabel.isEmpty())
                    ? "" : " · " + t.targetLabel;
            RunLog.write(context, "触发 " + t.timeText() + label + " · " + t.actionText());
        }

        // 先排下一天，再执行动作。顺序不能反过来：
        // 解锁链路要拉起界面，耗时且可能失败，万一中途出问题，
        // 至少明天的闹钟已经排上了，不会让整条任务从此静默。
        try {
            if (t != null && base > 0L) {
                Scheduler.onFired(context, t, base);
            } else {
                Scheduler.applyAll(context);
            }
        } catch (Exception e) {
            Log.e(Scheduler.TAG, "reschedule failed, fallback to applyAll", e);
            Scheduler.applyAll(context);
        }

        if (unlock) {
            // 广播只带来约 10 秒临时白名单，用 goAsync 争取时间。
            // 顺序很关键：先挂悬浮窗让本进程具备「可见窗口」，再启动界面。
            // 直接 startActivity 会被 BAL 打断（Abort background activity starts）。
            final PendingResult pr = goAsync();
            final Context app = context.getApplicationContext();
            new Thread(() -> {
                try {
                    boolean added = OverlayHolder.ensure(app);
                    Log.i(Scheduler.TAG, "overlay ensure=" + added);

                    // addView 是异步完成 surface 创建的，等它真正 attach
                    for (int i = 0; i < 24 && !OverlayHolder.isReady(); i++) {
                        Thread.sleep(50L);
                    }
                    Thread.sleep(450L);

                    Log.i(Scheduler.TAG, "overlay ready=" + OverlayHolder.isReady() + " -> startActivity");
                    doUnlock(app, pkg, action, delay, killAfter, id);
                } catch (Exception e) {
                    Log.e(Scheduler.TAG, "unlock thread error", e);
                } finally {
                    pr.finish();
                }
            }, "autoscreen-fire").start();
        } else {
            doLock(context);
        }
    }

    private static String hhmmss(long millis) {
        if (millis <= 0L) return "?";
        return new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(new java.util.Date(millis));
    }

    public static void doUnlock(Context ctx, String pkg, int action, int delaySeconds,
                                boolean killAfter, String taskId) {
        Intent i = new Intent(ctx, UnlockActivity.class);
        i.putExtra(Scheduler.EXTRA_ID, taskId);
        i.putExtra(Scheduler.EXTRA_TARGET, pkg == null ? "" : pkg);
        i.putExtra(Scheduler.EXTRA_ACTION, action);
        i.putExtra(Scheduler.EXTRA_DELAY, delaySeconds);
        i.putExtra(Scheduler.EXTRA_KILL, killAfter);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_NO_USER_ACTION
                | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);

        try {
            ctx.startActivity(i);
            Log.i(Scheduler.TAG, "startActivity(UnlockActivity) sent");
        } catch (Exception e) {
            Log.e(Scheduler.TAG, "startActivity failed", e);
            RunLog.write(ctx, "拉起解锁界面失败：" + e);
        }

        try {
            postFullScreen(ctx, i);
        } catch (Exception e) {
            Log.e(Scheduler.TAG, "fullscreen notification failed", e);
        }
    }

    /** 回到桌面。用于「启动 App → 延时 → 回桌面 → 锁屏」这条链路的中间步骤。 */
    public static void goHome(Context ctx) {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(home);
            Log.i(Scheduler.TAG, "goHome sent");
        } catch (Exception e) {
            Log.e(Scheduler.TAG, "goHome failed", e);
        }
    }

    /**
     * 结束目标应用的进程（只对「后台进程」有效）。
     *
     * 普通应用没有 force-stop 权限，能做的最接近的是
     * ActivityManager.killBackgroundProcesses()：
     *  - 需要 KILL_BACKGROUND_PROCESSES 权限（normal 级，安装即授予）；
     *  - 只杀 oom_adj 高于 SERVICE_ADJ 的进程，因此调用前必须先用 goHome
     *    把目标应用推到后台，再等一会儿让窗口切换完成，否则目标是前台进程会杀不动。
     *
     * 与「退到后台」的区别：后台进程仍驻留内存、仍可能跑同步任务或持有唤醒锁；
     * 进程被杀后这些立刻停止。若应用注册了 JobScheduler 或推送唤醒，仍可能被系统拉回，
     * 但到下一次任务触发前基本不会再活跃。
     */
    public static void killPackage(Context ctx, String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        android.app.ActivityManager am =
                (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) {
            Log.w(Scheduler.TAG, "killPackage: no ActivityManager");
            return;
        }
        try {
            am.killBackgroundProcesses(pkg);
            Log.i(Scheduler.TAG, "killBackgroundProcesses(" + pkg + ") sent");
            RunLog.write(ctx, "已请求结束后台进程（killBackgroundProcesses）");
        } catch (SecurityException e) {
            Log.e(Scheduler.TAG, "killPackage denied (KILL_BACKGROUND_PROCESSES?)", e);
            RunLog.write(ctx, "结束进程被拒：" + e);
        } catch (Throwable e) {
            Log.e(Scheduler.TAG, "killPackage failed: " + e, e);
            RunLog.write(ctx, "结束进程失败：" + e);
        }
    }

    public static void doLock(Context ctx) {
        DevicePolicyManager dpm =
                (DevicePolicyManager) ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
        ComponentName admin = new ComponentName(ctx, LockAdminReceiver.class);

        if (dpm != null && dpm.isAdminActive(admin)) {
            try {
                dpm.lockNow();
                Log.i(Scheduler.TAG, "lockNow() success");
                RunLog.write(ctx, "已锁屏");
                return;
            } catch (Exception e) {
                Log.e(Scheduler.TAG, "lockNow() threw", e);
                RunLog.write(ctx, "锁屏失败：" + e);
            }
        } else {
            Log.w(Scheduler.TAG, "device admin NOT active, cannot lock");
            RunLog.write(ctx, "锁屏失败：设备管理器未激活");
        }
    }

    private static void postFullScreen(Context ctx, Intent activityIntent) {
        NotificationManager nm =
                (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "定时动作", NotificationManager.IMPORTANCE_HIGH);
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            ch.enableVibration(false);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
        }

        int f = piFlags();
        PendingIntent pi = PendingIntent.getActivity(ctx, NOTIF_ID, activityIntent, f);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(ctx, CHANNEL)
                : new Notification.Builder(ctx);

        b.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("定时解锁")
                .setContentText("正在按计划解锁屏幕")
                .setPriority(Notification.PRIORITY_MAX)
                .setCategory(Notification.CATEGORY_ALARM)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true);

        try {
            nm.notify(NOTIF_ID, b.build());
            Log.i(Scheduler.TAG, "fullscreen notification posted");
        } catch (SecurityException e) {
            Log.e(Scheduler.TAG, "notify denied (POST_NOTIFICATIONS?)", e);
        }
    }

    private static int piFlags() {
        if (Build.VERSION.SDK_INT >= 23) {
            return PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.FLAG_UPDATE_CURRENT;
    }
}
