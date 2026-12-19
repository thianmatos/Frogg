package com.christian.gravadorsapo;

import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Botão no painel rápido: tocando, abre o app já pedindo a permissão de
 * captura (o Android exige esse consentimento, não dá pra pular); se já
 * estiver gravando, para a gravação.
 */
public class SapoTileService extends TileService {

    @Override public void onStartListening() {
        super.onStartListening();
        refresh();
    }

    private void refresh() {
        Tile t = getQsTile();
        if (t == null) return;
        t.setState(RecordService.recording ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        if (Build.VERSION.SDK_INT >= 29) {
            t.setSubtitle(RecordService.recording ? "Gravando, toque pra parar" : "Toque pra gravar");
        }
        t.updateTile();
    }

    @Override public void onClick() {
        super.onClick();
        Diag.init(this);
        Diag.log("painel: botao tocado, gravando=" + RecordService.recording);
        if (RecordService.recording) {
            startService(new Intent(this, RecordService.class).setAction(RecordService.ACTION_STOP));
            refresh();
            return;
        }
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("autostart", true);
        if (Build.VERSION.SDK_INT >= 34) {
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(
                    this, 7, open,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
            startActivityAndCollapse(pi);
        } else {
            startActivityAndCollapse(open);
        }
    }
}
