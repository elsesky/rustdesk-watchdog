package com.elsesky.rdwatchdog;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;

/**
 * WatchdogService：前台服务 + 常驻通知 + 心跳写入。
 *
 * - 通知低优先级不可滑动关闭（ongoing）
 * - 每 30s 写 run/app.heartbeat（root 侧 L2 读取判断 APK 存活）
 * - 周期检测：每 60s 通过 StateRepository 采集状态（供 UI 刷新）
 * - onTaskRemoved 中自我重排（MIUI 杀后台后恢复）
 */
public class WatchdogService extends Service {
    private static final String TAG = "WatchdogSvc";
    private static final String CHANNEL_ID = "rd_watchdog";
    private static final int NOTIF_ID = 1;
    private static final String HEARTBEAT_FILE = "/data/adb/rustdesk_watchdog/run/app.heartbeat";

    private RootExecutor root;
    private StateRepository stateRepo;
    private android.os.Handler handler;
    private boolean running;

    @Override
    public void onCreate() {
        super.onCreate();
        root = new RootExecutor();
        stateRepo = new StateRepository(root);
        handler = new android.os.Handler(getMainLooper());
        createChannel();
        startForegroundSafe();
        running = true;
        // 心跳 + 检测循环
        handler.postDelayed(tick, 30_000); // 30s
        Log.i(TAG, "WatchdogService created");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // START_STICKY：被杀后系统自动重启
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // MIUI 从最近任务划掉后自我重排
        Log.w(TAG, "onTaskRemoved - self restart");
        startForegroundSafe();
    }

    @Override
    public void onDestroy() {
        running = false;
        handler.removeCallbacksAndMessages(null);
        Log.i(TAG, "WatchdogService destroyed");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            writeHeartbeat();
            // 周期采集状态（纯异步，不阻塞 worker 线程）
            stateRepo.collectAsync(null);
            handler.postDelayed(this, 30_000);
        }
    };

    private void writeHeartbeat() {
        long ts = System.currentTimeMillis();
        // 心跳走 execWhenIdle：部署持锁时跳过（部署本身会重载守护，心跳可省）
        root.execWhenIdle(
                "echo " + ts + "|apk|" + getPackageName() + " > " + HEARTBEAT_FILE + " 2>/dev/null",
                5, null);
    }

    private void startForegroundSafe() {
        try {
            Notification notification = buildNotification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, notification);
            }
        } catch (Exception e) {
            Log.e(TAG, "startForeground fail", e);
        }
    }

    private Notification buildNotification() {
        Intent intent = new Intent(this, MainActivity.class);
        // FLAG_IMMUTABLE 是 API 31 引入；minSdk 29 时按版本选 flag，避免 Android 10 行为异常
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0, intent, piFlags);

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= 26) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }

        return builder
                .setContentTitle("RD看门狗运行中")
                .setContentText("守护 RustDesk 无障碍与进程")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentIntent(pi)
                .setOngoing(true)
                .setPriority(Notification.PRIORITY_LOW)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "看门狗服务", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("RustDesk 看门狗常驻通知");
            channel.setShowBadge(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(channel);
        }
    }
}
