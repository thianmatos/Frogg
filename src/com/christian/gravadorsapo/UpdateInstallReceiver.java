package com.christian.gravadorsapo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

// PRECISA ser public e ficar em arquivo proprio: o Android instancia
// receiver do manifesto por reflexao (AppComponentFactory). Como classe
// package-private dentro de UpdateInstaller.java, a instanciacao lancava
// IllegalAccessException e o processo morria ao receber o resultado do
// PackageInstaller: confirmacao nunca abria e dava 'falhas continuas'.
public class UpdateInstallReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context ctx, Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                PackageInstaller.STATUS_FAILURE);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = (Intent) intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                // Confirmacao aberta: trava continua ate o resultado
                // final; toques repetidos caem no intervalo de 60s.
                try { ctx.startActivity(confirm); return; }
                catch (Exception ignored) {}
            }
            UpdateInstaller.clearInstalling();
            UpdateInstaller.abandonOwnSessions(ctx);
            UpdateInstaller.fail(ctx, "O Android não abriu a confirmação de instalação. "
                    + "A atualização continua baixada: toque em Instalar atualização pra tentar de novo.");
            return;
        }
        UpdateInstaller.clearInstalling();
        if (status == PackageInstaller.STATUS_SUCCESS) {
            UpdateNotifier.onUpdateCompleted(ctx);
            ctx.getSharedPreferences("gravador_sapo", Context.MODE_PRIVATE).edit()
                    .remove("update_pending_version").remove("update_pending_name")
                    .remove("update_pending_url").remove("update_install_error").apply();
            return;
        }
        // Falha ou cancelamento: abandona qualquer sessao nossa que
        // tenha sobrado, pra nada acumular no armazenamento.
        UpdateInstaller.abandonOwnSessions(ctx);
        String detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        String msg = status == PackageInstaller.STATUS_FAILURE_ABORTED
                ? "Instalação cancelada. A atualização continua baixada: toque em Instalar atualização quando quiser."
                : "Não foi possível instalar a atualização"
                        + (detail == null || detail.isEmpty() ? "" : " (" + detail + ")")
                        + ". Ela continua baixada: toque em Instalar atualização pra tentar de novo.";
        UpdateInstaller.fail(ctx, msg,
                status == PackageInstaller.STATUS_FAILURE_ABORTED);
    }
}
