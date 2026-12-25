package com.minis.watchapp;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import org.json.JSONObject;

/**
 * WatchKeepService — 常驻前台服务，让 watchapp 脱离 Minis 独立看盘。
 *
 * 模式复制自 bookkeeping 的 KeepAliveService（2026-11-07 验证有效）:
 *   START_STICKY + 低优先级常驻通知把进程钉住，Handler 每分钟自查。
 *
 * 调度（北京时间）:
 *   交易时段      每10分钟 checkNow（基差/急跌/价位 → 系统通知）
 *   工作日 15:40  dailyClose（盘后采集+价位刷新+报告判断+本地存储）
 *   工作日 08:30  reportsAuto（周报/月报/季报，非报告日静默）
 *
 * 开关: 通知栏"关闭后台"按钮，或 App 设置页开关 → ACTION_STOP。
 */
public class WatchKeepService extends Service {
    public static final String ACTION_START = "com.minis.watchapp.KEEP_START";
    public static final String ACTION_STOP = "com.minis.watchapp.KEEP_STOP";
    private static final int ID = 7101;
    private static final long TICK_MS = 60_000L;
    private static final long CHECK_INTERVAL_MS = 600_000L; /* 盘中10分钟 */

    public static volatile boolean sRunning = false;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            try {
                doTick();
            } catch (Throwable ignored) {}
            handler.postDelayed(this, TICK_MS);
        }
    };

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        sRunning = true;
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, 2000);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            sRunning = false;
            setState(false);
            try { stopForeground(true); } catch (Exception ignored) {}
            stopSelf();
            return START_NOT_STICKY;
        }
        setState(true);
        show();
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, 2000);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        sRunning = false;
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void setState(boolean on) {
        try {
            JSONObject st = new JSONObject();
            String raw = readState();
            if (!raw.isEmpty()) st = new JSONObject(raw);
            st.put("keepalive", on);
            if (on) st.put("keepalive_on_at", WatchEngine.nowDate() + " " + WatchEngine.nowTime());
            java.io.FileOutputStream out = new java.io.FileOutputStream(new java.io.File(getFilesDir(), "state"));
            out.write(st.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.close();
        } catch (Exception ignored) {}
    }

    private String readState() {
        try {
            java.io.File f = new java.io.File(getFilesDir(), "state");
            if (!f.exists()) return "";
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            byte[] buf = new byte[(int) f.length()];
            in.read(buf);
            in.close();
            return new String(buf, java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) { return ""; }
    }

    private void doTick() {
        long now = System.currentTimeMillis();
        JSONObject st;
        try { st = new JSONObject(readState()); } catch (Exception e) { st = new JSONObject(); }
        long lastCheck = st.optLong("lastCheck", 0);
        String lastClose = st.optString("lastCloseDate", "");
        String lastReportDate = st.optString("lastReportDate", "");
        String today = WatchEngine.nowDate();
        boolean changed = false;

        try {
            /* 盘中检查 */
            if (WatchEngine.isTradingHours() && now - lastCheck >= CHECK_INTERVAL_MS) {
                WatchEngine.checkNow(this);
                st.put("lastCheck", now);
                changed = true;
            }
            /* 晚间采集 18:00-19:00 窗口（当日行情/收评/期指已发布；
               两融与沪市ETF份额 T+1，由次日早晨回填） */
            if (WatchEngine.isWeekday() && WatchEngine.bjHM() >= 1800 && WatchEngine.bjHM() < 1900
                    && !today.equals(lastClose)) {
                String r = WatchEngine.dailyClose(this);
                st.put("lastCloseDate", today);
                st.put("lastCloseResult", r);
                changed = true;
            }
            /* 早晨 08:30-09:30: 先回填昨日两融/ETF份额，再出定期报告 */
            if (WatchEngine.isWeekday() && WatchEngine.bjHM() >= 830 && WatchEngine.bjHM() < 930
                    && !today.equals(st.optString("lastRefreshDate", ""))) {
                String rf = WatchEngine.refreshPrevDay(this);
                st.put("lastRefreshDate", today);
                st.put("lastRefreshResult", rf);
                changed = true;
            }
            /* 定期报告 08:30-09:30 窗口（报告引擎内部判断周一/月初，否则静默） */
            if (WatchEngine.isWeekday() && WatchEngine.bjHM() >= 830 && WatchEngine.bjHM() < 930
                    && !today.equals(lastReportDate)) {
                String r = WatchEngine.reportsAuto(this);
                st.put("lastReportDate", today);
                if (!r.isEmpty()) st.put("lastReport", r);
                changed = true;
            }
        } catch (Throwable ignored) {}

        if (changed) {
            try {
                java.io.FileOutputStream out = new java.io.FileOutputStream(new java.io.File(getFilesDir(), "state"));
                out.write(st.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.close();
            } catch (Exception ignored) {}
        }
    }

    private void show() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel("watch_keepalive", "看盘后台常驻",
                        NotificationManager.IMPORTANCE_MIN);
                ch.setShowBadge(false);
                ch.enableVibration(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
            /* 点击通知直接回到 App（否则系统默认无动作，点了没反应） */
            android.app.PendingIntent pi = null;
            try {
                Intent open = new Intent(this, MainActivity.class);
                open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                int flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 31) flags |= android.app.PendingIntent.FLAG_IMMUTABLE;
                pi = android.app.PendingIntent.getActivity(this, 9001, open, flags);
            } catch (Exception ignored) {}
            Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                    ? new Notification.Builder(this, "watch_keepalive")
                    : new Notification.Builder(this);
            b.setContentTitle("看盘哨兵 · 后台运行中")
                    .setContentText("盘中10分钟巡检 · 18:00自动复盘 · 08:30定期报告")
                    .setSmallIcon(android.R.drawable.stat_notify_more)
                    .setOngoing(true)
                    .setPriority(Notification.PRIORITY_MIN);
            if (pi != null) b.setContentIntent(pi);
            Notification n = b.build();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(ID, n);
            }
        } catch (Exception ignored) {}
    }

    /** 供 Bridge 调用: 保证服务在跑 */
    public static void ensure(Context c) {
        if (!sRunning) {
            Intent i = new Intent(c, WatchKeepService.class);
            i.setAction(ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        }
    }

    public static void stop(Context c) {
        Intent i = new Intent(c, WatchKeepService.class);
        i.setAction(ACTION_STOP);
        c.startService(i);
    }
}
