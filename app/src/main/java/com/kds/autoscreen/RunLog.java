package com.kds.autoscreen;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 手机本地运行记录。
 *
 * 之前所有诊断信息只进 logcat，必须连电脑才能看。这里额外落盘一份
 * 精简的「人话」记录（触发 / 解锁 / 定位 / 网络 / 启动 / 结束应用 / 锁屏），
 * 供 App 内的「运行记录」页直接查看。
 *
 * 存储：files/run.log，纯文本，一行一条，最多保留 {@link #MAX_LINES} 行，
 * 超过 {@link #MAX_BYTES} 时自动裁掉前一半。写入走 append，不重写整文件，
 * 电量开销可忽略。
 *
 * 线程安全：执行链路分布在广播线程、UnlockActivity 主线程、无障碍服务线程，
 * 全部串行化到 {@link #LOCK} 上，避免并发写产生半行。
 */
public final class RunLog {

    private static final String FILE_NAME = "run.log";
    private static final int MAX_LINES = 800;
    private static final long MAX_BYTES = 128 * 1024L;
    private static final Object LOCK = new Object();
    private static final SimpleDateFormat FMT =
            new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US);

    private RunLog() {
    }

    /** 记一条运行记录，同时仍然打到 logcat，方便 adb 侧对照。 */
    public static void write(Context ctx, String msg) {
        if (msg == null || msg.isEmpty()) return;
        Log.i(Scheduler.TAG, msg);
        if (ctx == null) return;

        final Context app;
        try {
            app = ctx.getApplicationContext();
        } catch (Throwable e) {
            return;
        }
        if (app == null) return;

        synchronized (LOCK) {
            try {
                File f = file(app);
                if (f.length() > MAX_BYTES) {
                    trim(f);
                }
                String line = FMT.format(new Date()) + "  " + msg + "\n";
                FileOutputStream out = new FileOutputStream(f, true);
                try {
                    out.write(line.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } finally {
                    out.close();
                }
            } catch (Throwable e) {
                // 记录失败绝不能影响主流程
                Log.w(Scheduler.TAG, "runlog write failed: " + e);
            }
        }
    }

    /** 读取全部记录，最新的在最前面。 */
    public static String readAll(Context ctx) {
        synchronized (LOCK) {
            List<String> lines = lines(file(ctx));
            StringBuilder sb = new StringBuilder(lines.size() * 48);
            for (int i = lines.size() - 1; i >= 0; i--) {
                sb.append(lines.get(i)).append('\n');
            }
            return sb.toString();
        }
    }

    public static int count(Context ctx) {
        synchronized (LOCK) {
            return lines(file(ctx)).size();
        }
    }

    public static void clear(Context ctx) {
        synchronized (LOCK) {
            File f = file(ctx);
            try {
                if (f.exists() && !f.delete()) {
                    // 删不掉就清空内容，效果等价
                    new FileOutputStream(f).close();
                }
            } catch (Throwable e) {
                Log.w(Scheduler.TAG, "runlog clear failed: " + e);
            }
        }
    }

    private static File file(Context ctx) {
        return new File(ctx.getFilesDir(), FILE_NAME);
    }

    private static List<String> lines(File f) {
        List<String> out = new ArrayList<>();
        if (f == null || !f.exists()) return out;
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), StandardCharsets.UTF_8));
            String s;
            while ((s = r.readLine()) != null) {
                if (!s.trim().isEmpty()) out.add(s);
            }
        } catch (Throwable e) {
            Log.w(Scheduler.TAG, "runlog read failed: " + e);
        } finally {
            if (r != null) {
                try {
                    r.close();
                } catch (Exception ignored) {
                }
            }
        }
        return out;
    }

    /** 文件过大时只保留最近 MAX_LINES/2 行。 */
    private static void trim(File f) {
        try {
            List<String> all = lines(f);
            int keep = Math.max(50, MAX_LINES / 2);
            int from = Math.max(0, all.size() - keep);
            StringBuilder sb = new StringBuilder(keep * 48);
            for (int i = from; i < all.size(); i++) {
                sb.append(all.get(i)).append('\n');
            }
            FileOutputStream out = new FileOutputStream(f, false);
            try {
                out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                out.flush();
            } finally {
                out.close();
            }
        } catch (Throwable e) {
            Log.w(Scheduler.TAG, "runlog trim failed: " + e);
        }
    }
}
