package it.habix.confirm;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.media.AudioAttributes;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;

/**
 * Notifica di chiamata citofono: canale dedicato ad alta priorita',
 * categoria chiamata, vibrazione a pattern, suoneria di sistema e
 * full-screen intent verso DoorbellActivity (schermo spento/bloccato
 * si apre la schermata chiamata; sbloccato Android mostra heads-up).
 *
 * Android 14+: USE_FULL_SCREEN_INTENT non e' concesso di default
 * alle app che non sono telefono/sveglia. Se manca, il sistema
 * degrada a heads-up: canUseFullScreenIntent() lo dichiara e
 * DoorbellActivity offre il pulsante per concederlo nelle
 * impostazioni. Nessun aggiramento: e' una scelta dell'utente.
 */
final class DoorbellNotifications {

    static final String CHANNEL_ID = "habix_doorbell";
    // Esiti discreti (risposto da...): canale silenzioso separato,
    // niente suono ne' vibrazione aggiuntivi rispetto allo squillo.
    static final String INFO_CHANNEL_ID = "habix_doorbell_info";
    static final String EXTRA_SESSION_ID = "doorbell_session_id";
    static final String EXTRA_TITLE = "doorbell_title";
    static final String EXTRA_BODY = "doorbell_body";
    static final String EXTRA_HA_PATH = "doorbell_ha_path";
    static final String EXTRA_ANSWER_ON_OPEN = "doorbell_answer";
    static final String PREF_LAST_SESSION = "doorbell_last_session";

    private static final long[] VIBRATION =
            {0, 450, 200, 450, 200, 800, 400};

    private DoorbellNotifications() {
    }

    static int notificationId(String sessionId) {
        return 10000 + (sessionId == null
                ? 0 : (sessionId.hashCode() & 0x3FFF));
    }

    static void ensureChannel(Context ctx) {
        NotificationManager manager = manager(ctx);
        if (manager == null
                || manager.getNotificationChannel(CHANNEL_ID) != null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "Citofono",
                NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription(
                "Chiamate dal citofono: schermata intera, "
                        + "vibrazione e suoneria.");
        channel.enableVibration(true);
        channel.setVibrationPattern(VIBRATION);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        Uri ringtone = RingtoneManager.getDefaultUri(
                RingtoneManager.TYPE_RINGTONE);
        if (ringtone != null) {
            channel.setSound(ringtone, new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
        }
        manager.createNotificationChannel(channel);
    }

    /** True se Android lascera' partire la schermata intera. */
    static boolean canUseFullScreenIntent(Context ctx) {
        if (Build.VERSION.SDK_INT < 34) {
            return true;
        }
        NotificationManager manager = manager(ctx);
        return manager != null && manager.canUseFullScreenIntent();
    }

    static void showIncoming(Context ctx, String sessionId,
                             String title, String body,
                             String haPath) {
        show(ctx, sessionId, title, body, haPath, true);
    }

    /**
     * Aggiorna il testo della notifica in corso (es. esito apertura
     * cancelletto da azione notifica) senza ri-lanciare la
     * schermata intera.
     */
    static void updateText(Context ctx, String sessionId,
                           String title, String body, String haPath) {
        show(ctx, sessionId, title, body, haPath, false);
    }

    private static void show(Context ctx, String sessionId,
                             String title, String body,
                             String haPath, boolean fullScreen) {
        if (sessionId == null) {
            return;
        }
        ensureChannel(ctx);
        NotificationManager manager = manager(ctx);
        if (manager == null) {
            return;
        }
        HabixApi.prefs(ctx).edit()
                .putString(PREF_LAST_SESSION, sessionId).apply();

        String safeTitle = title == null || title.isEmpty()
                ? "Citofono" : title;
        String safeBody = body == null || body.isEmpty()
                ? "Qualcuno e' al cancelletto" : body;

        PendingIntent open = activityIntent(ctx, sessionId,
                safeTitle, safeBody, haPath, false,
                notificationId(sessionId));
        PendingIntent answer = activityIntent(ctx, sessionId,
                safeTitle, safeBody, haPath, true,
                notificationId(sessionId) + 50000);

        Notification.Builder builder =
                new Notification.Builder(ctx, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_bell)
                        .setContentTitle(safeTitle)
                        .setContentText(safeBody)
                        .setStyle(new Notification.BigTextStyle()
                                .bigText(safeBody))
                        .setCategory(Notification.CATEGORY_CALL)
                        .setVisibility(Notification.VISIBILITY_PUBLIC)
                        .setOngoing(true)
                        .setAutoCancel(false)
                        .setTimeoutAfter(600000)
                        .setContentIntent(open)
                        .addAction(new Notification.Action.Builder(
                                R.drawable.ic_phone, "Rispondi",
                                answer).build())
                        .addAction(new Notification.Action.Builder(
                                R.drawable.ic_gate, "Apri cancelletto",
                                actionIntent(ctx,
                                        DoorbellActionReceiver
                                                .ACTION_OPEN_GATE,
                                        sessionId, safeTitle,
                                        haPath)).build())
                        .addAction(new Notification.Action.Builder(
                                R.drawable.ic_phone_off, "Rifiuta",
                                actionIntent(ctx,
                                        DoorbellActionReceiver
                                                .ACTION_REJECT,
                                        sessionId, safeTitle,
                                        haPath)).build());
        if (fullScreen) {
            // Alta priorita' anche come attributo notifica: con
            // schermo spento/bloccato Android lancia l'activity.
            builder.setFullScreenIntent(open, true);
        }
        try {
            manager.notify(notificationId(sessionId),
                    builder.build());
        } catch (SecurityException ignored) {
            // Permesso notifiche negato: la chiamata resta
            // raggiungibile dal deep link, senza crash.
        }
    }

    /**
     * Chiamata persa: sostituisce la notifica di squillo con una
     * persistente (non ongoing, resta finche' l'utente la apre o
     * la scarta), con ora della suonata e azione Apri HA.
     */
    static void showMissed(Context ctx, String sessionId,
                           String title, String body,
                           String haPath, long createdAtMs,
                           Bitmap snapshot) {
        if (sessionId == null) return;
        ensureChannel(ctx);
        NotificationManager manager = manager(ctx);
        if (manager == null) return;
        String safeTitle = title == null || title.isEmpty()
                ? "Chiamata citofono persa" : title;
        String safeBody = body == null || body.isEmpty()
                ? "Qualcuno ha suonato al citofono" : body;
        Intent ha = new Intent(ctx, OpenHaActivity.class);
        ha.putExtra(OpenHaActivity.EXTRA_PATH,
                haPath == null || haPath.isEmpty()
                        ? "/dashboard-home-ui/citofono" : haPath);
        ha.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openHa = PendingIntent.getActivity(ctx,
                notificationId(sessionId) + 80000, ha,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder =
                new Notification.Builder(ctx, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_bell)
                        .setContentTitle(safeTitle)
                        .setContentText(safeBody)
                        .setCategory(Notification.CATEGORY_MISSED_CALL)
                        .setVisibility(Notification.VISIBILITY_PUBLIC)
                        .setOngoing(false)
                        .setAutoCancel(true)
                        .setContentIntent(openHa)
                        .addAction(new Notification.Action.Builder(
                                R.drawable.ic_home,
                                "Apri Home Assistant", openHa).build());
        if (createdAtMs > 0) {
            builder.setWhen(createdAtMs).setShowWhen(true);
        }
        if (snapshot != null) {
            builder.setLargeIcon(snapshot)
                    .setStyle(new Notification.BigPictureStyle()
                            .bigPicture(snapshot)
                            .bigLargeIcon((Bitmap) null)
                            .setSummaryText(safeBody));
        } else {
            builder.setStyle(new Notification.BigTextStyle()
                    .bigText(safeBody));
        }
        try {
            manager.notify(notificationId(sessionId), builder.build());
        } catch (SecurityException ignored) {
        }
    }

    static int answeredNotificationId(String sessionId) {
        // Id separato dallo squillo: un update successivo (rifiuto/
        // chiusura) cancella lo squillo ma non la traccia risposto.
        return notificationId(sessionId) + 20000;
    }

    static void ensureInfoChannel(Context ctx) {
        NotificationManager manager = manager(ctx);
        if (manager == null || manager.getNotificationChannel(
                INFO_CHANNEL_ID) != null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                INFO_CHANNEL_ID, "Citofono: esiti",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(
                "Tracce discrete delle chiamate citofono, "
                        + "senza suono ne' vibrazione.");
        channel.enableVibration(false);
        channel.setSound(null, null);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        manager.createNotificationChannel(channel);
    }

    /**
     * Qualcuno ha risposto: sostituisce lo squillo con traccia
     * persistente silenziosa (resta finche' aperta o scartata),
     * con ora della suonata, snapshot e azione Apri HA.
     */
    static void showAnswered(Context ctx, String sessionId,
                             String title, String body,
                             String haPath, long createdAtMs,
                             Bitmap snapshot) {
        if (sessionId == null) return;
        ensureInfoChannel(ctx);
        NotificationManager manager = manager(ctx);
        if (manager == null) return;
        // Lo squillo si chiude; resta solo la traccia discreta.
        manager.cancel(notificationId(sessionId));
        String safeTitle = title == null || title.isEmpty()
                ? "Citofono: risposto da casa" : title;
        String safeBody = body == null || body.isEmpty()
                ? "Qualcuno ha suonato al citofono" : body;
        Intent ha = new Intent(ctx, OpenHaActivity.class);
        ha.putExtra(OpenHaActivity.EXTRA_PATH,
                haPath == null || haPath.isEmpty()
                        ? "/dashboard-home-ui/citofono" : haPath);
        ha.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openHa = PendingIntent.getActivity(ctx,
                answeredNotificationId(sessionId) + 80000, ha,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder =
                new Notification.Builder(ctx, INFO_CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_bell)
                        .setContentTitle(safeTitle)
                        .setContentText(safeBody)
                        .setCategory(Notification.CATEGORY_STATUS)
                        .setVisibility(Notification.VISIBILITY_PUBLIC)
                        .setOngoing(false)
                        .setAutoCancel(true)
                        .setOnlyAlertOnce(true)
                        .setContentIntent(openHa)
                        .addAction(new Notification.Action.Builder(
                                R.drawable.ic_home,
                                "Apri Home Assistant", openHa).build());
        if (createdAtMs > 0) {
            builder.setWhen(createdAtMs).setShowWhen(true);
        }
        if (snapshot != null) {
            builder.setLargeIcon(snapshot)
                    .setStyle(new Notification.BigPictureStyle()
                            .bigPicture(snapshot)
                            .bigLargeIcon((Bitmap) null)
                            .setSummaryText(safeBody));
        } else {
            builder.setStyle(new Notification.BigTextStyle()
                    .bigText(safeBody));
        }
        try {
            manager.notify(answeredNotificationId(sessionId),
                    builder.build());
        } catch (SecurityException ignored) {
        }
    }

    static void cancelAnswered(Context ctx, String sessionId) {
        NotificationManager manager = manager(ctx);
        if (manager != null && sessionId != null) {
            manager.cancel(answeredNotificationId(sessionId));
        }
    }

    static void cancel(Context ctx, String sessionId) {
        NotificationManager manager = manager(ctx);
        if (manager == null) {
            return;
        }
        if (sessionId != null) {
            manager.cancel(notificationId(sessionId));
        }
        String last = HabixApi.prefs(ctx)
                .getString(PREF_LAST_SESSION, null);
        if (last != null && !last.equals(sessionId)) {
            manager.cancel(notificationId(last));
        }
    }

    private static PendingIntent activityIntent(
            Context ctx, String sessionId, String title,
            String body, String haPath, boolean answerOnOpen,
            int requestCode) {
        Intent intent = new Intent(ctx, DoorbellActivity.class);
        intent.putExtra(EXTRA_SESSION_ID, sessionId);
        intent.putExtra(EXTRA_TITLE, title);
        intent.putExtra(EXTRA_BODY, body);
        if (haPath != null) {
            intent.putExtra(EXTRA_HA_PATH, haPath);
        }
        intent.putExtra(EXTRA_ANSWER_ON_OPEN, answerOnOpen);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(ctx, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    private static PendingIntent actionIntent(
            Context ctx, String action, String sessionId,
            String title, String haPath) {
        Intent intent = new Intent(ctx, DoorbellActionReceiver.class);
        intent.setAction(action);
        intent.putExtra(EXTRA_SESSION_ID, sessionId);
        intent.putExtra(EXTRA_TITLE, title);
        if (haPath != null) {
            intent.putExtra(EXTRA_HA_PATH, haPath);
        }
        int requestCode = notificationId(sessionId)
                + (DoorbellActionReceiver.ACTION_OPEN_GATE.equals(action)
                ? 60000 : 70000);
        return PendingIntent.getBroadcast(ctx, requestCode, intent,
                PendingIntent.FLAG_UPDATE_CURRENT
                        | PendingIntent.FLAG_IMMUTABLE);
    }

    private static NotificationManager manager(Context ctx) {
        return (NotificationManager) ctx.getSystemService(
                Context.NOTIFICATION_SERVICE);
    }
}
