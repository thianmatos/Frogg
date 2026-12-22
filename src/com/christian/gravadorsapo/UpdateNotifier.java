package com.christian.gravadorsapo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Notificacao de resultado da atualizacao: "Atualizacao concluida"
// quando a nova versao termina de instalar, "Atualizacao mal
// sucedida" em falha/cancelamento. Nunca as duas: usam o mesmo id,
// uma substitui a outra.
//
// O processo pode morrer/ser trocado durante a instalacao, entao o
// desenho nao depende dele sobreviver:
// - antes de instalar, grava a versao alvo (commit sincrono);
// - MY_PACKAGE_REPLACED (receiver do manifesto, ja com o codigo
//   novo) avisa na hora, mesmo sem abrir o app e mesmo vindo de
//   versao antiga que nao gravava flag nenhuma;
// - na primeira abertura, mudanca de versao desde a ultima vista
//   cobre o caso do broadcast nao entregue (app forcado a parar);
// - cada versao so gera um aviso de conclusao (dedup gravado);
// - sem permissao de notificacao, nada quebra: o aviso de
//   conclusao fica pendente pra tentativa na abertura, e o de
//   falha simplesmente nao aparece (toast/tela ja avisaram).
final class UpdateNotifier {
    private UpdateNotifier() {}

    private static final String CANAL = "vexa_atualizacao";
    // Mesmo id pro sucesso e pra falha: nunca os dois na tela.
    private static final int NOTIF_ID = 31075;
    private static final int NOTIF_AVAIL_ID = 31073; // "vX disponivel"

    static final String PREF_TARGET = "update_install_target_version";
    private static final String PREF_DONE_PENDING = "update_done_pending_version";
    private static final String PREF_NOTIFIED = "update_done_notified_version";
    private static final String PREF_LAST_SEEN = "update_last_seen_version";

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("gravador_sapo", Context.MODE_PRIVATE);
    }

    static String versionFromApkName(String name) {
        if (name == null) return "";
        Matcher m = Pattern.compile("(?i)\\.v(\\d+\\.\\d+(?:\\.\\d+)?)\\.apk$")
                .matcher(name);
        if (m.find()) return m.group(1);
        m = Pattern.compile("(?i)v(\\d+\\.\\d+(?:\\.\\d+)?)").matcher(name);
        return m.find() ? m.group(1) : "";
    }

    /** Chamado logo antes de mandar instalar: flag sincrona, pra
     *  sobreviver ao processo morto pela troca do pacote. */
    static void markInstallStarting(Context ctx, String targetVersion) {
        try {
            SharedPreferences.Editor e = prefs(ctx).edit();
            if (targetVersion != null && !targetVersion.isEmpty())
                e.putString(PREF_TARGET, targetVersion);
            e.remove(PREF_DONE_PENDING);
            e.commit();
        } catch (Exception ignored) {}
    }

    /** Falha ou cancelamento: limpa a flag de conclusao (pra nunca
     *  mostrar "concluida" depois) e avisa uma vez. O APK baixado
     *  (update_pending_*) fica intacto pra tentar de novo. */
    static void onUpdateFailed(Context ctx, boolean cancelled) {
        try {
            prefs(ctx).edit().remove(PREF_TARGET)
                    .remove(PREF_DONE_PENDING).commit();
        } catch (Exception ignored) {}
        String texto = cancelled
                ? "A instalação foi cancelada. Toque para abrir o Vexa e tentar de novo quando quiser."
                : "Não foi possível concluir a atualização. Toque para abrir o Vexa e tentar de novo.";
        post(ctx, "Atualização mal sucedida", texto);
    }

    /** MY_PACKAGE_REPLACED ou STATUS_SUCCESS do instalador: a nova
     *  versao ja esta instalada. */
    static void onUpdateCompleted(Context ctx) {
        try {
            String cur = UpdateCheckReceiver.versao(ctx);
            SharedPreferences p = prefs(ctx);
            String target = p.getString(PREF_TARGET, "");
            if (!target.isEmpty()
                    && UpdateCheckReceiver.compareVersions(cur, target) < 0) {
                // Sucesso reportado mas o pacote ainda nao e o alvo
                // (processo antigo): nao marca nada, a conclusao de
                // verdade avisa pelo MY_PACKAGE_REPLACED/abertura.
                p.edit().putString(PREF_DONE_PENDING, target).commit();
                return;
            }
            if (cur.equals(p.getString(PREF_NOTIFIED, ""))) {
                p.edit().remove(PREF_TARGET).remove(PREF_DONE_PENDING)
                        .putString(PREF_LAST_SEEN, cur).commit();
                return;
            }
            boolean posted = post(ctx, "Atualização concluída",
                    "Vexa atualizado para a v" + cur + ". Toque para abrir.");
            SharedPreferences.Editor e = p.edit()
                    .remove(PREF_TARGET)
                    .putString(PREF_LAST_SEEN, cur);
            if (posted) {
                e.remove(PREF_DONE_PENDING).putString(PREF_NOTIFIED, cur);
            } else {
                // Sem permissao agora: tenta de novo na abertura.
                e.putString(PREF_DONE_PENDING, cur);
            }
            e.commit();
        } catch (Exception ignored) {}
    }

    /** Primeira abertura: cobre broadcast perdido e o aviso que
     *  ficou pendente por falta de permissao. Instalacao nova
     *  (sem boas-vindas vistas) nao gera aviso. */
    static void onLaunch(Context ctx) {
        try {
            String cur = UpdateCheckReceiver.versao(ctx);
            SharedPreferences p = prefs(ctx);
            String notified = p.getString(PREF_NOTIFIED, "");
            String pending = p.getString(PREF_DONE_PENDING, "");
            String target = p.getString(PREF_TARGET, "");
            String lastSeen = p.getString(PREF_LAST_SEEN, "");

            boolean deveAvisar = false;
            if (!cur.equals(notified)) {
                if (!pending.isEmpty()
                        && UpdateCheckReceiver.compareVersions(cur, pending) >= 0)
                    deveAvisar = true;
                else if (!target.isEmpty()
                        && UpdateCheckReceiver.compareVersions(cur, target) >= 0
                        && !cur.equals(lastSeen))
                    deveAvisar = true;
                else if (!lastSeen.isEmpty()
                        && UpdateCheckReceiver.compareVersions(cur, lastSeen) > 0)
                    deveAvisar = true;
                else if (lastSeen.isEmpty() && Prefs.welcomeSeen(ctx))
                    // Usuario antigo abrindo pela primeira vez uma
                    // versao com este aviso (a antiga nao gravava
                    // versao vista): chegou aqui por atualizacao.
                    deveAvisar = true;
            }

            SharedPreferences.Editor e = p.edit()
                    .putString(PREF_LAST_SEEN, cur)
                    .remove(PREF_DONE_PENDING);
            if (!target.isEmpty()
                    && UpdateCheckReceiver.compareVersions(cur, target) >= 0)
                e.remove(PREF_TARGET);
            if (deveAvisar) {
                // A pessoa ja esta no app: se nao der pra notificar
                // (sem permissao), nao fica pendente pra depois.
                if (post(ctx, "Atualização concluída",
                        "Vexa atualizado para a v" + cur + ". Toque para abrir."))
                    e.putString(PREF_NOTIFIED, cur);
            }
            e.commit();
        } catch (Exception ignored) {}
    }

    private static boolean post(Context ctx, String titulo, String texto) {
        try {
            if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(
                    "android.permission.POST_NOTIFICATIONS")
                    != PackageManager.PERMISSION_GRANTED)
                return false;
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null || !nm.areNotificationsEnabled()) return false;
            if (Build.VERSION.SDK_INT >= 26
                    && nm.getNotificationChannel(CANAL) == null) {
                nm.createNotificationChannel(new NotificationChannel(
                        CANAL, "Atualização Vexa",
                        NotificationManager.IMPORTANCE_DEFAULT));
            }
            Intent abrir = new Intent(ctx, MainActivity.class);
            abrir.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23)
                flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(ctx, 31074, abrir, flags);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(ctx, CANAL)
                    : new Notification.Builder(ctx);
            b.setSmallIcon(R.drawable.ic_launcher)
                    .setContentTitle(titulo)
                    .setContentText(texto)
                    .setStyle(new Notification.BigTextStyle().bigText(texto))
                    .setContentIntent(pi)
                    .setAutoCancel(true);
            nm.cancel(NOTIF_AVAIL_ID); // "disponivel" ja nao faz sentido
            nm.notify(NOTIF_ID, b.build());
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }
}
