package com.kds.autoscreen;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * 闹钟排期。
 *
 * 关键选择：用 setAlarmClock() 而不是 setExactAndAllowWhileIdle()。
 * 前者被系统视为「用户可见的闹钟」，在 Doze 深度休眠下依然精确触发，
 * 且国产 ROM 的省电策略对闹钟类豁免力度最大。代价是状态栏会出现闹钟图标。
 *
 * 随机浮动：
 *   基准时刻由任务的时间算出（永远指向「下一个」HH:mm），
 *   实际触发时刻 = 基准 + 随机偏移（±jitterMinutes 分钟内的均匀随机）。
 *   每次排期都重新抽一次随机数，所以每天的触发时刻都不一样。
 *
 * 基准与浮动的分离很重要：如果把随机值直接写进任务时间，就再也算不出
 * 「明天还是这个时间」了。所以基准每次都能从 hour/minute 复原，
 * 随机只作用在最终的那个毫秒值上。
 */
public final class Scheduler {

    public static final String TAG = "AutoScreen";
    public static final String ACTION_FIRE = "com.kds.autoscreen.FIRE";
    public static final String EXTRA_ID = "task_id";
    public static final String EXTRA_UNLOCK = "unlock";
    public static final String EXTRA_TARGET = "target";
    public static final String EXTRA_ACTION = "action";
    public static final String EXTRA_DELAY = "delay";
    /** 延时结束后是否结束目标应用进程。 */
    public static final String EXTRA_KILL = "kill_after";
    /** 本次闹钟所对应的「基准时刻」原值（未加浮动），用于排下一天和防重复触发。 */
    public static final String EXTRA_BASE = "base_millis";

    private static final Random RND = new Random();

    private Scheduler() {
    }

    private static int piFlags() {
        if (Build.VERSION.SDK_INT >= 23) {
            return PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.FLAG_UPDATE_CURRENT;
    }

    /**
     * 统一走广播路径。
     *
     * 曾尝试让解锁任务直接用 PendingIntent.getActivity() 由系统拉起 Activity，
     * 但在 Android 13 + MIUI 上验证失败：AlarmManager 发送 PendingIntent 时会把
     * idle-options 里的 android.pendingIntent.backgroundActivityAllowed 置为 false，
     * 即便系统日志先打印 "allowed because SYSTEM_ALERT_WINDOW permission is granted"，
     * 随后仍会被 ActivityTaskManager 以 "Abort background activity starts" 中止。
     *
     * 因此改为：广播 → 先挂常驻 1x1 悬浮窗让进程具备「可见窗口」→ 再 startActivity。
     * 这是 BAL 豁免里唯一稳定可控的条件。
     */
    public static PendingIntent fireIntent(Context c, Task t, long baseMillis) {
        Intent i = new Intent(c, AlarmReceiver.class);
        i.setAction(ACTION_FIRE + "." + t.id);
        i.putExtra(EXTRA_ID, t.id);
        i.putExtra(EXTRA_UNLOCK, t.needsUnlock());
        i.putExtra(EXTRA_ACTION, t.action);
        i.putExtra(EXTRA_DELAY, t.delaySeconds);
        i.putExtra(EXTRA_KILL, t.killAfter);
        i.putExtra(EXTRA_BASE, baseMillis);
        return PendingIntent.getBroadcast(c, t.id.hashCode(), i, piFlags());
    }

    /**
     * 算出「下一个基准时刻」：今天该时间已过就顺延到明天。
     *
     * 若算出来的基准正好是刚刚已经执行过的那个（lastBaseMillis），
     * 说明今天这一次已经跑完了（浮动为负时可能发生在基准时刻之前），
     * 必须再顺延一天，否则打开 App 会让它重复触发一次。
     */
    public static long nextBaseMillis(Task t) {
        return baseFrom(t, System.currentTimeMillis(), true);
    }

    private static long baseFrom(Task t, long fromMillis, boolean skipConsumed) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(fromMillis);
        c.set(Calendar.HOUR_OF_DAY, t.hour);
        c.set(Calendar.MINUTE, t.minute);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        if (c.getTimeInMillis() <= fromMillis) {
            c.add(Calendar.DAY_OF_YEAR, 1);
        }
        if (skipConsumed && t.lastBaseMillis > 0 && c.getTimeInMillis() == t.lastBaseMillis) {
            c.add(Calendar.DAY_OF_YEAR, 1);
        }
        return c.getTimeInMillis();
    }

    /** 在 ±jitterMinutes 内均匀抽一个偏移量（毫秒）。未设浮动时返回 0。 */
    public static long jitterMillis(Task t) {
        int j = Math.max(0, Math.min(Task.MAX_JITTER_MINUTES, t.jitterMinutes));
        if (j == 0) return 0L;

        int span = j * 60;                       // 上限 60 分 = 3600 秒
        int offsetSeconds = RND.nextInt(span * 2 + 1) - span;
        return offsetSeconds * 1000L;
    }

    public static void apply(Context c, Task t) {
        if (!t.enabled) {
            cancel(c, t);
            // 停用时必须把「已排期」标记清掉，否则重新启用时
            // 会因为「基准相同 + 触发时刻还在未来」被跳过，导致闹钟没被真正挂上。
            if (t.armedBaseMillis != 0L || t.armedFireAt != 0L) {
                t.armedBaseMillis = 0L;
                t.armedFireAt = 0L;
                Store.saveArmed(c, t.id, 0L, 0L);
            }
            return;
        }
        long base = nextBaseMillis(t);
        long now = System.currentTimeMillis();
        // 已经按同一个基准排好、且还没到点 —— 保持原样。
        // 否则每次回到界面都会重新抽随机数，浮动为负时可能抽到已过去的时刻，
        // 被补偿逻辑变成「立刻执行」，出现用户正在用手机却突然解锁的情况。
        if (base == t.armedBaseMillis && t.armedFireAt > now) {
            Log.i(TAG, "already armed " + t.timeText() + " -> "
                    + hhmmss(t.armedFireAt) + ", skip");
            return;
        }
        arm(c, t, base);
    }

    /** 强制重排一次，忽略「已排期」判断。用户改了任务参数时用。 */
    public static void rearm(Context c, Task t) {
        t.armedBaseMillis = 0L;
        t.armedFireAt = 0L;
        apply(c, t);
    }

    /**
     * 无条件重排全部任务。
     *
     * 专供开机 / 应用更新后调用：系统会清空 AlarmManager 里的所有闹钟，
     * 但 prefs 里的 armedFireAt 仍是旧值，走 apply() 会被误判成「已排好」而跳过，
     * 结果就是重启后任务永远不再触发。
     */
    public static void rearmAll(Context c) {
        for (Task t : Store.load(c)) {
            t.armedBaseMillis = 0L;
            t.armedFireAt = 0L;
            apply(c, t);
        }
    }

    /**
     * 按指定基准排一次闹钟（基准 + 本次随机浮动）。
     *
     * 浮动的下界可能把触发时刻推到过去（例如 09:00±5 但当前已经 08:58，
     * 抽到 -4 分就是 08:56）。这时不跳过，而是补偿到「现在 +2 秒」，
     * 因为它仍然落在用户允许的时间窗内，跳过反而会漏掉一天。
     */
    private static void arm(Context c, Task t, long baseMillis) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;

        long now = System.currentTimeMillis();
        long jitter = jitterMillis(t);
        long fireAt = baseMillis + jitter;
        boolean caughtUp = false;
        if (fireAt <= now + 2000L) {
            fireAt = now + 2000L;
            caughtUp = true;
        }

        PendingIntent pi = fireIntent(c, t, baseMillis);

        Intent show = new Intent(c, MainActivity.class);
        show.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent showPi = PendingIntent.getActivity(c, 0, show, piFlags());

        try {
            am.setAlarmClock(new AlarmManager.AlarmClockInfo(fireAt, showPi), pi);
            Log.i(TAG, "setAlarmClock " + t.timeText()
                    + (t.jitterMinutes > 0 ? (" jitter=" + signed(jitter) + "s") : "")
                    + " action=" + t.action
                    + " -> fires at " + hhmmss(fireAt)
                    + (caughtUp ? " (caught-up)" : "")
                    + " | base=" + hhmmss(baseMillis));
        } catch (Exception e) {
            Log.w(TAG, "setAlarmClock failed, fallback to setExact", e);
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fireAt, pi);
            } catch (Exception e2) {
                Log.w(TAG, "setExact failed, fallback to set", e2);
                am.set(AlarmManager.RTC_WAKEUP, fireAt, pi);
            }
        }

        t.armedBaseMillis = baseMillis;
        t.armedFireAt = fireAt;
        Store.saveArmed(c, t.id, baseMillis, fireAt);
    }

    public static void cancel(Context c, Task t) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        am.cancel(fireIntent(c, t, 0L));
        Log.i(TAG, "cancelled " + t.timeText());
    }

    /**
     * 闹钟刚触发：记下已消费的基准，再排下一天。
     *
     * 必须在执行动作之前调用。万一后面解锁失败、进程被杀，
     * 至少明天的闹钟已经排上了，不会因为一次异常导致整条任务断掉。
     */
    public static void onFired(Context c, Task t, long consumedBase) {
        if (t == null) return;

        t.lastBaseMillis = consumedBase;
        Store.saveLastBase(c, t.id, consumedBase);

        if (!t.enabled) {
            Log.i(TAG, "task disabled at fire time, not re-armed: " + t.id);
            return;
        }

        Calendar next = Calendar.getInstance();
        next.setTimeInMillis(consumedBase);
        next.add(Calendar.DAY_OF_YEAR, 1);
        next.set(Calendar.HOUR_OF_DAY, t.hour);
        next.set(Calendar.MINUTE, t.minute);
        next.set(Calendar.SECOND, 0);
        next.set(Calendar.MILLISECOND, 0);

        arm(c, t, next.getTimeInMillis());
    }

    public static void applyAll(Context c) {
        List<Task> tasks = Store.load(c);
        for (Task t : tasks) {
            apply(c, t);
        }
    }

    private static String signed(long millis) {
        long s = millis / 1000L;
        return (s >= 0 ? "+" : "") + s;
    }

    private static String hhmmss(long millis) {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date(millis));
    }
}
