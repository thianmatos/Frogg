package com.christian.gravadorsapo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.ServiceInfo;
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
import android.view.OrientationEventListener;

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
 * Gravação de tela 30 fps na resolução nativa do celular (padrão) ou
 * Full HD opcional, codificação por hardware em bitrate alto proporcional.
 * O arquivo temporário só some depois que o vídeo final é validado e salvo
 * na galeria (Movies/Frogg). Teto em GB para automaticamente.
 */
public class RecordService extends Service {
    private static final String TAG = "Frogg";
    static final String ACTION_START = "com.christian.gravadorsapo.START";
    static final String ACTION_STOP = "com.christian.gravadorsapo.STOP";

    // Estado lido pela tela (polling simples, sem broadcast)
    static volatile boolean recording = false;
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
    private OrientationEventListener orientationListener;
    private int lastOrientationBucket = -1;
    private int pendingOrientationBucket = -1;
    private boolean stopping = false;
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
        if (recording) return START_STICKY;
        if (processing) {
            status = "Aguarde terminar de processar a gravação anterior.";
            stopSelf();
            return START_NOT_STICKY;
        }

        int resultCode = intent.getIntExtra("resultCode", 0);
        Intent data = intent.getParcelableExtra("data");
        landscape = intent.getBooleanExtra("landscape", false);
        densityDpi = intent.getIntExtra("density", 320);
        followRotation = !Prefs.travarOrientacao(this);
        audioMode = Prefs.audioMode(this);
        deviceW = intent.getIntExtra("width", 1080);
        deviceH = intent.getIntExtra("height", 1920);
        ceilingBytes = (long) Prefs.tetoGb(this) * 1_000_000_000L;

        Diag.log("gravacao: pedido de inicio, tela nativa=" + deviceW + "x" + deviceH
                + ", horizontal=" + landscape + ", acompanharRotacao=" + followRotation
                + ", audio=" + audioMode + " (0 sistema, 1 microfone, 2 nenhum)"
                + ", qualidade=" + (Prefs.qualidade(this) == Prefs.QUALIDADE_FULL_HD
                        ? "full hd" : "nativa")
                + ", teto=" + Prefs.tetoGb(this) + " GB, " + Diag.batteryInfo(this));
        startForegroundWithNotification();
        acquireWakeLock();
        try {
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
            startSegment(landscape);
            recording = true;
            stopping = false;
            finalMillis = 0;
            startElapsed = SystemClock.elapsedRealtime();
            status = "Gravando " + currentDims + " na proporção do celular, 30 fps"
                    + (landscape ? " (horizontal)" : " (vertical)") + "."
                    + (systemAudioError.isEmpty() ? "" : " " + systemAudioError);
            lastStatsMs = startElapsed; lastStatsBytes = 0; statsCounter = 0;
            Diag.log("gravacao: iniciada " + currentDims + ", segmento " + segmentIndex
                    + ", servico em primeiro plano, continua em segundo plano ate parar");
            handler.postDelayed(ceilingWatch, 1000);
            if (followRotation) startOrientationWatch();
            updateNotification();
        } catch (Exception e) {
            Diag.log("gravacao: falha ao iniciar", e);
            Log.e(TAG, "falha ao iniciar", e);
            status = "Não consegui iniciar a gravação: " + e.getMessage();
            cleanupCapture();
            recording = false;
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
        File dir = new File(getExternalFilesDir(null), "temporario");
        if (!dir.exists()) dir.mkdirs();
        File out = new File(dir, baseName + "_parte" + segmentIndex + ".mp4");
        Seg seg = new Seg(out);
        segments.add(seg);
        systemAudioError = "";

        // Qualidade primeiro; se o encoder recusar tamanho/bitrate,
        // reduz mantendo a proporção do aparelho, nunca volta pra 16:9.
        double[] scales = {1.0, 0.833, 0.667};
        Exception last = null;
        for (double scale : scales) {
            int[] d = dims(land, scale);
            int targetBr = Prefs.bitratePara(Math.min(d[0], d[1]));
            int[] bitrates = {targetBr, targetBr * 3 / 4, targetBr / 2};
            for (int br : bitrates) {
                try {
                    recorder = new MediaRecorder();
                    if (audioMode == Prefs.AUDIO_MIC)
                        recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
                    recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
                    recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                    recorder.setOutputFile(out.getAbsolutePath());
                    recorder.setVideoSize(d[0], d[1]);
                    recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
                    recorder.setVideoEncodingBitRate(br);
                    recorder.setVideoFrameRate(30);
                    if (audioMode == Prefs.AUDIO_MIC) {
                        recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                        recorder.setAudioEncodingBitRate(128_000);
                        recorder.setAudioSamplingRate(44100);
                    }
                    recorder.prepare();
                    virtualDisplay = projection.createVirtualDisplay(
                            "Frogg", d[0], d[1], densityDpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            recorder.getSurface(), null, null);
                    long videoStartMs = SystemClock.elapsedRealtime();
                    recorder.start();
                    currentDims = d[0] + "x" + d[1];
                    Diag.log("encoder: segmento " + segmentIndex + " gravando " + currentDims
                            + " (tela nativa " + deviceW + "x" + deviceH + "), bitrate="
                            + String.format(Locale.US, "%.1f", br / 1000000.0)
                            + " Mbps, escala=" + scale + ", 30 fps, qualidade="
                            + (Prefs.qualidade(this) == Prefs.QUALIDADE_FULL_HD
                                    ? "full hd" : "nativa") + ")");
                    if (scale < 1.0 || br != targetBr) {
                        status = "Gravando " + currentDims + " (reduzido pelo limite do aparelho), 30 fps.";
                    }
                    if (audioMode == Prefs.AUDIO_SISTEMA) {
                        startSystemAudio(seg, dir, videoStartMs);
                    }
                    return;
                } catch (Exception e) {
                    last = e;
                    Diag.log("encoder: tentativa recusada " + d[0] + "x" + d[1]
                            + " a " + (br / 1000000) + " Mbps", e);
                    stopSystemAudio(seg);
                    releaseRecorderAndDisplay();
                }
            }
        }
        throw last != null ? last : new IllegalStateException("encoder indisponível");
    }

    /** Som do sistema: AudioPlaybackCapture (Android 10+) em paralelo,
     *  AAC temporário juntado ao vídeo ao salvar. App que bloqueia a
     *  captura sai mudo: detectamos silêncio total e avisamos honesto. */
    private void startSystemAudio(final Seg seg, File dir, final long videoStartMs) {
        if (Build.VERSION.SDK_INT < 29) {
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
                AudioPlaybackCaptureConfiguration cfg =
                        new AudioPlaybackCaptureConfiguration.Builder(projection)
                                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                                .build();
                AudioFormat fmt = new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(44100)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build();
                int minBuf = AudioRecord.getMinBufferSize(44100,
                        AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                ar = new AudioRecord.Builder()
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(Math.max(minBuf * 2, 65536))
                        .setAudioPlaybackCaptureConfig(cfg)
                        .build();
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

                byte[] pcm = new byte[8192];
                long samples = 0;
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                boolean eosSent = false, done = false;
                while (!done) {
                    if (systemAudioRunning) {
                        int n = ar.read(pcm, 0, pcm.length);
                        if (n > 0) {
                            for (int i = 0; i + 1 < n; i += 2) {
                                int v = (pcm[i] & 0xff) | (pcm[i + 1] << 8);
                                int a = Math.abs(v);
                                if (a > systemAudioMaxAmp) systemAudioMaxAmp = a;
                            }
                            int inIdx = codec.dequeueInputBuffer(10000);
                            if (inIdx >= 0) {
                                ByteBuffer in = codec.getInputBuffer(inIdx);
                                in.clear();
                                int chunk = Math.min(n, in.remaining());
                                in.put(pcm, 0, chunk);
                                long ptsUs = samples * 1_000_000L / 44100 / 2;
                                codec.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0);
                                samples += chunk / 2;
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
                Diag.log("audio sistema: terminou, amplitude maxima=" + systemAudioMaxAmp
                        + ", mudo=" + seg.audioSilent + ", deslocamento=" + seg.audioOffsetUs + " us");
                try { if (muxStarted) muxer.stop(); } catch (Exception ignored) {}
            } catch (Exception e) {
                Diag.log("audio sistema: falhou", e);
                Log.e(TAG, "som do sistema falhou", e);
                systemAudioError = "Não consegui capturar o som do sistema; o vídeo foi gravado sem esse áudio.";
                seg.audioSilent = true;
            } finally {
                try { if (ar != null) { ar.stop(); ar.release(); } } catch (Exception ignored) {}
                try { if (codec != null) { codec.stop(); codec.release(); } } catch (Exception ignored) {}
                try { if (muxer != null) muxer.release(); } catch (Exception ignored) {}
                systemAudioRecord = null;
            }
        }, "frogg-system-audio");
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

    private void startOrientationWatch() {
        lastOrientationBucket = landscape ? 1 : 0;
        pendingOrientationBucket = lastOrientationBucket;
        orientationListener = new OrientationEventListener(this) {
            @Override public void onOrientationChanged(int degrees) {
                if (!recording || stopping || degrees == ORIENTATION_UNKNOWN) return;
                int bucket = (degrees >= 45 && degrees < 135) || (degrees >= 225 && degrees < 315) ? 1 : 0;
                if (bucket == pendingOrientationBucket) return;
                pendingOrientationBucket = bucket;
                Diag.log("rotacao: sensor " + degrees + " graus, nova orientacao="
                        + (bucket == 1 ? "horizontal" : "vertical") + " (aguardando estabilizar)");
                // Debounce: so confirma se ficar na nova orientacao.
                handler.postDelayed(() -> {
                    if (!recording || stopping) return;
                    if (pendingOrientationBucket != bucket) return;
                    if (bucket == lastOrientationBucket) return;
                    lastOrientationBucket = bucket;
                    rotateSegment(bucket == 1);
                }, 800);
            }
        };
        if (orientationListener.canDetectOrientation()) {
            orientationListener.enable();
            Diag.log("rotacao: acompanhando (sem interromper a gravacao)");
        } else {
            Diag.log("rotacao: aparelho nao detecta orientacao");
        }
    }

    /**
     * Acompanhar rotacao SEM derrubar a gravacao.
     * Antes: fechava o segmento e recriava VirtualDisplay/MediaRecorder
     * na mesma projecao, com join do audio na thread principal. Isso
     * travava/desligava o app ao girar (campo 19/12/2026).
     * Agora: a gravacao continua no mesmo segmento, em segundo plano,
     * ate a pessoa parar. O espelhamento do Android acomoda o conteudo
     * girado na tela de gravacao atual.
     */
    private void rotateSegment(boolean newLandscape) {
        if (!recording || stopping) return;
        landscape = newLandscape;
        Diag.log("rotacao: confirmada para " + (landscape ? "horizontal" : "vertical")
                + ", gravacao continua sem interrupcao em " + currentDims);
        status = "Orientação mudou para " + (landscape ? "horizontal" : "vertical")
                + ", gravação continua.";
        updateNotification();
    }

    private void stopRecorderOnly() {
        try { if (recorder != null) recorder.stop(); } catch (Exception ignored) {}
        releaseRecorderAndDisplay();
        if (!segments.isEmpty()) stopSystemAudio(segments.get(segments.size() - 1));
    }

    private void releaseRecorderAndDisplay() {
        try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Exception ignored) {}
        virtualDisplay = null;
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
        if (orientationListener != null) orientationListener.disable();
        processing = true;
        processPercent = 0;
        processLabel = "Processando vídeo…";
        status = processLabel;
        updateNotification();
        // Parar recorder/audio pode levar segundos (join): fora da
        // thread principal pra nao travar nem derrubar o app.
        new Thread(() -> {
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
            List<String> saved = new ArrayList<>();
            for (int i = 0; i < segments.size(); i++) {
                Seg seg = segments.get(i);
                String name = segments.size() == 1
                        ? baseName + ".mp4"
                        : baseName + "_parte" + (i + 1) + ".mp4";
                boolean merge = seg.audio != null && !seg.audioSilent
                        && seg.audio.exists() && seg.audio.length() >= 1000;
                if (seg.audio != null && !merge) {
                    if (seg.audioSilent && systemAudioError.isEmpty()) {
                        systemAudioError = "O som do sistema veio mudo (o aplicativo pode bloquear a captura).";
                    }
                    try { seg.audio.delete(); } catch (Exception ignored) {}
                    seg.audio = null;
                }
                if (merge && directPossible) {
                    long mergeWork = seg.video.length() + seg.audio.length();
                    long t0 = SystemClock.elapsedRealtime();
                    if (mergeDirectToGallery(seg, name)) {
                        processDoneBytes += mergeWork;
                        setProcessProgress(processDoneBytes, processTotalBytes,
                                "Juntando áudio e vídeo…");
                        saved.add(name);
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
                if (!isValidVideo(tmp)) {
                    Diag.log("processamento: segmento invalido mantido temporario: "
                            + tmp.getName() + " (" + tmp.length() + " bytes)");
                    Log.w(TAG, "segmento inválido, mantido temporário: " + tmp);
                    processDoneBytes += tmp.length();
                    setProcessProgress(processDoneBytes, processTotalBytes, "Processando vídeo…");
                    continue;
                }
                try {
                    long t0 = SystemClock.elapsedRealtime();
                    publishToGallery(tmp, name);
                    saved.add(name);
                    Diag.log("processamento: salvo na galeria " + name + ", copia levou "
                            + ((SystemClock.elapsedRealtime() - t0) / 1000) + "s");
                    if (!tmp.delete()) Log.w(TAG, "não apagou temporário " + tmp);
                } catch (Exception e) {
                    Diag.log("processamento: falha ao publicar " + name, e);
                    Log.e(TAG, "falha ao publicar " + name, e);
                }
            }
            processPercent = 100;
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
        if (f == null || !f.exists() || f.length() < 10_000) return false;
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(f.getAbsolutePath());
            String dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return dur != null && Long.parseLong(dur) > 0;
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
            startForeground(1, n, type);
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
                .setContentText("Na proporção do celular, 30 fps. Toque para abrir ou parar.")
                .setContentIntent(openPi)
                .addAction(0, "Parar", stopPi)
                .setOngoing(true)
                .build();
    }
}
