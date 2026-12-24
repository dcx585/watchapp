package com.minis.watchapp;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.KeyEvent;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import java.io.ByteArrayInputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class MainActivity extends Activity {

    private WebView web;
    private static final String CHANNEL_ID = "watch_alerts";

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        /* ★ 行情接口走 https，WebView 需放行混合内容不适用（全是 https），默认即可 */
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(false);
        s.setSupportZoom(false);
        s.setTextZoom(100);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setSupportMultipleWindows(false);
        s.setLoadsImagesAutomatically(true);
        s.setDefaultTextEncodingName("UTF-8");
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        if (Build.VERSION.SDK_INT >= 21) {
            web.setOverScrollMode(android.view.View.OVER_SCROLL_NEVER);
        }
        web.setHorizontalScrollBarEnabled(false);
        web.setVerticalScrollBarEnabled(true);
        web.setBackgroundColor(0xFFFAFAFA);

        web.setWebViewClient(new WebViewClient() {
            /* ★ 新浪行情接口强制校验 Referer，浏览器/WebView 无法自定义。
               这里在原生层代理这些请求并注入合法 Referer，解决期指数据源 */
            @Override
            @Nullable
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                android.net.Uri uri = request.getUrl();
                String host = uri.getHost() == null ? "" : uri.getHost();
                if (host.equals("hq.sinajs.cn")) {
                    try {
                        HttpURLConnection conn = (HttpURLConnection) new URL(uri.toString()).openConnection();
                        conn.setRequestProperty("Referer", "https://finance.sina.com.cn");
                        conn.setConnectTimeout(8000);
                        conn.setReadTimeout(8000);
                        String ctype = conn.getContentType() == null ? "text/plain" : conn.getContentType();
                        String charset = ctype.contains("charset=") ? ctype.substring(ctype.indexOf("charset=") + 8) : "GBK";
                        return new WebResourceResponse("text/plain", charset,
                                new ByteArrayInputStream(conn.getInputStream().readAllBytes()));
                    } catch (Exception e) {
                        return null; /* 回落到 WebView 默认行为 */
                    }
                }
                return null;
            }
        });
        web.addJavascriptInterface(new Bridge(), "WatchBridge");
        web.loadUrl("file:///android_asset/app.html");

        createChannel();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "看盘提醒", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("价位触及与风险信号");
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.createNotificationChannel(ch);
        }
    }

    /** 原生桥：JS 调用发系统通知 */
    class Bridge {

        @JavascriptInterface
        public void notify(final String title, final String body) {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 33 &&
                    ContextCompat.checkSelfPermission(getApplicationContext(),
                        android.Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
                    return;
                }
                NotificationCompat.Builder nb = new NotificationCompat.Builder(
                    getApplicationContext(), CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true);
                NotificationManagerCompat.from(getApplicationContext())
                    .notify((int) System.currentTimeMillis() % 100000, nb.build());
            });
        }

        @JavascriptInterface
        public void toast(final String msg) {
            runOnUiThread(() -> Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show());
        }

        @JavascriptInterface
        public String loadState(String name) {
            String safe = (name == null ? "default" : name).replaceAll("[^A-Za-z0-9_.-]", "_");
            try {
                java.io.File f = new java.io.File(getFilesDir(), safe);
                if (!f.exists()) return "";
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                byte[] buf = new byte[(int) f.length()];
                in.read(buf); in.close();
                return new String(buf, java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception e) { return ""; }
        }

        @JavascriptInterface
        public void saveState(String name, String json) {
            String safe = (name == null ? "default" : name).replaceAll("[^A-Za-z0-9_.-]", "_");
            try {
                java.io.FileOutputStream out = openFileOutput(safe, MODE_PRIVATE);
                out.write(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.close();
            } catch (Exception ignored) {}
        }

        /* ===== 独立后台（2026-12-24）: 文件读取、目录列表、服务开关 ===== */

        /** 读 filesDir 下相对路径文件（含子目录），不存在返回 "" */
        @JavascriptInterface
        public String fileRead(String rel) {
            String safe = rel == null ? "" : rel.replaceAll("\\.\\.", "").replaceAll("^/+", "");
            try {
                java.io.File f = new java.io.File(getFilesDir(), safe);
                if (!f.exists() || !f.isFile()) return "";
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                byte[] buf = new byte[(int) f.length()];
                in.read(buf); in.close();
                return new String(buf, java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception e) { return ""; }
        }

        /** 列 filesDir 相对目录下的文件名，按名排序返回 JSON 数组字符串 */
        @JavascriptInterface
        public String fileList(String relDir) {
            String safe = relDir == null ? "" : relDir.replaceAll("\\.\\.", "").replaceAll("^/+", "");
            try {
                java.io.File d = safe.isEmpty() ? getFilesDir() : new java.io.File(getFilesDir(), safe);
                if (!d.exists() || !d.isDirectory()) return "[]";
                String[] names = d.list();
                java.util.Arrays.sort(names == null ? new String[0] : names);
                org.json.JSONArray a = new org.json.JSONArray();
                for (String n : names != null ? names : new String[0]) a.put(n);
                return a.toString();
            } catch (Exception e) { return "[]"; }
        }

        /** 开启后台常驻服务 */
        @JavascriptInterface
        public void startKeep() {
            WatchKeepService.ensure(getApplicationContext());
        }

        /** 关闭后台常驻服务 */
        @JavascriptInterface
        public void stopKeep() {
            WatchKeepService.stop(getApplicationContext());
        }

        /** 立即手动触发一轮盘后采集（调试用） */
        @JavascriptInterface
        public void manualClose() {
            new Thread(() -> WatchEngine.dailyClose(getApplicationContext())).start();
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && web.canGoBack()) {
            web.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }
}
