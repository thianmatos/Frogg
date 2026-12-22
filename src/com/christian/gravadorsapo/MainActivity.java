package com.christian.gravadorsapo;

import android.Manifest;
import android.app.Dialog;
import android.content.SharedPreferences;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.provider.Settings;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.StyleSpan;
import android.view.Window;
import android.widget.ProgressBar;
import android.widget.Toast;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Tela principal: mascote sapo (claro/escuro segue o tema), cronômetro grande
 * do tempo de gravação, botão Gravar/Parar e ajustes (teto em GB com tempo
 * estimado, orientação, microfone).
 */
public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 10;
    private static final int REQ_PERMS = 11;
    private static final int[] TETOS = {5, 10, 15, 20, 30};

    private boolean dark;
    private int bg, fg, muted, cardBg, chipSelBg, chipSelFg;
    private TextView timerView, statusView, estimateView, freeView, lastView;
    private TextView recordButton;
    private LinearLayout processCard;
    private ProgressBar processBar;
    private TextView processText;
    private TextView updateButton;
    // Trava anti-loop (22/12/2026): um download de atualizacao por vez,
    // nunca dois ao mesmo tempo, mesmo com toques repetidos.
    private static final AtomicBoolean updateDownloading = new AtomicBoolean(false);
    // Teto absoluto quando o tamanho esperado nao e conhecido. O Vexa
    // tem menos de 1 MB; 5 MB ja e folga de sobra.
    private static final long UPDATE_MAX_BYTES = 5L * 1024 * 1024;
    private File pendingUpdateFile;
    private String pendingUpdateUrl = "";
    private boolean aguardandoPermissaoInstalar = false;
    private boolean checkingUpdate = false;
    private boolean checkingUpdateManual = false;
    private String updateButtonResult = "";
    private final Runnable clearUpdateButtonResult = () -> {
        updateButtonResult = "";
        refreshUpdateButton();
    };
    private LinearLayout tetoRow, qualidadeRow, orientRow, micRow, temaRow;
    private static boolean splashShown = false;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean autoStartPending = false;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            refreshState();
            handler.postDelayed(this, 500); // UI leve; em segundo plano o tick para no onPause
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Diag.init(this);
        Diag.log("app: MainActivity criada, gravando=" + RecordService.recording
                + ", processando=" + RecordService.processing);
        if (getIntent() != null && getIntent().getBooleanExtra("autostart", false)) {
            autoStartPending = true;
        }
        applyTheme();
        setContentView(buildUi());
        String tileMessage = getIntent() != null
                ? getIntent().getStringExtra("tileMessage") : null;
        if (tileMessage != null && !tileMessage.isEmpty() && statusView != null) {
            if (!RecordService.recording && !RecordService.processing)
                RecordService.status = tileMessage;
            statusView.setText(tileMessage);
            Diag.log("painel: app aberto com aviso: " + tileMessage);
        }
        // Aviso de atualizacao concluida se o broadcast se perdeu
        // ou ficou pendente por falta de permissao.
        UpdateNotifier.onLaunch(this);
        cleanupUpdateCache();
        UpdateCheckReceiver.agendar(this);
        maybeSilentUpdateCheck();
        if (!splashShown && !autoStartPending) {
            splashShown = true;
            showSplash();
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent == null) return;
        String tileMessage = intent.getStringExtra("tileMessage");
        if (tileMessage != null && !tileMessage.isEmpty() && statusView != null) {
            if (!RecordService.recording && !RecordService.processing)
                RecordService.status = tileMessage;
            statusView.setText(tileMessage);
            Diag.log("painel: app ja aberto recebeu aviso: " + tileMessage);
        }
        if (intent.getBooleanExtra("autostart", false)
                && !RecordService.recording && !RecordService.processing) {
            autoStartPending = true;
        }
    }

    @Override protected void onResume() {
        super.onResume();
        Diag.log("app: tela em primeiro plano, gravando=" + RecordService.recording);
        handler.post(tick);
        refreshUpdateButton();
        SapoTileService.requestRefresh(this);
        // So relanca o instalador se acabou de voltar da tela de
        // permissao. Sem esta guarda, voltar do instalador
        // relancava em loop (licao do NV-CAT, campo 17/12/2026).
        if (aguardandoPermissaoInstalar) {
            aguardandoPermissaoInstalar = false;
            if (canInstallPackages() && pendingDownloadedApk() != null)
                launchUpdateInstaller();
        }
        if (autoStartPending && !RecordService.recording) {
            autoStartPending = false;
            handler.postDelayed(this::onRecordPressed, 400);
        }
    }

    @Override protected void onPause() {
        Diag.log("app: tela em segundo plano, gravando=" + RecordService.recording
                + " (a gravacao continua no servico ate a pessoa parar)");
        handler.removeCallbacks(tick);
        super.onPause();
    }

    @Override protected void onDestroy() {
        Diag.log("app: MainActivity destruida, gravando=" + RecordService.recording);
        super.onDestroy();
    }

    private void applyTheme() {
        int tema = Prefs.tema(this);
        if (tema == 1) dark = false;
        else if (tema == 2) dark = true;
        else dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        bg = dark ? Color.BLACK : Color.WHITE;
        fg = dark ? Color.WHITE : Color.BLACK;
        muted = dark ? Color.rgb(170, 170, 170) : Color.rgb(100, 100, 100);
        cardBg = dark ? Color.rgb(28, 28, 28) : Color.rgb(242, 242, 242);
        chipSelBg = dark ? Color.WHITE : Color.BLACK;
        chipSelFg = dark ? Color.BLACK : Color.WHITE;
    }

    /** Abertura: mascote surge e o nome Vexa (PNG na fonte dele) entra embaixo. */
    private void showSplash() {
        final FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(bg);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        frame.addView(col, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Tamanho visual normal, igual ao celular (mesmo sistema do
        // Nexo v0.29). Em paisagem baixa, encolhe so o necessario para
        // nao sobrepor o logo de baixo; nunca cresce em tablet/TV.
        // Quem se adapta a tela e a resolucao do PNG (artImage),
        // nao o tamanho na tela.
        DisplayMetrics dm = getResources().getDisplayMetrics();
        float widthDp = dm.widthPixels / dm.density;
        float heightDp = dm.heightPixels / dm.density;
        float fit = Math.min(1f, Math.min((widthDp - 48f) / 200f,
                (heightDp - 32f) / 395f));
        fit = Math.max(0.55f, fit);
        int splashMascotDp = Math.round(200 * fit);
        ImageView mascot = artImage(dark ? R.drawable.mascote_escuro : R.drawable.mascote_claro,
                splashMascotDp, splashMascotDp);
        LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(dp(splashMascotDp), dp(splashMascotDp));
        mp.gravity = Gravity.CENTER_HORIZONTAL;
        col.addView(mascot, mp);

        int splashNomeDp = Math.round(150 * fit);
        ImageView nome = artImage(dark ? R.drawable.nome_escuro : R.drawable.nome_claro,
                splashNomeDp, 0);
        // Mesma proporcao da abertura do Nexo: escrita 150dp, menor que o mascote.
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(dp(splashNomeDp), LinearLayout.LayoutParams.WRAP_CONTENT);
        np.gravity = Gravity.CENTER_HORIZONTAL;
        np.setMargins(0, dp(6), 0, 0);
        col.addView(nome, np);

        // Credito na base da abertura, perto da barra de gestos,
        // nao logo abaixo dos PNGs do mascote e do nome.
        int creditDp = Math.round(92 * fit);
        ImageView credit = artImage(dark ? R.drawable.logo_thianmatos_escuro : R.drawable.logo_thianmatos_claro,
                creditDp, 0);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(dp(creditDp),
                FrameLayout.LayoutParams.WRAP_CONTENT);
        cp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        cp.setMargins(0, 0, 0, dp(24));
        frame.addView(credit, cp);

        mascot.setAlpha(0f); mascot.setScaleX(0.82f); mascot.setScaleY(0.82f);
        mascot.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(550).start();
        nome.setAlpha(0f); nome.setTranslationY(dp(18));
        nome.animate().alpha(1f).translationY(0f).setStartDelay(280).setDuration(500).start();
        credit.setAlpha(0f);
        credit.animate().alpha(1f).setStartDelay(560).setDuration(450).start();

        final View main = getWindow().getDecorView().findViewById(android.R.id.content);
        // Troca o conteúdo pela abertura e volta pra tela principal depois.
        final View content = ((FrameLayout) main).getChildAt(0);
        setContentView(frame);
        handler.postDelayed(() -> {
            frame.animate().alpha(0f).setDuration(350).withEndAction(() -> {
                setContentView(content);
                refreshChips();
                refreshState();
                showWelcome();
            }).start();
        }, 1650);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** Arte exata do Christian, reamostrada para os pixels reais da tela
     *  (mesmo sistema do Nexo v0.29). Os PNGs ficam em drawable-nodpi
     *  para o Android nao aplicar uma escala de densidade generica;
     *  aqui decodificamos sem escala e reduzimos em etapas (ou
     *  ampliamos com filtro) ate o tamanho final em pixels deste
     *  aparelho (celular, tablet ou TV). Isso evita o serrilhado de
     *  deixar o ImageView/GPU esticar a imagem original. O tamanho
     *  visual em dp continua normal e fixo; so a resolucao muda. */
    private ImageView artImage(int resId, int widthDp, int heightDp) {
        ImageView iv = new ImageView(this);
        iv.setAdjustViewBounds(true);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int targetW = Math.max(1, dp(widthDp));
        int targetH = heightDp > 0 ? Math.max(1, dp(heightDp)) : 0;
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inScaled = false;
            Bitmap src = BitmapFactory.decodeResource(getResources(), resId, opts);
            if (src == null) { iv.setImageResource(resId); return iv; }
            float ratio = Math.min((float) targetW / src.getWidth(),
                    targetH > 0 ? (float) targetH / src.getHeight()
                            : (float) targetW / src.getWidth());
            int outW = Math.max(1, Math.round(src.getWidth() * ratio));
            int outH = Math.max(1, Math.round(src.getHeight() * ratio));
            Bitmap cur = src;
            // Reducao em etapas: cada passo no maximo metade, com filtro.
            while (cur.getWidth() > outW * 2 || cur.getHeight() > outH * 2) {
                int nextW = Math.max(outW, cur.getWidth() / 2);
                int nextH = Math.max(outH, cur.getHeight() / 2);
                Bitmap next = Bitmap.createScaledBitmap(cur, nextW, nextH, true);
                if (cur != src) cur.recycle();
                cur = next;
            }
            Bitmap scaled = (cur.getWidth() == outW && cur.getHeight() == outH)
                    ? cur : Bitmap.createScaledBitmap(cur, outW, outH, true);
            if (scaled != cur && cur != src) cur.recycle();
            scaled.setDensity(getResources().getDisplayMetrics().densityDpi);
            BitmapDrawable drawable = new BitmapDrawable(getResources(), scaled);
            drawable.setFilterBitmap(true);
            drawable.setAntiAlias(true);
            drawable.getPaint().setFlags(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
            iv.setImageDrawable(drawable);
        } catch (Exception e) {
            iv.setImageResource(resId);
        }
        return iv;
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(bg);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(dp(24), dp(28), dp(24), dp(28));
        scroll.addView(root);

        ImageView mascot = artImage(dark ? R.drawable.mascote_escuro : R.drawable.mascote_claro,
                150, 150);
        // Mesmo topo do Nexo: mascote 150dp e escrita (PNG dele) embaixo, menor.
        root.addView(mascot, new LinearLayout.LayoutParams(dp(150), dp(150)));

        ImageView nome = artImage(dark ? R.drawable.nome_escuro : R.drawable.nome_claro,
                120, 0);
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(dp(120),
                LinearLayout.LayoutParams.WRAP_CONTENT);
        np.setMargins(0, dp(2), 0, dp(4));
        root.addView(nome, np);

        timerView = text("00:00", 64, fg, true);
        timerView.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        timerView.setGravity(Gravity.CENTER);
        root.addView(timerView);

        statusView = text("Pronto pra gravar", 15, muted, false);
        statusView.setGravity(Gravity.CENTER);
        statusView.setPadding(dp(8), dp(2), dp(8), dp(18));
        root.addView(statusView);

        recordButton = text("Gravar", 19, chipSelFg, true);
        recordButton.setGravity(Gravity.CENTER);
        recordButton.setBackground(rounded(chipSelBg, 32));
        recordButton.setPadding(dp(24), dp(16), dp(24), dp(16));
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bp.setMargins(dp(16), 0, dp(16), dp(24));
        recordButton.setOnClickListener(v -> onRecordPressed());
        root.addView(recordButton, bp);

        // Barra de progresso do processamento (juntar audio, validar
        // e salvar na galeria), so aparece enquanto processa.
        processCard = new LinearLayout(this);
        processCard.setOrientation(LinearLayout.VERTICAL);
        processCard.setBackground(rounded(cardBg, 24));
        processCard.setPadding(dp(18), dp(14), dp(18), dp(14));
        processText = text("Processando vídeo… 0%", 14, fg, true);
        processText.setGravity(Gravity.CENTER);
        processCard.addView(processText);
        processBar = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        processBar.setMax(100);
        processBar.setProgressTintList(ColorStateList.valueOf(fg));
        processBar.setProgressBackgroundTintList(
                ColorStateList.valueOf(dark ? Color.rgb(60, 60, 60)
                        : Color.rgb(215, 215, 215)));
        LinearLayout.LayoutParams pbp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(10));
        pbp.setMargins(0, dp(10), 0, 0);
        processCard.addView(processBar, pbp);
        LinearLayout.LayoutParams pcp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        pcp.setMargins(dp(16), 0, dp(16), dp(24));
        processCard.setVisibility(View.GONE);
        root.addView(processCard, pcp);

        // Teto em GB
        root.addView(sectionLabel("Teto temporário"));
        tetoRow = chipRow();
        root.addView(tetoRow);
        estimateView = text("", 14, muted, false);
        estimateView.setPadding(dp(4), dp(8), dp(4), dp(2));
        root.addView(estimateView);
        freeView = text("", 14, muted, false);
        freeView.setPadding(dp(4), 0, dp(4), dp(18));
        root.addView(freeView);

        // Qualidade: nativa padrao, Full HD opcional com aviso.
        root.addView(sectionLabel("Qualidade"));
        qualidadeRow = chipRow();
        qualidadeRow.setOrientation(LinearLayout.VERTICAL);
        root.addView(qualidadeRow);
        TextView qualidadeHint = text("Nativa grava na resolução real da tela a 30 fps, qualidade máxima sem pesar no jogo. "
                + "Jogo fluido grava nativa a 60 fps pra jogo rápido. "
                + "FPS máximo reduz a resolução pra poupar o fps do jogo ao máximo. "
                + "Full HD amplia a imagem além da tela: não cria detalhe novo e pode derrubar o fps em jogo.",
                13, muted, false);
        qualidadeHint.setPadding(dp(4), dp(8), dp(4), dp(18));
        root.addView(qualidadeHint);

        // Orientação
        root.addView(sectionLabel("Orientação"));
        orientRow = chipRow();
        root.addView(orientRow);
        TextView orientHint = text("Travar mantém a orientação do início. Acompanhar segue a orientação do aplicativo exposto na tela, não o giro do celular: jogo horizontal grava horizontal, app vertical grava vertical, sem interromper a gravação.",
                13, muted, false);
        orientHint.setPadding(dp(4), dp(8), dp(4), dp(18));
        root.addView(orientHint);

        // Tema
        root.addView(sectionLabel("Tema"));
        temaRow = chipRow();
        root.addView(temaRow);
        TextView temaHint = text("Sistema segue o modo do celular. Claro e Escuro forçam o visual do Vexa.",
                13, muted, false);
        temaHint.setPadding(dp(4), dp(8), dp(4), dp(18));
        root.addView(temaHint);

        // Microfone
        root.addView(sectionLabel("Áudio"));
        micRow = chipRow();
        micRow.setOrientation(LinearLayout.VERTICAL);
        root.addView(micRow);
        TextView audioHint = text("Som do sistema grava o áudio interno do jogo ou vídeo. "
                + "Se o aplicativo bloquear a captura, a gravação sai sem esse som.",
                13, muted, false);
        audioHint.setPadding(dp(4), dp(8), dp(4), dp(4));
        root.addView(audioHint);

        lastView = text("", 13, muted, false);
        lastView.setGravity(Gravity.CENTER);
        lastView.setPadding(dp(8), dp(22), dp(8), 0);
        root.addView(lastView);

        TextView credit = text("Vexa v" + appVersion() + " · By @thianmatos", 12, muted, false);
        credit.setGravity(Gravity.CENTER);
        credit.setPadding(0, dp(10), 0, 0);
        root.addView(credit);

        // Ultimo botao: buscar atualizacoes.
        updateButton = text("Buscar atualizações", 16, fg, true);
        updateButton.setGravity(Gravity.CENTER);
        updateButton.setBackground(rounded(cardBg, 28));
        updateButton.setPadding(dp(24), dp(15), dp(24), dp(15));
        LinearLayout.LayoutParams up = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        up.setMargins(dp(16), dp(18), dp(16), 0);
        updateButton.setOnClickListener(v -> onUpdateButtonPressed());
        root.addView(updateButton, up);
        refreshUpdateButton();

        refreshChips();
        return scroll;
    }

    private TextView sectionLabel(String s) {
        TextView t = text(s, 15, fg, true);
        t.setPadding(dp(4), 0, dp(4), dp(8));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        t.setLayoutParams(p);
        return t;
    }

    private LinearLayout chipRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private TextView chip(String label, boolean selected, View.OnClickListener click) {
        TextView c = text(label, 14, selected ? chipSelFg : fg, selected);
        c.setGravity(Gravity.CENTER);
        c.setBackground(rounded(selected ? chipSelBg : cardBg, 20));
        c.setPadding(dp(10), dp(10), dp(10), dp(10));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        p.setMargins(dp(3), 0, dp(3), 0);
        c.setLayoutParams(p);
        c.setOnClickListener(click);
        return c;
    }

    private void refreshChips() {
        tetoRow.removeAllViews();
        for (int gb : TETOS) {
            tetoRow.addView(chip(gb + " GB", Prefs.tetoGb(this) == gb, v -> {
                Prefs.setTetoGb(this, gb);
                refreshChips();
            }));
        }
        DisplayMetrics dm = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        int shortNative = Math.min(dm.widthPixels, dm.heightPixels);
        int alvo = Prefs.ladoCurtoAlvo(this, shortNative);
        int bitrate = Prefs.bitratePreset(this, shortNative);
        long min = Prefs.minutosEstimados(Prefs.tetoGb(this), bitrate);
        estimateView.setText("Com teto de " + Prefs.tetoGb(this) + " GB: cerca de "
                + (min >= 60 ? (min / 60) + " h " + (min % 60) + " min" : min + " min")
                + " de vídeo a " + Prefs.fpsPara(this) + " fps (lado curto " + alvo + ", cerca de "
                + String.format(Locale.US, "%.0f", bitrate / 1000000.0) + " Mbps).");

        qualidadeRow.removeAllViews();
        String[] qualidades = {"Nativa do celular · 30 fps", "Jogo fluido · 60 fps",
                "FPS máximo · resolução reduzida", "Full HD · pode custar fps"};
        int[] qvals = {Prefs.QUALIDADE_NATIVA, Prefs.QUALIDADE_JOGO_FLUIDO,
                Prefs.QUALIDADE_FPS_MAXIMO, Prefs.QUALIDADE_FULL_HD};
        for (int i = 0; i < qualidades.length; i++) {
            final int q = qvals[i];
            TextView c = chip(qualidades[i], Prefs.qualidade(this) == q, v -> {
                Prefs.setQualidade(this, q);
                refreshChips();
            });
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            cp.setMargins(dp(3), dp(3), dp(3), dp(3));
            c.setLayoutParams(cp);
            qualidadeRow.addView(c);
        }
        freeView.setText("Espaço livre no aparelho: " + freeGb() + " GB.");

        orientRow.removeAllViews();
        orientRow.addView(chip("Travar no início", Prefs.travarOrientacao(this), v -> {
            Prefs.setTravarOrientacao(this, true);
            refreshChips();
        }));
        orientRow.addView(chip("Acompanhar o app", !Prefs.travarOrientacao(this), v -> {
            Prefs.setTravarOrientacao(this, false);
            refreshChips();
        }));

        temaRow.removeAllViews();
        String[] temas = {"Sistema", "Claro", "Escuro"};
        for (int i = 0; i < temas.length; i++) {
            final int v = i;
            temaRow.addView(chip(temas[i], Prefs.tema(this) == v, view -> {
                if (Prefs.tema(this) == v) return;
                Prefs.setTema(this, v);
                applyTheme();
                setContentView(buildUi());
                refreshState();
            }));
        }

        micRow.removeAllViews();
        String[] audios = {"Gravar som do sistema", "Gravar microfone", "Não gravar áudio"};
        for (int i = 0; i < audios.length; i++) {
            final int mode = i;
            TextView c = chip(audios[i], Prefs.audioMode(this) == mode, v -> {
                Prefs.setAudioMode(this, mode);
                refreshChips();
            });
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            cp.setMargins(dp(3), dp(3), dp(3), dp(3));
            c.setLayoutParams(cp);
            micRow.addView(c);
        }
    }

    private long freeGb() {
        try {
            StatFs fs = new StatFs(new File(getFilesDir().getAbsolutePath()).getPath());
            return fs.getAvailableBytes() / 1_000_000_000L;
        } catch (Exception e) {
            return 0;
        }
    }

    private void refreshState() {
        if (timerView == null) return;
        if (processCard != null) {
            if (RecordService.processing) {
                processCard.setVisibility(View.VISIBLE);
                processBar.setProgress(RecordService.processPercent);
                String label = RecordService.processLabel;
                processText.setText((label == null || label.isEmpty()
                        ? "Processando vídeo…" : label)
                        + " " + RecordService.processPercent + "%");
            } else {
                processCard.setVisibility(View.GONE);
            }
        }
        if (RecordService.processing) {
            timerView.setText(formatTime(RecordService.finalMillis));
            recordButton.setText("Processando…");
            statusView.setText(RecordService.status);
        } else if (RecordService.recording) {
            long ms = SystemClock.elapsedRealtime() - RecordService.startElapsed;
            timerView.setText(formatTime(ms));
            recordButton.setText("Parar");
            statusView.setText("● " + RecordService.status);
        } else {
            timerView.setText(formatTime(RecordService.finalMillis));
            recordButton.setText("Gravar");
            if (RecordService.status != null && !RecordService.status.isEmpty()) {
                statusView.setText(RecordService.status);
            }
        }
        String last = Prefs.ultimoArquivo(this);
        lastView.setText(last.isEmpty() ? "" : "Última gravação: " + last + " (galeria, Movies/Vexa)");
    }

    static String formatTime(long ms) {
        long s = ms / 1000;
        if (s >= 3600) {
            return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
        }
        return String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
    }


    // ---------- Janelas no estilo das referencias ----------
    // Cartao arredondado preto com sapo branco no escuro;
    // no claro inverte: cartao branco, sapo preto, texto preto.
    private LinearLayout dialogCard(Dialog dialog) {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        FrameLayout outer = new FrameLayout(this);
        outer.setPadding(dp(24), dp(24), dp(24), dp(24));
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(rounded(dark ? Color.rgb(18, 18, 18) : Color.WHITE, 32));
        card.setPadding(dp(28), dp(28), dp(28), dp(28));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Math.min(dp(460), getResources().getDisplayMetrics().widthPixels - dp(48)),
                FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        outer.addView(card, lp);
        dialog.setContentView(outer);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(
                    new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setLayout(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT);
        }
        return card;
    }

    private void addDialogFrog(LinearLayout card) {
        ImageView frog = artImage(dark ? R.drawable.mascote_escuro
                : R.drawable.mascote_claro, 130, 130);
        LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(dp(130), dp(130));
        fp.gravity = Gravity.CENTER_HORIZONTAL;
        card.addView(frog, fp);
    }

    private TextView pill(String label, boolean primary) {
        int bgc = primary ? (dark ? Color.WHITE : Color.BLACK)
                : (dark ? Color.rgb(45, 45, 45) : Color.rgb(238, 238, 238));
        int fgc = primary ? (dark ? Color.BLACK : Color.WHITE) : fg;
        TextView b = text(label, 16, fgc, true);
        b.setGravity(Gravity.CENTER);
        b.setBackground(rounded(bgc, 30));
        b.setPadding(dp(20), dp(14), dp(20), dp(14));
        return b;
    }

    private CharSequence boldParts(String full, String... parts) {
        SpannableStringBuilder sb = new SpannableStringBuilder(full);
        for (String part : parts) {
            int i = full.indexOf(part);
            if (i >= 0) sb.setSpan(new StyleSpan(Typeface.BOLD),
                    i, i + part.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return sb;
    }

    /** Mensagem depois da abertura: proposta e custo em armazenamento. */
    private void showWelcome() {
        // So na primeira vez que a pessoa abre o app.
        if (Prefs.welcomeSeen(this)) {
            Diag.log("boas-vindas: ja vista antes, nao mostrar de novo");
            return;
        }
        if (isFinishing() || RecordService.recording || RecordService.processing) return;
        Prefs.setWelcomeSeen(this);
        Diag.log("boas-vindas: primeira abertura, mostrando");
        final Dialog dialog = new Dialog(this);
        LinearLayout card = dialogCard(dialog);
        addDialogFrog(card);
        TextView title = text("Bem-vindo ao Vexa", 26, fg, true);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(14), 0, dp(8));
        card.addView(title);
        String body = "O Vexa grava sua tela na resolução nativa do celular, 30 fps, rodando leve "
                + "na hora da gravação. O custo dele é armazenamento: ele usa "
                + "espaço temporário pra manter a qualidade e apaga esse "
                + "temporário depois que o vídeo final entra na galeria. "
                + "Tenha uma memória generosa sobrando no celular antes de gravar.";
        TextView sub = text("", 15, muted, false);
        sub.setText(boldParts(body, "resolução nativa do celular, 30 fps", "rodando leve",
                "custo dele é armazenamento", "memória generosa sobrando"));
        sub.setGravity(Gravity.CENTER);
        sub.setLineSpacing(dp(3), 1f);
        card.addView(sub);
        TextView ok = pill("Entendi", true);
        LinearLayout.LayoutParams op = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        op.setMargins(0, dp(22), 0, 0);
        ok.setOnClickListener(v -> dialog.dismiss());
        card.addView(ok, op);
        dialog.show();
    }

    // ---------- Atualizacao dentro do app (licoes do NV-CAT) ----------
    private SharedPreferences prefs() { return Prefs.sp(this); }
    private String appVersion() { return UpdateCheckReceiver.versao(this); }

    /** Limpeza na abertura (anti-loop 22/12/2026): apaga downloads
     *  parciais (.part) e qualquer arquivo em cache/updates que nao
     *  seja o APK pendente ja validado, e abandona sessoes velhas do
     *  instalador. Assim nada de atualizacao acumula no celular. */
    private void cleanupUpdateCache() {
        try {
            UpdateInstaller.abandonOwnSessions(this);
            if (updateDownloading.get()) return; // download em andamento: nao mexer
            File valid = pendingDownloadedApk();
            File dir = new File(getCacheDir(), "updates");
            File[] files = dir.listFiles();
            if (files == null) return;
            for (File x : files) {
                if (valid != null && x.getAbsolutePath().equals(valid.getAbsolutePath()))
                    continue;
                try { if (x.delete()) Diag.log("atualizacao: limpeza apagou " + x.getName()); }
                catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    private void maybeSilentUpdateCheck() {
        long last = prefs().getLong("update_last_check", 0);
        pendingDownloadedApk();
        if (System.currentTimeMillis() - last < 24L * 3600 * 1000) return;
        checkForUpdate(false);
    }

    private String versionFromApkName(String name) {
        if (name == null) return "";
        Matcher m = Pattern.compile("(?i)\\.v(\\d+\\.\\d+(?:\\.\\d+)?)\\.apk$")
                .matcher(name);
        if (m.find()) return m.group(1);
        m = Pattern.compile("(?i)v(\\d+\\.\\d+(?:\\.\\d+)?)").matcher(name);
        return m.find() ? m.group(1) : "";
    }

    private boolean apkCompativel(File f) {
        java.util.zip.ZipFile zip = null;
        try {
            zip = new java.util.zip.ZipFile(f);
            java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zip.entries();
            boolean temLib = false;
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if (!n.startsWith("lib/") || !n.endsWith(".so")) continue;
                temLib = true;
                String abi = n.substring(4, n.indexOf('/', 4));
                for (String sup : Build.SUPPORTED_ABIS)
                    if (sup.equals(abi)) return true;
            }
            return !temLib;
        } catch (Exception e) {
            return false;
        } finally {
            try { if (zip != null) zip.close(); } catch (Exception ignored) {}
        }
    }

    private void clearPending() {
        prefs().edit().remove("update_pending_version")
                .remove("update_pending_name")
                .remove("update_pending_url").apply();
        pendingUpdateFile = null;
    }

    private void clearCachedUpdate() {
        prefs().edit().remove("update_avail_version")
                .remove("update_avail_size").remove("update_avail_body")
                .remove("update_avail_url").remove("update_avail_name").apply();
    }

    /** APK ja baixado e ainda nao instalado, ou null. Versao real
     *  vem do nome do arquivo, nunca do cache (licao NV-CAT). */
    private File pendingDownloadedApk() {
        String name = prefs().getString("update_pending_name", "");
        File dir = new File(getCacheDir(), "updates");
        File f = name.isEmpty() ? null : new File(dir, name);
        if (f == null || !f.exists() || f.length() == 0) {
            File[] files = dir.listFiles();
            if (files != null) for (File x : files) {
                if (x.getName().toLowerCase(Locale.US).endsWith(".apk")
                        && x.length() > 0) { f = x; name = x.getName(); break; }
            }
            if (f == null || !f.exists()) return null;
        }
        String ver = versionFromApkName(name);
        if (!apkCompativel(f) || ver.isEmpty()
                || UpdateCheckReceiver.compareVersions(ver, appVersion()) <= 0) {
            try { f.delete(); } catch (Exception ignored) {}
            clearPending();
            return null;
        }
        prefs().edit().putString("update_pending_version", ver)
                .putString("update_pending_name", name).apply();
        pendingUpdateFile = f;
        pendingUpdateUrl = prefs().getString("update_pending_url", "");
        return f;
    }

    private void refreshUpdateButton() {
        if (updateButton == null) return;
        boolean buscando = checkingUpdate && checkingUpdateManual;
        updateButton.setEnabled(!buscando);
        updateButton.setClickable(!buscando);
        updateButton.setAlpha(buscando ? 0.55f : 1f);
        if (buscando) {
            updateButton.setText("Buscando atualização…");
        } else if (pendingDownloadedApk() != null) {
            updateButton.setText("Instalar atualização");
        } else if (!updateButtonResult.isEmpty()) {
            updateButton.setText(updateButtonResult);
        } else {
            updateButton.setText(pendingDownloadedApk() != null
                    ? "Instalar atualização" : "Buscar atualizações");
        }
    }

    /** Resultado visivel no proprio botao (o status fica no topo,
     *  fora da vista de quem tocou no fim da tela). Volta ao rotulo
     *  normal depois de alguns segundos; tocar de novo busca de novo. */
    private void showUpdateButtonResult(String texto) {
        handler.removeCallbacks(clearUpdateButtonResult);
        updateButtonResult = texto;
        refreshUpdateButton();
        handler.postDelayed(clearUpdateButtonResult, 6000);
    }

    private void onUpdateButtonPressed() {
        if (checkingUpdate) return;
        handler.removeCallbacks(clearUpdateButtonResult);
        updateButtonResult = "";
        if (pendingDownloadedApk() != null) {
            if (canInstallPackages()) launchUpdateInstaller();
            else requestInstallPermission();
            return;
        }
        String ver = prefs().getString("update_avail_version", "");
        String url = prefs().getString("update_avail_url", "");
        if (!ver.isEmpty() && !url.isEmpty()
                && UpdateCheckReceiver.compareVersions(ver, appVersion()) > 0) {
            showUpdateButtonResult("Atualização v" + ver + " disponível");
            showUpdateDialog(ver, prefs().getLong("update_avail_size", 0),
                    prefs().getString("update_avail_body", ""), url,
                    prefs().getString("update_avail_name", ""));
            return;
        }
        clearCachedUpdate();
        checkForUpdate(true);
    }

    private void checkForUpdate(final boolean manual) {
        if (checkingUpdate) return;
        checkingUpdate = true;
        checkingUpdateManual = manual;
        if (manual) {
            handler.removeCallbacks(clearUpdateButtonResult);
            updateButtonResult = "";
            Diag.log("atualizacao: busca manual iniciada");
            if (statusView != null)
                statusView.setText("Buscando atualização no GitHub…");
            refreshUpdateButton();
        }
        new Thread(() -> {
            String bestVer = "", bestUrl = null, bestName = "", body = "";
            long bestSize = 0;
            boolean ok = false;
            try {
                HttpURLConnection c = (HttpURLConnection)
                        new URL(UpdateCheckReceiver.REPO_API).openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(10000);
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setRequestProperty("User-Agent", "Vexa/" + appVersion() + " (Android)");
                if (c.getResponseCode() == 200) {
                    BufferedReader r = new BufferedReader(
                            new InputStreamReader(c.getInputStream(), "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String linha;
                    while ((linha = r.readLine()) != null) sb.append(linha);
                    r.close();
                    org.json.JSONObject j = new org.json.JSONObject(sb.toString());
                    body = j.optString("body", "");
                    org.json.JSONArray assets = j.optJSONArray("assets");
                    if (assets != null) {
                        for (int i = 0; i < assets.length(); i++) {
                            org.json.JSONObject a = assets.optJSONObject(i);
                            if (a == null) continue;
                            String name = a.optString("name", "");
                            String lower = name.toLowerCase(Locale.US);
                            if (!lower.endsWith(".apk") || lower.contains("teste"))
                                continue;
                            Matcher mm = Pattern.compile(
                                    "(?i)\\.v(\\d+\\.\\d+(?:\\.\\d+)?)\\.apk$")
                                    .matcher(name);
                            if (!mm.find()) continue;
                            String ver = mm.group(1);
                            if (bestVer.isEmpty() || UpdateCheckReceiver
                                    .compareVersions(ver, bestVer) > 0) {
                                bestVer = ver;
                                bestUrl = a.optString("browser_download_url", null);
                                bestName = name;
                                bestSize = a.optLong("size", 0);
                            }
                        }
                    }
                    ok = true;
                }
            } catch (Exception ignored) {}
            final String fVer = bestVer, fUrl = bestUrl, fName = bestName, fBody = body;
            final long fSize = bestSize;
            final boolean fOk = ok;
            handler.post(() -> {
                checkingUpdate = false;
                checkingUpdateManual = false;
                if (!fOk) {
                    Diag.log("atualizacao: busca falhou (sem resposta do GitHub)");
                    if (manual) {
                        if (statusView != null)
                            statusView.setText("Não deu pra buscar agora. Confira a internet e tente de novo.");
                        showUpdateButtonResult("Não deu pra buscar. Toque pra tentar de novo");
                    } else {
                        refreshUpdateButton();
                    }
                    return;
                }
                prefs().edit().putLong("update_last_check",
                        System.currentTimeMillis()).apply();
                if (!fVer.isEmpty() && fUrl != null && !fUrl.isEmpty()
                        && UpdateCheckReceiver.compareVersions(fVer, appVersion()) > 0) {
                    prefs().edit()
                            .putString("update_avail_version", fVer)
                            .putLong("update_avail_size", fSize)
                            .putString("update_avail_body", fBody)
                            .putString("update_avail_url", fUrl)
                            .putString("update_avail_name", fName)
                            .apply();
                    Diag.log("atualizacao: v" + fVer + " disponivel");
                    if (manual) {
                        showUpdateButtonResult("Atualização v" + fVer + " disponível");
                        showUpdateDialog(fVer, fSize, fBody, fUrl, fName);
                    } else if (statusView != null && !RecordService.recording)
                        statusView.setText("Atualização v" + fVer + " disponível no botão abaixo.");
                } else {
                    clearCachedUpdate();
                    Diag.log("atualizacao: ja esta na versao mais recente v" + appVersion());
                    if (manual) {
                        if (statusView != null)
                            statusView.setText("Você já está na versão mais recente (v" + appVersion() + ").");
                        showUpdateButtonResult("Você já está na versão mais recente");
                        return;
                    }
                }
                refreshUpdateButton();
            });
        }, "vexa-update-check").start();
    }

    private String formatSize(long bytes) {
        if (bytes <= 0) return "";
        if (bytes < 1024 * 1024)
            return Math.max(1, Math.round(bytes / 1024f)) + " KB";
        float mb = bytes / (1024f * 1024f);
        if (mb < 10) return String.format(Locale.US, "%.1f MB", mb);
        return Math.round(mb) + " MB";
    }

    /** Janela da referencia: Atualizacao disponivel, pilula da
     *  versao, Atualizar depois / Atualizar agora. */
    private void showUpdateDialog(final String ver, long size, String body,
                                  final String url, final String assetName) {
        if (isFinishing()) return;
        final Dialog dialog = new Dialog(this);
        LinearLayout card = dialogCard(dialog);
        addDialogFrog(card);
        TextView title = text("Atualização disponível", 25, fg, true);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(14), 0, dp(12));
        card.addView(title);
        TextView pillVer = pill("Vexa v" + ver, false);
        pillVer.setTextSize(14);
        LinearLayout.LayoutParams pv = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        pv.gravity = Gravity.CENTER_HORIZONTAL;
        card.addView(pillVer, pv);
        TextView sub = text("Nova versão pronta para instalar"
                + (size > 0 ? " · " + formatSize(size) : ""), 15, muted, false);
        sub.setGravity(Gravity.CENTER);
        sub.setPadding(dp(6), dp(14), dp(6), 0);
        card.addView(sub);
        String notes = body == null ? "" : body.trim();
        if (!notes.isEmpty()) {
            if (notes.length() > 600) notes = notes.substring(0, 600) + "…";
            TextView n = text(notes, 13, muted, false);
            n.setPadding(dp(4), dp(12), dp(4), 0);
            ScrollView ns = new ScrollView(this);
            ns.addView(n);
            LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(120));
            card.addView(ns, nlp);
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView later = pill("Atualizar depois", false);
        TextView now = pill("Atualizar agora", true);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp1.setMargins(0, 0, dp(6), 0);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp2.setMargins(dp(6), 0, 0, 0);
        row.addView(later, lp1);
        row.addView(now, lp2);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rp.setMargins(0, dp(22), 0, 0);
        card.addView(row, rp);
        later.setOnClickListener(v -> dialog.dismiss());
        now.setOnClickListener(v -> {
            dialog.dismiss();
            startUpdateDownload(url, assetName, ver, size);
        });
        dialog.show();
    }

    private boolean canInstallPackages() {
        if (Build.VERSION.SDK_INT < 26) return true;
        try { return getPackageManager().canRequestPackageInstalls(); }
        catch (Exception e) { return false; }
    }

    private void requestInstallPermission() {
        aguardandoPermissaoInstalar = true;
        try {
            Toast.makeText(this, "Permita instalar apps pelo Vexa para concluir a atualização.",
                    Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception ignored) {}
    }

    /** Download dentro do app, sem pagina estranha: progresso,
     *  cache proprio, tamanho conferido, instalador do Android. */
    private void startUpdateDownload(final String url, String assetName,
                                     final String version, final long expectedSize) {
        // Um download por vez: toque repetido nao abre outro.
        if (!updateDownloading.compareAndSet(false, true)) {
            Diag.log("atualizacao: download ja em andamento, novo pedido recusado");
            if (statusView != null)
                statusView.setText("A atualização já está baixando. Aguarde terminar.");
            return;
        }
        final String name = (assetName == null || assetName.isEmpty())
                ? "Vexa.v" + version + ".apk" : assetName;
        pendingUpdateUrl = url;
        try {
        final Dialog dialog = new Dialog(this);
        dialog.setCancelable(false);
        LinearLayout card = dialogCard(dialog);
        addDialogFrog(card);
        TextView title = text("Baixando atualização…", 21, fg, true);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(12), 0, dp(6));
        card.addView(title);
        final TextView pct = text("0%", 30, fg, true);
        pct.setGravity(Gravity.CENTER);
        card.addView(pct);
        final ProgressBar bar = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.setMargins(0, dp(14), 0, 0);
        card.addView(bar, blp);
        dialog.show();
        new Thread(() -> {
            File part = null;
            HttpURLConnection c = null;
            try {
                // Teto duro: tamanho esperado do GitHub, ou 5 MB se
                // desconhecido. Passou do teto, aborta e apaga.
                final long cap = expectedSize > 0 ? expectedSize : UPDATE_MAX_BYTES;
                File dir = new File(getCacheDir(), "updates");
                if (!dir.exists()) dir.mkdirs();
                File out = new File(dir, name);
                part = new File(dir, name + ".part");
                try { part.delete(); } catch (Exception ignored) {}
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", "Vexa/" + appVersion() + " (Android)");
                if (c.getResponseCode() != 200)
                    throw new Exception("HTTP " + c.getResponseCode());
                long total = c.getContentLength();
                if (total > cap)
                    throw new Exception("tamanho anunciado " + total + " acima do teto " + cap);
                InputStream in = c.getInputStream();
                FileOutputStream fos = new FileOutputStream(part);
                byte[] buf = new byte[65536];
                long done = 0;
                int n, lastPct = -1;
                while ((n = in.read(buf)) > 0) {
                    if (done + n > cap) {
                        try { fos.close(); } catch (Exception ignored) {}
                        try { in.close(); } catch (Exception ignored) {}
                        throw new Exception("download passou do teto de " + cap + " bytes");
                    }
                    fos.write(buf, 0, n);
                    done += n;
                    final int p = total > 0 ? (int) (done * 100 / total) : -1;
                    final long doneNow = done;
                    if (p != lastPct) {
                        lastPct = p;
                        handler.post(() -> {
                            if (p >= 0) { pct.setText(p + "%"); bar.setProgress(p); }
                            else pct.setText(formatSize(doneNow));
                        });
                    }
                }
                fos.close(); in.close();
                if (total > 0 && done != total)
                    throw new Exception("tamanho " + done + "/" + total);
                if (expectedSize > 0 && done != expectedSize)
                    throw new Exception("tamanho " + done + "/" + expectedSize);
                if (!apkCompativel(part))
                    throw new Exception("arquivo incompativel");
                try { out.delete(); } catch (Exception ignored) {}
                if (!part.renameTo(out))
                    throw new Exception("nao foi possivel guardar o APK baixado");
                part = null;
                pendingUpdateFile = out;
                prefs().edit()
                        .putString("update_pending_version",
                                versionFromApkName(name).isEmpty()
                                        ? version : versionFromApkName(name))
                        .putString("update_pending_name", name)
                        .putString("update_pending_url", url)
                        .apply();
                handler.post(() -> {
                    dialog.dismiss();
                    refreshUpdateButton();
                    if (canInstallPackages()) launchUpdateInstaller();
                    else requestInstallPermission();
                });
            } catch (Exception e) {
                Diag.log("atualizacao: download abortado (" + e.getMessage() + ")");
                UpdateNotifier.onUpdateFailed(MainActivity.this, false);
                if (part != null) try { part.delete(); } catch (Exception ignored) {}
                handler.post(() -> {
                    dialog.dismiss();
                    refreshUpdateButton();
                    if (statusView != null)
                        statusView.setText("Não foi possível baixar a atualização. Tente de novo pelo botão abaixo.");
                });
            } finally {
                if (c != null) try { c.disconnect(); } catch (Exception ignored) {}
                updateDownloading.set(false);
            }
        }, "vexa-update-download").start();
        } catch (Exception e) {
            updateDownloading.set(false);
            Diag.log("atualizacao: nao foi possivel iniciar o download (" + e.getMessage() + ")");
            UpdateNotifier.onUpdateFailed(this, false);
        }
    }

    private void launchUpdateInstaller() {
        java.io.File f = pendingDownloadedApk();
        if (f == null) { refreshUpdateButton(); return; }
        refreshUpdateButton();
        UpdateInstaller.install(this, f);
    }

    private void onRecordPressed() {
        Diag.log("tela: botao Gravar/Parar tocado, gravando=" + RecordService.recording
                + ", processando=" + RecordService.processing);
        if (RecordService.processing) {
            statusView.setText("Aguarde terminar de processar a gravação anterior.");
            return;
        }
        if (RecordService.recording) {
            startService(new Intent(this, RecordService.class).setAction(RecordService.ACTION_STOP));
            return;
        }
        boolean needMic = Prefs.audioMode(this) != Prefs.AUDIO_NENHUM
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED;
        boolean needNotif = Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED;
        if (needMic || needNotif) {
            String[] perms = needMic && needNotif
                    ? new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS}
                    : new String[]{needMic ? Manifest.permission.RECORD_AUDIO : Manifest.permission.POST_NOTIFICATIONS};
            requestPermissions(perms, REQ_PERMS);
            return;
        }
        requestCapture();
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_PERMS) {
            if (Prefs.audioMode(this) != Prefs.AUDIO_NENHUM
                    && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                statusView.setText("Sem permissão de áudio. Escolha Não gravar áudio nos ajustes ou permita.");
                return;
            }
            requestCapture();
        }
    }

    private void requestCapture() {
        if (freeGb() < 1) {
            statusView.setText("Espaço livre insuficiente pra gravar.");
            return;
        }
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) return;
        if (resultCode != RESULT_OK || data == null) {
            Diag.log("tela: captura cancelada na permissao do Android");
            statusView.setText("Gravação cancelada na permissão do Android.");
            return;
        }
        Diag.log("tela: permissao de captura concedida, iniciando servico");
        DisplayMetrics dm = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        boolean landscape = dm.widthPixels > dm.heightPixels;
        Intent svc = new Intent(this, RecordService.class)
                .setAction(RecordService.ACTION_START)
                .putExtra("resultCode", resultCode)
                .putExtra("data", data)
                .putExtra("landscape", landscape)
                .putExtra("width", dm.widthPixels)
                .putExtra("height", dm.heightPixels)
                .putExtra("density", dm.densityDpi);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
        else startService(svc);
    }
}
