package com.elsesky.rdwatchdog;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * BootReceiver：监听开机/用户登录/应用升级。
 *
 * - BOOT_COMPLETED / LOCKED_BOOT_COMPLETED / USER_PRESENT → 只 startForegroundService（不自动升级）
 * - MY_PACKAGE_REPLACED → 触发 ScriptProvisioner 全量自检 + 允许 UPGRADE
 *
 * Receiver 内禁止耗时操作（>10s ANR），所有重活交给 WatchdogService/Provisioner 后台线程。
 */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "BootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;

        String action = intent.getAction();
        Log.i(TAG, "onReceive: " + action);

        switch (action) {
            case Intent.ACTION_BOOT_COMPLETED:
            case Intent.ACTION_LOCKED_BOOT_COMPLETED:
            case Intent.ACTION_USER_PRESENT:
                // 只拉起前台服务（root 侧 service.d 已独立拉 L2/L3，这里保 APK 自身）
                startWatchdog(context);
                break;

            case Intent.ACTION_MY_PACKAGE_REPLACED:
                // 应用升级：拉起服务 + 触发部署自检
                startWatchdog(context);
                triggerProvision(context);
                break;
        }
    }

    private void startWatchdog(Context context) {
        Intent svc = new Intent(context, WatchdogService.class);
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(svc);
        } else {
            context.startService(svc);
        }
    }

    private void triggerProvision(Context context) {
        // 延迟 5s 等系统稳定，再触发部署
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            try {
                RootExecutor root = new RootExecutor();
                ScriptProvisioner provisioner = new ScriptProvisioner(context, root);
                provisioner.provision(false, (success, msg) -> {
                    Log.i(TAG, "provision after upgrade: " + success + " " + msg);
                });
            } catch (Exception e) {
                Log.e(TAG, "triggerProvision error", e);
            }
        }, 5000);
    }
}
