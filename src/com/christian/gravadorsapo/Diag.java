package com.christian.gravadorsapo;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Registro interno do Frogg: grava o que ocorre no app num arquivo
 * interno (sem senhas, sem conteudo da tela, sem audio, sem dados
 * pessoais). Sem botao de diagnostico na tela (removido na v0.20,
 * como na v0.14).
 */
final class Diag {
    private static final long MAX_BYTES = 512 * 1024;
    private static Context app;
    private static final SimpleDateFormat FMT =
            new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);

    private Diag() {}

    static synchronized void init(Context c) {
        if (app == null) app = c.getApplicationContext();
    }

    private static File logFile() {
        File dir = new File(app.getFilesDir(), "diagnostico");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "frogg.log");
    }

    static synchronized void log(String msg) {
        if (app == null) return;
        try {
            File f = logFile();
            if (f.length() > MAX_BYTES) {
                // Rotacao simples: mantem a metade mais recente.
                String tail = readTail(f, (int) (MAX_BYTES / 2));
                FileWriter w = new FileWriter(f, false);
                w.write(tail);
                w.close();
            }
            FileWriter w = new FileWriter(f, true);
            w.write(FMT.format(new Date()));
            w.write("  ");
            w.write(msg);
            w.write("\n");
            w.close();
        } catch (Exception ignored) {}
    }

    static void log(String msg, Throwable t) {
        StringBuilder sb = new StringBuilder(msg);
        if (t != null) {
            sb.append(" | ").append(t.getClass().getName())
              .append(": ").append(String.valueOf(t.getMessage()));
            StackTraceElement[] st = t.getStackTrace();
            for (int i = 0; i < Math.min(8, st.length); i++)
                sb.append("\n    at ").append(st[i]);
            if (t.getCause() != null)
                sb.append("\n    causa: ").append(t.getCause());
        }
        log(sb.toString());
    }

    private static String readTail(File f, int maxChars) {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            char[] buf = new char[8192];
            int n;
            while ((n = r.read(buf)) > 0) {
                sb.append(buf, 0, n);
                if (sb.length() > maxChars * 2)
                    sb.delete(0, sb.length() - maxChars);
            }
        } catch (Exception ignored) {}
        if (sb.length() > maxChars) sb.delete(0, sb.length() - maxChars);
        return sb.toString();
    }

    static String batteryInfo(Context c) {
        try {
            Intent i = c.registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i == null) return "bateria: desconhecida";
            int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1);
            int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            String st = status == BatteryManager.BATTERY_STATUS_CHARGING ? "carregando"
                    : status == BatteryManager.BATTERY_STATUS_FULL ? "cheia" : "descarregando";
            return "bateria: " + (scale > 0 ? level * 100 / scale : level) + "% (" + st + ")"
                    + (temp > 0 ? ", temperatura " + (temp / 10.0) + " C" : "");
        } catch (Exception e) {
            return "bateria: erro " + e.getMessage();
        }
    }

}
