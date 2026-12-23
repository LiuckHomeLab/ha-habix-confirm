package it.habix.confirm;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Esecuzione shortcut dal widget: card trasparente sopra la home con
 * passi e stato live (poll ogni secondo). Se serve la conferma identità si apre
 * il prompt esistente di Habix Home Suite (deep link challenge) e poi si
 * torna qui: annullando la conferma il server segna denied e nessun
 * passo parte. Successo: chiusura automatica breve; errore: resta
 * aperta con esito chiaro e pulsante Chiudi.
 */
public class ShortcutRunActivity extends Activity {

    static final String EXTRA_SHORTCUT_ID = "shortcut_id";
    static final String EXTRA_SHORTCUT_NAME = "shortcut_name";
    static final String EXTRA_FINGERPRINT = "requires_fingerprint";

    private static final long POLL_MS = 1000;
    private static final long MAX_POLL_MS = 180000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private String shortcutId;
    private String shortcutName;
    private String runId;
    private String fingerprintChallengeId;
    private boolean fingerprintLaunched;
    private boolean finished;
    private long startedAt;
    private int pollFailures;

    private TextView stateView;
    private LinearLayout stepsBox;
    private Button closeButton;

    private final Runnable pollRunnable = this::poll;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setBackgroundDrawable(
                new ColorDrawable(Color.TRANSPARENT));
        Intent intent = getIntent();
        shortcutId = intent.getStringExtra(EXTRA_SHORTCUT_ID);
        shortcutName = intent.getStringExtra(EXTRA_SHORTCUT_NAME);
        if (shortcutName == null || shortcutName.isEmpty()) {
            shortcutName = "Shortcut";
        }
        buildUi(intent.getBooleanExtra(EXTRA_FINGERPRINT, false));
        if (shortcutId == null || shortcutId.isEmpty()) {
            showFinal("Shortcut non configurato: tocca il widget "
                    + "per scegliere quale eseguire.", false);
            return;
        }
        if (!HabixApi.isPaired(this)) {
            showFinal("Telefono non abbinato: apri Habix Home Suite "
                    + "e abbinalo a Home Assistant.", false);
            return;
        }
        startedAt = System.currentTimeMillis();
        startRun();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(pollRunnable);
        super.onDestroy();
    }

    private int dp(int value) {
        return Ui.dp(this, value);
    }

    private void buildUi(boolean fingerprintHint) {
        LinearLayout veil = new LinearLayout(this);
        veil.setOrientation(LinearLayout.VERTICAL);
        veil.setGravity(Gravity.CENTER);
        veil.setBackgroundColor(Color.parseColor("#8C000000"));
        veil.setPadding(dp(16), dp(24), dp(16), dp(24));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(Ui.rounded(this, Ui.CARD, 22, Ui.BORDER));
        card.setPadding(dp(20), dp(18), dp(20), dp(18));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        JSONObject shortcut = Widgets.findShortcut(this, shortcutId);
        ImageView icon = new ImageView(this);
        icon.setImageResource(shortcut == null
                ? R.drawable.ic_shortcut
                : Ui.shortcutIcon(shortcut.optString("icon", "")));
        icon.setLayoutParams(new LinearLayout.LayoutParams(dp(30), dp(30)));
        header.addView(icon);
        TextView title = Ui.text(this, shortcutName, 20, Ui.TEXT, true);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleLp.setMargins(dp(12), 0, 0, 0);
        title.setLayoutParams(titleLp);
        header.addView(title);
        if (fingerprintHint) {
            ImageView badge = new ImageView(this);
            badge.setImageResource(R.drawable.ic_fingerprint);
            badge.setBackground(Ui.rounded(this, Ui.TILE, 999, Ui.BORDER));
            badge.setPadding(dp(4), dp(4), dp(4), dp(4));
            badge.setLayoutParams(
                    new LinearLayout.LayoutParams(dp(28), dp(28)));
            header.addView(badge);
        }
        card.addView(header);

        stateView = Ui.text(this, "Avvio…", 15, Ui.MUTED, false);
        LinearLayout.LayoutParams stateLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        stateLp.setMargins(0, dp(12), 0, 0);
        stateView.setLayoutParams(stateLp);
        card.addView(stateView);

        stepsBox = new LinearLayout(this);
        stepsBox.setOrientation(LinearLayout.VERTICAL);
        ScrollView stepsScroll = new ScrollView(this);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        scrollLp.setMargins(0, dp(8), 0, 0);
        stepsScroll.setLayoutParams(scrollLp);
        stepsScroll.addView(stepsBox);
        card.addView(stepsScroll);

        closeButton = Ui.ghostButton(this, "Chiudi", Ui.TEXT);
        closeButton.setOnClickListener(v -> finish());
        card.addView(closeButton);

        veil.addView(card);
        setContentView(veil);
    }

    // ------------------------------------------------------------ esecuzione

    private void startRun() {
        setState("Avvio in Home Assistant…", Ui.MUTED);
        new Thread(() -> {
            try {
                JSONObject res = HabixApi.runShortcut(this, shortcutId);
                runId = res.optString("run_id", "");
                boolean needsFingerprint =
                        res.optBoolean("requires_fingerprint", false)
                                || "awaiting_fingerprint".equals(
                                res.optString("state", ""));
                String challengeId = res.optString("challenge_id", "");
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) {
                        return;
                    }
                    if (needsFingerprint && !challengeId.isEmpty()) {
                        launchFingerprint(challengeId);
                    }
                    schedulePoll(needsFingerprint ? 600 : 300);
                });
            } catch (Exception e) {
                main.post(() -> showFinal(
                        "Non avviato: " + e.getMessage(), false));
            }
        }).start();
    }

    /** Prompt identità esistente: ConfirmActivity trasparente sopra
     *  questa card; a conferma/annullamento si chiude e il poll qui
     *  sotto vede running oppure denied. */
    private void launchFingerprint(String challengeId) {
        if (fingerprintLaunched
                && challengeId.equals(fingerprintChallengeId)) {
            return;
        }
        fingerprintLaunched = true;
        fingerprintChallengeId = challengeId;
        setState("Conferma la tua identità per partire. "
                + "Se annulli, non parte niente.", Ui.MUTED);
        Intent intent = new Intent(Intent.ACTION_VIEW,
                Uri.parse("habixconfirm://challenge/"
                        + HabixApi.encode(challengeId)));
        intent.setPackage(getPackageName());
        try {
            startActivity(intent);
        } catch (Exception e) {
            showFinal("Prompt identità non avviato: " + e.getMessage(),
                    false);
        }
    }

    private void schedulePoll(long delayMs) {
        main.removeCallbacks(pollRunnable);
        main.postDelayed(pollRunnable, delayMs);
    }

    private void poll() {
        if (finished || isFinishing() || isDestroyed()) {
            return;
        }
        if (runId == null || runId.isEmpty()) {
            schedulePoll(POLL_MS);
            return;
        }
        if (System.currentTimeMillis() - startedAt > MAX_POLL_MS) {
            showFinal("Ancora in corso in Home Assistant: chiudi pure, "
                    + "l'esecuzione continua in casa.", false);
            return;
        }
        new Thread(() -> {
            try {
                JSONObject res = HabixApi.runStatus(this, runId);
                pollFailures = 0;
                main.post(() -> applyRun(res));
            } catch (HabixApi.ApiException e) {
                if (e.code == 404) {
                    main.post(() -> showFinal(
                            "Esecuzione non trovata in Home Assistant.",
                            false));
                    return;
                }
                onPollFailure(e);
            } catch (Exception e) {
                onPollFailure(e);
            }
        }).start();
    }

    private void onPollFailure(Exception e) {
        pollFailures++;
        main.post(() -> {
            if (finished || isFinishing()) {
                return;
            }
            // Rete ballerina: l'esecuzione continua in casa, riprova.
            if (pollFailures >= 5) {
                setState("Connessione instabile (" + e.getMessage()
                        + "). L'esecuzione continua in Home Assistant; "
                        + "riprovo…", Ui.WARN);
            }
            schedulePoll(POLL_MS);
        });
    }

    private void applyRun(JSONObject run) {
        if (finished || isFinishing() || isDestroyed()) {
            return;
        }
        String state = run.optString("state", "");
        String message = run.optString("message", "");
        String name = run.optString("name", "");
        showSteps(run.optJSONArray("steps"));

        if ("awaiting_fingerprint".equals(state)) {
            String challengeId = run.optString("challenge_id", "");
            if (!challengeId.isEmpty() && !fingerprintLaunched) {
                launchFingerprint(challengeId);
            } else {
                setState("In attesa della conferma identità… "
                        + "Se annulli, non parte niente.", Ui.MUTED);
            }
            schedulePoll(POLL_MS);
            return;
        }
        if ("running".equals(state)) {
            setState(message.isEmpty() ? "In esecuzione…" : message,
                    Ui.MUTED);
            schedulePoll(POLL_MS);
            return;
        }
        // Stati finali.
        finished = true;
        Widgets.refreshAll(this);
        String label = name.isEmpty() ? shortcutName : name;
        if ("completed".equals(state)) {
            showFinal(message.isEmpty()
                    ? label + ": fatto ✓" : message, true);
        } else if ("completed_with_errors".equals(state)) {
            showFinal(message.isEmpty()
                    ? label + ": completato con errori. "
                    + "Controlla i passi qui sopra." : message, false);
        } else if ("denied".equals(state)) {
            showFinal(message.isEmpty()
                    ? "Conferma annullata: nessuno passo eseguito."
                    : message, false);
        } else if ("expired".equals(state)) {
            showFinal(message.isEmpty()
                    ? "Richiesta scaduta: nessuno passo eseguito. "
                    + "Tocca di nuovo il widget per riprovare."
                    : message, false);
        } else {
            showFinal(message.isEmpty()
                    ? label + ": non riuscito. "
                    + "Controlla i passi qui sopra." : message, false);
        }
    }

    private void showSteps(JSONArray steps) {
        stepsBox.removeAllViews();
        if (steps == null) {
            return;
        }
        for (int i = 0; i < steps.length(); i++) {
            JSONObject step = steps.optJSONObject(i);
            if (step == null) {
                continue;
            }
            String state = step.optString("state", "pending");
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(Ui.rounded(this, Ui.TILE, 12, Ui.BORDER));
            row.setPadding(dp(14), dp(10), dp(14), dp(10));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, dp(6), 0, 0);
            row.setLayoutParams(lp);

            View dot = new View(this);
            dot.setBackground(Ui.rounded(this, stepColor(state), 999, 0));
            LinearLayout.LayoutParams dotLp =
                    new LinearLayout.LayoutParams(dp(10), dp(10));
            dot.setLayoutParams(dotLp);
            row.addView(dot);

            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams textsLp =
                    new LinearLayout.LayoutParams(0,
                            LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            textsLp.setMargins(dp(10), 0, 0, 0);
            texts.setLayoutParams(textsLp);
            texts.addView(Ui.text(this,
                    step.optString("label", "Passo"), 15, Ui.TEXT,
                    "running".equals(state)));
            String stepMessage = step.optString("message", "");
            if (!stepMessage.isEmpty()) {
                texts.addView(Ui.text(this, stepMessage, 13,
                        "failed".equals(state) ? Ui.RED : Ui.MUTED,
                        false));
            }
            row.addView(texts);
            row.addView(Ui.text(this, stepLabel(state), 12,
                    stepColor(state), true));
            stepsBox.addView(row);
        }
    }

    private int stepColor(String state) {
        switch (state) {
            case "done":
                return Ui.GREEN;
            case "running":
                return Ui.INFO;
            case "failed":
                return Ui.RED;
            case "skipped":
                return Ui.WARN;
            default:
                return Ui.FAINT;
        }
    }

    private String stepLabel(String state) {
        switch (state) {
            case "done":
                return "Fatto";
            case "running":
                return "In corso";
            case "failed":
                return "Fallito";
            case "skipped":
                return "Saltato";
            default:
                return "In attesa";
        }
    }

    private void setState(String message, int color) {
        stateView.setText(message);
        stateView.setTextColor(color);
    }

    /** Esito finale: successo = chiusura automatica breve;
     *  errore/annullamento = resta con pulsante Chiudi. */
    private void showFinal(String message, boolean success) {
        finished = true;
        main.removeCallbacks(pollRunnable);
        setState(message, success ? Ui.GREEN : Ui.WARN);
        closeButton.setText("Chiudi");
        if (success) {
            main.postDelayed(() -> {
                if (!isFinishing() && !isDestroyed()) {
                    finish();
                }
            }, 1800);
        }
    }
}
