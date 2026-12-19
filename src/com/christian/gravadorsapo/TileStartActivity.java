package com.christian.gravadorsapo;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.StatFs;
import android.util.DisplayMetrics;
import android.widget.Toast;

/**
 * Ponte transparente do botão do painel rápido.
 *
 * O Android exige uma tela pra pessoa conceder a captura; esta activity
 * não mostra a interface do Frogg, só pede as permissões necessárias e
 * entrega o token ao serviço. Se qualquer passo falhar, abre o app com
 * o motivo visível em vez de o toque morrer calado.
 */
public class TileStartActivity extends Activity {
    private static final int REQ_CAPTURE = 20;
    private static final int REQ_PERMS = 21;
    private boolean flowStarted = false;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Diag.init(this);
        Diag.log("painel: ponte de inicio aberta, gravando=" + RecordService.recording
                + ", iniciando=" + RecordService.starting
                + ", processando=" + RecordService.processing);
        if (RecordService.recording || RecordService.starting) {
            Toast.makeText(this, "O Frogg já está gravando.", Toast.LENGTH_SHORT).show();
            SapoTileService.requestRefresh(this);
            finish();
            return;
        }
        if (RecordService.processing) {
            openMain("Aguarde terminar de processar a gravação anterior.", false);
            return;
        }
        flowStarted = true;
        ensurePermissionsThenCapture();
    }

    private void ensurePermissionsThenCapture() {
        boolean needMic = Prefs.audioMode(this) != Prefs.AUDIO_NENHUM
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED;
        boolean needNotif = Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED;
        if (needMic || needNotif) {
            Diag.log("painel: pedindo permissoes antes da captura, audio=" + needMic
                    + ", notificacao=" + needNotif);
            String[] perms = needMic && needNotif
                    ? new String[]{Manifest.permission.RECORD_AUDIO,
                            Manifest.permission.POST_NOTIFICATIONS}
                    : new String[]{needMic ? Manifest.permission.RECORD_AUDIO
                            : Manifest.permission.POST_NOTIFICATIONS};
            requestPermissions(perms, REQ_PERMS);
            return;
        }
        requestCapture();
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code != REQ_PERMS) return;
        if (Prefs.audioMode(this) != Prefs.AUDIO_NENHUM
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
            Diag.log("painel: permissao de audio negada, abrindo app com o motivo");
            openMain("Sem permissão de áudio. Escolha Não gravar áudio nos ajustes ou permita.",
                    false);
            return;
        }
        requestCapture();
    }

    private void requestCapture() {
        try {
            if (freeGb() < 1) {
                Diag.log("painel: espaco livre insuficiente, abrindo app com o motivo");
                openMain("Espaço livre insuficiente pra gravar.", false);
                return;
            }
            MediaProjectionManager mpm =
                    (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            if (mpm == null) throw new IllegalStateException("captura indisponível");
            Diag.log("painel: pedindo permissao de captura do Android");
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
        } catch (Exception e) {
            Diag.log("painel: nao consegui pedir a captura, abrindo app", e);
            openMain("Não consegui abrir a permissão de captura pelo painel. "
                    + "Toque em Gravar aqui no app.", false);
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_CAPTURE) return;
        if (resultCode != RESULT_OK || data == null) {
            Diag.log("painel: captura cancelada na permissao do Android");
            Toast.makeText(this, "Gravação cancelada na permissão do Android.",
                    Toast.LENGTH_LONG).show();
            SapoTileService.requestRefresh(this);
            finish();
            return;
        }
        try {
            Diag.log("painel: permissao de captura concedida, iniciando servico");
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
            Toast.makeText(this, "Frogg gravando. Toque no botão do painel pra parar.",
                    Toast.LENGTH_SHORT).show();
            SapoTileService.requestRefresh(this);
            finish();
        } catch (Exception e) {
            Diag.log("painel: falha ao iniciar servico apos permissao, abrindo app", e);
            openMain("Não consegui iniciar pelo painel. Toque em Gravar aqui no app.", false);
        }
    }

    private void openMain(String message, boolean autostart) {
        try {
            Intent open = new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra("autostart", autostart)
                    .putExtra("tileMessage", message);
            startActivity(open);
        } catch (Exception e) {
            Diag.log("painel: nem abrir o app deu", e);
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        }
        finish();
    }

    private double freeGb() {
        try {
            StatFs fs = new StatFs(Environment.getDataDirectory().getPath());
            return fs.getAvailableBytes() / 1_000_000_000.0;
        } catch (Exception e) {
            return 99;
        }
    }

    @Override protected void onDestroy() {
        if (flowStarted) Diag.log("painel: ponte de inicio fechada");
        super.onDestroy();
    }
}
