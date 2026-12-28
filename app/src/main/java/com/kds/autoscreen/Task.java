package com.kds.autoscreen;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * 一条定时任务。
 *
 * 四种动作：
 *   ACTION_UNLOCK_ONLY      仅解锁（点亮屏幕、解除 keyguard）
 *   ACTION_UNLOCK_LAUNCH    解锁并启动指定应用
 *   ACTION_LOCK             仅锁屏
 *   ACTION_LAUNCH_THEN_LOCK 解锁 → 启动应用 → 等待 N 秒 → 回桌面 → 锁屏
 *
 * killAfter（仅对 ACTION_LAUNCH_THEN_LOCK 有意义）：
 *   为 true 时，回桌面之后会额外调用 ActivityManager.killBackgroundProcesses()
 *   把目标应用的进程结束掉，而不是只把它退到后台。省电效果明显：
 *   退到后台的进程仍会被系统保留在内存里，可能继续跑同步任务、持有唤醒锁。
 *   默认 true（老配置没有这个键时也按 true 处理）。
 *
 * 随机浮动（jitterMinutes）：
 *   0 表示准点执行。大于 0 时，实际触发时刻 = 基准时刻 ± 随机 N 分钟，
 *   每天重新随机一次。例：09:00 + 5 → 每天在 08:55~09:05 之间随机。
 *
 * lastBaseMillis 记录「最近一次已经被消费掉的基准时刻」。
 * 它解决的是一类隐蔽的重复触发：浮动为负时任务可能在基准时刻之前就执行完，
 * 此时如果打开 App 触发重排，算出来的「下一个基准」仍指向今天那个时刻，
 * 会再放一次闹钟。记下已消费的基准后，重排时就能识别并顺延到明天。
 *
 * 旧版本只存了 unlock 布尔值，fromJson 里做了兼容转换。
 */
public class Task {

    public static final int ACTION_UNLOCK_ONLY = 0;
    public static final int ACTION_UNLOCK_LAUNCH = 1;
    public static final int ACTION_LOCK = 2;
    public static final int ACTION_LAUNCH_THEN_LOCK = 3;

    public static final int DEFAULT_DELAY_SECONDS = 5;
    public static final int MAX_DELAY_SECONDS = 3600;

    public static final int MAX_JITTER_MINUTES = 60;

    public String id = "";
    public int hour = 7;
    public int minute = 30;
    public int action = ACTION_UNLOCK_ONLY;
    public boolean enabled = true;
    public String targetPackage = "";
    public String targetLabel = "";
    public int delaySeconds = DEFAULT_DELAY_SECONDS;
    public int jitterMinutes = 0;
    /** 延时结束后是否结束目标应用进程（true = 直接杀掉，而不只是退到后台）。 */
    public boolean killAfter = true;
    public long lastBaseMillis = 0L;

    /**
     * 当前已经挂到 AlarmManager 上的那一次排期（基准 + 实际触发时刻）。
     *
     * 有了它，重排就能做到「已经排好且还没到点就直接跳过」，
     * 避免每次回到 App 都重新抽随机数——否则浮动为负时可能把触发时刻
     * 重新抽到过去，进而被补偿成「立刻执行」，出现正在用手机却突然解锁的情况。
     *
     * 注意：重启后系统会清空所有闹钟，但这两个值仍留在 prefs 里，
     * 所以开机时必须走 rearmAll() 强制重排，不能依赖本字段判断。
     */
    public long armedBaseMillis = 0L;
    public long armedFireAt = 0L;

    public Task() {
    }

    /** 该任务是否需要点亮并解锁屏幕（除纯锁屏外都需要）。 */
    public boolean needsUnlock() {
        return action != ACTION_LOCK;
    }

    public boolean hasJitter() {
        return jitterMinutes > 0;
    }

    public String timeText() {
        return String.format(Locale.US, "%02d:%02d", hour, minute);
    }

    /** 形如「±5分」，无浮动时返回空串。 */
    public String jitterText() {
        return jitterMinutes > 0 ? ("±" + jitterMinutes + "分") : "";
    }

    /** 形如「08:55–09:05」，用于提示文案。 */
    public String windowText() {
        int j = Math.max(0, Math.min(MAX_JITTER_MINUTES, jitterMinutes));
        if (j == 0) return timeText();
        int base = hour * 60 + minute;
        return String.format(Locale.US, "%02d:%02d–%02d:%02d",
                ((base - j) % 1440 + 1440) % 1440 / 60, ((base - j) % 1440 + 1440) % 1440 % 60,
                ((base + j) % 1440 + 1440) % 1440 / 60, ((base + j) % 1440 + 1440) % 1440 % 60);
    }

    public String actionText() {
        switch (action) {
            case ACTION_LOCK:
                return "锁屏";
            case ACTION_UNLOCK_LAUNCH:
                return "解锁 → " + appName();
            case ACTION_LAUNCH_THEN_LOCK:
                return "解锁 → " + appName() + " → " + delaySeconds + "秒后回桌面、"
                        + (killAfter ? "结束应用" : "退到后台") + "并锁屏";
            case ACTION_UNLOCK_ONLY:
            default:
                return "解锁（仅点亮，不启动应用）";
        }
    }

    private String appName() {
        if (targetPackage == null || targetPackage.isEmpty()) {
            return "（未选应用）";
        }
        return (targetLabel == null || targetLabel.isEmpty()) ? targetPackage : targetLabel;
    }

    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("hour", hour);
        o.put("minute", minute);
        o.put("action", action);
        o.put("enabled", enabled);
        o.put("pkg", targetPackage == null ? "" : targetPackage);
        o.put("label", targetLabel == null ? "" : targetLabel);
        o.put("delay", delaySeconds);
        o.put("jitter", jitterMinutes);
        o.put("killAfter", killAfter);
        o.put("lastBase", lastBaseMillis);
        o.put("armedBase", armedBaseMillis);
        o.put("armedAt", armedFireAt);
        return o;
    }

    public static Task fromJson(JSONObject o) {
        Task t = new Task();
        t.id = o.optString("id", "");
        t.hour = o.optInt("hour", 7);
        t.minute = o.optInt("minute", 30);
        t.enabled = o.optBoolean("enabled", true);
        t.targetPackage = o.optString("pkg", "");
        t.targetLabel = o.optString("label", "");
        t.delaySeconds = o.optInt("delay", DEFAULT_DELAY_SECONDS);
        t.jitterMinutes = o.optInt("jitter", 0);
        // 老配置没有 killAfter 键，按 true 处理：覆盖安装后原有任务立即变成
        // 「结束后结束应用」，不需要逐条手动改。
        t.killAfter = o.optBoolean("killAfter", true);
        t.lastBaseMillis = o.optLong("lastBase", 0L);
        t.armedBaseMillis = o.optLong("armedBase", 0L);
        t.armedFireAt = o.optLong("armedAt", 0L);

        if (o.has("action")) {
            t.action = o.optInt("action", ACTION_UNLOCK_ONLY);
        } else {
            // 旧格式兼容：只有 unlock 布尔值
            boolean unlock = o.optBoolean("unlock", true);
            if (!unlock) {
                t.action = ACTION_LOCK;
            } else if (t.targetPackage == null || t.targetPackage.isEmpty()) {
                t.action = ACTION_UNLOCK_ONLY;
            } else {
                t.action = ACTION_UNLOCK_LAUNCH;
            }
        }
        return t;
    }
}
