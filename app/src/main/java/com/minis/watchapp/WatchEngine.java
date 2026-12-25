package com.minis.watchapp;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.ServiceInfo;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * WatchEngine — 独立数据引擎（Java 层，不依赖 Minis）。
 *
 * 职责（2026-12-24 用户要求完全独立运行）：
 *   checkNow     : 盘中检查（基差危机/加速、急跌、价位触及）→ 系统通知
 *   dailyClose   : 15:40 盘后采集 → records/YYYY-MM-DD.json + 价位自动刷新 + 仪表盘数据
 *   reportsAuto  : 08:30 判断周五报/月报/季报 → reports/*.md，全部本地存储
 *
 * 口径红线（与 scripts/fetch_common.py 完全一致）：
 *   期货昨结算 = (涨停[9]+跌停[10])/2；现货现价 = 指数 f[3]；OI=f[6]，昨OI=f[15]
 *   拿不到的字段写"缺失"，绝不用旧值顶替。
 */
public class WatchEngine {
    static final TimeZone TZ = TimeZone.getTimeZone("Asia/Shanghai");
    static final String ALERT_CH = "watch_alerts";
    static final String KEEP_CH = "watch_keepalive";

    static final String[] BASE_INDEX_CODES = {
            "sh000001", "sz399001", "sz399006", "sh000688",
            "sh000016", "sh000300", "sh000905", "sh000852"};

    static final String[][] FUT_DEF = {
            {"IF", "sh000300"}, {"IH", "sh000016"}, {"IC", "sh000905"}, {"IM", "sh000852"}};

    static final String[] TREA_CODES = {"nf_TS0", "nf_TF0", "nf_T0", "nf_TL0"};
    static final String[] COMM_CODES = {"nf_AU0", "nf_AG0", "nf_CU0", "nf_SC0", "nf_RB0", "nf_I0"};
    static final String[][] COMM_NAMES = {
            {"nf_AU0", "沪金"}, {"nf_AG0", "沪银"}, {"nf_CU0", "沪铜"},
            {"nf_SC0", "上海原油"}, {"nf_RB0", "螺纹钢"}, {"nf_I0", "铁矿石"},
            {"hf_XAU", "伦金"}, {"hf_CAD", "伦铜"}, {"hf_OIL", "布油"}};
    static final String[] ETF_SH_CODES = {"510050", "510300", "510500", "588000", "588080", "511090"};
    static final String[] ETF_SH_NAMES = {"50ETF", "300ETF", "500ETF", "科创50", "科创板50", "30年国债"};

    /* ================= 基础工具 ================= */

    static SimpleDateFormat fmt(String p) {
        SimpleDateFormat f = new SimpleDateFormat(p, Locale.US);
        f.setTimeZone(TZ);
        return f;
    }

    static String nowDate() { return fmt("yyyy-MM-dd").format(new Date()); }

    static String nowTime() { return fmt("HH:mm:ss").format(new Date()); }

    static int bjHM() {
        Calendar c = Calendar.getInstance(TZ);
        return c.get(Calendar.HOUR_OF_DAY) * 100 + c.get(Calendar.MINUTE);
    }

    static int bjDow() { return Calendar.getInstance(TZ).get(Calendar.DAY_OF_WEEK); }

    static boolean isTradingHours() {
        int dow = bjDow();
        if (dow == Calendar.SATURDAY || dow == Calendar.SUNDAY) return false;
        int hm = bjHM();
        return (hm >= 930 && hm <= 1130) || (hm >= 1300 && hm <= 1500);
    }

    static boolean isWeekday() {
        int dow = bjDow();
        return dow != Calendar.SATURDAY && dow != Calendar.SUNDAY;
    }

    static File fdir(Context c) { return c.getFilesDir(); }

    static File sub(Context c, String rel) {
        File f = new File(fdir(c), rel);
        File p = f.getParentFile();
        if (p != null) p.mkdirs();
        return f;
    }

    static String readText(File f) {
        try {
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) { return ""; }
    }

    static void writeText(File f, String s) {
        try {
            FileOutputStream out = new FileOutputStream(f);
            out.write(s.getBytes(StandardCharsets.UTF_8));
            out.close();
        } catch (Exception ignored) {}
    }

    static JSONObject jget(Context c, String rel) {
        String s = readText(new File(fdir(c), rel));
        if (s.isEmpty()) return new JSONObject();
        try { return new JSONObject(s); } catch (Exception e) { return new JSONObject(); }
    }

    static void jput(Context c, String rel, JSONObject o) { writeText(new File(fdir(c), rel), o.toString()); }

    static String httpGet(String url, String referer) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            if (referer != null) conn.setRequestProperty("Referer", referer);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13)");
            conn.setConnectTimeout(9000);
            conn.setReadTimeout(9000);
            int code = conn.getResponseCode();
            if (code != 200) return "";
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            byte[] raw = bo.toByteArray();
            String out = new String(raw, StandardCharsets.UTF_8);
            if (out.contains("\ufffd")) out = new String(raw, "GBK");
            return out;
        } catch (Exception e) { return ""; }
    }

    /** 新浪批量行情 → {code: fields[]} */
    static JSONObject sinaBatch(List<String> codes) {
        if (codes.isEmpty()) return new JSONObject();
        StringBuilder sb = new StringBuilder("https://hq.sinajs.cn/list=");
        for (int i = 0; i < codes.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(codes.get(i));
        }
        String raw = httpGet(sb.toString(), "https://finance.sina.com.cn");
        JSONObject out = new JSONObject();
        for (String line : raw.split(";")) {
            Matcher m = Pattern.compile("hq_str_(\\w+)=\"([^\"]*)\"").matcher(line);
            if (m.find() && !m.group(2).isEmpty()) {
                try {
                    out.put(m.group(1), new JSONArray(joinSplit(m.group(2))));
                } catch (Exception ignored) {}
            }
        }
        return out;
    }

    static List<String> joinSplit(String s) {
        List<String> arr = new ArrayList<>();
        for (String x : s.split(",")) arr.add(x);
        return arr;
    }

    static JSONArray arrOf(String... xs) {
        JSONArray a = new JSONArray();
        for (String x : xs) a.put(x);
        return a;
    }

    static List<String> arrList(String[] xs) {
        List<String> l = new ArrayList<>();
        for (String x : xs) l.add(x);
        return l;
    }

    /* ================= 快照 ================= */

    /** 指数快照（额外带上 watchlist 里的 ETF/指数代码） */
    static JSONObject indicesSnapshot(Context c, JSONObject watchlist) {
        List<String> codes = new ArrayList<>();
        for (String s : BASE_INDEX_CODES) codes.add(s);
        try {
            JSONArray items = watchlist.optJSONArray("items");
            if (items != null) for (int i = 0; i < items.length(); i++) {
                String code = items.getJSONObject(i).optString("code");
                if (!codes.contains(code)) codes.add(code);
            }
        } catch (Exception ignored) {}
        JSONObject d = sinaBatch(codes);
        JSONObject res = new JSONObject();
        for (String code : codes) {
            JSONArray f = d.optJSONArray(code);
            JSONObject r = new JSONObject();
            try {
                if (f == null || f.length() < 6 || f.optString(3).isEmpty()) {
                    r.put("status", "缺失");
                } else {
                    double prev = Double.parseDouble(f.optString(2, "0"));
                    double cur = Double.parseDouble(f.optString(3, "0"));
                    if (prev == 0 || cur == 0) { r.put("status", "缺失"); }
                    else {
                        r.put("name", f.optString(0));
                        r.put("prev", prev);
                        r.put("price", cur);
                        r.put("high", Double.parseDouble(f.optString(4, "0")));
                        r.put("low", Double.parseDouble(f.optString(5, "0")));
                        r.put("pct", Math.round((cur - prev) / prev * 10000.0) / 100.0);
                        r.put("status", "ok");
                    }
                }
            } catch (Exception e) { try { r.put("status", "缺失"); } catch (Exception ignored2) {} }
            try { res.put(code, r); } catch (Exception ignored) {}
        }
        return res;
    }

    /** 期指快照：正确基差口径 */
    static JSONObject futuresSnapshot(JSONObject idx) {
        List<String> codes = new ArrayList<>();
        for (String[] p : FUT_DEF) codes.add("nf_" + p[0] + "0");
        JSONObject d = sinaBatch(codes);
        JSONObject res = new JSONObject();
        for (String[] p : FUT_DEF) {
            String key = "nf_" + p[0] + "0";
            JSONArray f = d.optJSONArray(key);
            JSONObject r = new JSONObject();
            try {
                if (f == null || f.length() < 16 || f.optString(3).isEmpty()
                        || "0.000".equals(f.optString(9))) {
                    r.put("status", "缺失");
                } else {
                    double close = Double.parseDouble(f.optString(3));
                    double presettle = (Double.parseDouble(f.optString(9)) + Double.parseDouble(f.optString(10))) / 2;
                    double oi = Double.parseDouble(f.optString(6));
                    double preOi = Double.parseDouble(f.optString(15));
                    r.put("close", close);
                    r.put("chg_settle", Math.round((close - presettle) * 10) / 10.0);
                    r.put("oi", oi);
                    r.put("d_oi", Math.round(oi - preOi));
                    r.put("status", "ok");
                    JSONObject sp = idx.optJSONObject(p[1]);
                    if (sp != null && sp.optDouble("price", 0) > 0) {
                        double price = sp.getDouble("price");
                        double b = close - price;
                        r.put("spot", price);
                        r.put("basis", Math.round(b * 10) / 10.0);
                        r.put("basis_pct", Math.round(b / price * 10000.0) / 100.0);
                    } else {
                        r.put("basis_pct", JSONObject.NULL);
                    }
                }
            } catch (Exception e) { try { r.put("status", "缺失"); } catch (Exception ignored2) {} }
            try { res.put(p[0], r); } catch (Exception ignored) {}
        }
        return res;
    }

    static JSONObject treasurySnapshot() {
        JSONObject d = sinaBatch(arrList(TREA_CODES));
        JSONObject res = new JSONObject();
        for (String p : new String[]{"TS", "TF", "T", "TL"}) {
            JSONArray f = d.optJSONArray("nf_" + p + "0");
            JSONObject r = new JSONObject();
            try {
                if (f == null || f.length() < 16 || "0.000".equals(f.optString(9))) {
                    r.put("status", "缺失");
                } else {
                    double close = Double.parseDouble(f.optString(3));
                    double presettle = (Double.parseDouble(f.optString(9)) + Double.parseDouble(f.optString(10))) / 2;
                    r.put("close", close);
                    r.put("chg_settle", Math.round((close - presettle) * 1000) / 1000.0);
                    r.put("d_oi", Math.round(Double.parseDouble(f.optString(6)) - Double.parseDouble(f.optString(15))));
                    r.put("status", "ok");
                }
            } catch (Exception e) { try { r.put("status", "缺失"); } catch (Exception ignored2) {} }
            try { res.put(p, r); } catch (Exception ignored) {}
        }
        return res;
    }

    static JSONObject commoditiesSnapshot() {
        List<String> codes = new ArrayList<>();
        for (String[] x : COMM_NAMES) codes.add(x[0]);
        JSONObject d = sinaBatch(codes);
        JSONObject res = new JSONObject();
        for (String[] def : COMM_NAMES) {
            JSONArray f = d.optJSONArray(def[0]);
            JSONObject r = new JSONObject();
            try {
                if (f == null || f.length() < 10) { r.put("status", "缺失"); }
                else if (def[0].startsWith("hf_")) { /* 外盘: 现价=f0, 昨收=f8 */
                    double cur = Double.parseDouble(f.optString(0));
                    double prev = Double.parseDouble(f.optString(8));
                    r.put("name", def[1]);
                    r.put("close", cur);
                    r.put("prev_close", Double.parseDouble(f.optString(7)));
                    r.put("pct", prev != 0 ? Math.round((cur - prev) / prev * 10000.0) / 100.0 : JSONObject.NULL);
                    r.put("status", "ok");
                } else { /* 内盘: 现价=f8, 昨结=f9 */
                    double cur = Double.parseDouble(f.optString(8));
                    double pres = Double.parseDouble(f.optString(9));
                    r.put("name", def[1]);
                    r.put("pct", pres != 0 ? Math.round((cur - pres) / pres * 10000.0) / 100.0 : JSONObject.NULL);
                    r.put("status", "ok");
                }
            } catch (Exception e) { try { r.put("status", "缺失"); } catch (Exception ignored2) {} }
            try { res.put(def[0], r); } catch (Exception ignored) {}
        }
        return res;
    }

    static JSONObject usSnapshot() {
        String raw = httpGet("https://qt.gtimg.cn/q=usDJI,usIXIC,usINX", null);
        JSONObject res = new JSONObject();
        String[][] defs = {{"usDJI", "道琼斯"}, {"usIXIC", "纳斯达克"}, {"usINX", "标普500"}};
        for (String[] def : defs) {
            int at = raw.indexOf("v_" + def[0] + "=\"");
            JSONObject r = new JSONObject();
            try {
                if (at < 0) { r.put("status", "缺失"); }
                else {
                    int end = raw.indexOf('"', at + def[0].length() + 4);
                    String body = raw.substring(at + def[0].length() + 4, end < 0 ? raw.length() : end);
                    String[] f = body.split("~");
                    if (f.length > 5) {
                        double close = Double.parseDouble(f[3]);
                        double prev = Double.parseDouble(f[4]);
                        r.put("name", def[1]);
                        r.put("close", close);
                        r.put("prev", prev);
                        r.put("pct", prev != 0 ? Math.round((close - prev) / prev * 10000.0) / 100.0 : 0);
                        r.put("status", "ok");
                    } else r.put("status", "缺失");
                }
            } catch (Exception e) { try { r.put("status", "缺失"); } catch (Exception ignored2) {} }
            try { res.put(def[1], r); } catch (Exception ignored) {}
        }
        return res;
    }

    /** 美债官方CSV → 最近一行 {y2,y10,y30,date} */
    static JSONObject ustSnapshot() {
        String csv = httpGet("https://home.treasury.gov/resource-center/data-chart-center/interest-rates" +
                "/daily-treasury-rates.csv/2026/all?type=daily_treasury_yield_curve&field_tdr_date_value=2026&page&_format=csv", null);
        JSONObject r = new JSONObject();
        try {
            String[] lines = csv.trim().split("\n");
            if (lines.length < 3) { r.put("status", "缺失"); return r; }
            String[] last = lines[lines.length - 1].split(",");
            if (last.length >= 15) {
                r.put("date", last[0]);
                r.put("y2", Double.parseDouble(last[8]));
                r.put("y10", Double.parseDouble(last[12]));
                r.put("y30", Double.parseDouble(last[14]));
                r.put("status", "ok");
            } else r.put("status", "缺失");
        } catch (Exception e) { try { r.put("status", "缺失"); } catch (Exception ignored2) {} }
        return r;
    }

    /** 沪市ETF份额，当日未发布自动回退前一日 */
    static JSONObject etfSharesSnapshot(String date) {
        JSONObject r = new JSONObject();
        try {
            SimpleDateFormat inF = fmt("yyyy-MM-dd");
            Date d = inF.parse(date);
            Calendar cal = Calendar.getInstance(TZ);
            cal.setTime(d);
            for (int attempt = 0; attempt < 4; attempt++) {
                String ds = fmt("yyyy-MM-dd").format(cal.getTime());
                String url = ("http://query.sse.com.cn/commonQuery.do?isPagination=true&pageHelp.pageSize=100" +
                        "&pageHelp.pageNo=1&sqlId=COMMON_SSE_ZQPZ_ETFZL_XXPL_ETFGM_SEARCH_L&STAT_DATE=" + ds);
                String out = httpGet(url, "http://www.sse.com.cn/");
                JSONObject vol = new JSONObject();
                try {
                    JSONArray data = new JSONObject(out).getJSONArray("result");
                    for (int i = 0; i < data.length(); i++) {
                        JSONObject row = data.getJSONObject(i);
                        String code = row.optString("SEC_CODE");
                        for (int k = 0; k < ETF_SH_CODES.length; k++) {
                            if (ETF_SH_CODES[k].equals(code)) {
                                vol.put(ETF_SH_NAMES[k], Double.parseDouble(row.optString("TOT_VOL", "0")));
                            }
                        }
                    }
                } catch (Exception ignored) {}
                if (vol.length() > 0) {
                    r.put("status", "ok");
                    r.put("date", date);
                    r.put("actual_date", ds + (ds.equals(date) ? "" : "（当日数据T+1，回退至最近可得）"));
                    r.put("vol_wan", vol);
                    return r;
                }
                cal.add(Calendar.DAY_OF_MONTH, -1);
            }
            r.put("status", "缺失");
        } catch (Exception e) { try { r.put("status", "缺失"); } catch (Exception ignored2) {} }
        return r;
    }

    /** 财联社电报（今日）→ [{text, time}] */
    static JSONArray clsToday() {
        JSONArray out = new JSONArray();
        String lastTime = "";
        String today = nowDate();
        for (int page = 0; page < 12; page++) {
            /* 参数按字典序: app, category, last_time, os, refresh_type, rn, sv
               签名 = md5( sha1(该排序query) ) —— 必须与请求参数完全一致 */
            String q = "app=CailianpressWeb&category=&last_time=" + lastTime
                    + "&os=web&refresh_type=1&rn=30&sv=8.4.6";
            String sign = clsSign(q);
            String url = "https://www.cls.cn/v1/roll/get_roll_list?" + q + "&sign=" + sign;
            String raw = httpGet(url, "https://www.cls.cn/telegraph");
            if (raw.isEmpty()) break;
            JSONArray arr = null;
            try {
                arr = new JSONObject(raw).getJSONObject("data").getJSONArray("roll_data");
            } catch (Exception e) { break; }
            if (arr == null || arr.length() == 0) break;
            boolean old = false;
            for (int i = arr.length() - 1; i >= 0; i--) {
                try {
                    JSONObject it = arr.getJSONObject(i);
                    long ts = it.optLong("ctime") * 1000L;
                    String ds = fmt("yyyy-MM-dd").format(new Date(ts));
                    lastTime = String.valueOf(it.optLong("ctime"));
                    if (today.equals(ds)) {
                        JSONObject o = new JSONObject();
                        o.put("text", it.optString("content", it.optString("title", "")));
                        o.put("ts", ts);
                        out.put(o);
                    } else if (ds.compareTo(today) < 0) old = true;
                } catch (Exception ignored) {}
            }
            if (old) break;
        }
        return out;
    }

    static String clsSign(String queryNoSign) {
        try {
            java.security.MessageDigest sha1 = java.security.MessageDigest.getInstance("SHA-1");
            byte[] h1 = sha1.digest(queryNoSign.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb1 = new StringBuilder();
            for (byte b : h1) sb1.append(String.format("%02x", b));
            java.security.MessageDigest md5 = java.security.MessageDigest.getInstance("MD5");
            byte[] h2 = md5.digest(sb1.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder sb2 = new StringBuilder();
            for (byte b : h2) sb2.append(String.format("%02x", b));
            return sb2.toString();
        } catch (Exception e) { return ""; }
    }

    static String findTelegram(JSONArray list, String... keys) {
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o == null) continue;
            String t = o.optString("text");
            boolean all = true;
            for (String k : keys) if (!t.contains(k)) { all = false; break; }
            if (all && !t.isEmpty()) return t.length() > 600 ? t.substring(0, 600) : t;
        }
        return "缺失";
    }

    /* ================= 盘中检查 ================= */

    static void notifyAlert(Context c, String title, String body) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(ALERT_CH, "看盘提醒",
                        NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("价位触及与风险信号");
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = (Build.VERSION.SDK_INT >= 26)
                    ? new Notification.Builder(c, ALERT_CH)
                    : new Notification.Builder(c);
            b.setContentTitle(title).setContentText(body)
                    .setSmallIcon(android.R.drawable.ic_dialog_alert)
                    .setAutoCancel(true);
            nm.notify((int) (System.currentTimeMillis() % 100000), b.build());
        } catch (Exception ignored) {}
    }

    /** 盘中一轮检查，返回 alerts 数（供日志） */
    public static int checkNow(Context c) {
        JSONObject wl = jget(c, "watchlist");
        JSONObject idx = indicesSnapshot(c, wl);
        JSONObject fut = futuresSnapshot(idx);
        List<String> alerts = new ArrayList<>();
        JSONObject st = jget(c, "state");
        JSONObject prev = st.optJSONObject("prev_close_basis");
        if (prev == null) prev = new JSONObject();

        /* 基差规则: 危机 / 跳扩 / 加速 */
        for (String p : new String[]{"IM", "IC"}) {
            JSONObject r = fut.optJSONObject(p);
            if (r == null || !r.has("basis_pct") || r.isNull("basis_pct")) continue;
            double bp = r.optDouble("basis_pct");
            if (bp <= -3.0) {
                alerts.add("基差危机|" + p + "基差率" + String.format(Locale.US, "%.2f", bp) + "%，贴水深度越过-3%警戒线");
            }
            if (prev.has(p)) {
                double pp = prev.optDouble(p);
                double jump = bp - pp;
                if (jump <= -1.0) {
                    alerts.add("贴水跳扩|" + p + "基差" + String.format(Locale.US, "%.2f", bp)
                            + "%较昨收" + String.format(Locale.US, "%.2f", pp) + "%扩张"
                            + String.format(Locale.US, "%.2f", -jump) + "pp");
                } else {
                    double widen = pp - bp;
                    if (widen >= 0.30 && bp <= -2.5) {
                        alerts.add("贴水加速|" + p + "基差" + String.format(Locale.US, "%.2f", bp)
                                + "%较昨收" + String.format(Locale.US, "%.2f", pp) + "%扩张"
                                + String.format(Locale.US, "%.2f", widen) + "pp，贴水加深中");
                    }
                }
            }
        }
        /* 急跌 */
        for (String code : new String[]{"sh000688", "sz399006"}) {
            JSONObject r = idx.optJSONObject(code);
            if (r != null && "ok".equals(r.optString("status")) && r.optDouble("pct", 0) <= -2.5) {
                alerts.add("急跌|" + r.optString("name") + " " + String.format(Locale.US, "%.2f", r.optDouble("pct", 0))
                        + "%，现价" + r.optDouble("price", 0));
            }
        }
        /* 价位触及（双向 + 盘中穿越回稳/回落） */
        try {
            JSONArray items = wl.optJSONArray("items");
            if (items != null) for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                JSONObject r = idx.optJSONObject(it.optString("code"));
                if (r == null || !"ok".equals(r.optString("status"))) continue;
                double cur = r.optDouble("price", 0);
                JSONArray lvls = it.optJSONArray("levels");
                if (lvls == null) continue;
                for (int k = 0; k < lvls.length(); k++) {
                    JSONObject lv = lvls.getJSONObject(k);
                    if (lv.optBoolean("stale")) continue;
                    double lp = lv.optDouble("price", 0);
                    if (lp == 0) continue;
                    String side = lv.optString("side");
                    String label = lv.optString("label");
                    String hit = null;
                    if (("down".equals(side) || "both".equals(side)) && cur <= lp)
                        hit = "跌破" + label + " " + lp;
                    else if (("up".equals(side) || "both".equals(side)) && cur >= lp)
                        hit = "触及" + label + " " + lp;
                    double low = r.optDouble("low", 0), high = r.optDouble("high", 0);
                    if (hit == null && "down".equals(side) && low > 0 && low <= lp && cur > lp)
                        hit = "盘中下探" + label + " " + lp + "后回稳";
                    if (hit == null && "up".equals(side) && high > 0 && high >= lp && cur < lp)
                        hit = "盘中触及" + label + " " + lp + "后回落";
                    if (hit != null) {
                        alerts.add(it.optString("name") + "|" + hit + "，现价" + cur
                                + "（" + String.format(Locale.US, "%+.2f", r.optDouble("pct", 0)) + "%）");
                    }
                }
            }
        } catch (Exception ignored) {}

        /* 去重 30 分钟后发通知 */
        long now = System.currentTimeMillis();
        JSONObject fired = st.optJSONObject("fired");
        if (fired == null) fired = new JSONObject();
        int sent = 0;
        for (String a : alerts) {
            int bar = a.indexOf('|');
            String kind = bar > 0 ? a.substring(0, bar) : a;
            String body = bar > 0 ? a.substring(bar + 1) : "";
            String key = kind + "|" + (body.contains("，") ? body.substring(0, body.indexOf('，')) : body);
            if (now - fired.optLong(key, 0) < 1800_000L) continue;
            notifyAlert(c, "⚠️ " + kind, body);
            try { fired.put(key, now); } catch (Exception ignored) {}
            sent++;
        }
        try { st.put("fired", fired); } catch (Exception ignored) {}
        if (bjHM() >= 1500 && bjHM() < 1600) {
            JSONObject base = new JSONObject();
            for (String p : new String[]{"IF", "IH", "IC", "IM"}) {
                JSONObject r = fut.optJSONObject(p);
                if (r != null && r.has("basis_pct") && !r.isNull("basis_pct")) {
                    try { base.put(p, r.getDouble("basis_pct")); } catch (Exception ignored) {}
                }
            }
            try { st.put("prev_close_basis", base); } catch (Exception ignored) {}
        }
        jput(c, "state", st);

        /* live.json 同步给界面 */
        JSONObject live = new JSONObject();
        try {
            live.put("time", nowTime());
            live.put("date", nowDate());
            live.put("indices", idx);
            live.put("futures", fut);
            JSONArray al = new JSONArray();
            for (String a : alerts) al.put(a);
            live.put("alerts", al);
        } catch (Exception ignored) {}
        jput(c, "live", live);
        /* 同步镜像一份带扩展名的，便于 web 端读取 */
        writeText(sub(c, "data/live.json"), live.toString());
        return sent;
    }

    /* ================= 日K与价位自动刷新 ================= */

    static JSONArray kline(String symbol, int datalen) {
        String url = "https://quotes.sina.cn/cn/api/jsonp_v2.php/x/CN_MarketDataService.getKLineData" +
                "?symbol=" + symbol + "&scale=240&ma=no&datalen=" + datalen;
        String out = httpGet(url, "https://finance.sina.com.cn");
        int s = out.indexOf('('), e2 = out.lastIndexOf(')');
        if (s < 0 || e2 <= s) return new JSONArray();
        try { return new JSONArray(out.substring(s + 1, e2)); } catch (Exception ex) { return new JSONArray(); }
    }

    /** 价位自动刷新：回填 auto 结构位 + 手工价 stale 标记。返回摘要行 */
    public static List<String> levelsRefresh(Context c) {
        List<String> summary = new ArrayList<>();
        JSONObject wl = jget(c, "watchlist");
        try {
            JSONArray items = wl.optJSONArray("items");
            if (items == null) return summary;
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.getJSONObject(i);
                JSONArray ks = kline(it.optString("code"), 250);
                if (ks.length() < 15) {
                    summary.add(it.optString("name") + ": 跳过（K线不足）");
                    continue;
                }
                double price = 0, ma60 = 0, yLow = Double.MAX_VALUE;
                double swLow = Double.MAX_VALUE, swHigh = 0;
                List<Double> closes = new ArrayList<>();
                List<Double> recentLow = new ArrayList<>(), recentHigh = new ArrayList<>();
                int n = ks.length();
                for (int k = 0; k < n; k++) {
                    double cl = ks.getJSONObject(k).optDouble("close");
                    double hi = ks.getJSONObject(k).optDouble("high");
                    double lo = ks.getJSONObject(k).optDouble("low");
                    closes.add(cl);
                    if (k >= n - 10) { recentLow.add(lo); recentHigh.add(hi); }
                    if (lo < yLow) yLow = lo;
                }
                price = closes.get(n - 1);
                int nn = Math.min(60, n);
                for (int k = n - nn; k < n; k++) ma60 += closes.get(k);
                ma60 /= nn;
                for (double x : recentLow) if (x < swLow) swLow = x;
                for (double x : recentHigh) if (x > swHigh) swHigh = x;

                /* 手工价过时判定 */
                int staled = 0;
                JSONArray lvls = it.optJSONArray("levels");
                if (lvls != null) for (int k = 0; k < lvls.length(); k++) {
                    JSONObject lv = lvls.getJSONObject(k);
                    if (lv.optBoolean("auto")) continue;
                    double lp = lv.optDouble("price", 0);
                    String side = lv.optString("side");
                    if (lp == 0 || side.isEmpty()) continue;
                    boolean allBelow = true, allAbove = true;
                    for (double cl : closes.subList(Math.max(0, n - 3), n)) {
                        if (cl >= lp) allBelow = false;
                        if (cl <= lp) allAbove = false;
                    }
                    String reason = null;
                    if ("down".equals(side) && allBelow) reason = "连续3日收于" + lp + "下方";
                    else if ("up".equals(side) && allAbove) reason = "连续3日收于" + lp + "上方";
                    else if (Math.abs(price - lp) / price > 0.30) reason = "偏离现价超30%";
                    if (reason != null) {
                        lv.put("stale", true);
                        lv.put("stale_reason", reason);
                        staled++;
                    } else {
                        lv.remove("stale");
                        lv.remove("stale_reason");
                    }
                }
                /* 自动结构位: 移除旧auto再加新 */
                JSONArray manual = new JSONArray();
                if (lvls != null) for (int k = 0; k < lvls.length(); k++) {
                    if (!lvls.getJSONObject(k).optBoolean("auto")) manual.put(lvls.getJSONObject(k));
                }
                JSONArray autos = new JSONArray();
                double r60 = Math.round(ma60 * 10) / 10.0;
                autos.put(new JSONObject().put("label", price < ma60 ? "MA60收复(自动)" : "MA60破位(自动)")
                        .put("price", r60).put("side", price < ma60 ? "up" : "down").put("auto", true));
                autos.put(new JSONObject().put("label", "10日低(自动)")
                        .put("price", Math.round(swLow * 10) / 10.0).put("side", "down").put("auto", true));
                autos.put(new JSONObject().put("label", "10日高(自动)")
                        .put("price", Math.round(swHigh * 10) / 10.0).put("side", "up").put("auto", true));
                if (price > yLow * 1.03)
                    autos.put(new JSONObject().put("label", "年内低(自动)")
                            .put("price", Math.round(yLow * 10) / 10.0).put("side", "down").put("auto", true));
                JSONArray merged = new JSONArray();
                for (int k = 0; k < manual.length(); k++) merged.put(manual.getJSONObject(k));
                for (int k = 0; k < autos.length(); k++) merged.put(autos.getJSONObject(k));
                it.put("levels", merged);
                String line = it.optString("name") + ": 自动价位" + autos.length() + "条(现价" + price + ")"
                        + (staled > 0 ? "，手工价过时" + staled + "条" : "");
                summary.add(line);
            }
            wl.put("updated", nowDate());
            wl.put("levels_auto_refreshed", nowDate());
            jput(c, "watchlist", wl);
            writeText(sub(c, "data/watchlist.json"), wl.toString());
        } catch (Exception e) {
            summary.add("levels err: " + e.getMessage());
        }
        return summary;
    }

    /* ================= 盘后采集 ================= */

    /**
     * 次日早晨回填 T+1 数据：两融 + 沪市ETF份额 + 纳指详情。
     * 只补缺失项，不覆盖已有值；若全部已填则静默跳过。
     */
    public static String refreshPrevDay(Context c) {
        try {
            /* 找到最近一个早于今天的、存在记录的交易日 */
            File dir = sub(c, "data/records");
            String[] fs = dir.list();
            if (fs == null) return "";
            String today = nowDate();
            String target = null;
            for (String f : fs) {
                if (!f.matches("\\d{4}-\\d{2}-\\d{2}\\.json")) continue;
                String d = f.substring(0, 10);
                if (d.compareTo(today) < 0 && (target == null || d.compareTo(target) > 0)) target = d;
            }
            if (target == null) return "";

            JSONObject rec = new JSONObject(readText(sub(c, "data/records/" + target + ".json")));
            boolean changed = false;

            /* 回填 ETF 份额（T+1，早晨应已发布 target 当日数据） */
            JSONObject es = rec.optJSONObject("etf_shares");
            if (es == null || !"ok".equals(es.optString("status"))
                    || !es.optString("actual_date", "").startsWith(target)) {
                JSONObject fresh = etfSharesSnapshot(target);
                if ("ok".equals(fresh.optString("status"))
                        && fresh.optString("actual_date", "").startsWith(target)) {
                    rec.put("etf_shares", fresh);
                    changed = true;
                }
            }
            /* 回填两融（早间电报发布 T-1 数据） */
            String marg = rec.optString("margin_telegram", "缺失");
            if (marg.isEmpty() || "缺失".equals(marg)) {
                JSONArray tels = clsToday(); /* 今天早上发的电报，内容是 target 的两融 */
                String t = findTelegram(tels, "融资余额");
                if (!"缺失".equals(t)) {
                    rec.put("margin_telegram", t);
                    changed = true;
                }
            }
            if (!changed) return "昨日记录已完整，无需回填";

            writeText(recFile(c, target), rec.toString());
            exportDashboard(c);
            return "已回填 " + target + " 的两融/ETF份额数据";
        } catch (Exception e) {
            return "";
        }
    }

    static File recFile(Context c, String date) {
        return sub(c, "data/records/" + date + ".json");
    }

    public static String dailyClose(Context c) {
        String date = nowDate();
        File recFile = sub(c, "data/records/" + date + ".json");
        if (recFile.exists()) return "已存在，跳过";
        try {
            JSONObject rec = new JSONObject();
            rec.put("date", date);
            rec.put("generated", nowDate() + "T" + nowTime() + " +08:00");
            JSONObject wl = jget(c, "watchlist");
            JSONObject idx = indicesSnapshot(c, wl);
            JSONObject fut = futuresSnapshot(idx);
            rec.put("indices", idx);
            rec.put("futures", fut);
            rec.put("treasury_futures", treasurySnapshot());
            rec.put("commodities", commoditiesSnapshot());
            rec.put("us", usSnapshot());
            rec.put("ust", ustSnapshot());
            rec.put("etf_shares", etfSharesSnapshot(date));
            JSONArray tels = clsToday();
            rec.put("margin_telegram", findTelegram(tels, "融资余额"));
            rec.put("lianban_telegram", findTelegram(tels, "连板股分析"));
            rec.put("shouping_telegram", findTelegram(tels, "收评"));
            rec.put("nanxiang_telegram", "缺失");
            rec.put("notes", new JSONArray());
            writeText(recFile, rec.toString());

            /* index.json 维护 */
            File idxFile = sub(c, "data/records/index.json");
            JSONArray index;
            try { index = new JSONArray(readText(idxFile)); }
            catch (Exception e) { index = new JSONArray(); }
            JSONObject entry = new JSONObject();
            entry.put("date", date);
            JSONObject kc = idx.optJSONObject("sh000688");
            JSONObject im = fut.optJSONObject("IM");
            entry.put("kc50_pct", kc == null ? JSONObject.NULL : kc.opt("pct"));
            entry.put("im_basis", im == null ? JSONObject.NULL : im.opt("basis_pct"));
            entry.put("im_doi", im == null ? JSONObject.NULL : im.opt("d_oi"));
            JSONArray newArr = new JSONArray();
            boolean replaced = false;
            for (int i = 0; i < index.length(); i++) {
                JSONObject e = index.getJSONObject(i);
                if (date.equals(e.optString("date"))) { newArr.put(entry); replaced = true; }
                else newArr.put(e);
            }
            if (!replaced) { /* 排序插入 */
                int pos = 0;
                for (int i = 0; i < newArr.length(); i++) {
                    if (newArr.getJSONObject(i).optString("date").compareTo(date) < 0) pos = i + 1;
                }
                JSONArray tmp = new JSONArray();
                for (int i = 0; i < pos; i++) tmp.put(newArr.getJSONObject(i));
                tmp.put(entry);
                for (int i = pos; i < newArr.length(); i++) tmp.put(newArr.getJSONObject(i));
                newArr = tmp;
            }
            writeText(idxFile, newArr.toString());

            /* 价位刷新 + 报告判断 */
            List<String> lv = levelsRefresh(c);
            StringBuilder sb = new StringBuilder();
            for (String s : lv) sb.append(s).append('\n');
            /* 15:40 采集也跑一次报告判断（周一早上漏跑的兜底） */
            String rep = reportsAuto(c);
            exportDashboard(c);

            /* 收盘通知（一句话） */
            double kcPct = kc == null ? 0 : kc.optDouble("pct", 0);
            String miss = "";
            JSONObject imR = fut.optJSONObject("IM");
            JSONObject icR = fut.optJSONObject("IC");
            if (imR == null || !"ok".equals(imR.optString("status"))) miss += "IM基差";
            if (icR == null || !"ok".equals(icR.optString("status"))) miss += miss.isEmpty() ? "IC基差" : " IC基差";
            String esStatus = rec.optJSONObject("etf_shares") == null ? "缺失"
                    : rec.optJSONObject("etf_shares").optString("status");
            if (!"ok".equals(esStatus)) miss += miss.isEmpty() ? "ETF份额" : " ETF份额";
            notifyAlert(c, "盘后记录 " + date,
                    "科创50 " + String.format(Locale.US, "%.2f", kcPct) + "% | "
                            + (miss.isEmpty() ? "数据齐全" : "缺失:" + miss));
            return "saved " + date + "\n" + sb + (rep.isEmpty() ? "" : "report: " + rep);
        } catch (Exception e) {
            return "err: " + e.getMessage();
        }
    }

    /** 把 records/live 等打包成仪表盘嵌入数据（web端 index_data） */
    static void exportDashboard(Context c) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("live", jget(c, "live"));
            payload.put("wl", jget(c, "watchlist"));
            JSONArray index;
            try { index = new JSONArray(readText(sub(c, "data/records/index.json"))); }
            catch (Exception e) { index = new JSONArray(); }
            payload.put("idx", index);
            if (index.length() > 0) {
                String last = index.getJSONObject(index.length() - 1).optString("date");
                String recStr = readText(sub(c, "data/records/" + last + ".json"));
                try {
                    JSONObject rec = new JSONObject(recStr);
                    rec.put("margin_telegram", truncate(rec.optString("margin_telegram"), 200));
                    rec.put("lianban_telegram", truncate(rec.optString("lianban_telegram"), 200));
                    rec.put("shouping_telegram", truncate(rec.optString("shouping_telegram"), 200));
                    rec.put("nanxiang_telegram", truncate(rec.optString("nanxiang_telegram"), 200));
                    payload.put("record", rec);
                } catch (Exception ignored) {}
            }
            writeText(sub(c, "data/index_data.json"), payload.toString());
        } catch (Exception ignored) {}
    }

    static String truncate(String s, int n) {
        if (s == null) return "";
        return s.length() > n ? s.substring(0, n) : s;
    }

    /* ================= 定期报告 ================= */

    /** 08:30 / 盘后兜底: 判断今天该出什么报告。返回报告路径或空串 */
    public static String reportsAuto(Context c) {
        Calendar cal = Calendar.getInstance(TZ);
        int dow = cal.get(Calendar.DAY_OF_WEEK);
        int day = cal.get(Calendar.DAY_OF_MONTH);
        String kind = null;
        if (dow == Calendar.MONDAY) kind = "weekly";
        else if (day == 1) kind = (cal.get(Calendar.MONTH) == Calendar.JANUARY
                || cal.get(Calendar.MONTH) == Calendar.APRIL
                || cal.get(Calendar.MONTH) == Calendar.JULY
                || cal.get(Calendar.MONTH) == Calendar.OCTOBER) ? "quarterly" : "monthly";
        if (kind == null) return "";

        Calendar start = (Calendar) cal.clone(), end = (Calendar) cal.clone();
        if ("weekly".equals(kind)) {
            while (start.get(Calendar.DAY_OF_WEEK) != Calendar.MONDAY) start.add(Calendar.DAY_OF_MONTH, -1);
            start.add(Calendar.DAY_OF_MONTH, -7);
            end.setTimeInMillis(start.getTimeInMillis());
            end.add(Calendar.DAY_OF_MONTH, 6);
        } else {
            end.set(Calendar.DAY_OF_MONTH, 1);
            end.add(Calendar.DAY_OF_MONTH, -1);
            start.setTimeInMillis(end.getTimeInMillis());
            start.set(Calendar.DAY_OF_MONTH, 1);
            if ("quarterly".equals(kind)) {
                int m = end.get(Calendar.MONTH); /* 上季度末月 */
                start.set(Calendar.MONTH, m - 2);
            }
        }
        SimpleDateFormat df = fmt("yyyy-MM-dd");
        return buildReport(c, kind, df.format(start.getTime()), df.format(end.getTime()));
    }

    static String buildReport(Context c, String kind, String start, String end) {
        try {
            File dir = sub(c, "data/records");
            List<String> dates = new ArrayList<>();
            String[] fs = dir.list();
            if (fs != null) for (String f : fs) {
                if (f.matches("\\d{4}-\\d{2}-\\d{2}\\.json")) {
                    String d = f.substring(0, 10);
                    if (d.compareTo(start) >= 0 && d.compareTo(end) <= 0) dates.add(d);
                }
            }
            java.util.Collections.sort(dates);
            String cn = "weekly".equals(kind) ? "周报" : "monthly".equals(kind) ? "月报" : "季报";
            StringBuilder L = new StringBuilder();
            L.append("## ").append(cn).append(' ').append(start).append(" ~ ").append(end)
                    .append("（覆盖 ").append(dates.size()).append(" 个交易日）\n\n");
            if (dates.isEmpty()) {
                L.append("全期无盘后记录，无法出报。\n");
                writeText(sub(c, "data/reports/" + kind + "_" + end + ".md"), L.toString());
                return "data/reports/" + kind + "_" + end + ".md";
            }
            List<JSONObject> recs = new ArrayList<>();
            for (String d : dates) {
                try { recs.add(new JSONObject(readText(sub(c, "data/records/" + d + ".json")))); }
                catch (Exception e) { recs.add(new JSONObject()); }
            }
            JSONObject first = recs.get(0), last = recs.get(recs.size() - 1);

            /* 一、行情 */
            L.append("**一、行情**\n");
            String[][] idxDefs = {{"上证", "sh000001"}, {"深成", "sz399001"}, {"创业板", "sz399006"},
                    {"科创50", "sh000688"}, {"上证50", "sh000016"}, {"沪深300", "sh000300"},
                    {"中证500", "sh000905"}, {"中证1000", "sh000852"}};
            for (String[] def : idxDefs) {
                JSONObject a = first.optJSONObject("indices") == null ? null
                        : first.optJSONObject("indices").optJSONObject(def[1]);
                JSONObject b = last.optJSONObject("indices") == null ? null
                        : last.optJSONObject("indices").optJSONObject(def[1]);
                if (a != null && b != null && a.optDouble("prev", 0) > 0 && b.optDouble("price", 0) > 0) {
                    double cum = (b.getDouble("price") / a.getDouble("prev") - 1) * 100;
                    L.append("- ").append(def[0]).append(" 区间 ")
                            .append(String.format(Locale.US, "%+.2f%%", cum))
                            .append("（").append(a.optDouble("prev", 0)).append(" → ")
                            .append(b.optDouble("price", 0)).append("）\n");
                }
            }
            int ups = 0, days = 0;
            String worstDay = "", bestDay = "";
            double worst = 99, best = -99;
            for (int i = 0; i < recs.size(); i++) {
                JSONObject ix = recs.get(i).optJSONObject("indices");
                if (ix == null) continue;
                JSONObject kc = ix.optJSONObject("sh000688");
                if (kc == null || !kc.has("pct")) continue;
                double p = kc.getDouble("pct");
                days++;
                if (p > 0) ups++;
                if (p < worst) { worst = p; worstDay = dates.get(i); }
                if (p > best) { best = p; bestDay = dates.get(i); }
            }
            L.append("- 科创50: ").append(ups).append(" 涨 / ").append(days - ups).append(" 跌")
                    .append(worst < 99 ? "，最差单日 " + String.format(Locale.US, "%+.2f%%", worst) + "（" + worstDay + "）" : "")
                    .append(best > -99 ? "，最好单日 " + String.format(Locale.US, "%+.2f%%", best) + "（" + bestDay + "）" : "")
                    .append('\n');

            /* 二、宽度与情绪 */
            L.append("\n**二、宽度与情绪**\n");
            int ztSum = 0, ztN = 0, jjSum = 0, jjN = 0, jjMax = 0;
            for (JSONObject r : recs) {
                String lb = r.optString("lianban_telegram", "");
                Matcher mz = Pattern.compile("共(\\d+)股涨停").matcher(lb);
                if (mz.find()) { ztSum += Integer.parseInt(mz.group(1)); ztN++; }
                Matcher mj = Pattern.compile("晋级率(\\d+)%").matcher(lb);
                if (mj.find()) {
                    int v = Integer.parseInt(mj.group(1));
                    jjSum += v; jjN++;
                    if (v > jjMax) jjMax = v;
                }
            }
            L.append("- 涨停: 日均 ").append(ztN > 0 ? ztSum / ztN : 0).append(" 家")
                    .append(ztN > 0 ? "（共 " + ztN + " 日有数据）" : "（无数据）").append('\n');
            if (jjN > 0) {
                int avg = jjSum / jjN;
                L.append("- 晋级率: 日均 ").append(avg).append("%，最高 ").append(jjMax).append("%")
                        .append(" → ").append(jjMax >= 35 ? "情绪修复过冰点"
                                : avg < 20 ? "整体处于冰点区（<20%），短线情绪弱" : "偏弱区间").append('\n');
            } else {
                L.append("- 晋级率: 无数据\n");
            }

            /* 三、期指与基差 */
            L.append("\n**三、期指与基差（现货收盘口径）**\n");
            double imMin = 0, imMax = 0, ifMin = 0;
            long imDoiSum = 0, ifDoiSum = 0;
            boolean imAny = false, imFirst = true;
            for (JSONObject r : recs) {
                JSONObject fu = r.optJSONObject("futures");
                if (fu == null) continue;
                JSONObject im = fu.optJSONObject("IM");
                if (im != null && "ok".equals(im.optString("status")) && im.has("basis_pct")) {
                    double bp = im.getDouble("basis_pct");
                    if (imFirst) { imMin = bp; imMax = bp; imFirst = false; }
                    if (bp < imMin) imMin = bp;
                    if (bp > imMax) imMax = bp;
                    imDoiSum += im.optLong("d_oi", 0);
                    imAny = true;
                }
                JSONObject jf = fu.optJSONObject("IF");
                if (jf != null && "ok".equals(jf.optString("status"))) ifDoiSum += jf.optLong("d_oi", 0);
            }
            if (imAny) {
                L.append("- IM 基差: 最深 ").append(String.format(Locale.US, "%.2f%%", imMin))
                        .append("，最浅 ").append(String.format(Locale.US, "%.2f%%", imMax))
                        .append(imMin <= -3 ? "（盘中出现危机级贴水）"
                                : imMin <= -2.5 ? "（深贴水区间但未到危机线）" : "")
                        .append('\n');
                L.append("- IM 持仓日增合计 ").append(imDoiSum >= 0 ? "+" : "").append(imDoiSum)
                        .append(" 手，IF 合计 ").append(ifDoiSum >= 0 ? "+" : "").append(ifDoiSum)
                        .append(" 手\n");
                if (imDoiSum < -5000)
                    L.append("- 定性: 全期以减仓/空头回补为主，对冲盘未加码\n");
                else if (imDoiSum > 5000)
                    L.append("- 定性: 持仓显著增加，对冲/空头需求上升，警惕\n");
                else
                    L.append("- 定性: 持仓基本持平，常态化对冲\n");
            } else {
                L.append("- 该时期指数据缺失\n");
            }

            /* 四、资金 */
            L.append("\n**四、资金**\n");
            double mSum = 0;
            int mN = 0, mNeg = 0, mPos = 0;
            String mRun = "";
            for (int i = 0; i < recs.size(); i++) {
                double v = marginDelta(recs.get(i).optString("margin_telegram", ""));
                if (!Double.isNaN(v)) {
                    mSum += v; mN++;
                    if (v < 0) mNeg++;
                    if (v > 0) mPos++;
                    mRun += dates.get(i).substring(5) + " " + String.format(Locale.US, "%+.1f", v) + "；";
                }
            }
            if (mN > 0) {
                L.append("- 两融: ").append(mN).append(" 日合计 ")
                        .append(String.format(Locale.US, "%+.1f", mSum)).append(" 亿")
                        .append(mNeg == mN ? "（每日净流出，杠杆连续退潮）"
                                : mPos == mN ? "（每日净流入）" : "（有流出有流入）")
                        .append('\n');
                L.append("  - 逐日: ").append(mRun).append('\n');
            } else {
                L.append("- 两融: 无数据（次日 08:30 回填后重出报告可得）\n");
            }
            /* ETF 相邻日份额差 → 净申赎 */
            double etfFlow = 0;
            boolean etfAny = false;
            for (int i = 1; i < recs.size(); i++) {
                JSONObject a = recs.get(i - 1).optJSONObject("etf_shares");
                JSONObject b = recs.get(i).optJSONObject("etf_shares");
                if (a == null || b == null) continue;
                JSONObject va = a.optJSONObject("vol_wan"), vb = b.optJSONObject("vol_wan");
                if (va == null || vb == null) continue;
                for (String k : new String[]{"300ETF", "500ETF", "50ETF", "科创50", "科创板50"}) {
                    if (va.has(k) && vb.has(k)) {
                        etfFlow += vb.optDouble(k) - va.optDouble(k);
                        etfAny = true;
                    }
                }
            }
            if (etfAny) {
                L.append("- 五大宽基ETF 份额净变动合计 ").append(String.format(Locale.US, "%+.0f", etfFlow))
                        .append(" 万份 → ").append(etfFlow > 0 ? "净申购（有资金承接）"
                                : etfFlow < 0 ? "净赎回（主动减仓）" : "持平").append('\n');
            }

            /* 五、每日盘面一句话（收评标题） */
            L.append("\n**五、每日收评标题**\n");
            for (int i = 0; i < recs.size(); i++) {
                String sp = recs.get(i).optString("shouping_telegram", "");
                int s0 = sp.indexOf("【");
                int s1 = sp.indexOf("】");
                if (s0 >= 0 && s1 > s0) {
                    String title = sp.substring(s0 + 1, Math.min(s1, s0 + 60));
                    L.append("- ").append(dates.get(i).substring(5)).append(" ").append(title).append('\n');
                }
            }
            L.append("\n---\n*报告由 App 自动生成，数据覆盖不足的项如实标注；两融/沪市ETF份额为 T+1，报告窗口前会自动回填上一交易日。*\n");

            String path = "data/reports/" + kind + "_" + end + ".md";
            writeText(sub(c, path), L.toString());
            return path;
        } catch (Exception e) {
            return "";
        }
    }

    /** 从两融电报提取当日变动（亿），无数据返回 NaN */
    static double marginDelta(String txt) {
        if (txt == null || txt.isEmpty() || "缺失".equals(txt)) return Double.NaN;
        Matcher m = Pattern.compile("(减少|增加)([\\d.]+)亿").matcher(txt);
        if (!m.find()) return Double.NaN;
        double v = Double.parseDouble(m.group(2));
        return "减少".equals(m.group(1)) ? -v : v;
    }
}
