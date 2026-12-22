package com.christian.gravadorsapo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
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

    // Canal NOVO e versionado, so pro resultado (concluida/mal
    // sucedida): o canal antigo "vexa_atualizacao" nasceu
    // IMPORTANCE_DEFAULT (so cortina, sem flutuar) e importancia
    // de canal ja criado e imutavel pelo app -- recriar com o
    // mesmo id nao sobe. O antigo continua existindo pro aviso
    // discreto "vX disponivel" (UpdateCheckReceiver), que nao
    // deve flutuar. Este nasce IMPORTANCE_HIGH = heads-up
    // flutuando na tela + som/vibracao, respeitando o que a
    // pessoa mudar depois nas configuracoes (nunca recriamos
    // por cima da escolha dela) e o Nao Perturbe.
    private static final String CANAL = "vexa_atualizacao_resultado_v2";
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
        post(ctx, "Atualização mal sucedida", texto, Notification.CATEGORY_ERROR);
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
                    "Vexa atualizado para a v" + cur + ". Toque para abrir.",
                    Notification.CATEGORY_STATUS);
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
                        "Vexa atualizado para a v" + cur + ". Toque para abrir.",
                        Notification.CATEGORY_STATUS))
                    e.putString(PREF_NOTIFIED, cur);
            }
            e.commit();
        } catch (Exception ignored) {}
    }

    private static boolean post(Context ctx, String titulo, String texto,
            String categoria) {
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
                NotificationChannel canal = new NotificationChannel(
                        CANAL, "Resultado da atualização",
                        NotificationManager.IMPORTANCE_HIGH);
                canal.setDescription("Aviso flutuante de "
                        + "\"Atualização concluída\" ou "
                        + "\"Atualização mal sucedida\".");
                // Som + vibracao padrao: em varios aparelhos
                // (incl. Samsung) e o que garante o heads-up
                // flutuar, nao so ficar na cortina.
                Uri som = RingtoneManager.getDefaultUri(
                        RingtoneManager.TYPE_NOTIFICATION);
                if (som != null) // sem som padrao, nao silencia o canal
                    canal.setSound(som, new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                            .setContentType(
                                    AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build());
                canal.enableVibration(true);
                canal.setShowBadge(true);
                canal.setLockscreenVisibility(
                        Notification.VISIBILITY_PUBLIC);
                nm.createNotificationChannel(canal);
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
                    .setAutoCancel(true)
                    // Heads-up de verdade, sem fullScreenIntent
                    // (que e pra chamada/alarme e o Android
                    // restringe): prioridade alta + categoria
                    // certa + alerta sempre (nunca silencioso).
                    .setPriority(Notification.PRIORITY_HIGH)
                    .setCategory(categoria)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setDefaults(Notification.DEFAULT_SOUND
                            | Notification.DEFAULT_VIBRATE
                            | Notification.DEFAULT_LIGHTS)
                    .setOnlyAlertOnce(false)
                    .setWhen(System.currentTimeMillis())
                    .setShowWhen(true);
            nm.cancel(NOTIF_AVAIL_ID); // "disponivel" ja nao faz sentido
            // Cancela um resultado anterior ainda na cortina pra
            // este entrar como notificacao nova e flutuar de
            // novo, em vez de so atualizar a antiga em silencio.
            nm.cancel(NOTIF_ID);
            nm.notify(NOTIF_ID, b.build());
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }
}
