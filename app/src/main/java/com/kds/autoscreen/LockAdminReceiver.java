package com.kds.autoscreen;

import android.app.admin.DeviceAdminReceiver;
import android.content.Context;
import android.content.Intent;

/** 只申请 force-lock 一项策略，权限面尽量小。 */
public class LockAdminReceiver extends DeviceAdminReceiver {

    @Override
    public CharSequence onDisableRequested(Context context, Intent intent) {
        return "禁用后，「定时锁屏」将无法执行。确定要禁用吗？";
    }
}
