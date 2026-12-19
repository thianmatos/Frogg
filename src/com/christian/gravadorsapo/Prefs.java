package com.christian.gravadorsapo;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    static final int BITRATE = 32_000_000; // 32 Mbps, hardware, qualidade alta

    private Prefs() {}

    static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("gravador_sapo", Context.MODE_PRIVATE);
    }

    static int tetoGb(Context c) { return sp(c).getInt("teto_gb", 15); }
    static void setTetoGb(Context c, int gb) {
        sp(c).edit().putInt("teto_gb", gb).apply();
        Diag.init(c); Diag.log("ajuste: teto temporario = " + gb + " GB");
    }

    /** Boas-vindas: so na primeira vez que a pessoa abre o app. */
    static boolean welcomeSeen(Context c) { return sp(c).getBoolean("welcome_seen", false); }
    static void setWelcomeSeen(Context c) { sp(c).edit().putBoolean("welcome_seen", true).apply(); }

    /** true = travar na orientação do início; false = acompanhar rotação */
    static boolean travarOrientacao(Context c) { return sp(c).getBoolean("travar", true); }
    static void setTravarOrientacao(Context c, boolean v) {
        sp(c).edit().putBoolean("travar", v).apply();
        Diag.init(c); Diag.log("ajuste: orientacao = " + (v ? "travar no inicio" : "acompanhar rotacao"));
    }

    /** 0 = som do sistema, 1 = microfone, 2 = sem áudio.
     *  Migração: quem já usava mantém microfone ligado/desligado. */
    static final int AUDIO_SISTEMA = 0, AUDIO_MIC = 1, AUDIO_NENHUM = 2;
    static int audioMode(Context c) {
        if (sp(c).contains("audio_mode")) return sp(c).getInt("audio_mode", AUDIO_SISTEMA);
        return sp(c).getBoolean("mic", true) ? AUDIO_MIC : AUDIO_NENHUM;
    }
    static void setAudioMode(Context c, int v) {
        sp(c).edit().putInt("audio_mode", v).apply();
        Diag.init(c); Diag.log("ajuste: audio = " + v + " (0 sistema, 1 microfone, 2 nenhum)");
    }
    static boolean microfone(Context c) { return audioMode(c) == AUDIO_MIC; }

    /** 0 = seguir o sistema, 1 = claro, 2 = escuro */
    static int tema(Context c) { return sp(c).getInt("tema", 0); }
    static void setTema(Context c, int v) {
        sp(c).edit().putInt("tema", v).apply();
        Diag.init(c); Diag.log("ajuste: tema = " + v);
    }

    static String ultimoArquivo(Context c) { return sp(c).getString("ultimo", ""); }
    static void setUltimoArquivo(Context c, String v) { sp(c).edit().putString("ultimo", v).apply(); }

    /** minutos estimados para o teto no bitrate atual */
    static long minutosEstimados(int tetoGb) {
        long bytes = (long) tetoGb * 1_000_000_000L;
        return bytes * 8 / BITRATE / 60;
    }
}
