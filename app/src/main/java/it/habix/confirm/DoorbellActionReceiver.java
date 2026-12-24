package it.habix.confirm;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.widget.Toast;

import org.json.JSONObject;

/**
 * Azioni rapide dalla notifica citofono, senza aprire la schermata:
 * "Apri cancelletto" e "Rifiuta". L'esito apertura torna nella
 * notifica stessa (Invio… / Aperto ✓ / Non confermata, riprova):
 * "aperto" si dichiara solo con conferma del backend, come in
 * DoorbellActivity. Receiver non esportato: lo raggiungono solo i
 * PendingIntent della nostra notifica.
 */
public class DoorbellActionReceiver extends BroadcastReceiver {

    static final String ACTION_OPEN_GATE =
            "it.habix.confirm.DOORBELL_OPEN_GATE";
    static final String ACTION_REJECT =
            "it.habix.confirm.DOORBELL_REJECT";

    @Override
    public void onReceive(Context context, Intent intent) {
        final Context ctx = context.getApplicationContext();
        final String action = intent.getAction();
        final String sessionId = intent.getStringExtra(
                DoorbellNotifications.EXTRA_SESSION_ID);
        final String title = intent.getStringExtra(
                DoorbellNotifications.EXTRA_TITLE);
        final String haPath = intent.getStringExtra(
                DoorbellNotifications.EXTRA_HA_PATH);
        if (sessionId == null
                || !DoorbellContract.isValidSessionId(sessionId)) {
            return;
        }
        final PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                if (ACTION_OPEN_GATE.equals(action)) {
                    openGate(ctx, sessionId, title, haPath);
                } else if (ACTION_REJECT.equals(action)) {
                    reject(ctx, sessionId);
                }
            } finally {
                pending.finish();
            }
        }).start();
    }

    private void openGate(Context ctx, String sessionId,
                          String title, String haPath) {
        DoorbellNotifications.updateText(ctx, sessionId, title,
                "Apertura cancelletto: invio…", haPath);
        String outcome;
        String detail = "";
        try {
            JSONObject res = HabixApi.doorbellOpen(ctx, sessionId);
            JSONObject session = res.optJSONObject("session");
            outcome = DoorbellContract.openOutcome(
                    res.optBoolean("ok", false),
                    session == null ? ""
                            : session.optString("lock_feedback",
                            ""));
            detail = res.optBoolean("already_opened", false)
                    ? "gia' aperto in questa chiamata" : "";
        } catch (Exception e) {
            outcome = DoorbellContract.OPEN_FAILED;
            detail = e.getMessage() == null ? "" : e.getMessage();
        }
        String body;
        if (DoorbellContract.OPEN_CONFIRMED.equals(outcome)) {
            body = "Cancelletto aperto ✓";
        } else if (DoorbellContract.OPEN_UNCONFIRMED.equals(outcome)) {
            body = "Comando inviato, apertura non confermata";
        } else {
            body = "Apertura non riuscita, riprova"
                    + (detail.isEmpty() ? "" : " (" + detail + ")");
        }
        DoorbellNotifications.updateText(ctx, sessionId, title,
                body, haPath);
        toast(ctx, body);
    }

    private void reject(Context ctx, String sessionId) {
        String message = "Chiamata rifiutata";
        try {
            HabixApi.doorbellReject(ctx, sessionId);
        } catch (Exception e) {
            // La notifica si chiude comunque: restare appesi a una
            // chiamata che l'utente ha rifiutato e' peggio.
            message = "Rifiuto non inviato a Home Assistant";
        }
        DoorbellNotifications.cancel(ctx, sessionId);
        toast(ctx, message);
    }

    private void toast(Context ctx, String message) {
        new android.os.Handler(android.os.Looper.getMainLooper())
                .post(() -> Toast.makeText(ctx, message,
                        Toast.LENGTH_SHORT).show());
    }
}
