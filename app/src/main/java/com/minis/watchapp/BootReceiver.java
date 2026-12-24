package com.minis.watchapp;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机自启: 恢复看盘常驻服务（仅当用户之前开启过） */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
            /* 只在用户开启过服务时自启（state 里 keepalive=true） */
            java.io.File f = new java.io.File(context.getFilesDir(), "state");
            if (!f.exists()) return;
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            byte[] buf = new byte[(int) f.length()];
            in.read(buf);
            in.close();
            String s = new String(buf, java.nio.charset.StandardCharsets.UTF_8);
            if (s.contains("\"keepalive\":true")) {
                WatchKeepService.ensure(context.getApplicationContext());
            }
        } catch (Exception ignored) {}
    }
}
