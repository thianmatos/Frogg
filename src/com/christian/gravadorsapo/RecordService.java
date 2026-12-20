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
    private int currentFps = 30;
    private String encoderPath = "";
    private static class Seg {
        File video; File audio; long audioOffsetUs = 0; boolean audioSilent = true;
        Seg(File v) { video = v; }
    }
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
            // Listener/configuracao sao o caminho principal; esta
            // verificacao e so rede de seguranca, 1x por segundo
            // pra nao acordar a thread principal a toa no jogo.
            handler.postDelayed(this, 1000);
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
            // Diagnostico a cada ~10 s: ritmo de escrita e bateria.
            // Registro interno nao pode competir com o jogo.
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
            // Teto em GB nao precisa de checagem a cada segundo:
            // a cada 2 s o excesso possivel e de poucos MB.
            handler.postDelayed(this, 2000);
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
            handler.postDelayed(ceilingWatch, 2000);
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
                // Keyframe a cada 5 s: menos picos de trabalho do
                // encoder durante o jogo. A troca e busca no video
                // um pouco menos fina; cada parte nova ja comeca
                // com keyframe proprio.
                fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5);
                if (tuned == 1) {
                    // Limite real de quadros ao encoder.
                    fmt.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, (float) currentFps);
                    fmt.setInteger(MediaFormat.KEY_PRIORITY, 0); // realtime
                    fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, currentFps);
                    if (Build.VERSION.SDK_INT >= 29)
                        fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                    if (Build.VERSION.SDK_INT >= 30)
                        fmt.setInteger(MediaFormat.KEY_LATENCY, 1);
                    // VBR: cena parada/menus nao forcam escrita
                    // constante; o bitrate vira alvo medio, nao piso.
                    fmt.setInteger(MediaFormat.KEY_BITRATE_MODE,
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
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
                codecEos = false;
                videoCodec.start();
                startDrainThread();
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
                        + ", keyframe=5s, vbr=" + (tuned == 1));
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

    private void startDrainThread() {
        drainThread = new Thread(() -> {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int track = -1;
            boolean muxStarted = false;
            long frameIntervalUs = 1_000_000L / Math.max(1, currentFps);
            try {
                while (!codecEos) {
                    // Timeout maior: em cena parada a thread acorda
                    // menos; quadro disponivel retorna na hora.
                    int idx = videoCodec.dequeueOutputBuffer(info, 50000);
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
                        + ", descartesEst=" + framesDroppedEst);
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
            recorder.setAudioEncodingBitRate(128_000);
            recorder.setAudioSamplingRate(44100);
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

    /** Som do sistema: AudioPlaybackCapture (Android 10+) em paralelo,
     *  AAC temporário juntado ao vídeo ao salvar. App que bloqueia a
     *  captura sai mudo: detectamos silêncio total e avisamos honesto. */
    private void startAudioCapture(final Seg seg, File dir, final long videoStartMs) {
        if (audioMode == Prefs.AUDIO_SISTEMA && Build.VERSION.SDK_INT < 29) {
            systemAudioError = "Som do sistema precisa de Android 10 ou mais novo; gravando sem áudio.";
            return;
        }
        final File audioFile = new File(dir, baseName + "_parte" + segmentIndex + "_audio.m4a");
        seg.audio = audioFile;
        systemAudioMaxAmp = 0;
        systemAudioFirstSampleMs = 0;
        systemAudioRunning = true;
        systemAudioThread = new Thread(() -> {
            AudioRecord ar = null; MediaCodec codec = null; MediaMuxer muxer = null;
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
                        .setSampleRate(44100)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build();
                int minBuf = AudioRecord.getMinBufferSize(44100,
                        AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                AudioRecord.Builder arb = new AudioRecord.Builder()
                        .setAudioFormat(fmt)
                        // Buffer maior: menos acordadas da thread de
                        // audio durante o jogo, sem mudar sincronia
                        // (o tempo vem da contagem de amostras).
                        .setBufferSizeInBytes(Math.max(minBuf * 8, 262144));
                if (cfg != null) arb.setAudioPlaybackCaptureConfig(cfg);
                else arb.setAudioSource(MediaRecorder.AudioSource.MIC);
                ar = arb.build();
                if (ar.getState() != AudioRecord.STATE_INITIALIZED)
                    throw new IllegalStateException("captura de áudio não inicializou");
                systemAudioRecord = ar;

                MediaFormat outFmt = MediaFormat.createAudioFormat(
                        MediaFormat.MIMETYPE_AUDIO_AAC, 44100, 2);
                outFmt.setInteger(MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                outFmt.setInteger(MediaFormat.KEY_BIT_RATE, 128_000);
                outFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
                codec.configure(outFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                codec.start();
                muxer = new MediaMuxer(audioFile.getAbsolutePath(),
                        MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                int track = -1; boolean muxStarted = false;
                ar.startRecording();
                systemAudioFirstSampleMs = SystemClock.elapsedRealtime();
                seg.audioOffsetUs = Math.max(0,
                        (systemAudioFirstSampleMs - videoStartMs) * 1000L);

                byte[] pcm = new byte[65536];
                long samples = 0;
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                boolean eosSent = false, done = false;
                while (!done) {
                    if (systemAudioRunning) {
                        int n = ar.read(pcm, 0, pcm.length);
                        if (n > 0) {
                            // Varredura amostrada (1 em 16) so pra
                            // detectar silencio: nao pesa no jogo.
                            for (int i = 0; i + 1 < n; i += 32) {
                                int v = (pcm[i] & 0xff) | (pcm[i + 1] << 8);
                                int a = Math.abs(v);
                                if (a > systemAudioMaxAmp) systemAudioMaxAmp = a;
                            }
                            int off = 0;
                            while (off < n) {
                                int inIdx = codec.dequeueInputBuffer(10000);
                                if (inIdx < 0) break;
                                ByteBuffer in = codec.getInputBuffer(inIdx);
                                in.clear();
                                int chunk = Math.min(n - off, in.remaining());
                                in.put(pcm, off, chunk);
                                long ptsUs = samples * 1_000_000L / 44100 / 2;
                                codec.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0);
                                samples += chunk / 2;
                                off += chunk;
                            }
                        }
                    } else if (!eosSent) {
                        int inIdx = codec.dequeueInputBuffer(10000);
                        if (inIdx >= 0) {
                            codec.queueInputBuffer(inIdx, 0, 0,
                                    samples * 1_000_000L / 44100 / 2,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            eosSent = true;
                        }
                    }
                    int outIdx;
                    while ((outIdx = codec.dequeueOutputBuffer(info, eosSent ? 100000 : 0)) >= 0
                            || outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            track = muxer.addTrack(codec.getOutputFormat());
                            muxer.start(); muxStarted = true;
                            continue;
                        }
                        ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                        if (muxStarted && info.size > 0
                                && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + info.size);
                            muxer.writeSampleData(track, outBuf, info);
                        }
                        boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        codec.releaseOutputBuffer(outIdx, false);
                        if (eos) { done = true; break; }
                    }
                }
                seg.audioSilent = systemAudioMaxAmp == 0;
                Diag.log("audio " + (audioMode == Prefs.AUDIO_MIC ? "microfone" : "sistema") + ": terminou, amplitude maxima=" + systemAudioMaxAmp
                        + ", mudo=" + seg.audioSilent + ", deslocamento=" + seg.audioOffsetUs + " us");
                try { if (muxStarted) muxer.stop(); } catch (Exception ignored) {}
            } catch (Exception e) {
                Diag.log("audio captura: falhou", e);
                Log.e(TAG, "som do sistema falhou", e);
                systemAudioError = audioMode == Prefs.AUDIO_MIC
                        ? "Não consegui capturar o microfone; o vídeo foi gravado sem esse áudio."
                        : "Não consegui capturar o som do sistema; o vídeo foi gravado sem esse áudio.";
                seg.audioSilent = true;
            } finally {
                try { if (ar != null) { ar.stop(); ar.release(); } } catch (Exception ignored) {}
                try { if (codec != null) { codec.stop(); codec.release(); } } catch (Exception ignored) {}
                try { if (muxer != null) muxer.release(); } catch (Exception ignored) {}
                systemAudioRecord = null;
            }
        }, "frogg-system-audio");
        // Audio tem buffer grande; pode ceder vez pro jogo.
        systemAudioThread.setPriority(Math.max(Thread.MIN_PRIORITY,
                Thread.NORM_PRIORITY - 1));
        systemAudioThread.start();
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
        handler.postDelayed(displayOrientationPoll, 1000);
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
        Thread stopThread = new Thread(() -> {
            long wait0 = SystemClock.elapsedRealtime();
            while (rotating && SystemClock.elapsedRealtime() - wait0 < 10000) {
                try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            }
            stopRecorderOnly();
            cleanupCapture();
            publishSegments();
        }, "frogg-stop");
        // Processamento pesado so depois de parar, e ainda assim
        // abaixo da prioridade normal pra nao roubar fps se a
        // pessoa voltar pro jogo enquanto ele termina. A barra de
        // progresso continua mostrando o andamento real.
        stopThread.setPriority(Math.max(Thread.MIN_PRIORITY,
                Thread.NORM_PRIORITY - 2));
        stopThread.start();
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
                    long pts = Math.max(lastA + 1, aPts);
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
