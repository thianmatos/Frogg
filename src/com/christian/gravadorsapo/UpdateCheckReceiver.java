package com.christian.gravadorsapo;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Verificacao automatica de atualizacao 1x/dia no GitHub,
// mesmo desenho provado no NV-CAT: alarme inexato (economico),
// so com internet, falha silenciosa, notificacao discreta uma
// vez por versao, sem forcar instalacao e sem sair do app.
public class UpdateCheckReceiver extends BroadcastReceiver {
    static final String REPO_API =
            "https://api.github.com/repos/thianmatos/Vexa/releases/latest";
    private static final long DIA_MS = 24L * 3600 * 1000;

    public static void agendar(Context ctx) {
        try {
            AlarmManager am = (AlarmManager)
                    ctx.getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent i = new Intent(ctx, UpdateCheckReceiver.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23)
                flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(ctx, 31071, i, flags);
            long last = Prefs.sp(ctx).getLong("update_last_check", 0);
            long quando = last + DIA_MS;
            long minimo = System.currentTimeMillis() + 15L * 60 * 1000;
            if (quando < minimo) quando = minimo;
            am.setInexactRepeating(AlarmManager.RTC, quando,
                    AlarmManager.INTERVAL_DAY, pi);
        } catch (Exception ignored) {}
    }

    @Override public void onReceive(final Context ctx, Intent intent) {
        // Pacote substituido = atualizacao instalada (este receiver
        // ja roda com o codigo novo): avisa "Atualizacao concluida"
        // na hora, sem precisar abrir o app.
        if (intent != null
                && Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction()))
            UpdateNotifier.onUpdateCompleted(ctx);
        agendar(ctx);
        final PendingResult pendente = goAsync();
        new Thread(() -> {
            try { verificar(ctx); }
            catch (Exception ignored) {}
            finally { if (pendente != null) pendente.finish(); }
        }, "vexa-update-auto").start();
    }

    private void verificar(Context ctx) {
        SharedPreferences prefs = Prefs.sp(ctx);
        long last = prefs.getLong("update_last_check", 0);
        if (System.currentTimeMillis() - last < 20L * 3600 * 1000) return;
        if (!temInternet(ctx)) return;
        try {
            HttpURLConnection c = (HttpURLConnection)
                    new URL(REPO_API).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestProperty("Accept", "application/vnd.github+json");
            c.setRequestProperty("User-Agent", "Vexa/" + versao(ctx) + " (Android)");
            if (c.getResponseCode() != 200) return;
            BufferedReader r = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String linha;
            while ((linha = r.readLine()) != null) sb.append(linha);
            r.close();
            org.json.JSONObject j = new org.json.JSONObject(sb.toString());
            org.json.JSONArray assets = j.optJSONArray("assets");
            String bestUrl = null, bestName = "", bestVer = "";
            long bestSize = 0;
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    org.json.JSONObject a = assets.optJSONObject(i);
                    if (a == null) continue;
                    String name = a.optString("name", "");
                    String lower = name.toLowerCase(Locale.US);
                    if (!lower.endsWith(".apk") || lower.contains("teste")) continue;
                    Matcher mm = Pattern
                            .compile("(?i)\\.v(\\d+\\.\\d+(?:\\.\\d+)?)\\.apk$")
                            .matcher(name);
                    if (!mm.find()) continue;
                    String ver = mm.group(1);
                    if (bestVer.isEmpty() || compareVersions(ver, bestVer) > 0) {
                        bestVer = ver;
                        bestUrl = a.optString("browser_download_url", null);
                        bestName = name;
                        bestSize = a.optLong("size", 0);
                    }
                }
            }
            prefs.edit().putLong("update_last_check",
                    System.currentTimeMillis()).apply();
            if (!bestVer.isEmpty() && compareVersions(bestVer, versao(ctx)) > 0
                    && bestUrl != null && !bestUrl.isEmpty()) {
                prefs.edit()
                        .putString("update_avail_version", bestVer)
                        .putLong("update_avail_size", bestSize)
                        .putString("update_avail_body", j.optString("body", ""))
                        .putString("update_avail_url", bestUrl)
                        .putString("update_avail_name", bestName)
                        .apply();
                notificar(ctx, prefs, bestVer);
            } else if (!bestVer.isEmpty()) {
                prefs.edit().remove("update_avail_version")
                        .remove("update_avail_size").remove("update_avail_body")
                        .remove("update_avail_url").remove("update_avail_name")
                        .apply();
            }
        } catch (Exception ignored) {}
    }

    private boolean temInternet(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network n = cm.getActiveNetwork();
            if (n == null) return false;
            NetworkCapabilities cap = cm.getNetworkCapabilities(n);
            return cap != null && cap.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) { return false; }
    }

    private void notificar(Context ctx, SharedPreferences prefs, String ver) {
        try {
            if (ver.equals(prefs.getString("update_notified_version", "")))
                return;
            if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(
                    "android.permission.POST_NOTIFICATIONS")
                    != android.content.pm.PackageManager.PERMISSION_GRANTED)
                return;
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            String canalId = "vexa_atualizacao";
            if (Build.VERSION.SDK_INT >= 26
                    && nm.getNotificationChannel(canalId) == null) {
                nm.createNotificationChannel(new NotificationChannel(
                        canalId, "Atualização Vexa",
                        NotificationManager.IMPORTANCE_DEFAULT));
            }
            Intent abrir = new Intent(ctx, MainActivity.class);
            abrir.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23)
                flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(ctx, 31072, abrir, flags);
            android.app.Notification.Builder b =
                    Build.VERSION.SDK_INT >= 26
                    ? new android.app.Notification.Builder(ctx, canalId)
                    : new android.app.Notification.Builder(ctx);
            b.setSmallIcon(R.drawable.ic_launcher)
                    .setContentTitle("Vexa v" + ver + " disponível")
                    .setContentText("Toque para abrir e atualizar quando quiser.")
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            nm.notify(31073, b.build());
            prefs.edit().putString("update_notified_version", ver).apply();
        } catch (Exception ignored) {}
    }

    static String versao(Context ctx) {
        try {
            return ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0).versionName;
        } catch (Exception e) { return "0"; }
    }

    static int[] parseVersion(String v) {
        if (v == null) return new int[]{0};
        String t = v.trim();
        if (t.startsWith("v") || t.startsWith("V")) t = t.substring(1);
        int dash = t.indexOf('-');
        if (dash >= 0) t = t.substring(0, dash);
        String[] parts = t.split("\\.");
        int[] out = new int[Math.max(1, parts.length)];
        for (int i = 0; i < parts.length; i++) {
            try { out[i] = Integer.parseInt(parts[i].replaceAll("[^0-9]", "")); }
            catch (Exception e) { out[i] = 0; }
        }
        return out;
    }

    static int compareVersions(String a, String b) {
        int[] x = parseVersion(a), y = parseVersion(b);
        int n = Math.max(x.length, y.length);
        for (int i = 0; i < n; i++) {
            int xi = i < x.length ? x[i] : 0;
            int yi = i < y.length ? y[i] : 0;
            if (xi != yi) return xi < yi ? -1 : 1;
        }
        return 0;
    }
}
