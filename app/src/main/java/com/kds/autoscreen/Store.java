package com.kds.autoscreen;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 任务持久化：SharedPreferences 里存一段 JSON 数组，避免引入数据库依赖。 */
public final class Store {

    private static final String PREF = "autoscreen";
    private static final String KEY = "tasks";

    private Store() {
    }

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static List<Task> load(Context c) {
        List<Task> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(sp(c).getString(KEY, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                out.add(Task.fromJson(arr.getJSONObject(i)));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public static void save(Context c, List<Task> list) {
        JSONArray arr = new JSONArray();
        for (Task t : list) {
            try {
                arr.put(t.toJson());
            } catch (Exception ignored) {
            }
        }
        sp(c).edit().putString(KEY, arr.toString()).apply();
    }

    /**
     * 只更新某条任务「最近已执行的基准时刻」。
     * 由闹钟接收器在后台线程调用，用来防止浮动为负时重复触发。
     */
    public static void saveLastBase(Context c, String id, long baseMillis) {
        if (id == null) return;
        List<Task> list = load(c);
        boolean hit = false;
        for (Task t : list) {
            if (id.equals(t.id)) {
                t.lastBaseMillis = baseMillis;
                hit = true;
                break;
            }
        }
        if (hit) {
            save(c, list);
        }
    }

    /** 记下某条任务当前挂在 AlarmManager 上的那次排期。 */
    public static void saveArmed(Context c, String id, long baseMillis, long fireAt) {
        if (id == null) return;
        List<Task> list = load(c);
        boolean hit = false;
        for (Task t : list) {
            if (id.equals(t.id)) {
                t.armedBaseMillis = baseMillis;
                t.armedFireAt = fireAt;
                hit = true;
                break;
            }
        }
        if (hit) {
            save(c, list);
        }
    }

    public static Task find(Context c, String id) {
        if (id == null) return null;
        for (Task t : load(c)) {
            if (id.equals(t.id)) return t;
        }
        return null;
    }

    public static String newId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }
}
