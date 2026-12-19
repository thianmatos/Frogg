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
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.view.OrientationEventListener;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Gravação de tela Full HD 30 fps com codificação por hardware em bitrate alto.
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

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private MediaRecorder recorder;
    private final List<File> segments = new ArrayList<>();
    private int segmentIndex = 0;
    private String baseName = "";
    private boolean landscape;
    private boolean followRotation;
    private boolean useMic;
    private int densityDpi;
    private long ceilingBytes;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private OrientationEventListener orientationListener;
    private int lastOrientationBucket = -1;
    private boolean stopping = false;

    private final Runnable ceilingWatch = new Runnable() {
        @Override public void run() {
            if (!recording || stopping) return;
            long total = 0;
            for (File f : segments) total += f.length();
            if (total >= ceilingBytes) {
                status = "Teto de " + Prefs.tetoGb(RecordService.this) + " GB atingido, gravação encerrada.";
                stopRecording();
                return;
            }
            handler.postDelayed(this, 1000);
        }
    };

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) { stopSelf(); return START_NOT_STICKY; }
        if (ACTION_STOP.equals(intent.getAction())) {
            if (recording) stopRecording(); else stopSelf();
            return START_NOT_STICKY;
        }
        if (recording) return START_STICKY;

        int resultCode = intent.getIntExtra("resultCode", 0);
        Intent data = intent.getParcelableExtra("data");
        landscape = intent.getBooleanExtra("landscape", false);
        densityDpi = intent.getIntExtra("density", 320);
        followRotation = !Prefs.travarOrientacao(this);
        useMic = Prefs.microfone(this);
        ceilingBytes = (long) Prefs.tetoGb(this) * 1_000_000_000L;

        startForegroundWithNotification();
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            projection = mpm.getMediaProjection(resultCode, data);
            if (projection == null) throw new IllegalStateException("projeção nula");
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() {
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
            status = "Gravando em Full HD 30 fps" + (landscape ? " (horizontal)" : " (vertical)") + ".";
            handler.postDelayed(ceilingWatch, 1000);
            if (followRotation) startOrientationWatch();
            updateNotification();
        } catch (Exception e) {
            Log.e(TAG, "falha ao iniciar", e);
            status = "Não consegui iniciar a gravação: " + e.getMessage();
            cleanupCapture();
            recording = false;
            stopForeground(true);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private int[] dims(boolean land) {
        return land ? new int[]{1920, 1080} : new int[]{1080, 1920};
    }

    private void startSegment(boolean land) throws Exception {
        int[] d = dims(land);
        segmentIndex++;
        File dir = new File(getExternalFilesDir(null), "temporario");
        if (!dir.exists()) dir.mkdirs();
        File out = new File(dir, baseName + "_parte" + segmentIndex + ".mp4");
        segments.add(out);

        int[] bitrates = {Prefs.BITRATE, 24_000_000, 16_000_000};
        Exception last = null;
        for (int br : bitrates) {
            try {
                recorder = new MediaRecorder();
                if (useMic) recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
                recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                recorder.setOutputFile(out.getAbsolutePath());
                recorder.setVideoSize(d[0], d[1]);
                recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
                recorder.setVideoEncodingBitRate(br);
                recorder.setVideoFrameRate(30);
                if (useMic) {
                    recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                    recorder.setAudioEncodingBitRate(128_000);
                    recorder.setAudioSamplingRate(44100);
                }
                recorder.prepare();
                virtualDisplay = projection.createVirtualDisplay(
                        "Frogg", d[0], d[1], densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        recorder.getSurface(), null, null);
                recorder.start();
                if (br != Prefs.BITRATE) {
                    status = "Gravando com bitrate reduzido (" + (br / 1_000_000) + " Mbps), limite do aparelho.";
                }
                return;
            } catch (Exception e) {
                last = e;
                releaseRecorderAndDisplay();
            }
        }
        throw last != null ? last : new IllegalStateException("encoder indisponível");
    }

    private void startOrientationWatch() {
        lastOrientationBucket = landscape ? 1 : 0;
        orientationListener = new OrientationEventListener(this) {
            @Override public void onOrientationChanged(int degrees) {
                if (!recording || stopping || degrees == ORIENTATION_UNKNOWN) return;
                int bucket = (degrees >= 45 && degrees < 135) || (degrees >= 225 && degrees < 315) ? 1 : 0;
                if (bucket != lastOrientationBucket) {
                    lastOrientationBucket = bucket;
                    boolean newLandscape = bucket == 1;
                    handler.post(() -> rotateSegment(newLandscape));
                }
            }
        };
        if (orientationListener.canDetectOrientation()) orientationListener.enable();
    }

    /** Acompanhar rotação: fecha a parte atual e abre outra na nova orientação. */
    private void rotateSegment(boolean newLandscape) {
        if (!recording || stopping || newLandscape == landscape) return;
        try {
            stopRecorderOnly();
            landscape = newLandscape;
            startSegment(landscape);
            status = "Orientação mudou, nova parte em " + (landscape ? "horizontal" : "vertical") + ".";
            updateNotification();
        } catch (Exception e) {
            Log.e(TAG, "falha ao girar segmento", e);
            status = "Falha ao acompanhar a rotação, encerrando e salvando o que gravou.";
            stopRecording();
        }
    }

    private void stopRecorderOnly() {
        try { if (recorder != null) recorder.stop(); } catch (Exception ignored) {}
        releaseRecorderAndDisplay();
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
        handler.removeCallbacks(ceilingWatch);
        if (orientationListener != null) orientationListener.disable();
        stopRecorderOnly();
        cleanupCapture();
        // Validar e publicar fora da thread principal
        new Thread(this::publishSegments).start();
    }

    private void cleanupCapture() {
        try { if (projection != null) projection.stop(); } catch (Exception ignored) {}
        projection = null;
    }

    /** Só apaga o temporário depois que o final valida e entra na galeria. */
    private void publishSegments() {
        List<String> saved = new ArrayList<>();
        for (int i = 0; i < segments.size(); i++) {
            File tmp = segments.get(i);
            String name = segments.size() == 1
                    ? baseName + ".mp4"
                    : baseName + "_parte" + (i + 1) + ".mp4";
            if (!isValidVideo(tmp)) {
                Log.w(TAG, "segmento inválido, mantido temporário: " + tmp);
                continue;
            }
            try {
                publishToGallery(tmp, name);
                saved.add(name);
                if (!tmp.delete()) Log.w(TAG, "não apagou temporário " + tmp);
            } catch (Exception e) {
                Log.e(TAG, "falha ao publicar " + name, e);
            }
        }
        if (!saved.isEmpty()) {
            Prefs.setUltimoArquivo(this, saved.get(saved.size() - 1));
            if (status == null || !status.contains("Teto")) {
                status = saved.size() == 1
                        ? "Salvo na galeria: " + saved.get(0)
                        : "Salvas " + saved.size() + " partes na galeria.";
            }
        } else if (status == null || status.startsWith("Gravando")) {
            status = "A gravação não gerou vídeo válido.";
        }
        handler.post(() -> {
            stopForeground(true);
            stopSelf();
        });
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
                copy(in, out);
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
                copy(in, out);
            }
        }
    }

    private void copy(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.flush();
    }

    private void startForegroundWithNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(
                    "gravacao", "Gravação de tela", NotificationManager.IMPORTANCE_LOW));
        }
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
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
        return b.setSmallIcon(R.drawable.ic_tile)
                .setContentTitle("Frogg gravando")
                .setContentText("Full HD 30 fps. Toque para abrir ou parar.")
                .setContentIntent(openPi)
                .addAction(0, "Parar", stopPi)
                .setOngoing(true)
                .build();
    }
}
