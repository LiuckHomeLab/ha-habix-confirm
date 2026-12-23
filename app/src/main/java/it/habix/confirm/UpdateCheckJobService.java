package it.habix.confirm;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Controllo aggiornamenti in background, circa una volta al giorno.
 *
 * JobScheduler di sistema (nessuna dipendenza): job periodico 24 ore
 * con finestra flessibile di 6 ore, solo con rete disponibile.
 * Non persistente: BootReceiver lo riprogramma al riavvio, evitando
 * blocchi permessi/autostart di alcuni produttori. Android può rimandarlo per risparmio
 * batteria (Doze/app standby): la cadenza reale è «circa giornaliera,
 * quando il sistema lo consente», non un orario esatto.
 *
 * Se app-version.json dichiara una versione più recente, notifica
 * locale una sola volta per versione («Habix Home aggiornamento
 * disponibile»); tocco apre l'app sulla schermata aggiornamenti.
 * Stessa versione mai rinotificata. Durante una conferma impronta
 * in corso il controllo viene rimandato di 15 minuti: mai disturbare
 * la challenge. Senza permesso notifiche il controllo avviene ma
 * non notifica (e non segna la versione come notificata).
 */
public class UpdateCheckJobService extends JobService {

    static final String EXTRA_OPEN_UPDATE = "open_update";
    static final String PREF_NOTIFIED_VERSION =
            "update_notified_version_code";
    static final String PREF_CHALLENGE_ACTIVE_AT =
            "challenge_active_at";

    private static final int JOB_ID = 4101;
    private static final int JOB_ID_RETRY = 4102;
    private static final long PERIOD_MS = 24L * 60 * 60 * 1000;
    private static final long FLEX_MS = 6L * 60 * 60 * 1000;
    private static final String CHANNEL_ID = "habix_updates";
    private static final String UPDATE_INFO_URL =
            "https://raw.githubusercontent.com/LiuckHomeLab/"
                    + "ha-habix-confirm/main/app-version.json";

    /** Programma (o riprogramma) il controllo giornaliero. */
    static void schedule(Context ctx) {
        try {
            JobScheduler scheduler = (JobScheduler) ctx.getSystemService(
                    Context.JOB_SCHEDULER_SERVICE);
            if (scheduler == null) {
                return;
            }
            JobInfo job = new JobInfo.Builder(JOB_ID,
                    new ComponentName(ctx, UpdateCheckJobService.class))
                    .setPeriodic(PERIOD_MS, FLEX_MS)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(false)
                    .build();
            scheduler.schedule(job);
        } catch (Exception ignored) {
            // Alcuni telefoni (MIUI/HyperOS) bloccano avvio in
            // background/autostart: il controllo giornaliero è
            // opzionale e non deve mai far crashare l'app.
        }
    }

    private static void scheduleRetry(Context ctx) {
        try {
            JobScheduler scheduler = (JobScheduler) ctx.getSystemService(
                    Context.JOB_SCHEDULER_SERVICE);
            if (scheduler == null) {
                return;
            }
            JobInfo job = new JobInfo.Builder(JOB_ID_RETRY,
                    new ComponentName(ctx, UpdateCheckJobService.class))
                    .setMinimumLatency(15L * 60 * 1000)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(false)
                    .build();
            scheduler.schedule(job);
        } catch (Exception ignored) {
            // Come schedule(): mai crashare per un controllo opzionale.
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        Context app = getApplicationContext();
        SharedPreferences prefs = HabixApi.prefs(app);
        long challengeAt = prefs.getLong(PREF_CHALLENGE_ACTIVE_AT, 0);
        if (System.currentTimeMillis() - challengeAt < 2 * 60 * 1000) {
            // Conferma impronta in corso: rimanda, non disturbare.
            scheduleRetry(app);
            return false;
        }
        new Thread(() -> {
            try {
                checkOnce(app);
            } catch (Exception ignored) {
                // Rete assente/errore: riprova al prossimo giro
                // giornaliero, senza disturbare l'utente.
            }
            jobFinished(params, false);
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }

    private void checkOnce(Context ctx) throws Exception {
        HttpURLConnection conn = (HttpURLConnection)
                new URL(UPDATE_INFO_URL).openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(15000);
        if (conn.getResponseCode() != 200) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream(),
                        StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
        }
        JSONObject info = new JSONObject(sb.toString());
        long remoteCode = info.optLong("version_code", 0);
        String remoteName = info.optString("version_name", "");
        long installedCode = ctx.getPackageManager()
                .getPackageInfo(ctx.getPackageName(), 0)
                .getLongVersionCode();
        if (remoteCode <= installedCode) {
            return;
        }
        SharedPreferences prefs = HabixApi.prefs(ctx);
        if (prefs.getLong(PREF_NOTIFIED_VERSION, 0) >= remoteCode) {
            return; // stessa versione: mai rinotificare
        }
        if (!canNotify(ctx)) {
            return; // senza permesso non segnare come notificata
        }
        notifyUpdate(ctx, remoteName);
        prefs.edit().putLong(PREF_NOTIFIED_VERSION, remoteCode)
                .apply();
    }

    private boolean canNotify(Context ctx) {
        NotificationManager manager = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null || !manager.areNotificationsEnabled()) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            return ctx.checkSelfPermission(
                    Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void notifyUpdate(Context ctx, String versionName) {
        NotificationManager manager = (NotificationManager)
                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Aggiornamenti Habix Home",
                    NotificationManager.IMPORTANCE_DEFAULT);
            channel.setDescription(
                    "Avviso quando è disponibile una nuova versione "
                            + "di Habix Home (controllo circa "
                            + "giornaliero).");
            manager.createNotificationChannel(channel);
        }
        Intent intent = new Intent(ctx, MainActivity.class);
        intent.putExtra(EXTRA_OPEN_UPDATE, true);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pending = PendingIntent.getActivity(ctx, 4103,
                intent, PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        String text = versionName.isEmpty()
                ? "Tocca per aggiornare Habix Home."
                : "Versione " + versionName
                        + " disponibile. Tocca per aggiornare.";
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(ctx, CHANNEL_ID)
                : new Notification.Builder(ctx);
        Notification notification = builder
                .setSmallIcon(R.drawable.ic_home)
                .setContentTitle(
                        "Habix Home aggiornamento disponibile")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle()
                        .bigText(text))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build();
        try {
            manager.notify(4104, notification);
        } catch (Exception ignored) {
            // Permesso revocato tra controllo e invio, o blocco
            // notifiche del produttore: niente crash.
        }
    }
}
