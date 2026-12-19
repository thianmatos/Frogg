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
    static void setTetoGb(Context c, int gb) { sp(c).edit().putInt("teto_gb", gb).apply(); }

    /** true = travar na orientação do início; false = acompanhar rotação */
    static boolean travarOrientacao(Context c) { return sp(c).getBoolean("travar", true); }
    static void setTravarOrientacao(Context c, boolean v) { sp(c).edit().putBoolean("travar", v).apply(); }

    static boolean microfone(Context c) { return sp(c).getBoolean("mic", true); }
    static void setMicrofone(Context c, boolean v) { sp(c).edit().putBoolean("mic", v).apply(); }

    /** 0 = seguir o sistema, 1 = claro, 2 = escuro */
    static int tema(Context c) { return sp(c).getInt("tema", 0); }
    static void setTema(Context c, int v) { sp(c).edit().putInt("tema", v).apply(); }

    static String ultimoArquivo(Context c) { return sp(c).getString("ultimo", ""); }
    static void setUltimoArquivo(Context c, String v) { sp(c).edit().putString("ultimo", v).apply(); }

    /** minutos estimados para o teto no bitrate atual */
    static long minutosEstimados(int tetoGb) {
        long bytes = (long) tetoGb * 1_000_000_000L;
        return bytes * 8 / BITRATE / 60;
    }
}
