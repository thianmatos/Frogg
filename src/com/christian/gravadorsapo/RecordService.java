package com.christian.gravadorsapo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaMetadataRetriever;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Gravacao de tela na resolucao nativa (padrao 30 fps), jogo fluido
 * 60 fps, fps maximo reduzido ou Full HD opcional. Caminho principal
 * MediaCodec Surface com limite de quadros ao encoder e ajustes de
 * tempo real; MediaRecorder fica como fallback se o encoder recusar.
 * O arquivo temporário só some depois que o vídeo final é validado e salvo
 * na galeria (Movies/Frogg). Teto em GB para automaticamente.
 */
public class RecordService extends Service {
    private static final String TAG = "Frogg";
    static final String ACTION_START = "com.christian.gravadorsapo.START";
    static final String ACTION_STOP = "com.christian.gravadorsapo.STOP";

    // Estado lido pela tela (polling simples, sem broadcast)
    static volatile boolean recording = false;
    static volatile boolean starting = false;
    static volatile long startElapsed = 0;
    static volatile long finalMillis = 0;
    static volatile String status = "";
    // Pos-processamento (juntar audio, validar e salvar na galeria):
    // progresso real em bytes, lido pela barra na tela.
    static volatile boolean processing = false;
    static volatile int processPercent = 0;
    static volatile String processLabel = "";
    private long processTotalBytes = 0;
    private long processDoneBytes = 0;
    private int lastNotifiedPercent = -1;

    private void setProcessProgress(long done, long total, String label) {
        int pct = total > 0 ? (int) Math.min(100, done * 100 / total) : 0;
        // Aceleracao: merge/copia chamam isto por amostra/bloco.
        // So atualiza estado quando a porcentagem ou o rotulo mudam.
        if (pct == processPercent && label.equals(processLabel) && pct < 100) return;
        processLabel = label;
        processPercent = pct;
        status = label + " " + pct + "%";
        if (pct != lastNotifiedPercent && pct % 5 == 0) {
            lastNotifiedPercent = pct;
            updateNotification();
        }
    }

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private MediaRecorder recorder;
    // Caminho MediaCodec (v0.8): controle real do encoder.
    private MediaCodec videoCodec;
    private Surface codecSurface;
    private MediaMuxer videoMuxer;
    private Thread drainThread;
    private volatile boolean codecEos = false;
    private volatile long framesEncoded = 0;
    private volatile long framesDroppedEst = 0;
    private volatile long lastFramePtsUs = -1;
    private volatile long firstFramePtsUs = -1;
    private int currentFps = 30;
    private String encoderPath = "";
    private static class Seg {
        File video; File audio; long audioOffsetUs = 0; boolean audioSilent = true;
        long videoStartMs = 0;
        // Primeiro quadro real do segmento: pts (relogio monotonico,
        // mesmo do carimbo de audio) e hora em que o drain o recebeu.
        volatile long firstFramePtsUs = -1;
        volatile long firstFrameDrainMs = 0;
        long audioBytesRead = 0, audioBytesQueued = 0, audioBytesDiscarded = 0;
        long audioFirstPtsUs = -1, audioLastPtsUs = -1;
        Seg(File v) { video = v; }
    }
    // Resumo da ultima captura de audio, pro diagnostico copiavel.
    static volatile String lastAudioDiag = "sem captura de audio nesta sessao";
    // Qualidade de audio (teste v0.19, relato 19/12/2026: som seco,
    // sem detalhe; antes da v0.15 parecia perfeito): diff v0.14 x
    // v0.17/v0.18 provou taxa/bitrate/perfil/canais IDENTICOS
    // (44,1 kHz, AAC LC 128 kbps, estereo PCM16, merge copia direta).
    // O que mudou foi a alimentacao: leitura 32 KB -> 16 KB e
    // prioridade de audio na thread. Esta versao restaura a
    // alimentacao exata da v0.14 (leitura 32 KB, prioridade padrao)
    // mantendo so a sincronia provada (sem descarte silencioso,
    // deslocamento medido, silencio fisico) e o diagnostico.
    // Bitrate novo NAO assumido: se a qualidade nao voltar, ai sim
    // testa bitrate maior como variavel isolada.
    private static final int AUDIO_SAMPLE_RATE = 44100;
    private static final int AUDIO_BIT_RATE = 128_000;
    private static final int AUDIO_CHANNELS = 2;
    // Compensacao de sincronia: o pts do primeiro quadro e o instante
    // de apresentacao na tela (depois do som do evento no jogo) e o
    // AAC tem atraso de priming do encoder/decoder que o muxer nao
    // sinaliza; na reproducao isso empurra o audio pra tras. Estimativa
    // registrada no diagnostico pra calibrar com o veredito em campo.
    private static final long SYNC_COMPENSATION_US = 100_000L;
    private final List<Seg> segments = new ArrayList<>();
    private int segmentIndex = 0;
    private String baseName = "";
    private boolean landscape;
    private boolean followRotation;
    private int audioMode;
    private int deviceW, deviceH;
    private String currentDims = "";
    private volatile boolean systemAudioRunning = false;
    private Thread systemAudioThread;
    private AudioRecord systemAudioRecord;
    private volatile long systemAudioFirstSampleMs = 0;
    private volatile int systemAudioMaxAmp = 0;
    private volatile String systemAudioError = "";
    private int densityDpi;
    private long ceilingBytes;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private DisplayManager displayManager;
    private DisplayManager.DisplayListener displayListener;
    private int lastOrientationBucket = -1;
    private int pendingOrientationBucket = -1;
    private final Runnable displayOrientationPoll = new Runnable() {
        @Override public void run() {
            if (!recording || stopping || !followRotation) return;
            checkDisplayOrientation("verificacao periodica");
            handler.postDelayed(this, 500);
        }
    };
    private boolean stopping = false;
    private volatile boolean rotating = false;
    private long segmentStartElapsed = 0;
    private long framesBase = 0;
    private PowerManager.WakeLock wakeLock;
    private long lastStatsMs = 0;
    private long lastStatsBytes = 0;
    private int statsCounter = 0;

    private final Runnable ceilingWatch = new Runnable() {
        @Override public void run() {
            if (!recording || stopping) return;
            long total = 0;
            for (Seg seg : segments) {
                total += seg.video.length();
                if (seg.audio != null) total += seg.audio.length();
            }
            // Diagnostico a cada ~5 s: ritmo de escrita e bateria.
            if (++statsCounter % 5 == 0) {
                long now = SystemClock.elapsedRealtime();
                double mbps = lastStatsMs > 0
                        ? (total - lastStatsBytes) / 1048576.0
                          / Math.max(0.001, (now - lastStatsMs) / 1000.0) : 0;
                Diag.log("gravacao: t=" + ((now - startElapsed) / 1000) + "s, arquivo="
                        + String.format(Locale.US, "%.1f", total / 1048576.0) + " MB, escrita="
                        + String.format(Locale.US, "%.2f", mbps) + " MB/s, dims=" + currentDims
                        + ", caminho=" + encoderPath + ", quadros=" + framesEncoded
                        + ", fpsReal~" + String.format(Locale.US, "%.1f",
                                (framesBase + framesEncoded) * 1000.0 / Math.max(1, now - startElapsed))
                        + ", descartesEst=" + framesDroppedEst
                        + ", " + Diag.batteryInfo(RecordService.this));
                lastStatsMs = now; lastStatsBytes = total;
            }
            if (total >= ceilingBytes) {
                Diag.log("gravacao: teto atingido (" + total + " bytes), encerrando e salvando");
                status = "Teto de " + Prefs.tetoGb(RecordService.this) + " GB atingido, gravação encerrada.";
                stopRecording();
                return;
            }
            handler.postDelayed(this, 1000);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        Diag.init(this);
        final Thread.UncaughtExceptionHandler prev =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                Diag.log("app: falha nao tratada na thread " + t.getName(), e);
                status = "O Frogg encontrou um erro e parou: " + e.getMessage();
                starting = false;
            } catch (Exception ignored) {}
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        Diag.init(this);
        Diag.log("servico: onStartCommand acao=" + (intent == null ? "null" : intent.getAction())
                + ", gravando=" + recording + ", processando=" + processing);
        if (intent == null) {
            // Reinicio pelo sistema sem intencao: nao derruba nada aqui;
            // sem projecao nao ha o que gravar.
            if (!recording && !processing) stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(intent.getAction())) {
            Diag.log("servico: parada pedida pela pessoa (tela, notificacao ou painel)");
            if (recording) stopRecording(); else if (!processing) stopSelf();
            return START_NOT_STICKY;
        }
        if (recording || starting) {
            Diag.log("gravacao: pedido de inicio ignorado, ja "
                    + (recording ? "gravando" : "iniciando")
                    + " (token de captura e de uso unico)");
            return START_STICKY;
        }
        if (processing) {
            status = "Aguarde terminar de processar a gravação anterior.";
            stopSelf();
            return START_NOT_STICKY;
        }

        int resultCode = intent.getIntExtra("resultCode", 0);
        Intent data = intent.getParcelableExtra("data");
        landscape = intent.getBooleanExtra("landscape", false);
        // Orientacao do aplicativo EXPOSTO (display logico), nao do
        // sensor fisico: jogo horizontal com celular em pe continua
        // horizontal; app vertical com celular deitado continua
        // vertical. A tela que chamou pode estar vertical (painel)
        // com o jogo horizontal atras dela.
        int exposedBucket = displayOrientationBucket();
        if (exposedBucket >= 0 && (exposedBucket == 1) != landscape) {
            Diag.log("orientacao exposta: inicio ajustado de "
                    + (landscape ? "horizontal" : "vertical") + " para "
                    + (exposedBucket == 1 ? "horizontal" : "vertical")
                    + " pelo display, sensor fisico ignorado");
            landscape = exposedBucket == 1;
        }
        densityDpi = intent.getIntExtra("density", 320);
        followRotation = !Prefs.travarOrientacao(this);
        audioMode = Prefs.audioMode(this);
        deviceW = intent.getIntExtra("width", 1080);
        deviceH = intent.getIntExtra("height", 1920);
        ceilingBytes = (long) Prefs.tetoGb(this) * 1_000_000_000L;

        Diag.log("gravacao: pedido de inicio, tela nativa=" + deviceW + "x" + deviceH
                + ", horizontal=" + landscape + ", acompanharRotacao=" + followRotation
                + ", audio=" + audioMode + " (0 sistema, 1 microfone, 2 nenhum)"
                + ", qualidade=" + Prefs.nomeQualidade(Prefs.qualidade(this))
                + ", teto=" + Prefs.tetoGb(this) + " GB, " + Diag.batteryInfo(this));
        starting = true;
        status = "Iniciando gravação…";
        SapoTileService.requestRefresh(this);
        try {
            startForegroundWithNotification();
            Diag.log("servico: primeiro plano ativo");
            acquireWakeLock();
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            projection = mpm.getMediaProjection(resultCode, data);
            if (projection == null) throw new IllegalStateException("projeção nula");
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() {
                    Diag.log("projecao: Android chamou onStop, gravando=" + recording
                            + ", parando=" + stopping);
                    if (recording && !stopping) {
                        status = "O Android encerrou a captura de tela.";
                        stopRecording();
                    }
                }
            }, handler);

            baseName = "Frogg_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            segmentIndex = 0;
            segments.clear();
            Diag.log("servico: projecao obtida, iniciando segmento");
            startSegment(landscape);
            recording = true;
            starting = false;
            stopping = false;
            finalMillis = 0;
            startElapsed = SystemClock.elapsedRealtime();
            status = "Gravando " + currentDims + " na proporção do celular, " + currentFps + " fps"
                    + (landscape ? " (horizontal)" : " (vertical)") + "."
                    + (systemAudioError.isEmpty() ? "" : " " + systemAudioError);
            lastStatsMs = startElapsed; lastStatsBytes = 0; statsCounter = 0;
            Diag.log("gravacao: iniciada " + currentDims + ", segmento " + segmentIndex
                    + ", servico em primeiro plano, continua em segundo plano ate parar");
            handler.postDelayed(ceilingWatch, 1000);
            if (followRotation) startOrientationWatch();
            updateNotification();
            SapoTileService.requestRefresh(this);
        } catch (Throwable e) {
            Diag.log("gravacao: falha ao iniciar", e);
            Log.e(TAG, "falha ao iniciar", e);
            status = "Não consegui iniciar a gravação: " + e.getMessage();
            cleanupCapture();
            recording = false;
            starting = false;
            SapoTileService.requestRefresh(this);
            releaseWakeLock();
            stopForeground(true);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    /** Proporção real do aparelho, sempre par (H.264).
     *  Padrao v0.7: resolucao NATIVA da tela (A06: 720x1600), sem
     *  upscale. Full HD opcional mira lado curto 1080 (A06 vira
     *  1080x2400) com aviso de custo de fps em jogo. */
    private int[] dims(boolean land, double scale) {
        int shortNative = Math.min(deviceW, deviceH);
        int longNative = Math.max(deviceW, deviceH);
        if (shortNative <= 0) { shortNative = 720; longNative = 1600; }
        double aspect = (double) longNative / shortNative;
        int alvo = Prefs.ladoCurtoAlvo(this, shortNative);
        int shortSide = (int) Math.round(alvo * scale);
        int longSide = (int) Math.round(shortSide * aspect);
        if (longSide > 2560) { longSide = 2560; shortSide = (int) Math.round(longSide / aspect); }
        shortSide = Math.max(320, shortSide - (shortSide % 2));
        longSide = Math.max(320, longSide - (longSide % 2));
        return land ? new int[]{longSide, shortSide} : new int[]{shortSide, longSide};
    }

    private void startSegment(boolean land) throws Exception {
        segmentIndex++;
        segmentStartElapsed = SystemClock.elapsedRealtime();
        File dir = new File(getExternalFilesDir(null), "temporario");
        if (!dir.exists()) dir.mkdirs();
        File out = new File(dir, baseName + "_parte" + segmentIndex + ".mp4");
        Seg seg = new Seg(out);
        segments.add(seg);
        systemAudioError = "";
        currentFps = Prefs.fpsPara(this);
        int shortNative = Math.min(deviceW, deviceH);

        // Qualidade primeiro; se o encoder recusar tamanho/bitrate,
        // reduz mantendo a proporcao do aparelho, nunca volta pra 16:9.
        double[] scales = {1.0, 0.833, 0.667};
        Exception last = null;
        for (double scale : scales) {
            int[] d = dims(land, scale);
            int targetBr = scale == 1.0
                    ? Prefs.bitratePreset(this, shortNative)
                    : Prefs.bitratePara(Math.min(d[0], d[1]));
            if (currentFps == 60 && scale != 1.0)
                targetBr = Math.min(40_000_000, Math.round(targetBr * 1.3f));
            int[] bitrates = {targetBr, targetBr * 3 / 4, targetBr / 2};
            for (int br : bitrates) {
                // 1) MediaCodec: KEY_MAX_FPS_TO_ENCODER limita os
                // quadros entregues ao encoder (jogo a 60 nao faz o
                // encoder processar 60 pra descartar depois), sem
                // B-frames, keyframe a cada 3 s, prioridade realtime.
                try {
                    startSegmentCodec(seg, dir, out, d, br, scale);
                    return;
                } catch (Exception e) {
                    last = e;
                    Diag.log("encoder: MediaCodec recusado " + d[0] + "x" + d[1]
                            + " a " + (br / 1000000) + " Mbps/" + currentFps
                            + " fps, tentando MediaRecorder", e);
                    stopSystemAudio(seg);
                    releaseCodecPath(rotating);
                    try { out.delete(); } catch (Exception ignored) {}
                }
                // 2) Fallback MediaRecorder (caminho provado ate v0.7).
                try {
                    startSegmentRecorder(seg, dir, out, d, br, scale);
                    return;
                } catch (Exception e) {
                    last = e;
                    Diag.log("encoder: MediaRecorder recusado " + d[0] + "x" + d[1]
                            + " a " + (br / 1000000) + " Mbps", e);
                    stopSystemAudio(seg);
                    releaseRecorderAndDisplay(rotating);
                    try { out.delete(); } catch (Exception ignored) {}
                }
            }
        }
        throw last != null ? last : new IllegalStateException("encoder indisponível");
    }

    private void startSegmentCodec(Seg seg, File dir, File out, int[] d,
                                   int br, double scale) throws Exception {
        // Tenta formato ajustado; se o encoder do aparelho recusar
        // alguma chave, tenta formato basico antes de desistir.
        Exception last = null;
        for (int tuned = 1; tuned >= 0; tuned--) {
            try {
                MediaFormat fmt = MediaFormat.createVideoFormat(
                        MediaFormat.MIMETYPE_VIDEO_AVC, d[0], d[1]);
                fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                fmt.setInteger(MediaFormat.KEY_BIT_RATE, br);
                fmt.setInteger(MediaFormat.KEY_FRAME_RATE, currentFps);
                fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3);
                if (tuned == 1) {
                    // Limite real de quadros ao encoder.
                    fmt.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, (float) currentFps);
                    fmt.setInteger(MediaFormat.KEY_PRIORITY, 0); // realtime
                    fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, currentFps);
                    if (Build.VERSION.SDK_INT >= 29)
                        fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                    if (Build.VERSION.SDK_INT >= 30)
                        fmt.setInteger(MediaFormat.KEY_LATENCY, 1);
                    fmt.setInteger(MediaFormat.KEY_BITRATE_MODE,
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
                }
                videoCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                String codecName = videoCodec.getName();
                videoCodec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                codecSurface = videoCodec.createInputSurface();
                videoMuxer = new MediaMuxer(out.getAbsolutePath(),
                        MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                if (virtualDisplay == null) {
                    virtualDisplay = projection.createVirtualDisplay(
                            "Frogg", d[0], d[1], densityDpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            codecSurface, null, null);
                } else {
                    // Mesma projecao, mesmo VirtualDisplay: so muda
                    // tamanho e superficie. Criar outro VirtualDisplay
                    // na mesma projecao e recusado no Android novo.
                    virtualDisplay.resize(d[0], d[1], densityDpi);
                    virtualDisplay.setSurface(codecSurface);
                }
                if (virtualDisplay == null)
                    throw new IllegalStateException("VirtualDisplay nulo");
                framesEncoded = 0; framesDroppedEst = 0; lastFramePtsUs = -1;
                firstFramePtsUs = -1;
                seg.firstFramePtsUs = -1; seg.firstFrameDrainMs = 0;
                codecEos = false;
                videoCodec.start();
                startDrainThread(seg);
                long videoStartMs = SystemClock.elapsedRealtime();
                currentDims = d[0] + "x" + d[1];
                encoderPath = "MediaCodec " + codecName + (tuned == 1 ? " ajustado" : " basico");
                Diag.log("encoder: segmento " + segmentIndex + " gravando " + currentDims
                        + " (tela nativa " + deviceW + "x" + deviceH + "), bitrate="
                        + String.format(Locale.US, "%.1f", br / 1000000.0)
                        + " Mbps, escala=" + scale + ", " + currentFps + " fps, qualidade="
                        + Prefs.nomeQualidade(Prefs.qualidade(this))
                        + ", caminho=" + encoderPath
                        + ", maxFpsEncoder=" + currentFps
                        + ", semBFrames=" + (tuned == 1)
                        + ", keyframe=3s");
                if (scale < 1.0) {
                    status = "Gravando " + currentDims
                            + " (reduzido pelo limite do aparelho), " + currentFps + " fps.";
                }
                if (audioMode != Prefs.AUDIO_NENHUM) {
                    startAudioCapture(seg, dir, videoStartMs);
                }
                return;
            } catch (Exception e) {
                last = e;
                Diag.log("encoder: formato MediaCodec " + (tuned == 1 ? "ajustado" : "basico")
                        + " recusado", e);
                releaseCodecPath();
                try { out.delete(); } catch (Exception ignored) {}
            }
        }
        throw last != null ? last : new IllegalStateException("MediaCodec indisponível");
    }

    private void startDrainThread(final Seg seg) {
        drainThread = new Thread(() -> {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int track = -1;
            boolean muxStarted = false;
            long frameIntervalUs = 1_000_000L / Math.max(1, currentFps);
            try {
                while (!codecEos) {
                    int idx = videoCodec.dequeueOutputBuffer(info, 10000);
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = videoMuxer.addTrack(videoCodec.getOutputFormat());
                        videoMuxer.start();
                        muxStarted = true;
                        continue;
                    }
                    if (idx < 0) continue;
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (muxStarted && info.size > 0
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        ByteBuffer buf = videoCodec.getOutputBuffer(idx);
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        videoMuxer.writeSampleData(track, buf, info);
                        if (framesEncoded == 0) {
                            firstFramePtsUs = info.presentationTimeUs;
                            seg.firstFramePtsUs = info.presentationTimeUs;
                            seg.firstFrameDrainMs = SystemClock.elapsedRealtime();
                            Diag.log("video sync: primeiro quadro ptsUs="
                                    + info.presentationTimeUs
                                    + ", drainElapsedMs=" + seg.firstFrameDrainMs
                                    + ", nanoTime=" + System.nanoTime());
                        }
                        framesEncoded++;
                        if (lastFramePtsUs >= 0) {
                            long gap = info.presentationTimeUs - lastFramePtsUs;
                            if (gap > frameIntervalUs * 3 / 2) {
                                framesDroppedEst += Math.max(0,
                                        Math.round((double) gap / frameIntervalUs) - 1);
                            }
                        }
                        lastFramePtsUs = info.presentationTimeUs;
                    }
                    videoCodec.releaseOutputBuffer(idx, false);
                    if (eos) break;
                }
                if (muxStarted) {
                    try { videoMuxer.stop(); } catch (Exception ignored) {}
                }
                Diag.log("encoder: drain terminou, quadros=" + framesEncoded
                        + ", descartesEst=" + framesDroppedEst
                        + ", primeiroPtsUs=" + firstFramePtsUs
                        + ", ultimoPtsUs=" + lastFramePtsUs);
            } catch (Exception e) {
                Diag.log("encoder: drain falhou", e);
                Log.e(TAG, "drain MediaCodec falhou", e);
            }
        }, "frogg-video-drain");
        drainThread.start();
    }

    private void releaseCodecPath() { releaseCodecPath(false); }
    private void releaseCodecPath(boolean keepDisplay) {
        if (keepDisplay) {
            try { if (virtualDisplay != null) virtualDisplay.setSurface(null); } catch (Exception ignored) {}
        } else {
            try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Exception ignored) {}
            virtualDisplay = null;
        }
        Thread dt = drainThread;
        drainThread = null;
        if (videoCodec != null) {
            try { videoCodec.signalEndOfInputStream(); } catch (Exception ignored) {}
        }
        if (dt != null) {
            try { dt.join(5000); } catch (InterruptedException ignored) {}
        }
        codecEos = true;
        try { if (videoCodec != null) { videoCodec.stop(); videoCodec.release(); } }
        catch (Exception ignored) {}
        videoCodec = null;
        try { if (videoMuxer != null) videoMuxer.release(); } catch (Exception ignored) {}
        videoMuxer = null;
        try { if (codecSurface != null) codecSurface.release(); } catch (Exception ignored) {}
        codecSurface = null;
    }

    private void startSegmentRecorder(Seg seg, File dir, File out, int[] d,
                                      int br, double scale) throws Exception {
        recorder = new MediaRecorder();
        if (audioMode == Prefs.AUDIO_MIC)
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
        recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        recorder.setOutputFile(out.getAbsolutePath());
        recorder.setVideoSize(d[0], d[1]);
        recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
        recorder.setVideoEncodingBitRate(br);
        recorder.setVideoFrameRate(currentFps);
        if (audioMode == Prefs.AUDIO_MIC) {
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioEncodingBitRate(AUDIO_BIT_RATE);
            recorder.setAudioSamplingRate(AUDIO_SAMPLE_RATE);
        }
        recorder.prepare();
        if (virtualDisplay == null) {
            virtualDisplay = projection.createVirtualDisplay(
                    "Frogg", d[0], d[1], densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    recorder.getSurface(), null, null);
        } else {
            virtualDisplay.resize(d[0], d[1], densityDpi);
            virtualDisplay.setSurface(recorder.getSurface());
        }
        long videoStartMs = SystemClock.elapsedRealtime();
        recorder.start();
        currentDims = d[0] + "x" + d[1];
        encoderPath = "MediaRecorder (fallback)";
        framesEncoded = 0; framesDroppedEst = 0;
        Diag.log("encoder: segmento " + segmentIndex + " gravando " + currentDims
                + " (tela nativa " + deviceW + "x" + deviceH + "), bitrate="
                + String.format(Locale.US, "%.1f", br / 1000000.0)
                + " Mbps, escala=" + scale + ", " + currentFps + " fps, qualidade="
                + Prefs.nomeQualidade(Prefs.qualidade(this))
                + ", caminho=" + encoderPath);
        if (audioMode == Prefs.AUDIO_SISTEMA) {
            startAudioCapture(seg, dir, videoStartMs);
        }
    }

    /** Estado do muxer de audio compartilhado entre enfileirar e drenar. */
    private static class AudioMuxState {
        int track = -1;
        boolean started = false;
        boolean eos = false;
        long firstOutPtsUs = -1;
        long lastOutPtsUs = -1;
        long outSamples = 0;
        String outFormatDesc = "sem formato de saida ainda";
    }

    /** Drena a saida do encoder AAC pro muxer. Nunca descarta amostra
     *  de entrada: quem espera buffer chama isto pra liberar espaco. */
    private void drainAudioOutput(MediaCodec codec, MediaMuxer muxer,
                                  AudioMuxState st, long timeoutUs) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int outIdx;
        while ((outIdx = codec.dequeueOutputBuffer(info, timeoutUs)) >= 0
                || outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            timeoutUs = 0;
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat of = codec.getOutputFormat();
                st.outFormatDesc = of.toString();
                st.track = muxer.addTrack(of);
                muxer.start();
                st.started = true;
                continue;
            }
            ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
            if (st.started && info.size > 0
                    && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                outBuf.position(info.offset);
                outBuf.limit(info.offset + info.size);
                muxer.writeSampleData(st.track, outBuf, info);
                if (st.firstOutPtsUs < 0) st.firstOutPtsUs = info.presentationTimeUs;
                st.lastOutPtsUs = info.presentationTimeUs;
                st.outSamples++;
            }
            boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            codec.releaseOutputBuffer(outIdx, false);
            if (eos) { st.eos = true; break; }
        }
    }

    /** Som do sistema: AudioPlaybackCapture (Android 10+) em paralelo,
     *  AAC temporário juntado ao vídeo ao salvar. App que bloqueia a
     *  captura sai mudo: detectamos silêncio total e avisamos honesto.
     *
     *  Sincronia (teste v0.17-v0.18, atraso relatado 19/12/2026):
     *  - leitura de 16 KB (antes 32 KB) e prioridade de audio;
     *  - NUNCA descartar amostra em silencio: sem buffer do encoder,
     *    drena a saida e espera; se passar de 2 s, o trecho descartado
     *    vira buraco no relogio (pts avanca), sem emendar cortando;
     *  - deslocamento medido do carimbo real da captura
     *    (AudioRecord.getTimestamp) ate o primeiro quadro REAL do
     *    video (pts monotonico, mesmo relogio), nao ate a chamada de
     *    inicio: na v0.17 o tempo de abertura da captura (~1,2 s)
     *    virou silencio e atraso fixo. Silencio com teto de 1 s;
     *  - deslocamento positivo vira silencio PCM no inicio do audio,
     *    entao nenhum player/edit-list desfaz o alinhamento;
     *  - diagnostico registra bytes lidos/enfileirados/descartados,
     *    deslocamento, pts inicial/final e deriva periodica. */
    private void startAudioCapture(final Seg seg, File dir, final long videoStartMs) {
        if (audioMode == Prefs.AUDIO_SISTEMA && Build.VERSION.SDK_INT < 29) {
            systemAudioError = "Som do sistema precisa de Android 10 ou mais novo; gravando sem áudio.";
            return;
        }
        final File audioFile = new File(dir, baseName + "_parte" + segmentIndex + "_audio.m4a");
        seg.audio = audioFile;
        seg.videoStartMs = videoStartMs;
        systemAudioMaxAmp = 0;
        systemAudioFirstSampleMs = 0;
        systemAudioRunning = true;
        systemAudioThread = new Thread(() -> {
            AudioRecord ar = null; MediaCodec codec = null; MediaMuxer muxer = null;
            long bytesRead = 0, bytesQueued = 0, bytesDiscarded = 0;
            long bytesTrimmed = 0, silenceBytes = 0;
            long timelineFrames = 0; // relogio do audio, em quadros estereo
            long offsetUs = 0; // deslocamento aplicado (com teto)
            long rawOffsetUs = 0; // medido, antes do teto
            long videoRefMs = videoStartMs; // t=0 real do video
            String videoRefSource = "chamada de inicio (sem quadro ainda)";
            long firstReadMs = 0, firstReadBytes = 0;
            String offsetSource = "sem medida";
            AudioMuxState st = new AudioMuxState();
            final long[] counters = new long[3]; // queued, discarded, timelineFrames
            try {
                AudioPlaybackCaptureConfiguration cfg = null;
                if (audioMode == Prefs.AUDIO_SISTEMA) {
                    cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME)
                            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                            .build();
                }
                AudioFormat fmt = new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(AUDIO_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build();
                int minBuf = AudioRecord.getMinBufferSize(AUDIO_SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                AudioRecord.Builder arb = new AudioRecord.Builder()
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(Math.max(minBuf * 4, 131072));
                if (cfg != null) arb.setAudioPlaybackCaptureConfig(cfg);
                else arb.setAudioSource(MediaRecorder.AudioSource.MIC);
                ar = arb.build();
                if (ar.getState() != AudioRecord.STATE_INITIALIZED)
                    throw new IllegalStateException("captura de áudio não inicializou");
                systemAudioRecord = ar;

                MediaFormat outFmt = MediaFormat.createAudioFormat(
                        MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_SAMPLE_RATE, AUDIO_CHANNELS);
                outFmt.setInteger(MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                outFmt.setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BIT_RATE);
                outFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
                codec.configure(outFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                codec.start();
                muxer = new MediaMuxer(audioFile.getAbsolutePath(),
                        MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                ar.startRecording();
                long startCallMs = SystemClock.elapsedRealtime();
                systemAudioFirstSampleMs = startCallMs;

                byte[] pcm = new byte[32768]; // leitura da v0.14 (perfeita)
                byte[] silence = new byte[16384];
                boolean offsetDone = false;
                boolean eosSent = false;
                long lastSyncLogMs = startCallMs;
                int readErrors = 0;
                while (!st.eos) {
                    if (systemAudioRunning) {
                        int n = ar.read(pcm, 0, pcm.length);
                        if (n > 0) {
                            bytesRead += n;
                            if (!offsetDone) {
                                offsetDone = true;
                                firstReadMs = SystemClock.elapsedRealtime();
                                firstReadBytes = n;
                                // Carimbo real do audio: quando a primeira
                                // amostra capturada existiu no relogio do
                                // aparelho (monotonico).
                                long audioFirstMs = startCallMs;
                                offsetSource = "hora da chamada startRecording";
                                try {
                                    android.media.AudioTimestamp ts =
                                            new android.media.AudioTimestamp();
                                    if (ar.getTimestamp(ts,
                                            android.media.AudioTimestamp.TIMEBASE_MONOTONIC)
                                            == AudioRecord.SUCCESS) {
                                        long elapsedNow = SystemClock.elapsedRealtime();
                                        long nanoNow = System.nanoTime();
                                        long tsElapsedMs = elapsedNow
                                                - (nanoNow - ts.nanoTime) / 1_000_000L;
                                        audioFirstMs = tsElapsedMs
                                                - ts.framePosition * 1000L / (long) AUDIO_SAMPLE_RATE;
                                        offsetSource = "AudioRecord.getTimestamp framePosition="
                                                + ts.framePosition;
                                    }
                                } catch (Exception e) {
                                    Diag.log("audio sync: getTimestamp falhou, usando chamada", e);
                                }
                                // Referencia do video = primeiro quadro REAL,
                                // nao a chamada de inicio. Na v0.17 a referencia
                                // era videoStartMs, anterior a abertura da
                                // captura de audio (~1,2 s no A06): esse tempo
                                // de abertura virou silencio e atraso fixo.
                                // O pts do quadro e o carimbo do audio vivem no
                                // mesmo relogio monotonico, entao da pra por os
                                // dois na mesma linha do tempo.
                                if (encoderPath.startsWith("MediaCodec")) {
                                    long waitUntil = SystemClock.elapsedRealtime() + 600;
                                    while (seg.firstFramePtsUs < 0
                                            && SystemClock.elapsedRealtime() < waitUntil) {
                                        try { Thread.sleep(10); }
                                        catch (InterruptedException ignored) { break; }
                                    }
                                }
                                videoRefMs = videoStartMs;
                                videoRefSource = "chamada de inicio (sem quadro)";
                                if (seg.firstFramePtsUs > 0) {
                                    long elapsedNow = SystemClock.elapsedRealtime();
                                    long nanoNow = System.nanoTime();
                                    long ptsElapsedMs = elapsedNow
                                            - (nanoNow / 1_000_000L
                                                    - seg.firstFramePtsUs / 1000L);
                                    // Saneamento: quadro capturado antes do drain
                                    // recebe-lo e perto do inicio do segmento.
                                    if (ptsElapsedMs <= seg.firstFrameDrainMs + 50
                                            && ptsElapsedMs >= seg.firstFrameDrainMs - 3000
                                            && ptsElapsedMs >= videoStartMs - 2000) {
                                        videoRefMs = ptsElapsedMs;
                                        videoRefSource = "primeiro quadro pts monotonico";
                                    } else if (seg.firstFrameDrainMs > 0) {
                                        videoRefMs = seg.firstFrameDrainMs;
                                        videoRefSource = "primeiro quadro no drain (pts fora da faixa: "
                                                + ptsElapsedMs + ")";
                                    }
                                } else if (seg.firstFrameDrainMs > 0) {
                                    videoRefMs = seg.firstFrameDrainMs;
                                    videoRefSource = "primeiro quadro no drain";
                                }
                                rawOffsetUs = (audioFirstMs - videoRefMs) * 1000L;
                                // Teto de seguranca: silencio provado no maximo
                                // 1 s. Excesso nao vai pro merge (recriaria o
                                // atraso); fica registrado no diagnostico.
                                offsetUs = Math.max(-1_000_000L,
                                        Math.min(rawOffsetUs - SYNC_COMPENSATION_US,
                                                1_000_000L));
                                Diag.log("audio sync: primeiro read bytes=" + n
                                        + ", videoStartMs=" + videoStartMs
                                        + ", aberturaCapturaMs=" + (startCallMs - videoStartMs)
                                        + ", startCallMs=" + startCallMs
                                        + ", firstReadMs=" + firstReadMs
                                        + ", audioFirstMs=" + audioFirstMs
                                        + " (" + offsetSource + ")"
                                        + ", primeiroQuadroPtsUs=" + seg.firstFramePtsUs
                                        + ", primeiroQuadroDrainMs=" + seg.firstFrameDrainMs
                                        + ", videoRefMs=" + videoRefMs
                                        + " (" + videoRefSource + ")"
                                        + ", deslocamentoBrutoUs=" + rawOffsetUs
                                        + ", compensacaoUs=" + SYNC_COMPENSATION_US
                                        + ", deslocamentoAplicadoUs=" + offsetUs);
                                if (offsetUs > 0) {
                                    // Silencio fisico no inicio: alinhamento
                                    // que nenhum player desfaz, so o provado
                                    // (com teto de 1 s aplicado acima).
                                    long silenceFrames = offsetUs * (long) AUDIO_SAMPLE_RATE / 1_000_000L;
                                    long remain = silenceFrames * 4L;
                                    silenceBytes = remain;
                                    while (remain > 0) {
                                        int chunk = (int) Math.min(remain, silence.length);
                                        queueAudioPcm(codec, muxer, st, silence, 0, chunk,
                                                counters);
                                        remain -= chunk;
                                    }
                                    seg.audioOffsetUs = 0;
                                } else if (offsetUs < 0) {
                                    // Audio comecou antes do primeiro quadro:
                                    // apara o inicio equivalente neste read.
                                    long trim = Math.min(n,
                                            (-offsetUs) * (long) AUDIO_SAMPLE_RATE / 1_000_000L * 4L);
                                    trim -= trim % 4;
                                    bytesTrimmed = trim;
                                    seg.audioOffsetUs = 0;
                                    if (trim > 0) {
                                        System.arraycopy(pcm, (int) trim, pcm, 0,
                                                (int) (n - trim));
                                        n -= (int) trim;
                                    }
                                } else {
                                    seg.audioOffsetUs = 0;
                                }
                            }
                            // Varredura amostrada (1 em 16) so pra
                            // detectar silencio: nao pesa no jogo.
                            for (int i = 0; i + 1 < n; i += 32) {
                                int v = (pcm[i] & 0xff) | (pcm[i + 1] << 8);
                                int a = Math.abs(v);
                                if (a > systemAudioMaxAmp) systemAudioMaxAmp = a;
                            }
                            if (n > 0) queueAudioPcm(codec, muxer, st, pcm, 0, n, counters);
                        } else if (n < 0) {
                            if (++readErrors <= 3)
                                Diag.log("audio sync: read retornou erro " + n);
                            try { Thread.sleep(10); } catch (InterruptedException ignored) {}
                        }
                    } else if (!eosSent) {
                        int inIdx = codec.dequeueInputBuffer(10000);
                        if (inIdx >= 0) {
                            codec.queueInputBuffer(inIdx, 0, 0,
                                    counters[2] * 1_000_000L / (long) AUDIO_SAMPLE_RATE,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            eosSent = true;
                        } else {
                            drainAudioOutput(codec, muxer, st, 0);
                        }
                    }
                    drainAudioOutput(codec, muxer, st, eosSent ? 100000 : 0);
                    long nowMs = SystemClock.elapsedRealtime();
                    if (offsetDone && nowMs - lastSyncLogMs >= 10000) {
                        lastSyncLogMs = nowMs;
                        long audioEndMs = counters[2] * 1000L / (long) AUDIO_SAMPLE_RATE;
                        long expectedMs = nowMs - videoRefMs;
                        Diag.log("audio sync: t=" + ((nowMs - videoRefMs) / 1000)
                                + "s, bytesLidos=" + bytesRead
                                + ", bytesEnfileirados=" + counters[0]
                                + ", bytesDescartados=" + counters[1]
                                + ", fimAudioMs=" + audioEndMs
                                + ", relogioVideoMs=" + expectedMs
                                + ", derivaMs=" + (audioEndMs - expectedMs)
                                + " (negativo = latencia normal de captura)");
                    }
                }
                bytesQueued = counters[0];
                bytesDiscarded = counters[1];
                timelineFrames = counters[2];
                seg.audioSilent = systemAudioMaxAmp == 0;
                seg.audioBytesRead = bytesRead;
                seg.audioBytesQueued = bytesQueued;
                seg.audioBytesDiscarded = bytesDiscarded;
                seg.audioFirstPtsUs = st.firstOutPtsUs;
                seg.audioLastPtsUs = st.lastOutPtsUs;
                String summary = "modo=" + (audioMode == Prefs.AUDIO_MIC ? "microfone" : "sistema")
                        + ", taxaAmostragemHz=" + AUDIO_SAMPLE_RATE
                        + ", canais=" + AUDIO_CHANNELS
                        + ", captura=PCM16 estereo, leitura32KB, prioridadePadrao (alimentacao v0.14)"
                        + ", aacPerfil=LC, aacBitrate=" + AUDIO_BIT_RATE
                        + ", reencodeNoMerge=nenhum (copia direta das amostras)"
                        + ", formatoSaidaEncoder=" + st.outFormatDesc
                        + ", compensacaoUs=" + SYNC_COMPENSATION_US
                        + ", deslocamentoBrutoUs=" + rawOffsetUs
                        + ", deslocamentoAplicadoUs=" + offsetUs
                        + " (" + offsetSource + ")"
                        + ", referenciaVideoMs=" + videoRefMs
                        + " (" + videoRefSource + ")"
                        + ", silencioInicialBytes=" + silenceBytes
                        + ", aparadoInicioBytes=" + bytesTrimmed
                        + ", deslocamentoMergeUs=" + seg.audioOffsetUs
                        + ", bytesLidos=" + bytesRead
                        + ", bytesEnfileirados=" + bytesQueued
                        + ", bytesDescartados=" + bytesDiscarded
                        + ", primeiroReadBytes=" + firstReadBytes
                        + ", ptsInicialUs=" + st.firstOutPtsUs
                        + ", ptsFinalUs=" + st.lastOutPtsUs
                        + ", amostrasSaida=" + st.outSamples
                        + ", amplitudeMaxima=" + systemAudioMaxAmp
                        + ", mudo=" + seg.audioSilent;
                lastAudioDiag = summary;
                Diag.log("audio " + (audioMode == Prefs.AUDIO_MIC ? "microfone" : "sistema")
                        + ": terminou, " + summary);
                try { if (st.started) muxer.stop(); } catch (Exception ignored) {}
            } catch (Exception e) {
                Diag.log("audio captura: falhou", e);
                Log.e(TAG, "som do sistema falhou", e);
                systemAudioError = audioMode == Prefs.AUDIO_MIC
                        ? "Não consegui capturar o microfone; o vídeo foi gravado sem esse áudio."
                        : "Não consegui capturar o som do sistema; o vídeo foi gravado sem esse áudio.";
                seg.audioSilent = true;
                lastAudioDiag = "falhou: " + e.getClass().getSimpleName()
                        + ": " + e.getMessage()
                        + ", bytesLidos=" + bytesRead
                        + ", bytesEnfileirados=" + counters[0]
                        + ", bytesDescartados=" + counters[1]
                        + ", deslocamentoUs=" + offsetUs;
            } finally {
                try { if (ar != null) { ar.stop(); ar.release(); } } catch (Exception ignored) {}
                try { if (codec != null) { codec.stop(); codec.release(); } } catch (Exception ignored) {}
                try { if (muxer != null) muxer.release(); } catch (Exception ignored) {}
                systemAudioRecord = null;
            }
        }, "frogg-system-audio");
        systemAudioThread.start();
    }

    /** Enfileira PCM no encoder AAC sem descartar em silencio.
     *  counters: [0]=bytes enfileirados, [1]=bytes descartados,
     *  [2]=quadros na linha do tempo (inclui buraco de descarte). */
    private void queueAudioPcm(MediaCodec codec, MediaMuxer muxer, AudioMuxState st,
                               byte[] data, int off, int len, long[] counters) {
        int pos = off;
        int end = off + len;
        long waitStartMs = 0;
        while (pos < end) {
            int inIdx = codec.dequeueInputBuffer(10000);
            if (inIdx < 0) {
                // Encoder cheio: drena a saida pra liberar buffer e
                // espera. Antes (v0.14-v0.16) isto era break e o resto
                // do bloco sumia sem contar no relogio.
                drainAudioOutput(codec, muxer, st, 0);
                if (waitStartMs == 0) waitStartMs = SystemClock.elapsedRealtime();
                if (SystemClock.elapsedRealtime() - waitStartMs > 2000) {
                    int discarded = end - pos;
                    counters[1] += discarded;
                    counters[2] += discarded / 4; // buraco vira silencio no pts
                    Diag.log("audio sync: encoder sem buffer por mais de 2 s, "
                            + "descartando " + discarded + " bytes com buraco no relogio "
                            + "(sincronia preservada, total descartado=" + counters[1] + ")");
                    return;
                }
                continue;
            }
            waitStartMs = 0;
            ByteBuffer in = codec.getInputBuffer(inIdx);
            in.clear();
            int room = in.remaining();
            room -= room % 4;
            int chunk = Math.min(end - pos, room);
            if (chunk <= 0) {
                codec.queueInputBuffer(inIdx, 0, 0,
                        counters[2] * 1_000_000L / (long) AUDIO_SAMPLE_RATE, 0);
                drainAudioOutput(codec, muxer, st, 0);
                continue;
            }
            in.put(data, pos, chunk);
            long ptsUs = counters[2] * 1_000_000L / (long) AUDIO_SAMPLE_RATE;
            codec.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0);
            counters[0] += chunk;
            counters[2] += chunk / 4;
            pos += chunk;
        }
    }


    private void stopSystemAudio(Seg seg) {
        if (!systemAudioRunning && systemAudioThread == null) return;
        systemAudioRunning = false;
        Thread t = systemAudioThread;
        systemAudioThread = null;
        if (t != null) {
            try { t.join(4000); } catch (InterruptedException ignored) {}
            if (t.isAlive() && systemAudioRecord != null) {
                try { systemAudioRecord.stop(); } catch (Exception ignored) {}
                try { t.join(2000); } catch (InterruptedException ignored) {}
            }
        }
    }

    /**
     * Orientacao do conteudo EXPOSTO: rotacao logica do display
     * padrao (Surface.ROTATION_*). E o que o aplicativo em primeiro
     * plano esta mostrando, nao o giro fisico do aparelho: com
     * rotacao travada ou app vertical, deitar o celular nao muda o
     * display e nao gera parte nova; jogo que forca horizontal muda
     * o display mesmo com o celular em pe. Retorna 1 horizontal,
     * 0 vertical, -1 se o display nao puder ser lido.
     */
    private int displayOrientationBucket() {
        try {
            if (displayManager == null)
                displayManager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            if (displayManager == null) return -1;
            Display d = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
            if (d == null) return -1;
            int r = d.getRotation();
            return (r == Surface.ROTATION_90 || r == Surface.ROTATION_270) ? 1 : 0;
        } catch (Exception e) {
            return -1;
        }
    }

    private String displayRotationName() {
        try {
            if (displayManager == null)
                displayManager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            Display d = displayManager == null ? null
                    : displayManager.getDisplay(Display.DEFAULT_DISPLAY);
            if (d == null) return "desconhecida";
            switch (d.getRotation()) {
                case Surface.ROTATION_90: return "90";
                case Surface.ROTATION_180: return "180";
                case Surface.ROTATION_270: return "270";
                default: return "0";
            }
        } catch (Exception e) {
            return "desconhecida";
        }
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // Mudanca de configuracao acompanha o conteudo exposto;
        // serve de gatilho extra, a decisao continua sendo o display.
        if (recording && followRotation)
            checkDisplayOrientation("configuracao do sistema");
    }

    private void startOrientationWatch() {
        int exposed = displayOrientationBucket();
        lastOrientationBucket = exposed >= 0 ? exposed : (landscape ? 1 : 0);
        pendingOrientationBucket = lastOrientationBucket;
        try {
            if (displayManager == null)
                displayManager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            displayListener = new DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int displayId) {}
                @Override public void onDisplayRemoved(int displayId) {}
                @Override public void onDisplayChanged(int displayId) {
                    if (displayId == Display.DEFAULT_DISPLAY)
                        checkDisplayOrientation("mudanca do display");
                }
            };
            if (displayManager != null)
                displayManager.registerDisplayListener(displayListener, handler);
        } catch (Exception e) {
            Diag.log("orientacao exposta: listener do display recusado, "
                    + "verificacao periodica continua", e);
        }
        // Verificacao periodica barata como rede de seguranca pra
        // aparelho que nao avisar a mudanca do display.
        handler.removeCallbacks(displayOrientationPoll);
        handler.postDelayed(displayOrientationPoll, 500);
        Diag.log("orientacao exposta: acompanhando o aplicativo exposto "
                + "(display rotacao=" + displayRotationName() + ", "
                + (lastOrientationBucket == 1 ? "horizontal" : "vertical")
                + "), sensor fisico do celular ignorado");
    }

    private void stopOrientationWatch() {
        handler.removeCallbacks(displayOrientationPoll);
        try {
            if (displayManager != null && displayListener != null)
                displayManager.unregisterDisplayListener(displayListener);
        } catch (Exception ignored) {}
        displayListener = null;
    }

    private void checkDisplayOrientation(String source) {
        if (!recording || stopping || rotating || !followRotation) return;
        int bucket = displayOrientationBucket();
        if (bucket < 0 || bucket == pendingOrientationBucket) return;
        pendingOrientationBucket = bucket;
        if (bucket == lastOrientationBucket) {
            Diag.log("orientacao exposta: voltou para "
                    + (bucket == 1 ? "horizontal" : "vertical")
                    + " antes de estabilizar, troca cancelada sem parte nova");
            return;
        }
        Diag.log("orientacao exposta: aplicativo exposto agora "
                + (bucket == 1 ? "horizontal" : "vertical")
                + " (display rotacao=" + displayRotationName() + ", via "
                + source + "), aguardando estabilizar");
        final int target = bucket;
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (!recording || stopping || rotating) return;
                if (pendingOrientationBucket != target) return;
                if (displayOrientationBucket() != target) return;
                if (target == lastOrientationBucket) return;
                if (SystemClock.elapsedRealtime() - segmentStartElapsed < 2000) {
                    handler.postDelayed(this, 1000);
                    return;
                }
                lastOrientationBucket = target;
                rotateSegment(target == 1);
            }
        }, 700);
    }

    /**
     * Acompanhar rotacao DE VERDADE (v0.9): fecha o segmento atual e
     * abre outro ja nas dimensoes da nova orientacao, reusando o mesmo
     * VirtualDisplay (resize + setSurface) na mesma projecao.
     * Tudo fora da thread principal, com trava anti-reentrada e
     * debounce. Se o novo segmento falhar, tenta voltar pra orientacao
     * anterior; se nem isso, encerra e publica as partes ja gravadas.
     * O app nao desliga e a gravacao segue em segundo plano.
     */
    private void rotateSegment(final boolean newLandscape) {
        if (!recording || stopping || rotating) return;
        rotating = true;
        final boolean oldLandscape = landscape;
        Diag.log("orientacao exposta: confirmada para " + (newLandscape ? "horizontal" : "vertical")
                + ", trocando segmento de " + currentDims);
        status = "Girando para " + (newLandscape ? "horizontal" : "vertical") + "…";
        updateNotification();
        new Thread(() -> {
            try {
                framesBase += framesEncoded;
                // Fecha segmento atual mantendo projecao/VirtualDisplay.
                if (videoCodec != null) releaseCodecPath(true);
                else {
                    try { if (recorder != null) recorder.stop(); } catch (Exception ignored) {}
                    releaseRecorderAndDisplay(true);
                }
                if (!segments.isEmpty()) stopSystemAudio(segments.get(segments.size() - 1));
                if (stopping) return;
                landscape = newLandscape;
                try {
                    startSegment(newLandscape);
                } catch (Exception e) {
                    Diag.log("rotacao: novo segmento falhou, tentando voltar", e);
                    landscape = oldLandscape;
                    lastOrientationBucket = oldLandscape ? 1 : 0;
                    pendingOrientationBucket = lastOrientationBucket;
                    startSegment(oldLandscape);
                }
                Diag.log("orientacao exposta: segmento " + segmentIndex + " gravando " + currentDims
                        + " (" + (landscape ? "horizontal" : "vertical") + "), sem desligar");
                status = "Gravando " + currentDims + " (" + (landscape ? "horizontal" : "vertical") + ").";
                updateNotification();
            } catch (Exception e) {
                Diag.log("rotacao: troca falhou de vez, encerrando e salvando partes", e);
                status = "A rotação interrompeu a gravação; salvando as partes gravadas.";
                handler.post(this::stopRecordingFromRotation);
            } finally {
                rotating = false;
            }
        }, "frogg-rotate").start();
    }

    private void stopRecordingFromRotation() {
        if (recording && !stopping) stopRecording();
    }

    private void stopRecorderOnly() {
        if (videoCodec != null) {
            releaseCodecPath();
        } else {
            try { if (recorder != null) recorder.stop(); } catch (Exception ignored) {}
            releaseRecorderAndDisplay();
        }
        if (!segments.isEmpty()) stopSystemAudio(segments.get(segments.size() - 1));
    }

    private void releaseRecorderAndDisplay() { releaseRecorderAndDisplay(false); }
    private void releaseRecorderAndDisplay(boolean keepDisplay) {
        if (keepDisplay) {
            try { if (virtualDisplay != null) virtualDisplay.setSurface(null); } catch (Exception ignored) {}
        } else {
            try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Exception ignored) {}
            virtualDisplay = null;
        }
        try { if (recorder != null) { recorder.reset(); recorder.release(); } } catch (Exception ignored) {}
        recorder = null;
    }

    private void stopRecording() {
        if (stopping) return;
        stopping = true;
        recording = false;
        finalMillis = SystemClock.elapsedRealtime() - startElapsed;
        Diag.log("gravacao: parada iniciada, duracao=" + (finalMillis / 1000) + "s, segmentos="
                + segments.size());
        handler.removeCallbacks(ceilingWatch);
        stopOrientationWatch();
        processing = true;
        SapoTileService.requestRefresh(this);
        processPercent = 0;
        processLabel = "Processando vídeo…";
        status = processLabel;
        updateNotification();
        // Parar recorder/audio pode levar segundos (join): fora da
        // thread principal pra nao travar nem derrubar o app.
        new Thread(() -> {
            long wait0 = SystemClock.elapsedRealtime();
            while (rotating && SystemClock.elapsedRealtime() - wait0 < 10000) {
                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            }
            stopRecorderOnly();
            cleanupCapture();
            publishSegments();
        }, "frogg-stop").start();
    }

    private void acquireWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Frogg:gravacao");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(6L * 3600 * 1000);
            Diag.log("servico: wake lock adquirido (segundo plano estavel)");
        } catch (Exception e) {
            Diag.log("servico: wake lock falhou", e);
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {}
        wakeLock = null;
    }

    private void cleanupCapture() {
        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Exception ignored) {}
        virtualDisplay = null;
        try { if (projection != null) projection.stop(); } catch (Exception ignored) {}
        projection = null;
    }

    /** Só apaga o temporário depois que o final valida e entra na galeria.
     *  Aceleracao v0.7: com som do sistema, o merge escreve DIRETO no
     *  arquivo pendente da galeria (MediaStore), numa passada so.
     *  Antes eram duas passadas de centenas de MB (juntar temporario
     *  + copiar pra galeria); diagnostico 19/12 levou mais de 1 min.
     *  Se o caminho direto falhar, volta pro merge em arquivo + copia,
     *  sem perder a gravacao. Progresso honesto em bytes do trabalho. */
    private void publishSegments() {
        long processStartMs = SystemClock.elapsedRealtime();
        try {
            boolean directPossible = Build.VERSION.SDK_INT >= 29;
            processTotalBytes = 0;
            for (Seg seg : segments) {
                boolean merge = seg.audio != null && !seg.audioSilent
                        && seg.audio.exists() && seg.audio.length() >= 1000;
                if (merge && directPossible) {
                    processTotalBytes += seg.video.length() + seg.audio.length();
                } else {
                    processTotalBytes += seg.video.length(); // copia pra galeria
                    if (merge) processTotalBytes += seg.video.length() + seg.audio.length();
                }
            }
            processDoneBytes = 0;
            lastNotifiedPercent = -1;
            processPercent = 0; processLabel = "";
            setProcessProgress(0, processTotalBytes, "Processando vídeo…");
            Diag.log("processamento: inicio, trabalho estimado="
                    + (processTotalBytes / 1048576) + " MB, diretoPraGaleria="
                    + directPossible);
            // Valida antes pra numerar so as partes que vao pra galeria
            // (sem buraco parte2..parte6) e pra agregar o aviso de mudo:
            // segmento curto mudo nao apaga o audio da parte principal.
            boolean[] validVideo = new boolean[segments.size()];
            int validCount = 0;
            for (int i = 0; i < segments.size(); i++) {
                validVideo[i] = isValidVideo(segments.get(i).video);
                if (validVideo[i]) validCount++;
            }
            int savedAudible = 0, savedSilent = 0, partNumber = 0;
            List<String> saved = new ArrayList<>();
            for (int i = 0; i < segments.size(); i++) {
                Seg seg = segments.get(i);
                String name = validCount <= 1
                        ? baseName + ".mp4"
                        : baseName + "_parte" + (partNumber + 1) + ".mp4";
                boolean merge = seg.audio != null && !seg.audioSilent
                        && seg.audio.exists() && seg.audio.length() >= 1000;
                if (seg.audio != null && !merge) {
                    // Sem aviso aqui: o mudo e decidido no conjunto ao
                    // final (parte curta muda + parte principal com som
                    // nao e gravacao muda).
                    try { seg.audio.delete(); } catch (Exception ignored) {}
                    seg.audio = null;
                }
                boolean audibleSaved = false;
                if (merge && directPossible) {
                    long mergeWork = seg.video.length() + seg.audio.length();
                    long t0 = SystemClock.elapsedRealtime();
                    if (mergeDirectToGallery(seg, name)) {
                        processDoneBytes += mergeWork;
                        setProcessProgress(processDoneBytes, processTotalBytes,
                                "Juntando áudio e vídeo…");
                        saved.add(name);
                        partNumber++; savedAudible++;
                        Diag.log("processamento: merge direto pra galeria ok em "
                                + ((SystemClock.elapsedRealtime() - t0) / 1000)
                                + "s, salvo " + name);
                        try { seg.video.delete(); seg.audio.delete(); }
                        catch (Exception ignored) {}
                        seg.audio = null;
                        continue;
                    }
                    Diag.log("processamento: merge direto falhou, voltando pro caminho em arquivo");
                    // Total honesto: agora havera merge em arquivo + copia.
                    processTotalBytes += seg.video.length();
                }
                if (merge) {
                    File merged = new File(seg.video.getParentFile(),
                            seg.video.getName().replace(".mp4", "_final.mp4"));
                    long mergeWork = seg.video.length() + seg.audio.length();
                    long t0 = SystemClock.elapsedRealtime();
                    if (mergeAudioVideo(seg.video, seg.audio, seg.audioOffsetUs, merged)) {
                        try { seg.video.delete(); seg.audio.delete(); } catch (Exception ignored) {}
                        merged.renameTo(seg.video);
                        audibleSaved = true;
                    } else {
                        try { seg.audio.delete(); } catch (Exception ignored) {}
                    }
                    Diag.log("processamento: merge em arquivo levou "
                            + ((SystemClock.elapsedRealtime() - t0) / 1000) + "s");
                    processDoneBytes += mergeWork;
                    setProcessProgress(processDoneBytes, processTotalBytes,
                            "Juntando áudio e vídeo…");
                    seg.audio = null;
                }
                File tmp = seg.video;
                processLabel = "Validando vídeo…";
                if (!validVideo[i] && !audibleSaved) {
                    // Fragmento minusculo sem duracao valida nao e video
                    // recuperavel: descarta em vez de acumular temporario
                    // pra sempre. Arquivo maior invalido continua guardado.
                    if (tmp.length() < 10_000) {
                        Diag.log("processamento: fragmento invalido pequeno descartado: "
                                + tmp.getName() + " (" + tmp.length() + " bytes)");
                        try { tmp.delete(); } catch (Exception ignored) {}
                        if (seg.audio != null) {
                            try { seg.audio.delete(); } catch (Exception ignored) {}
                            seg.audio = null;
                        }
                    } else {
                        Diag.log("processamento: segmento invalido mantido temporario: "
                                + tmp.getName() + " (" + tmp.length() + " bytes)");
                        Log.w(TAG, "segmento inválido, mantido temporário: " + tmp);
                    }
                    processDoneBytes += tmp.length();
                    setProcessProgress(processDoneBytes, processTotalBytes, "Processando vídeo…");
                    continue;
                }
                try {
                    long t0 = SystemClock.elapsedRealtime();
                    publishToGallery(tmp, name);
                    saved.add(name);
                    partNumber++;
                    if (audibleSaved) savedAudible++; else savedSilent++;
                    Diag.log("processamento: salvo na galeria " + name + ", copia levou "
                            + ((SystemClock.elapsedRealtime() - t0) / 1000) + "s");
                    if (!tmp.delete()) Log.w(TAG, "não apagou temporário " + tmp);
                } catch (Exception e) {
                    Diag.log("processamento: falha ao publicar " + name, e);
                    Log.e(TAG, "falha ao publicar " + name, e);
                }
            }
            processPercent = 100;
            // Aviso de mudo so se NENHUMA parte salva tiver audio.
            if (!saved.isEmpty() && savedAudible == 0 && savedSilent > 0
                    && audioMode != Prefs.AUDIO_NENHUM
                    && systemAudioError.isEmpty()) {
                systemAudioError = audioMode == Prefs.AUDIO_MIC
                        ? "O microfone veio mudo."
                        : "O som do sistema veio mudo (o aplicativo pode bloquear a captura).";
            }
            Diag.log("processamento: partes salvas=" + saved.size()
                    + ", comAudio=" + savedAudible + ", mudas=" + savedSilent);
            if (!saved.isEmpty()) {
                Prefs.setUltimoArquivo(this, saved.get(saved.size() - 1));
                if (status == null || !status.contains("Teto")) {
                    status = (saved.size() == 1
                            ? "Salvo na galeria: " + saved.get(0)
                            : "Salvas " + saved.size() + " partes na galeria.")
                            + (systemAudioError.isEmpty() ? "" : " " + systemAudioError);
                }
            } else if (status == null || status.startsWith("Gravando")
                    || status.startsWith("Processando") || status.startsWith("Juntando")
                    || status.startsWith("Salvando")) {
                status = "A gravação não gerou vídeo válido.";
            }
        } finally {
            Diag.log("processamento: terminou em "
                    + ((SystemClock.elapsedRealtime() - processStartMs) / 1000)
                    + "s, status=" + status);
            processing = false;
            SapoTileService.requestRefresh(this);
            processLabel = "";
            releaseWakeLock();
            handler.post(() -> {
                stopForeground(true);
                stopSelf();
            });
        }
    }

    /** Merge direto no item pendente da galeria: uma passada so.
     *  Valida a duracao no Uri antes de liberar o item; se falhar,
     *  apaga o item e o chamador usa o caminho em arquivo. */
    private boolean mergeDirectToGallery(Seg seg, String name) {
        Uri uri = null;
        ParcelFileDescriptor pfd = null;
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
            v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Frogg");
            v.put(MediaStore.Video.Media.IS_PENDING, 1);
            uri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) return false;
            pfd = getContentResolver().openFileDescriptor(uri, "w");
            if (pfd == null) throw new IllegalStateException("sem fd da galeria");
            MediaMuxer muxer = new MediaMuxer(pfd.getFileDescriptor(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            boolean ok;
            try {
                ok = mergeIntoMuxer(seg.video, seg.audio, seg.audioOffsetUs, muxer);
            } finally {
                try { muxer.release(); } catch (Exception ignored) {}
            }
            try { pfd.close(); } catch (Exception ignored) {}
            pfd = null;
            if (!ok || !isValidVideoUri(uri)) {
                try { getContentResolver().delete(uri, null, null); } catch (Exception ignored) {}
                return false;
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Video.Media.IS_PENDING, 0);
            getContentResolver().update(uri, done, null, null);
            return true;
        } catch (Exception e) {
            Diag.log("processamento: merge direto excecao", e);
            if (uri != null) {
                try { getContentResolver().delete(uri, null, null); } catch (Exception ignored) {}
            }
            return false;
        } finally {
            try { if (pfd != null) pfd.close(); } catch (Exception ignored) {}
        }
    }

    private boolean isValidVideoUri(Uri uri) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(this, uri);
            String dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return dur != null && Long.parseLong(dur) > 0;
        } catch (Exception e) {
            return false;
        } finally {
            try { r.release(); } catch (Exception ignored) {}
        }
    }

    /** Junta vídeo (MediaRecorder) + áudio do sistema (AAC) num MP4 só. */
    private boolean mergeAudioVideo(File video, File audio, long audioOffsetUs, File out) {
        MediaMuxer muxer = null;
        try {
            muxer = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            boolean ok = mergeIntoMuxer(video, audio, audioOffsetUs, muxer);
            return ok && out.exists() && out.length() > 10000;
        } catch (Exception e) {
            Log.e(TAG, "merge áudio/vídeo falhou", e);
            try { out.delete(); } catch (Exception ignored) {}
            return false;
        } finally {
            try { if (muxer != null) muxer.release(); } catch (Exception ignored) {}
        }
    }

    private boolean mergeIntoMuxer(File video, File audio, long audioOffsetUs,
                                   MediaMuxer muxer) {
        MediaExtractor vex = null, aex = null;
        try {
            vex = new MediaExtractor(); vex.setDataSource(video.getAbsolutePath());
            aex = new MediaExtractor(); aex.setDataSource(audio.getAbsolutePath());
            int vTrack = -1, aTrack = -1;
            for (int i = 0; i < vex.getTrackCount(); i++)
                if (vex.getTrackFormat(i).getString(MediaFormat.KEY_MIME).startsWith("video/")) vTrack = i;
            for (int i = 0; i < aex.getTrackCount(); i++)
                if (aex.getTrackFormat(i).getString(MediaFormat.KEY_MIME).startsWith("audio/")) aTrack = i;
            if (vTrack < 0 || aTrack < 0) return false;
            vex.selectTrack(vTrack); aex.selectTrack(aTrack);
            int outV = muxer.addTrack(vex.getTrackFormat(vTrack));
            int outA = muxer.addTrack(aex.getTrackFormat(aTrack));
            muxer.start();
            ByteBuffer buf = ByteBuffer.allocate(4 * 1024 * 1024);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean vDone = false, aDone = false;
            long lastA = -1;
            long firstVPts = -1, firstAPtsRaw = -1, firstAPtsWritten = -1;
            long lastVPts = -1, lastAPtsWritten = -1;
            long mergeTotal = video.length() + audio.length();
            long mergeWritten = 0;
            long baseDone = processDoneBytes;
            while (!vDone || !aDone) {
                long vPts = vDone ? Long.MAX_VALUE : vex.getSampleTime();
                long aPts = aDone ? Long.MAX_VALUE : aex.getSampleTime() + audioOffsetUs;
                if (vPts < 0) vDone = true;
                if (!aDone && aex.getSampleTime() < 0) aDone = true;
                if (vDone && aDone) break;
                if (!vDone && (aDone || vPts <= aPts)) {
                    int n = vex.readSampleData(buf, 0);
                    if (n < 0) { vDone = true; continue; }
                    if (firstVPts < 0) firstVPts = vPts;
                    lastVPts = vPts;
                    info.set(0, n, Math.max(0, vPts),
                            (vex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                                    ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                    muxer.writeSampleData(outV, buf, info);
                    mergeWritten += n;
                    setProcessProgress(baseDone + Math.min(mergeWritten, mergeTotal),
                            processTotalBytes, "Juntando áudio e vídeo…");
                    vex.advance();
                } else if (!aDone) {
                    int n = aex.readSampleData(buf, 0);
                    if (n < 0) { aDone = true; continue; }
                    if (firstAPtsRaw < 0) firstAPtsRaw = aex.getSampleTime();
                    long pts = Math.max(lastA + 1, aPts);
                    if (firstAPtsWritten < 0) firstAPtsWritten = pts;
                    lastAPtsWritten = pts;
                    lastA = pts;
                    info.set(0, n, pts, 0);
                    muxer.writeSampleData(outA, buf, info);
                    mergeWritten += n;
                    setProcessProgress(baseDone + Math.min(mergeWritten, mergeTotal),
                            processTotalBytes, "Juntando áudio e vídeo…");
                    aex.advance();
                }
            }
            muxer.stop();
            Diag.log("merge sync: deslocamentoAudioUs=" + audioOffsetUs
                    + ", primeiroVideoPtsUs=" + firstVPts
                    + ", ultimoVideoPtsUs=" + lastVPts
                    + ", primeiroAudioPtsBrutoUs=" + firstAPtsRaw
                    + ", primeiroAudioPtsEscritoUs=" + firstAPtsWritten
                    + ", ultimoAudioPtsEscritoUs=" + lastAPtsWritten);
            return true;
        } catch (Exception e) {
            Diag.log("processamento: merge falhou", e);
            Log.e(TAG, "merge áudio/vídeo falhou", e);
            return false;
        } finally {
            try { if (vex != null) vex.release(); } catch (Exception ignored) {}
            try { if (aex != null) aex.release(); } catch (Exception ignored) {}
        }
    }

    private boolean isValidVideo(File f) {
        // Tamanho sozinho nao decide: segmento curto de tela parada
        // pode ter poucos KB e ser video valido (parte1 de 6240 bytes
        // no diagnostico 19/12). Quem decide e duracao + dimensoes.
        if (f == null || !f.exists() || f.length() < 1024) return false;
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(f.getAbsolutePath());
            String dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            String w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            return dur != null && Long.parseLong(dur) > 0
                    && w != null && Integer.parseInt(w) > 0
                    && h != null && Integer.parseInt(h) > 0;
        } catch (Exception e) {
            return false;
        } finally {
            try { r.release(); } catch (Exception ignored) {}
        }
    }

    private void publishToGallery(File tmp, String name) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
            v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            v.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Frogg");
            v.put(MediaStore.Video.Media.IS_PENDING, 1);
            Uri uri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IllegalStateException("MediaStore recusou");
            try (InputStream in = new FileInputStream(tmp);
                 OutputStream out = getContentResolver().openOutputStream(uri)) {
                copyWithProgress(in, out, tmp.length());
            }
            v.clear();
            v.put(MediaStore.Video.Media.IS_PENDING, 0);
            getContentResolver().update(uri, v, null, null);
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_MOVIES), "Frogg");
            if (!dir.exists()) dir.mkdirs();
            try (InputStream in = new FileInputStream(tmp);
                 OutputStream out = new FileOutputStream(new File(dir, name))) {
                copyWithProgress(in, out, tmp.length());
            }
        }
    }

    private void copyWithProgress(InputStream in, OutputStream out, long total) throws Exception {
        byte[] buf = new byte[1024 * 1024];
        int n;
        long done = 0;
        long baseDone = processDoneBytes;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            done += n;
            setProcessProgress(baseDone + Math.min(done, total),
                    processTotalBytes, "Salvando na galeria…");
        }
        out.flush();
        processDoneBytes = baseDone + total;
        setProcessProgress(processDoneBytes, processTotalBytes, "Salvando na galeria…");
    }

    private void startForegroundWithNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                    "gravacao", "Gravação de tela", NotificationManager.IMPORTANCE_LOW));
        }
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            if (audioMode != Prefs.AUDIO_NENHUM)
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            try {
                startForeground(1, n, type);
            } catch (Throwable e) {
                // Android novo pode recusar o tipo microfone em
                // segundo plano ou com bateria critica (diagnostico
                // 19/12 18:15, bateria 2%: inicio morria sem log
                // porque isto ficava fora do try). Tenta so
                // projecao; o audio segue e, se falhar, avisa honesto.
                Diag.log("servico: primeiro plano com tipo " + type
                        + " recusado, tentando so projecao", e);
                startForeground(1, n,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
                Diag.log("servico: primeiro plano so projecao ativo");
            }
        } else {
            startForeground(1, n);
        }
    }

    private void updateNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(1, buildNotification());
    }

    private Notification buildNotification() {
        Intent stop = new Intent(this, RecordService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 2, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 3, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, "gravacao")
                : new Notification.Builder(this);
        if (processing) {
            return b.setSmallIcon(R.drawable.ic_tile)
                    .setContentTitle("Frogg processando vídeo")
                    .setContentText(processLabel + " " + processPercent + "%")
                    .setProgress(100, processPercent, false)
                    .setContentIntent(openPi)
                    .setOngoing(true)
                    .build();
        }
        return b.setSmallIcon(R.drawable.ic_tile)
                .setContentTitle("Frogg gravando")
                .setContentText("Na proporção do celular, " + currentFps + " fps. Toque para abrir ou parar.")
                .setContentIntent(openPi)
                .addAction(0, "Parar", stopPi)
                .setOngoing(true)
                .build();
    }
}
