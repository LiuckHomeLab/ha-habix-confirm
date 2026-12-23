package it.habix.confirm;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.view.View;
import android.widget.Toast;

import org.json.JSONObject;

/**
 * Apertura da Home Assistant (deep link pannello o notifica):
 * activity trasparente sopra la pagina HA, che resta visibile
 * dietro. Nessuna interfaccia Habix Home: arriva solo il
 * prompt identità, poi chiusura totale e ritorno a HA, sia a
 * conferma sia ad annullamento/rifiuto.
 *
 * L'apertura a mano dall'icona usa MainActivity con UI normale
 * (abbinamento, aggiornamenti, prova conferma).
 */
public class ConfirmActivity extends MainActivity {

    private boolean flowErrorHandled;

    @Override
    protected boolean isTransparentConfirm() {
        return true;
    }

    @Override
    protected void buildUi() {
        // Nessuna UI: finestra trasparente, HA visibile dietro.
        // La view vuota a tutto schermo blocca i tocchi sulla
        // pagina sotto finché il prompt non si conclude.
        getWindow().setBackgroundDrawable(
                new ColorDrawable(Color.TRANSPARENT));
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        View empty = new View(this);
        empty.setBackgroundColor(Color.TRANSPARENT);
        setContentView(empty);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Segna challenge in corso: il controllo aggiornamenti in
        // background si rimanda, mai disturbare l'impronta.
        getSharedPreferences("habix_confirm", MODE_PRIVATE).edit()
                .putLong(UpdateCheckJobService.PREF_CHALLENGE_ACTIVE_AT,
                        System.currentTimeMillis())
                .apply();
        super.onCreate(savedInstanceState);
        if (!isPaired()) {
            // Senza abbinamento il prompt non può partire: apri la
            // UI normale per abbinare il telefono.
            startActivity(new Intent(this, MainActivity.class));
            finish();
        }
    }

    /**
     * Errore (rete, metodo non disponibile, chiave non valida): avviso
     * breve sopra HA, rifiuto in HA se c'è una richiesta da
     * chiudere, poi chiusura totale. Niente UI da gestire.
     */
    @Override
    protected void onDestroy() {
        getSharedPreferences("habix_confirm", MODE_PRIVATE).edit()
                .remove(UpdateCheckJobService.PREF_CHALLENGE_ACTIVE_AT)
                .apply();
        super.onDestroy();
    }

    @Override
    protected void handleFlowError(String message,
                                   JSONObject challengeToReject) {
        synchronized (this) {
            if (flowErrorHandled) {
                return;
            }
            flowErrorHandled = true;
        }
        runOnUiThread(() -> Toast.makeText(getApplicationContext(),
                message, Toast.LENGTH_LONG).show());
        if (challengeToReject != null) {
            rejectAndClose(challengeToReject, message);
        } else {
            closeAndReturn(message);
        }
    }

    /** Indietro prima/durante l'attesa = annullamento: rifiuta in
     *  HA (se la richiesta è nota) e chiudi, tornando a HA. */
    @Override
    public void onBackPressed() {
        if (promptShowing) {
            // Il prompt identità gestisce da solo l'annullamento:
            // non chiudere l'activity sotto il prompt.
            return;
        }
        JSONObject ch = currentChallenge;
        if (ch == null && wantedChallengeId != null) {
            try {
                ch = new JSONObject().put("challenge_id",
                        wantedChallengeId);
            } catch (Exception ignored) {
            }
        }
        if (ch != null) {
            rejectAndClose(ch, "Conferma annullata.");
        } else {
            closeAndReturn("Conferma annullata.");
        }
    }
}
