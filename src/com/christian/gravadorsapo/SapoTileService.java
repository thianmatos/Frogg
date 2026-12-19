package com.christian.gravadorsapo;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;

/**
 * Botão Frogg no painel rápido.
 *
 * Estado pedido pelo Christian: desligado = botão escuro; ligado =
 * botão branco. Quem pinta o círculo é o Android/Samsung a partir do
 * estado do tile, então aqui o estado precisa ser honesto:
 * STATE_INACTIVE parado/processando e STATE_ACTIVE iniciando/gravando.
 * O ícone é a máscara alfa do sapinho exato do app: o painel pinta o
 * sapo de claro no botão escuro e de escuro no botão branco, sem sumir.
 */
public class SapoTileService extends TileService {
    private final Handler handler = new Handler(Looper.getMainLooper());

    /** Pede ao sistema pra reler o estado do botão (início/parada/processamento). */
    static void requestRefresh(Context ctx) {
        try {
            TileService.requestListeningState(ctx,
                    new ComponentName(ctx, SapoTileService.class));
        } catch (Exception ignored) {
            // Aparelho sem o botão adicionado: nada a atualizar.
        }
    }

    @Override public void onTileAdded() {
        super.onTileAdded();
        Diag.init(this);
        Diag.log("painel: botao Frogg adicionado");
        refresh();
    }

    @Override public void onTileRemoved() {
        Diag.init(this);
        Diag.log("painel: botao Frogg removido");
        super.onTileRemoved();
    }

    @Override public void onStartListening() {
        super.onStartListening();
        refresh();
    }

    private void refresh() {
        Tile t = getQsTile();
        if (t == null) return;
        boolean on = RecordService.recording || RecordService.starting;
        t.setLabel("Frogg");
        // Icones separados como no 67 Glock: sapo claro no botao escuro
        // e sapo escuro no botao branco. Se o painel pintar a mascara,
        // o resultado e o mesmo; se nao pintar, tambem nao some.
        t.setIcon(Icon.createWithResource(this,
                on ? R.drawable.ic_tile_on : R.drawable.ic_tile_off));
        // Escuro desligado / branco ligado: é o estado que manda.
        t.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        String subtitle;
        if (RecordService.recording) subtitle = "Gravando · toque pra parar";
        else if (RecordService.starting) subtitle = "Iniciando gravação…";
        else if (RecordService.processing) subtitle = "Processando vídeo…";
        else subtitle = "Toque pra gravar";
        if (Build.VERSION.SDK_INT >= 29) t.setSubtitle(subtitle);
        if (Build.VERSION.SDK_INT >= 30) {
            t.setStateDescription(subtitle);
            t.setContentDescription("Frogg, " + subtitle);
        }
        t.updateTile();
    }

    @Override public void onClick() {
        super.onClick();
        Diag.init(this);
        Diag.log("painel: botao tocado, gravando=" + RecordService.recording
                + ", iniciando=" + RecordService.starting
                + ", processando=" + RecordService.processing
                + ", bloqueado=" + isLocked());
        if (isLocked()) {
            // Com a tela bloqueada, o Android pede desbloqueio antes
            // de gravar/parar; sem isso o toque morreria sem resposta.
            unlockAndRun(this::performClick);
            return;
        }
        performClick();
    }

    private void performClick() {
        if (RecordService.recording) {
            // Parar não abre o app: manda o serviço parar e o botão
            // volta a escuro quando o estado muda de verdade.
            try {
                startService(new Intent(this, RecordService.class)
                        .setAction(RecordService.ACTION_STOP));
                Diag.log("painel: parada pedida sem abrir o app");
                Toast.makeText(this, "Parando e salvando a gravação…",
                        Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Diag.log("painel: nao consegui pedir a parada, abrindo app", e);
                openMain("Não consegui parar pelo painel. Toque em Parar aqui no app.");
                return;
            }
            refresh();
            handler.postDelayed(this::refresh, 400);
            handler.postDelayed(this::refresh, 1500);
            return;
        }
        if (RecordService.starting) {
            Toast.makeText(this, "O Frogg já está iniciando a gravação.",
                    Toast.LENGTH_SHORT).show();
            refresh();
            return;
        }
        if (RecordService.processing) {
            // Não dá pra começar outra enquanto salva a anterior:
            // abre o app mostrando o processamento, sem fingir que gravou.
            Diag.log("painel: toque durante processamento, abrindo app com o estado");
            openMain("Aguarde terminar de processar a gravação anterior.");
            return;
        }
        // Parado: ponte transparente pede a permissão de captura e
        // começa, sem abrir a tela principal do Frogg.
        Intent start = new Intent(this, TileStartActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            collapseAndStart(start, 7);
            Diag.log("painel: abrindo permissao de captura");
        } catch (Exception e) {
            Diag.log("painel: nao consegui abrir a permissao, abrindo app pronto", e);
            openMainAutostart();
        }
    }

    private void openMain(String message) {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra("tileMessage", message);
        try {
            collapseAndStart(open, 8);
        } catch (Exception e) {
            Diag.log("painel: nem abrir o app deu", e);
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        }
    }

    private void openMainAutostart() {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("autostart", true)
                .putExtra("tileMessage",
                        "Não consegui abrir a permissão pelo painel; tentei pelo app.");
        try {
            collapseAndStart(open, 9);
        } catch (Exception e) {
            Diag.log("painel: fallback pelo app tambem falhou", e);
            Toast.makeText(this,
                    "Não consegui iniciar pelo painel. Abra o Frogg e toque em Gravar.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void collapseAndStart(Intent intent, int requestCode) {
        if (Build.VERSION.SDK_INT >= 34) {
            PendingIntent pi = PendingIntent.getActivity(
                    this, requestCode, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            startActivityAndCollapse(pi);
        } else {
            startActivityAndCollapse(intent);
        }
    }
}
