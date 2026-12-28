package com.kds.autoscreen;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 重启或 App 更新后，AlarmManager 里的闹钟会被清空，必须重新排一遍。
 * 这是「设好之后隔天就不灵了」最常见的原因。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        Log.i(Scheduler.TAG, "boot/replace received: " + intent.getAction());
        RunLog.write(context, "系统重启或应用更新 → 重排全部任务");
        // 必须用 rearmAll：系统在重启时会清空所有闹钟，但 prefs 里还留着
        // 「已排期」的标记，走普通 applyAll 会被误判成已排好而跳过。
        Scheduler.rearmAll(context);
    }
}
