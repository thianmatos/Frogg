package com.christian.gravadorsapo;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Diagnostico do Frogg: registra tudo o que ocorre no app num arquivo
 * interno (sem senhas, sem conteudo da tela, sem audio, sem dados
 * pessoais) e gera um .txt pronto pra compartilhar pelo botao
 * "Compartilhar diagnostico".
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

    /** Gera o .txt em cache/diagnosticos e devolve o arquivo. */
    static synchronized File buildReport(Context c) throws Exception {
        init(c);
        log("diagnostico: relatorio gerado pelo botao Compartilhar diagnostico");
        StringBuilder sb = new StringBuilder();
        sb.append("Frogg - diagnostico\n");
        sb.append("Gerado em: ").append(FMT.format(new Date())).append("\n");
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            sb.append("App: Frogg v").append(pi.versionName)
              .append(" (versionCode ").append(pi.versionCode).append(")\n");
        } catch (Exception ignored) {}
        sb.append("Aparelho: ").append(Build.MANUFACTURER).append(" ")
          .append(Build.MODEL).append(" (").append(Build.DEVICE).append(")\n");
        sb.append("Android: ").append(Build.VERSION.RELEASE)
          .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("ABIs: ");
        for (String a : Build.SUPPORTED_ABIS) sb.append(a).append(" ");
        sb.append("\n");
        try {
            DisplayMetrics dm = new DisplayMetrics();
            WindowManager wm = (WindowManager) c.getSystemService(Context.WINDOW_SERVICE);
            wm.getDefaultDisplay().getRealMetrics(dm);
            sb.append("Tela nativa: ").append(dm.widthPixels).append("x")
              .append(dm.heightPixels).append(", ").append(dm.densityDpi)
              .append(" dpi, refresh ")
              .append(String.format(Locale.US, "%.1f", wm.getDefaultDisplay().getRefreshRate()))
              .append(" Hz\n");
        } catch (Exception ignored) {}
        try {
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            sb.append("RAM total: ").append(mi.totalMem / 1048576).append(" MB, livre: ")
              .append(mi.availMem / 1048576).append(" MB\n");
        } catch (Exception ignored) {}
        try {
            StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
            sb.append("Armazenamento livre: ")
              .append(fs.getAvailableBytes() / 1_000_000_000L).append(" GB de ")
              .append(fs.getTotalBytes() / 1_000_000_000L).append(" GB\n");
        } catch (Exception ignored) {}
        sb.append(batteryInfo(c)).append("\n");
        sb.append("\nAjustes atuais:\n");
        sb.append("- teto temporario: ").append(Prefs.tetoGb(c)).append(" GB\n");
        sb.append("- qualidade: ").append(Prefs.nomeQualidade(Prefs.qualidade(c))).append("\n");
        sb.append("- gravacao: ").append(Prefs.fpsPara(c))
          .append(" fps, bitrate alto proporcional (nativa A06 720x1600 cerca de 14 Mbps a 30 fps, 18 Mbps a 60; fps maximo 540x1200 cerca de 8; full hd 32)\n");
        sb.append("- encoder: MediaCodec com limite de quadros ao encoder, sem B-frames, keyframe 3s, prioridade realtime; MediaRecorder so como fallback\n");
        sb.append("- orientacao: ").append(Prefs.travarOrientacao(c)
                ? "travar no inicio" : "acompanhar orientacao do aplicativo exposto").append("\n");
        int am2 = Prefs.audioMode(c);
        sb.append("- audio: ").append(am2 == Prefs.AUDIO_SISTEMA ? "som do sistema"
                : am2 == Prefs.AUDIO_MIC ? "microfone" : "sem audio").append("\n");
        sb.append("- tema: ").append(Prefs.tema(c)).append(" (0 sistema, 1 claro, 2 escuro)\n");
        sb.append("- ultima gravacao: ").append(Prefs.ultimoArquivo(c)).append("\n");
        sb.append("\nEstado agora: gravando=").append(RecordService.recording)
          .append(", processando=").append(RecordService.processing)
          .append(", status=").append(RecordService.status).append("\n");
        sb.append("\n--- Registro de eventos (mais antigo -> mais recente) ---\n");
        File f = logFile();
        if (f.exists()) sb.append(readTail(f, (int) MAX_BYTES));
        else sb.append("(sem eventos registrados)\n");

        File dir = new File(c.getCacheDir(), "diagnosticos");
        if (!dir.exists()) dir.mkdirs();
        String name = "Frogg-diagnostico-"
                + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date())
                + ".txt";
        File out = new File(dir, name);
        FileWriter w = new FileWriter(out, false);
        w.write(sb.toString());
        w.close();
        return out;
    }
}
