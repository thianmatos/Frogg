package com.christian.gravadorsapo;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.widget.Toast;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

// Instalacao direta pelo PackageInstaller. O caminho antigo
// (ACTION_VIEW num content:// do provider proprio) podia abrir e
// fechar em silencio no Android/Samsung, sem erro nenhum na tela:
// a atualizacao "carregava e nada acontecia". Aqui o sistema
// devolve o resultado: confirmacao, cancelamento ou o motivo da
// falha, e o APK baixado continua guardado para tentar de novo.
//
// Travas anti-loop (22/12/2026, depois de um download infinito
// lotar o celular): uma instalacao por vez, no minimo 60 segundos
// entre tentativas (horario guardado nas preferencias, sobrevive
// a fechar o app), sessoes velhas abandonadas e APK grande demais
// recusado antes de copiar pra sessao do instalador.
public final class UpdateInstaller {
    private UpdateInstaller() {}

    private static final AtomicBoolean installing = new AtomicBoolean(false);
    private static final long MIN_INTERVAL_MS = 60_000L;
    // Se o resultado nunca chegar (sessao morta pelo sistema), a
    // trava nao pode prender o app pra sempre.
    private static final long STALE_MS = 5 * 60_000L;
    private static final long MAX_APK_BYTES = 5L * 1024 * 1024;
    static final String PREF_LAST_ATTEMPT = "update_install_last_attempt";

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("gravador_sapo", Context.MODE_PRIVATE);
    }

    /** Abandona todas as sessoes do instalador criadas por este app. */
    static void abandonOwnSessions(Context ctx) {
        try {
            PackageInstaller pi = ctx.getApplicationContext()
                    .getPackageManager().getPackageInstaller();
            for (PackageInstaller.SessionInfo s : pi.getMySessions()) {
                try { pi.abandonSession(s.getSessionId()); }
                catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    /** Libera a trava quando chega o resultado final (sucesso,
     *  falha ou cancelamento). Na confirmacao pendente a trava
     *  continua, porque o resultado ainda vem depois. */
    static void clearInstalling() { installing.set(false); }

    public static void install(final Context ctx, final File apk) {
        final Context app = ctx.getApplicationContext();
        long now = System.currentTimeMillis();
        long last = prefs(app).getLong(PREF_LAST_ATTEMPT, 0);
        if (installing.get() && now - last > STALE_MS) installing.set(false);
        if (now - last < MIN_INTERVAL_MS) {
            toast(app, "A instalação já foi tentada agora há pouco. "
                    + "Aguarde um minuto e toque de novo se precisar.");
            return;
        }
        if (!installing.compareAndSet(false, true)) {
            toast(app, "A instalação já está em andamento. Aguarde a confirmação do Android.");
            return;
        }
        prefs(app).edit().putLong(PREF_LAST_ATTEMPT, now).apply();
        new Thread(new Runnable() {
            @Override public void run() {
                PackageInstaller.Session session = null;
                try {
                    if (apk == null || !apk.exists() || apk.length() == 0)
                        throw new Exception("arquivo da atualização não encontrado");
                    if (apk.length() > MAX_APK_BYTES)
                        throw new Exception("arquivo da atualização grande demais ("
                                + apk.length() + " bytes)");
                    PackageInstaller pi = app.getPackageManager().getPackageInstaller();
                    // Limpa sessoes velhas nossas abandonadas.
                    abandonOwnSessions(app);
                    PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                            PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                    params.setAppPackageName(app.getPackageName());
                    params.setSize(apk.length());
                    int id = pi.createSession(params);
                    session = pi.openSession(id);
                    OutputStream out = session.openWrite("update.apk", 0, apk.length());
                    FileInputStream in = new FileInputStream(apk);
                    byte[] buf = new byte[65536]; int n;
                    long written = 0;
                    while ((n = in.read(buf)) > 0) {
                        written += n;
                        if (written > apk.length())
                            throw new Exception("arquivo cresceu durante a instalação");
                        out.write(buf, 0, n);
                    }
                    in.close();
                    session.fsync(out);
                    out.close();
                    Intent intent = new Intent(app, UpdateInstallReceiver.class);
                    intent.setAction(app.getPackageName() + ".UPDATE_INSTALL_RESULT");
                    int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                    if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
                    PendingIntent pending = PendingIntent.getBroadcast(app, id, intent, flags);
                    session.commit(pending.getIntentSender());
                    // Trava continua ate o receiver receber o resultado
                    // final; o horario da tentativa ja esta guardado.
                } catch (final Exception e) {
                    try { if (session != null) session.abandon(); } catch (Exception ignored) {}
                    abandonOwnSessions(app);
                    clearInstalling();
                    fail(app, "Não foi possível iniciar a instalação (" + e.getMessage()
                            + "). A atualização continua baixada: toque em Instalar atualização pra tentar de novo.");
                }
            }
        }, "update-install").start();
    }

    private static void toast(final Context app, final String msg) {
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                Toast.makeText(app, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    static void fail(Context ctx, String msg) {
        try {
            prefs(ctx).edit().putString("update_install_error", msg).apply();
        } catch (Exception ignored) {}
        toast(ctx.getApplicationContext(), msg);
    }
}

class UpdateInstallReceiver extends BroadcastReceiver {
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
        UpdateInstaller.fail(ctx, msg);
    }
}
