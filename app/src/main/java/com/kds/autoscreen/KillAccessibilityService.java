package com.kds.autoscreen;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 用无障碍服务完成一次「强行停止」。
 *
 * 为什么需要它：
 * 普通应用没有 force-stop 权限，能调用的只有 ActivityManager.killBackgroundProcesses()。
 * 但实测（小米 10 / HyperOS 1.0 / Android 13）该方法对飞书这类「有前台服务 + Activity 绑定」
 * 的应用完全无效：进程处于 fg / top-sleeping，oomAdj 低于可杀阈值，连续 5 分钟反复调用
 * 都杀不掉，最后是系统自己回收的。
 *
 * 唯一不需要额外安装工具的办法，是走系统自带的应用信息页：
 *   打开「应用信息 → 结束运行 → 确定」，
 * 这条路径由 com.miui.securitycenter 执行真正的 forceStopPackage，
 * 结束后 dumpsys package 里 stopped=true，效果与 adb am force-stop 完全一致。
 *
 * 本服务就是自动完成这两次点击。它只在被 arm() 后的 12 秒内动作，
 * 其余时间收到任何事件都直接返回，不会干扰用户正常操作。
 */
public class KillAccessibilityService extends AccessibilityService {

    private final Handler handler = new Handler(Looper.getMainLooper());

    /** 超时保护：armed 之后超过这个时间还没完成就放弃。 */
    private static final long ARM_TIMEOUT_MS = 12000L;
    /** 重试节奏。 */
    private static final long RETRY_INTERVAL_MS = 250L;

    private static volatile KillAccessibilityService instance;
    private static volatile String armedPkg;
    private static volatile long armedAt;
    private static volatile boolean clickedStop;

    /**
     * 同一时刻只允许存在一个待执行的 tryAct。
     *
     * 早期版本用「重试次数」限流，但 MIUI 的应用信息页会在几百毫秒内抛出几十个
     * TYPE_WINDOW_CONTENT_CHANGED 事件，每个事件都排一次 tryAct，400ms 内就把
     * 40 次配额耗光并直接放弃（实机日志：give up after 40 retries，距打开页面仅 1.9s）。
     * 改成按截止时间收敛，事件再多也不会透支预算。
     */
    private boolean actScheduled;
    /** 熄屏时补一次唤醒，避免反复在无窗口树的状态里空转。 */
    private long lastWakeTry;

    /**
     * 整条「结束应用 → 回桌面 → 锁屏」链路的收敛标志。
     * 无障碍服务点击成功与 UnlockActivity 的兜底定时器都会尝试置位，
     * 只有第一个成功的负责执行后续动作，避免重复锁屏。
     */
    private static final AtomicBoolean flowDone = new AtomicBoolean(false);

    public static boolean isConnected() {
        return instance != null;
    }

    /** 在系统设置里是否已勾选本服务。用于主页的权限检查。 */
    public static boolean isEnabledInSettings(Context c) {
        String enabled = Settings.Secure.getString(c.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabled == null || enabled.isEmpty()) return false;
        String full = new ComponentName(c, KillAccessibilityService.class)
                .flattenToString();
        String shortForm = c.getPackageName() + "/." + KillAccessibilityService.class.getSimpleName();
        return enabled.contains(full) || enabled.contains(shortForm);
    }

    /**
     * 开始一次结束应用的流程。
     */
    public static void arm(String pkg) {
        if (!isConnected()) {
            Log.w(Scheduler.TAG, "kill arm ignored: service not connected");
            return;
        }
        flowDone.set(false);
        clickedStop = false;
        armedPkg = pkg;
        armedAt = System.currentTimeMillis();
        Log.i(Scheduler.TAG, "kill arm for " + pkg);
    }

    public static void disarm() {
        armedPkg = null;
    }

    public static void resetFlow() {
        flowDone.set(false);
    }

    /** 抢占收尾动作。返回 true 表示本次调用负责后续的回桌面与锁屏。 */
    public static boolean claimFlowDone() {
        return flowDone.compareAndSet(false, true);
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.i(Scheduler.TAG, "accessibility service connected");
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        instance = null;
        Log.i(Scheduler.TAG, "accessibility service unbound");
        return super.onUnbind(intent);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (armedPkg == null) return;
        if (expired()) {
            giveUp("arm timeout");
            return;
        }
        // 事件刚到时窗口往往还没布局完，稍等再找节点
        scheduleTryAct(200L);
    }

    @Override
    public void onInterrupt() {
    }

    private boolean expired() {
        return System.currentTimeMillis() - armedAt > ARM_TIMEOUT_MS;
    }

    private void scheduleTryAct(long delayMs) {
        if (actScheduled) return;
        actScheduled = true;
        handler.postDelayed(() -> {
            actScheduled = false;
            tryAct();
        }, delayMs);
    }

    private void tryAct() {
        final String pkg = armedPkg;
        if (pkg == null) return;
        if (expired()) {
            giveUp("deadline reached");
            return;
        }

        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            ensureScreenOn();
            scheduleTryAct(RETRY_INTERVAL_MS);
            return;
        }

        if (!clickedStop) {
            AccessibilityNodeInfo stop = findClickable(root, "结束运行", "强行停止");
            if (stop != null) {
                boolean ok = stop.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                clickedStop = true;
                Log.i(Scheduler.TAG, "click 结束运行 ok=" + ok
                        + " window=" + classNameOf(root));
                scheduleTryAct(700L);
            } else {
                scheduleTryAct(RETRY_INTERVAL_MS);
            }
            return;
        }

        AccessibilityNodeInfo confirm = findClickable(root, "确定", "确认");
        if (confirm != null) {
            boolean ok = confirm.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            Log.i(Scheduler.TAG, "click 确定 ok=" + ok + " -> force stop sent");
            RunLog.write(this, ok ? "已确认「结束运行」，应用被强制结束"
                    : "「确定」点击未生效，应用可能仍在运行");
            armedPkg = null;
            if (claimFlowDone()) {
                handler.post(() -> {
                    AlarmReceiver.goHome(this);
                    handler.postDelayed(() -> {
                        AlarmReceiver.doLock(this);
                        OverlayHolder.releaseScreenHold();
                    }, 800L);
                });
            }
            return;
        }
        scheduleTryAct(RETRY_INTERVAL_MS);
    }

    /** 放弃本次点击，但仍按「回桌面 → 锁屏」收尾，避免停在应用信息页。 */
    private void giveUp(String why) {
        Log.w(Scheduler.TAG, "kill give up (" + why + ") after "
                + (System.currentTimeMillis() - armedAt) + "ms");
        RunLog.write(this, "结束应用失败（" + why + "）：没能点到「结束运行」");
        armedPkg = null;
        if (claimFlowDone()) {
            AlarmReceiver.goHome(this);
            handler.postDelayed(() -> {
                AlarmReceiver.doLock(this);
                OverlayHolder.releaseScreenHold();
            }, 800L);
        }
    }

    /**
     * 熄屏状态下无障碍拿不到窗口树（日志里表现为 displayInfo is null），
     * 这里补一次点亮，让重试能继续进行。
     */
    private void ensureScreenOn() {
        long now = System.currentTimeMillis();
        if (now - lastWakeTry < 2000L) return;
        lastWakeTry = now;
        try {
            android.os.PowerManager pm =
                    (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null || pm.isInteractive()) return;
            android.os.PowerManager.WakeLock wl = pm.newWakeLock(
                    android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "autoscreen:kill");
            wl.acquire(20000L);
            Log.w(Scheduler.TAG, "screen off during kill -> wake requested");
        } catch (Throwable e) {
            Log.w(Scheduler.TAG, "kill wake failed", e);
        }
    }

    private String classNameOf(AccessibilityNodeInfo root) {
        CharSequence p = root.getPackageName();
        return p == null ? "?" : p.toString();
    }

    /**
     * 在节点树里找文案精确匹配、且自身或祖先可点击的节点。
     * 用精确匹配是因为 findAccessibilityNodeInfosByText 是「包含」语义，
     * 会把「取消」「确定」这类短词匹配到一堆无关的长文本上。
     */
    private AccessibilityNodeInfo findClickable(AccessibilityNodeInfo root, String... texts) {
        for (String t : texts) {
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(t);
            if (nodes == null) continue;
            for (AccessibilityNodeInfo n : nodes) {
                CharSequence txt = n.getText();
                CharSequence desc = n.getContentDescription();
                boolean exact = (txt != null && t.contentEquals(txt))
                        || (desc != null && t.contentEquals(desc));
                if (!exact) continue;
                AccessibilityNodeInfo clickable = clickableSelfOrParent(n);
                if (clickable != null) return clickable;
            }
        }
        return null;
    }

    private AccessibilityNodeInfo clickableSelfOrParent(AccessibilityNodeInfo n) {
        AccessibilityNodeInfo cur = n;
        for (int depth = 0; depth < 4 && cur != null; depth++) {
            if (cur.isClickable() && cur.isEnabled()) return cur;
            cur = cur.getParent();
        }
        return null;
    }
}
