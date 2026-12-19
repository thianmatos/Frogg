package com.christian.gravadorsapo;

import android.content.Context;
import android.content.SharedPreferences;

final class Prefs {
    static final int BITRATE_FULL_HD = 32_000_000; // 32 Mbps, hardware, qualidade alta
    // Compatibilidade com estimativas antigas; o bitrate real da
    // gravacao vem de bitratePara(), proporcional a resolucao.
    static final int BITRATE = BITRATE_FULL_HD;

    /** Qualidade: 0 = nativa do celular (padrao), 1 = Full HD.
     *  Diagnostico 19/12/2026: upscale 720x1600 -> 1080x2400 a
     *  32 Mbps derrubou o fps do jogo (16-45 contra 53-59 do
     *  concorrente) sem criar detalhe real. Nativa mantem a mesma
     *  qualidade por pixel com muito menos peso. */
    static final int QUALIDADE_NATIVA = 0, QUALIDADE_FULL_HD = 1;
    static int qualidade(Context c) {
        return sp(c).getInt("qualidade", QUALIDADE_NATIVA);
    }
    static void setQualidade(Context c, int v) {
        sp(c).edit().putInt("qualidade", v).apply();
        Diag.init(c); Diag.log("ajuste: qualidade = "
                + (v == QUALIDADE_FULL_HD ? "full hd (upscale, pode custar fps em jogo)"
                                          : "nativa do celular"));
    }

    /** Lado curto alvo: nativa usa a tela real; Full HD mira 1080. */
    static int ladoCurtoAlvo(Context c, int shortNative) {
        if (qualidade(c) == QUALIDADE_FULL_HD) return 1080;
        return shortNative > 0 ? shortNative : 720;
    }

    /** Bitrate alto proporcional aos pixels: mesma qualidade por
     *  pixel do Full HD a 32 Mbps. A06 nativo 720x1600 -> ~14 Mbps,
     *  contra 32 Mbps do upscale. */
    static int bitratePara(int shortSide) {
        double ratio = (double) shortSide / 1080.0;
        int br = (int) Math.round(BITRATE_FULL_HD * ratio * ratio);
        return Math.max(6_000_000, Math.min(BITRATE_FULL_HD, br));
    }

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

    /** minutos estimados para o teto num bitrate dado */
    static long minutosEstimados(int tetoGb, int bitrate) {
        long bytes = (long) tetoGb * 1_000_000_000L;
        return bytes * 8 / Math.max(1, bitrate) / 60;
    }
    static long minutosEstimados(int tetoGb) {
        return minutosEstimados(tetoGb, BITRATE);
    }
}
