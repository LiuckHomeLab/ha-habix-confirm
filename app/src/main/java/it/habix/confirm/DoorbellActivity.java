package it.habix.confirm;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;


/**
 * Schermata chiamata Habix Citofono (render approvato): full-screen
 * sopra blocco schermo, snapshot subito e live WebRTC appena
 * pronto, indicatori Snapshot/Video/Audio sempre visibili,
 * Rispondi/Rifiuta/Muto e "Apri cancelletto" SEMPRE visibile con
 * esito Invio… / Aperto ✓ / Non confermata, riprova.
 * Fallback sempre raggiungibile: Riprova live / Apri HA.
 *
 * Live e audio visitatore: WebView con client WebRTC inline
 * (niente dipendenze native). Il token di abbinamento resta nel
 * codice nativo: la pagina chiede le chiamate API al bridge, che
 * accetta solo percorsi /api/habix_confirm/phone/doorbell/*.
 * Rispondi abilita il microfono (permesso RECORD_AUDIO) e
 * ri-negozia con talkback; Muto accende/spegne la traccia.
 * Se il live non parte resta lo snapshot, aggiornato a intervalli.
 */
public class DoorbellActivity extends Activity {

    private static final String TAG = "HabixDoorbell";
    private static final int REQ_MIC = 4201;
    private static final int REQ_NOTIFICATIONS = 4202;
    private static final long SESSION_POLL_MS = 5000;
    private static final long SNAPSHOT_REFRESH_MS = 8000;

    private final Handler main = new Handler(Looper.getMainLooper());

    private String sessionId;
    private String haPath = "/dashboard-home-ui";
    private String gateLabel = "cancelletto";
    private long expiresAtMs;
    private boolean answered;
    private String answeredByName;
    private String answeredFrom;
    private boolean micActive;
    private boolean muted;
    private boolean liveConnected;
    private boolean gateBusy;
    private boolean openedByMe;
    private boolean seenSession;
    private boolean finishedCall;
    private boolean snapshotShown;
    private boolean liveWanted = true;
    private int previousAudioMode = AudioManager.MODE_NORMAL;

    private TextView titleView;
    private TextView subtitleView;
    private TextView statusView;
    private TextView diagnosticView;
    private String liveDiagnostic = "Video: avvio";
    private int liveGeneration;
    private TextView chipSnapshot;
    private TextView chipVideo;
    private TextView chipAudio;
    private Button gateButton;
    private Button answerButton;
    private Button muteButton;
    private Button rejectButton;
    private Button notificationsButton;
    private Button fullScreenButton;
    private ImageView snapshotView;
    private TextView placeholderView;
    private WebView webView;

    private final Runnable sessionPoll = new Runnable() {
        @Override
        public void run() {
            if (finishedCall || isFinishing()) {
                return;
            }
            checkExpiry();
            loadSession(true);
            main.postDelayed(this, SESSION_POLL_MS);
        }
    };

    private final Runnable snapshotRefresh = new Runnable() {
        @Override
        public void run() {
            if (finishedCall || isFinishing()) {
                return;
            }
            if (!liveConnected) {
                loadSnapshot();
            }
            main.postDelayed(this, SNAPSHOT_REFRESH_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Chiamata in arrivo: sopra blocco schermo, schermo acceso.
        setShowWhenLocked(true);
        setTurnScreenOn(true);
        getWindow().addFlags(
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        readIntent(getIntent());
        buildUi();
        DoorbellNotifications.cancel(this, sessionId);
        refreshPermissionButtons();
        if (!DoorbellContract.isValidSessionId(sessionId)) {
            setStatus("Chiamata senza sessione valida: apri "
                    + "Home Assistant per vedere il citofono.",
                    Ui.WARN);
            setChip(chipSnapshot, "Snapshot", Ui.FAINT);
            setChip(chipVideo, "Video", Ui.FAINT);
            setChip(chipAudio, "Audio", Ui.FAINT);
            return;
        }
        startCall(false);
        if (getIntent().getBooleanExtra(
                DoorbellNotifications.EXTRA_ANSWER_ON_OPEN, false)) {
            // Azione "Rispondi" dalla notifica: consenso gia' dato
            // col tocco, il microfono parte appena possibile.
            main.postDelayed(this::answerCall, 600);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String previous = sessionId;
        readIntent(intent);
        if (sessionId != null && !sessionId.equals(previous)
                && DoorbellContract.isValidSessionId(sessionId)) {
            // Nuova chiamata mentre la schermata era aperta.
            answered = false;
            answeredByName = null;
            answeredFrom = null;
            openedByMe = false;
            seenSession = false;
            micActive = false;
            muted = false;
            liveConnected = false;
            finishedCall = false;
            snapshotShown = false;
            answerButton.setText("Rispondi");
            answerButton.setEnabled(true);
            rejectButton.setText("Rifiuta");
            updateMuteButton();
            DoorbellNotifications.cancel(this, sessionId);
            startCall(false);
        }
    }

    private void readIntent(Intent intent) {
        sessionId = intent.getStringExtra(
                DoorbellNotifications.EXTRA_SESSION_ID);
        if (sessionId == null && intent.getData() != null) {
            sessionId = DoorbellContract.sessionIdFromDeepLink(
                    intent.getData().toString());
        }
        String path = intent.getStringExtra(
                DoorbellNotifications.EXTRA_HA_PATH);
        if (path != null && path.startsWith("/")) {
            haPath = path;
        }
        String title = intent.getStringExtra(
                DoorbellNotifications.EXTRA_TITLE);
        String body = intent.getStringExtra(
                DoorbellNotifications.EXTRA_BODY);
        if (titleView != null) {
            if (title != null && !title.isEmpty()) {
                titleView.setText(title);
            }
            if (body != null && !body.isEmpty()) {
                subtitleView.setText(body);
            }
        }
    }

    private void startCall(boolean retryLiveOnly) {
        if (!retryLiveOnly) {
            setStatus("Chiamata in arrivo…", Ui.MUTED);
            setChip(chipSnapshot, "Snapshot: in attesa", Ui.WARN);
            setChip(chipVideo, "Video: connessione…", Ui.WARN);
            setChip(chipAudio, "Audio: in attesa", Ui.WARN);
            startRingingVibration();
            loadSession(false);
            loadSnapshot();
            main.removeCallbacks(sessionPoll);
            main.removeCallbacks(snapshotRefresh);
            main.postDelayed(sessionPoll, SESSION_POLL_MS);
            main.postDelayed(snapshotRefresh, SNAPSHOT_REFRESH_MS);
        }
        if (liveWanted) {
            startLive();
        }
    }

    // ------------------------------------------------------------ UI

    private int dp(int value) {
        return Ui.dp(this, value);
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        setupWebView();
        root.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        snapshotView = new ImageView(this);
        snapshotView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        snapshotView.setBackgroundColor(Color.BLACK);
        snapshotView.setVisibility(View.GONE);
        root.addView(snapshotView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        placeholderView = Ui.text(this,
                "In attesa dell'immagine del citofono…",
                16, Ui.MUTED, false);
        placeholderView.setGravity(Gravity.CENTER);
        root.addView(placeholderView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        root.addView(buildTopPanel(), topParams());
        root.addView(buildBottomPanel(), bottomParams());
        setContentView(root);
    }

    private FrameLayout.LayoutParams topParams() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP);
        return lp;
    }

    private FrameLayout.LayoutParams bottomParams() {
        return new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
    }

    private LinearLayout buildTopPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(Color.parseColor("#CC101112"));
        panel.setPadding(dp(18), dp(42), dp(18), dp(12));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        ImageView bell = new ImageView(this);
        bell.setImageResource(R.drawable.ic_bell);
        bell.setLayoutParams(
                new LinearLayout.LayoutParams(dp(30), dp(30)));
        header.addView(bell);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titlesLp =
                new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titlesLp.setMargins(dp(12), 0, 0, 0);
        titles.setLayoutParams(titlesLp);
        titleView = Ui.text(this, "Citofono", 22, Ui.TEXT, true);
        subtitleView = Ui.text(this, "Qualcuno e' al cancelletto",
                14, Ui.MUTED, false);
        titles.addView(titleView);
        titles.addView(subtitleView);
        header.addView(titles);
        panel.addView(header);

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams chipsLp =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        chipsLp.setMargins(0, dp(12), 0, 0);
        chips.setLayoutParams(chipsLp);
        chipSnapshot = chip(chips, "Snapshot: in attesa");
        chipVideo = chip(chips, "Video: connessione…");
        chipAudio = chip(chips, "Audio: in attesa");
        panel.addView(chips);
        return panel;
    }

    private TextView chip(LinearLayout parent, String label) {
        TextView chip = Ui.text(this, "● " + label, 12, Ui.WARN, true);
        chip.setBackground(Ui.rounded(this, Ui.TILE, 999, Ui.BORDER));
        chip.setPadding(dp(8), dp(6), dp(8), dp(6));
        chip.setGravity(Gravity.CENTER);
        chip.setSingleLine(true);
        chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(0, 0, dp(8), 0);
        chip.setLayoutParams(lp);
        parent.addView(chip);
        return chip;
    }

    private void setChip(TextView chip, String label, int color) {
        chip.setText("● " + label);
        chip.setTextColor(color);
    }

    private LinearLayout buildBottomPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(Color.parseColor("#CC101112"));
        panel.setPadding(dp(18), dp(12), dp(18), dp(26));

        statusView = Ui.text(this, "", 14, Ui.MUTED, false);
        panel.addView(statusView);
        diagnosticView = Ui.text(this, liveDiagnostic, 11,
                Ui.FAINT, false);
        diagnosticView.setSingleLine(true);
        diagnosticView.setEllipsize(
                android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams diagnosticLp =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        diagnosticLp.setMargins(0, dp(4), 0, 0);
        diagnosticView.setLayoutParams(diagnosticLp);
        panel.addView(diagnosticView);

        // Apri cancelletto: sempre visibile, primo e grande.
        gateButton = new Button(this);
        gateButton.setText("Apri cancelletto");
        gateButton.setAllCaps(false);
        gateButton.setTextSize(18);
        gateButton.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        gateButton.setTextColor(Color.WHITE);
        gateButton.setBackground(Ui.gradient(this, 16));
        gateButton.setCompoundDrawablesWithIntrinsicBounds(
                R.drawable.ic_gate, 0, 0, 0);
        gateButton.setCompoundDrawablePadding(dp(10));
        LinearLayout.LayoutParams gateLp =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(64));
        gateLp.setMargins(0, dp(12), 0, 0);
        gateButton.setLayoutParams(gateLp);
        gateButton.setOnClickListener(v -> openGate());
        panel.addView(gateButton);

        LinearLayout callRow = new LinearLayout(this);
        callRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, dp(12), 0, 0);
        callRow.setLayoutParams(rowLp);
        answerButton = rowButton(callRow, "Rispondi",
                R.drawable.ic_phone,
                Color.parseColor("#14532D"), Color.WHITE);
        answerButton.setOnClickListener(v -> answerCall());
        muteButton = rowButton(callRow, "Muto",
                R.drawable.ic_mic_off, Ui.TILE, Ui.MUTED);
        muteButton.setOnClickListener(v -> toggleMute());
        rejectButton = rowButton(callRow, "Rifiuta",
                R.drawable.ic_phone_off,
                Color.parseColor("#7F1D1D"), Color.WHITE);
        rejectButton.setOnClickListener(v -> rejectCall());
        panel.addView(callRow);

        // Fallback sempre raggiungibile.
        LinearLayout fallbackRow = new LinearLayout(this);
        fallbackRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams fallbackLp =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        fallbackLp.setMargins(0, dp(10), 0, 0);
        fallbackRow.setLayoutParams(fallbackLp);
        Button retry = rowButton(fallbackRow, "Riprova live",
                R.drawable.ic_refresh, Ui.TILE, Ui.TEXT);
        retry.setOnClickListener(v -> retryLive());
        Button openHa = rowButton(fallbackRow, "Apri HA",
                R.drawable.ic_home, Ui.TILE, Ui.TEXT);
        openHa.setOnClickListener(v -> openHomeAssistant());
        panel.addView(fallbackRow);

        // Permessi mancanti: pulsanti espliciti, mai richieste a
        // sorpresa. Visibili solo se servono davvero.
        notificationsButton = Ui.ghostButton(this,
                "Consenti notifiche citofono", Ui.WARN);
        notificationsButton.setOnClickListener(v -> requestPermissions(
                new String[]{Manifest.permission.POST_NOTIFICATIONS},
                REQ_NOTIFICATIONS));
        panel.addView(notificationsButton);
        fullScreenButton = Ui.ghostButton(this,
                "Consenti schermata intera per le chiamate",
                Ui.WARN);
        fullScreenButton.setOnClickListener(
                v -> openFullScreenSettings());
        panel.addView(fullScreenButton);
        return panel;
    }

    private Button rowButton(LinearLayout parent, String label,
                             int icon, int bg, int fg) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        button.setTextColor(fg);
        button.setBackground(Ui.rounded(this, bg, 14, Ui.BORDER));
        button.setCompoundDrawablesWithIntrinsicBounds(icon, 0, 0, 0);
        button.setCompoundDrawablePadding(dp(6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, dp(56), 1f);
        lp.setMargins(dp(4), 0, dp(4), 0);
        button.setLayoutParams(lp);
        parent.addView(button);
        return button;
    }

    private void setStatus(String message, int color) {
        statusView.setText(message);
        statusView.setTextColor(color);
    }

    private void refreshPermissionButtons() {
        boolean notificationsMissing =
                Build.VERSION.SDK_INT >= 33
                        && checkSelfPermission(
                        Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED;
        notificationsButton.setVisibility(
                notificationsMissing ? View.VISIBLE : View.GONE);
        fullScreenButton.setVisibility(
                DoorbellNotifications.canUseFullScreenIntent(this)
                        ? View.GONE : View.VISIBLE);
    }

    private void openFullScreenSettings() {
        if (Build.VERSION.SDK_INT < 34) {
            return;
        }
        try {
            Intent intent = new Intent(
                    Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this,
                    "Impostazioni non aperte: cerca Habix Home in "
                            + "Impostazioni → App → Accesso speciale.",
                    Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------- sessione

    private void loadSession(boolean poll) {
        if (!DoorbellContract.isValidSessionId(sessionId)) {
            return;
        }
        new Thread(() -> {
            try {
                JSONObject session =
                        HabixApi.doorbellSession(this);
                main.post(() -> applySession(session, poll));
            } catch (HabixApi.ApiException e) {
                if (!poll) {
                    main.post(() -> {
                        if (e.code == 404) {
                            setStatus("Citofono non disponibile in "
                                    + "Home Assistant: aggiorna "
                                    + "Habix Confirm. Snapshot e "
                                    + "apertura restano tentati.",
                                    Ui.WARN);
                        } else if (e.code == 0) {
                            setStatus("Telefono non abbinato: apri "
                                    + "Habix Home e abbinalo.",
                                    Ui.WARN);
                        }
                    });
                }
            } catch (Exception ignored) {
                // Poll: rete ballerina, si riprova al giro dopo.
            }
        }).start();
    }

    private void applySession(JSONObject payload, boolean poll) {
        if (finishedCall || isFinishing() || isDestroyed()) {
            return;
        }
        JSONObject session = payload.optJSONObject("session");
        if (session == null
                || !sessionId.equals(
                session.optString("session_id", ""))) {
            // Sessione non piu' visibile: esito da last_session se
            // e' la nostra, altrimenti chiamata finita/scaduta.
            JSONObject last = payload.optJSONObject("last_session");
            if (last != null && sessionId.equals(
                    last.optString("session_id", ""))) {
                endCallFromBackend(
                        last.optString("state", "ended"));
            } else if (seenSession || poll) {
                endCallFromBackend("ended");
            } else {
                setStatus("Chiamata non piu' attiva in Home "
                        + "Assistant.", Ui.WARN);
            }
            return;
        }
        seenSession = true;
        String name = session.optString("name", "");
        if (!name.isEmpty()) {
            titleView.setText(name);
        }
        long expiresEpoch = session.optLong("expires_at", 0);
        if (expiresEpoch > 0) {
            expiresAtMs = expiresEpoch * 1000L;
        }
        if (!session.optBoolean("snapshot_available", true)
                && !snapshotShown) {
            setChip(chipSnapshot, "Snapshot non disponibile",
                    Ui.FAINT);
        }
        if (!session.optBoolean("camera_available", true)
                && liveWanted && !liveConnected) {
            liveWanted = false;
            setChip(chipVideo, "Video non disponibile", Ui.FAINT);
            if (!answered) {
                setStatus("Live non disponibile: resta lo "
                        + "snapshot. Puoi comunque aprire il "
                        + gateLabel + ".", Ui.WARN);
            }
        }
        if (!session.optBoolean("lock_available", true)
                && !answered && !openedByMe) {
            setStatus("Serratura " + gateLabel + " non "
                    + "configurata in Home Assistant: il pulsante "
                    + "resta visibile ma l'apertura dara' errore.",
                    Ui.WARN);
        }
        answeredByName = session.optString("answered_by_name", "");
        answeredFrom = session.optString("answered_from", "");
        String state = session.optString("state", "");
        if (!answered && answeredFrom != null
                && !answeredFrom.isEmpty()
                && !"answered_elsewhere".equals(state)) {
            // Risposto da un altro telefono: la mia schermata si
            // chiude, resta la notifica discreta con il nome.
            endCallFromBackend("answered_by_other");
            return;
        }
        if ("opened".equals(session.optString("open_state", ""))
                && !openedByMe && !gateBusy) {
            gateButton.setText("Aperto ✓");
            setStatus("Cancelletto aperto da un altro telefono.",
                    Ui.GREEN);
        }
        if (DoorbellContract.isTerminalState(state)) {
            endCallFromBackend(state);
        }
    }

    private void checkExpiry() {
        if (expiresAtMs > 0 && !answered && !openedByMe
                && System.currentTimeMillis() > expiresAtMs) {
            endCallFromBackend("expired");
        }
    }

    private void endCallFromBackend(String state) {
        if (finishedCall) {
            return;
        }
        finishedCall = true;
        stopRingingVibration();
        DoorbellNotifications.cancel(this, sessionId);
        jsCall("stop");
        String message;
        if ("opened_elsewhere".equals(state)) {
            message = "Cancelletto aperto da un altro telefono.";
        } else if ("answered_elsewhere".equals(state)
                || "answered_by_other".equals(state)) {
            message = DoorbellContract.answeredLabel(
                    answeredByName,
                    answeredFrom == null || answeredFrom.isEmpty()
                            ? "home" : answeredFrom) + ".";
        } else if ("expired".equals(state)) {
            message = "Chiamata terminata: nessuno ha risposto.";
        } else if ("rejected".equals(state)) {
            message = "Chiamata rifiutata.";
        } else {
            message = "Chiamata terminata.";
        }
        setStatus(message, Ui.MUTED);
        answerButton.setEnabled(false);
        main.postDelayed(() -> {
            if (!isFinishing() && !isDestroyed()) {
                finish();
            }
        }, 2500);
    }

    private void loadSnapshot() {
        if (!DoorbellContract.isValidSessionId(sessionId)) {
            return;
        }
        new Thread(() -> {
            try {
                byte[] bytes =
                        HabixApi.doorbellSnapshot(this, sessionId);
                Bitmap bitmap = BitmapFactory.decodeByteArray(
                        bytes, 0, bytes.length);
                main.post(() -> {
                    if (bitmap == null) {
                        onSnapshotFailed();
                        return;
                    }
                    snapshotShown = true;
                    snapshotView.setImageBitmap(bitmap);
                    if (!liveConnected) {
                        snapshotView.setVisibility(View.VISIBLE);
                        placeholderView.setVisibility(View.GONE);
                    }
                    setChip(chipSnapshot, "Snapshot ✓", Ui.GREEN);
                });
            } catch (Exception e) {
                main.post(this::onSnapshotFailed);
            }
        }).start();
    }

    private void onSnapshotFailed() {
        if (!snapshotShown) {
            setChip(chipSnapshot, "Snapshot non disponibile",
                    Ui.RED);
            if (!liveConnected) {
                placeholderView.setText(
                        "Immagine non disponibile.\n"
                                + "Prova Riprova live o Apri HA.");
                placeholderView.setVisibility(View.VISIBLE);
            }
        }
        // Con uno snapshot gia' mostrato un refresh fallito non
        // toglie l'immagine: resta l'ultima buona.
    }

    // ---------------------------------------------------------- azioni

    private void openGate() {
        if (gateBusy) {
            return;
        }
        if (!DoorbellContract.isValidSessionId(sessionId)) {
            setStatus("Sessione non valida: apertura non inviata.",
                    Ui.WARN);
            return;
        }
        gateBusy = true;
        gateButton.setEnabled(false);
        gateButton.setText("Invio…");
        gateButton.setBackground(Ui.rounded(this, Ui.TILE, 16,
                Ui.BORDER));
        setStatus("Apertura " + gateLabel + ": invio…", Ui.MUTED);
        new Thread(() -> {
            String outcome;
            String detail = "";
            try {
                JSONObject res =
                        HabixApi.doorbellOpen(this, sessionId);
                JSONObject session = res.optJSONObject("session");
                boolean ok = res.optBoolean("ok", false);
                if (ok) {
                    // Apertura una sola volta; chiamata resta attiva.
                    openedByMe = true;
                }
                outcome = DoorbellContract.openOutcome(ok,
                        session == null ? ""
                                : session.optString(
                                "lock_feedback", ""));
                detail = res.optBoolean("already_opened", false)
                        ? "gia' aperto in questa chiamata" : "";
            } catch (Exception e) {
                outcome = DoorbellContract.OPEN_FAILED;
                detail = e.getMessage() == null
                        ? "" : e.getMessage();
            }
            final String finalOutcome = outcome;
            final String finalDetail = detail;
            main.post(() -> onGateOutcome(finalOutcome, finalDetail));
        }).start();
    }

    private void onGateOutcome(String outcome, String detail) {
        gateBusy = false;
        gateButton.setEnabled(true);
        if (DoorbellContract.OPEN_CONFIRMED.equals(outcome)) {
            gateButton.setText("Aperto ✓");
            gateButton.setBackground(Ui.rounded(this,
                    Color.parseColor("#14532D"), 16, Ui.BORDER));
            setStatus("Cancelletto aperto ✓", Ui.GREEN);
            vibrateShort();
        } else if (DoorbellContract.OPEN_UNCONFIRMED
                .equals(outcome)) {
            gateButton.setText("Non confermata, riprova");
            gateButton.setBackground(Ui.rounded(this,
                    Color.parseColor("#713F12"), 16, Ui.BORDER));
            setStatus("Comando inviato, apertura non confermata "
                    + "dallo stato serratura"
                    + (detail.isEmpty() ? "" : " (" + detail + ")")
                    + ". Controlla il " + gateLabel + ".",
                    Ui.WARN);
        } else {
            gateButton.setText("Non confermata, riprova");
            gateButton.setBackground(Ui.rounded(this,
                    Color.parseColor("#7F1D1D"), 16, Ui.BORDER));
            setStatus("Apertura non riuscita"
                    + (detail.isEmpty() ? "." : ": " + detail)
                    + " Riprova.", Ui.RED);
        }
        // Torna all'etichetta normale: il pulsante resta sempre
        // visibile e riutilizzabile (seconda apertura inclusa).
        main.postDelayed(() -> {
            if (!gateBusy && !isFinishing()) {
                gateButton.setText("Apri " + gateLabel);
                gateButton.setBackground(Ui.gradient(this, 16));
            }
        }, 4000);
    }

    private void answerCall() {
        if (answered || finishedCall) {
            return;
        }
        if (!DoorbellContract.isValidSessionId(sessionId)) {
            setStatus("Sessione non valida: non posso rispondere.",
                    Ui.WARN);
            return;
        }
        answered = true;
        stopRingingVibration();
        DoorbellNotifications.cancel(this, sessionId);
        DoorbellNotifications.cancelAnswered(this, sessionId);
        // Rispondi esplicito al backend: gli altri utenti ricevono
        // traccia discreta col mio nome, anche se il microfono
        // viene negato. Best-effort: la chiamata continua comunque.
        final String answerSession = sessionId;
        final android.content.Context app =
                getApplicationContext();
        new Thread(() -> {
            try {
                HabixApi.doorbellAnswer(app, answerSession);
            } catch (Exception ignored) {
                // Backend vecchio o rete: resta la strada WebRTC
                // sendrecv, che il backend riconosce come risposta.
            }
        }).start();
        answerButton.setText("Risposto");
        answerButton.setEnabled(false);
        rejectButton.setText("Termina");
        enterCallAudioMode();
        // Rispondi avvia una nuova negoziazione: il timeout live
        // riparte da ora, non dall'avvio della prima sessione.
        if (!liveConnected) {
            ++liveGeneration;
            scheduleLiveTimeout();
        }
        jsCall("unmuteVideo");
        setStatus("Risposto: attivo il microfono…", Ui.MUTED);
        // La ri-negoziazione WebRTC con microfono dichiara anche
        // answered nell'offerta, come seconda strada.
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {
            jsCall("enableMic");
        } else {
            requestPermissions(
                    new String[]{Manifest.permission.RECORD_AUDIO},
                    REQ_MIC);
        }
    }

    private void toggleMute() {
        if (!answered) {
            setStatus("Rispondi prima: il microfono si attiva "
                    + "con Rispondi.", Ui.MUTED);
            return;
        }
        if (!micActive) {
            setStatus("Microfono non attivo: controlla il "
                    + "permesso microfono per Habix Home.",
                    Ui.WARN);
            return;
        }
        muted = !muted;
        jsCall(muted ? "setMuted(true)" : "setMuted(false)");
        updateMuteButton();
        setChip(chipAudio,
                muted ? "Audio: muto" : "Audio: microfono attivo",
                muted ? Ui.WARN : Ui.GREEN);
        setStatus(muted
                ? "Microfono in muto: il visitatore non ti sente."
                : "Microfono attivo: il visitatore ti sente.",
                Ui.MUTED);
    }

    private void updateMuteButton() {
        muteButton.setText(muted ? "Riattiva" : "Muto");
        muteButton.setTextColor(
                micActive && !muted ? Ui.TEXT : Ui.MUTED);
        muteButton.setCompoundDrawablesWithIntrinsicBounds(
                muted || !micActive
                        ? R.drawable.ic_mic_off : R.drawable.ic_mic,
                0, 0, 0);
    }

    private void rejectCall() {
        if (finishedCall) {
            finish();
            return;
        }
        finishedCall = true;
        stopRingingVibration();
        DoorbellNotifications.cancel(this, sessionId);
        jsCall("stop");
        if (DoorbellContract.isValidSessionId(sessionId)) {
            final String id = sessionId;
            final android.content.Context app =
                    getApplicationContext();
            new Thread(() -> {
                try {
                    HabixApi.doorbellReject(app, id);
                } catch (Exception e) {
                    main.post(() -> Toast.makeText(app,
                            "Rifiuto non inviato a Home Assistant",
                            Toast.LENGTH_SHORT).show());
                }
            }).start();
        }
        finish();
    }

    private void retryLive() {
        if (!DoorbellContract.isValidSessionId(sessionId)) {
            setStatus("Sessione non valida: live non avviabile.",
                    Ui.WARN);
            return;
        }
        liveWanted = true;
        liveConnected = false;
        if (snapshotShown) {
            snapshotView.setVisibility(View.VISIBLE);
            placeholderView.setVisibility(View.GONE);
        }
        setChip(chipVideo, "Video: connessione…", Ui.WARN);
        setStatus("Riprovo il video in diretta…", Ui.MUTED);
        startLive();
        loadSnapshot();
    }

    private void openHomeAssistant() {
        Intent intent = new Intent(this, OpenHaActivity.class);
        intent.putExtra(OpenHaActivity.EXTRA_PATH, haPath);
        startActivity(intent);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
                                           String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions,
                grantResults);
        boolean granted = grantResults.length > 0
                && grantResults[0]
                == PackageManager.PERMISSION_GRANTED;
        if (requestCode == REQ_MIC) {
            if (granted) {
                jsCall("enableMic");
            } else {
                setChip(chipAudio, "Audio: senza microfono",
                        Ui.WARN);
                setStatus("Risposto senza microfono (permesso "
                        + "negato): vedi e senti il visitatore, "
                        + "lui non sente te.", Ui.WARN);
            }
        } else if (requestCode == REQ_NOTIFICATIONS) {
            refreshPermissionButtons();
        }
    }

    @Override
    public void onBackPressed() {
        // Indietro = rifiuta/termina: niente schermata chiamata
        // dimenticata in background con microfono aperto.
        rejectCall();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshPermissionButtons();
        if (!finishedCall) {
            DoorbellNotifications.cancel(this, sessionId);
        }
        if (webView != null) {
            webView.onResume();
        }
    }

    @Override
    protected void onPause() {
        // Se l'utente esce senza rifiutare, la notifica in corso
        // gli permette di rientrare (senza ri-lanciare full-screen).
        if (!finishedCall
                && DoorbellContract.isValidSessionId(sessionId)
                && !isFinishing()) {
            DoorbellNotifications.updateText(this, sessionId,
                    titleView.getText().toString(),
                    answered ? "Chiamata citofono in corso"
                            : "Chiamata citofono in arrivo",
                    haPath);
        }
        if (webView != null) {
            webView.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(sessionPoll);
        main.removeCallbacks(snapshotRefresh);
        stopRingingVibration();
        restoreAudioMode();
        if (webView != null) {
            jsCall("stop");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    // ------------------------------------------------- vibrazione/audio

    private void startRingingVibration() {
        try {
            Vibrator vibrator = vibrator();
            if (vibrator != null && vibrator.hasVibrator()) {
                vibrator.vibrate(VibrationEffect.createWaveform(
                        new long[]{0, 450, 200, 450, 200, 800, 600},
                        0));
            }
        } catch (Exception ignored) {
            // Senza vibrazione resta suoneria/notifica.
        }
    }

    private void vibrateShort() {
        try {
            Vibrator vibrator = vibrator();
            if (vibrator != null && vibrator.hasVibrator()) {
                vibrator.vibrate(VibrationEffect.createOneShot(
                        120, VibrationEffect.DEFAULT_AMPLITUDE));
                if (!answered && !finishedCall) {
                    // La vibrazione di squillo riprende dopo il
                    // breve segnale di conferma apertura.
                    main.postDelayed(this::startRingingVibration,
                            400);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void stopRingingVibration() {
        try {
            Vibrator vibrator = vibrator();
            if (vibrator != null) {
                vibrator.cancel();
            }
        } catch (Exception ignored) {
        }
    }

    private Vibrator vibrator() {
        if (Build.VERSION.SDK_INT >= 31) {
            VibratorManager manager = (VibratorManager)
                    getSystemService(VIBRATOR_MANAGER_SERVICE);
            return manager == null ? null
                    : manager.getDefaultVibrator();
        }
        return (Vibrator) getSystemService(VIBRATOR_SERVICE);
    }

    private void enterCallAudioMode() {
        try {
            AudioManager audio = (AudioManager)
                    getSystemService(AUDIO_SERVICE);
            if (audio != null) {
                previousAudioMode = audio.getMode();
                audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
                audio.setSpeakerphoneOn(true);
            }
        } catch (Exception ignored) {
            // L'audio WebRTC resta comunque instradato da Android.
        }
    }

    private void restoreAudioMode() {
        try {
            AudioManager audio = (AudioManager)
                    getSystemService(AUDIO_SERVICE);
            if (audio != null
                    && audio.getMode()
                    == AudioManager.MODE_IN_COMMUNICATION) {
                audio.setSpeakerphoneOn(false);
                audio.setMode(previousAudioMode);
            }
        } catch (Exception ignored) {
        }
    }

    // -------------------------------------------------------- WebRTC

    private void setupWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setDomStorageEnabled(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        webView.addJavascriptInterface(new DoorbellBridge(),
                "HabixBridge");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view,
                                                    String url) {
                // Solo la pagina inline: nessuna navigazione.
                return true;
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(
                    final PermissionRequest request) {
                // Microfono solo se il permesso Android e' concesso
                // (lo chiede Rispondi); mai videocamera.
                boolean audioGranted = checkSelfPermission(
                        Manifest.permission.RECORD_AUDIO)
                        == PackageManager.PERMISSION_GRANTED;
                java.util.List<String> grant =
                        new java.util.ArrayList<>();
                for (String resource : request.getResources()) {
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE
                            .equals(resource) && audioGranted) {
                        grant.add(resource);
                    }
                }
                if (grant.isEmpty()) {
                    request.deny();
                } else {
                    request.grant(grant.toArray(new String[0]));
                }
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage message) {
                Log.d(TAG, "WebRTC: " + message.message());
                return true;
            }
        });
    }

    private void startLive() {
        if (webView == null
                || !DoorbellContract.isValidSessionId(sessionId)) {
            return;
        }
        ++liveGeneration;
        setLiveDiagnostic("Video: avvio WebRTC");
        scheduleLiveTimeout();
        jsCall("stop");
        String base = HabixApi.baseUrl(this);
        String origin = base == null || base.isEmpty()
                ? "https://habix.invalid/" : base + "/";
        webView.loadDataWithBaseURL(origin,
                doorbellHtml(sessionId, answered && micActive),
                "text/html", "UTF-8", null);
    }

    private void scheduleLiveTimeout() {
        final int generation = liveGeneration;
        main.postDelayed(() -> {
            if (generation == liveGeneration && !liveConnected
                    && !finishedCall && !isFinishing()
                    && !isDestroyed()) {
                onLiveFailed("il citofono non ha risposto "
                        + "al video");
                jsCall("stop");
            }
        }, 25000);
    }

    private void jsCall(String call) {
        if (webView == null) {
            return;
        }
        String suffix = call.contains("(") ? "" : "()";
        webView.evaluateJavascript(
                "window.HabixDoorbell&&HabixDoorbell." + call + suffix,
                null);
    }

    /** Bridge JS -> nativo: API citofono ed eventi di stato. */
    public final class DoorbellBridge {

        @JavascriptInterface
        public void request(final int callbackId,
                            final String method,
                            final String path,
                            final String bodyJson) {
            new Thread(() -> {
                int status;
                String body;
                try {
                    JSONObject res = HabixApi.doorbellBridgeRequest(
                            DoorbellActivity.this, method, path,
                            bodyJson);
                    status = res.optInt("status", 0);
                    body = res.optString("body", "");
                } catch (Exception e) {
                    status = 0;
                    body = "{\"error\":"
                            + JSONObject.quote(
                            e.getMessage() == null
                                    ? "errore" : e.getMessage())
                            + "}";
                }
                final int finalStatus = status;
                final String finalBody = body;
                main.post(() -> {
                    if (webView != null && !isDestroyed()) {
                        webView.evaluateJavascript(
                                "window.__habixCallback(" + callbackId
                                        + "," + finalStatus + ","
                                        + JSONObject.quote(finalBody)
                                        + ")", null);
                    }
                });
            }).start();
        }

        @JavascriptInterface
        public void onEvent(String json) {
            main.post(() -> handleWebRtcEvent(json));
        }
    }

    private void setLiveDiagnostic(String text) {
        liveDiagnostic = text;
        if (diagnosticView != null) {
            diagnosticView.setText(text);
        }
        Log.i(TAG, text);
    }

    private void handleWebRtcEvent(String json) {
        if (finishedCall || isFinishing() || isDestroyed()) {
            return;
        }
        try {
            JSONObject event = new JSONObject(json);
            String type = event.optString("type", "");
            JSONObject data = event.optJSONObject("data");
            if (data == null) {
                data = new JSONObject();
            }
            if ("diag".equals(type)) {
                String stage = data.optString("stage", "");
                String detail = data.optString("detail", "");
                setLiveDiagnostic("Video: " + stage
                        + (detail.isEmpty() ? "" : " · " + detail));
                if (!liveConnected) {
                    setChip(chipVideo, "Video: connessione…",
                            Ui.WARN);
                }
            } else if ("frame".equals(type)) {
                // Solo un frame realmente presentato accende il chip
                // live e toglie lo snapshot: track/answer/ICE connesso
                // non bastano (BTicino puo' non mandare frame).
                onLiveConnected();
            } else if ("track".equals(type)) {
                if ("video".equals(data.optString("kind", ""))) {
                    setLiveDiagnostic("Video: track ricevuta, "
                            + "attendo frame");
                    if (!liveConnected) {
                        setChip(chipVideo,
                                "Video: attendo frame…", Ui.WARN);
                    }
                } else if ("audio".equals(
                        data.optString("kind", "")) && !micActive) {
                    setChip(chipAudio, "Audio visitatore",
                            Ui.GREEN);
                }
            } else if ("pc".equals(type)) {
                String state = data.optString("state", "");
                if ("connected".equals(state)) {
                    setLiveDiagnostic("Video: connessione pronta, "
                            + "attendo frame");
                    if (!liveConnected) {
                        setChip(chipVideo,
                                "Video: attendo frame…", Ui.WARN);
                    }
                } else if ("failed".equals(state)
                        || "disconnected".equals(state)) {
                    onLiveFailed("connessione video interrotta");
                }
            } else if ("error".equals(type)) {
                if ("talkback".equals(data.optString("where", ""))
                        || "mic".equals(
                        data.optString("where", ""))) {
                    micActive = false;
                    updateMuteButton();
                    setChip(chipAudio, "Audio: microfono non attivo",
                            Ui.WARN);
                    setStatus("Microfono non attivo: vedi e senti "
                            + "il visitatore, lui non sente te. "
                            + "Puoi comunque aprire il " + gateLabel
                            + ".", Ui.WARN);
                } else {
                    String message = data.optString("message", "");
                    if (message.contains("no_answer")
                            || message.contains("answer timeout")
                            || message.contains("non ha risposto")) {
                        onLiveFailed("il citofono non ha "
                                + "risposto al video");
                    } else if (message.contains("not supported")
                            || message.contains("senza WebRTC")) {
                        onLiveFailed("video live non supportato "
                                + "da questa camera");
                    } else {
                        onLiveFailed("video live non partito");
                    }
                }
            } else if ("mic".equals(type)) {
                String state = data.optString("state", "");
                if ("on".equals(state)) {
                    micActive = true;
                    muted = false;
                    updateMuteButton();
                    setChip(chipAudio, "Audio: microfono attivo",
                            Ui.GREEN);
                    setStatus("In conversazione: il visitatore "
                            + "ti sente.", Ui.GREEN);
                } else if ("muted".equals(state)) {
                    muted = true;
                    updateMuteButton();
                } else if ("unmuted".equals(state)) {
                    muted = false;
                    updateMuteButton();
                }
            } else if ("autoplay-muted".equals(type)
                    && !answered) {
                setChip(chipAudio, "Audio: tocca Rispondi",
                        Ui.WARN);
            }
        } catch (Exception ignored) {
            // Evento illeggibile: la UI resta com'e'.
        }
    }

    private void onLiveConnected() {
        if (liveConnected) {
            return;
        }
        liveConnected = true;
        setLiveDiagnostic("Video: live ricevuto");
        snapshotView.setVisibility(View.GONE);
        placeholderView.setVisibility(View.GONE);
        setChip(chipVideo, "Video live ✓", Ui.GREEN);
        if (!answered) {
            setStatus("Video in diretta. Rispondi per parlare, "
                    + "oppure apri subito il " + gateLabel + ".",
                    Ui.MUTED);
        }
    }

    private void onLiveFailed() {
        onLiveFailed(liveDiagnostic);
    }

    private void onLiveFailed(String reason) {
        boolean wasConnected = liveConnected;
        liveConnected = false;
        setLiveDiagnostic("Video non disponibile · " + reason);
        setChip(chipVideo, "Video non disponibile", Ui.RED);
        if (snapshotShown) {
            snapshotView.setVisibility(View.VISIBLE);
            placeholderView.setVisibility(View.GONE);
            setStatus("Live non disponibile: " + reason
                    + ". Resta lo snapshot aggiornato; "
                    + "puoi riprovare o aprire HA.", Ui.WARN);
        } else {
            placeholderView.setText(
                    "Live non disponibile.\n"
                            + "Riprova live o Apri HA.");
            placeholderView.setVisibility(View.VISIBLE);
            if (!wasConnected) {
                setStatus("Live non disponibile: " + reason
                        + ". Riprova live oppure Apri HA; Apri "
                        + gateLabel + " resta disponibile.",
                        Ui.WARN);
            }
        }
    }

    /**
     * Client WebRTC inline, signaling del backend
     * (docs/doorbell-api.md): config ICE, offerta SDP inoltrata
     * alla camera HA, answer/candidati in polling su messages,
     * candidati locali via candidate, chiusura via close.
     * Offerta iniziale identica al frontend HA: audio recvonly,
     * video recvonly, data channel solo se configurato, nessuna
     * traccia locale e nessuna preferenza codec (setCodecPreferences
     * cambia i payload type Chrome che il firmware BTicino si
     * aspetta; l'app ufficiale non li tocca). Solo Rispondi apre
     * una nuova sessione sendrecv con microfono vero, come il
     * toggle microfono HA: la precedente viene chiusa prima.
     */
    private String doorbellHtml(String id, boolean autoMic) {
        return "<!doctype html><html><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,"
                + "initial-scale=1'>"
                + "<style>html,body{margin:0;padding:0;background:#000;"
                + "height:100%;overflow:hidden}"
                + "video{width:100%;height:100%;object-fit:cover;"
                + "background:#000}"
                + "video::-webkit-media-controls," 
                + "video::-webkit-media-controls-enclosure,"
                + "video::-webkit-media-controls-overlay-play-button,"
                + "video::-webkit-media-controls-play-button"
                + "{display:none!important;-webkit-appearance:none}"
                + "</style></head><body>"
                + "<video id='v' autoplay playsinline></video>"
                + "<script>"
                + "var SESSION=" + JSONObject.quote(id) + ";"
                + "var AUTO_MIC=" + (autoMic ? "true" : "false") + ";"
                + DOORBELL_JS
                + "</script></body></html>";
    }

    private static final String DOORBELL_JS =
            "var pc=null,webrtcId=null,pendingId=null,micTrack=null,audioSender=null,audioTransceiver=null,talkback=false,seq=0,cbs={},connectSeq=0,activeConnect=null,clientStartedAt=Date.now();"
            + "window.__habixCallback=function(id,status,body){var cb=cbs[id];delete cbs[id];if(cb)cb(status,body);};"
            + "function req(method,path,body){return new Promise(function(resolve){var id=++seq;cbs[id]=function(status,text){var json=null;try{json=JSON.parse(text);}catch(e){}resolve({status:status,json:json,text:text});};HabixBridge.request(id,method,path,body?JSON.stringify(body):'');});}"
            + "function ev(type,data){try{HabixBridge.onEvent(JSON.stringify({type:type,data:data||{}}));}catch(e){}}"
            + "function diag(stage,detail,state){if(state&&state.gen!==connectSeq)return;ev('diag',{stage:stage,detail:detail||''});}"
            + "function base(){return '/api/habix_confirm/phone/doorbell/webrtc';}"
            + "function errText(r){return (r&&r.json&&(r.json.error||r.json.message||r.json.code))||('HTTP '+(r?r.status:0));}"
            + "async function addRemote(peer,state,candidate){"
            + "  if(!candidate||!candidate.candidate)return;"
            + "  if(!state.remoteReady){state.remoteIce.push(candidate);diag('ICE remoto in coda',state.remoteIce.length+' candidati',state);return;}"
            + "  try{await peer.addIceCandidate({candidate:candidate.candidate,sdpMid:candidate.sdpMid,sdpMLineIndex:candidate.sdpMLineIndex});state.remoteAdded++;diag('ICE remoto',state.remoteAdded+' applicati',state);}"
            + "  catch(e){state.remoteFailed++;diag('ICE remoto rifiutato',String(e),state);}"
            + "}"
            + "async function applyMessages(peer,state,messages){"
            + "  var answer=null;"
            + "  for(var i=0;i<(messages||[]).length;i++){"
            + "    var m=messages[i];"
            + "    if(m.type==='answer'&&m.answer){answer=m.answer;diag('answer ricevuta','attendo applicazione',state);}"
            + "    else if(m.type==='candidate'&&m.candidate){await addRemote(peer,state,m.candidate);}"
            + "    else if(m.type==='error'){throw new Error((m.code?m.code+': ':'')+(m.message||'errore WebRTC camera'));}"
            + "  }"
            + "  return answer;"
            + "}"
            + "async function setAnswer(peer,state,answer){"
            + "  await peer.setRemoteDescription({type:'answer',sdp:answer});"
            + "  state.remoteReady=true;"
            + "  diag('answer applicata',state.remoteIce.length+' ICE in coda',state);"
            + "  var queued=state.remoteIce;state.remoteIce=[];"
            + "  for(var i=0;i<queued.length;i++)await addRemote(peer,state,queued[i]);"
            + "}"
            + "function sendCandidate(state,id,candidate){"
            + "  if(state.gen!==connectSeq)return;"
            + "  state.localSent++;"
            + "  req('POST',base()+'/'+encodeURIComponent(id)+'/candidate',{candidate:{candidate:candidate.candidate,sdpMid:candidate.sdpMid,sdpMLineIndex:candidate.sdpMLineIndex}}).then(function(r){"
            + "    if(r.status<200||r.status>=300){state.localFailed++;diag('ICE locale rifiutato',errText(r),state);}"
            + "    else diag('ICE locale inviato',state.localSent+' candidati',state);"
            + "  });"
            + "}"
            + "function pollMessages(peer,state,id){"
            + "  if(state.pollTimer)clearInterval(state.pollTimer);"
            + "  var polls=0;"
            + "  state.pollTimer=setInterval(async function(){"
            + "    polls++;"
            + "    if(polls>80||pc!==peer||state.gen!==connectSeq){clearInterval(state.pollTimer);return;}"
            + "    var r=await req('GET',base()+'/'+encodeURIComponent(id)+'/messages?since='+state.since,null);"
            + "    if(state.gen!==connectSeq)return;"
            + "    if(r.status<200||r.status>=300||!r.json){diag('polling signaling fallito',errText(r),state);return;}"
            + "    if(typeof r.json.next_since==='number')state.since=r.json.next_since;"
            + "    try{await applyMessages(peer,state,r.json.messages);}"
            + "    catch(e){if(state.gen===connectSeq)ev('error',{where:'signaling',message:String(e)});clearInterval(state.pollTimer);}"
            + "    if(r.json.closed)clearInterval(state.pollTimer);"
            + "  },700);"
            + "}"
            + "function offerSummary(sdp){var out=[],cur=null;sdp.split(/\\r?\\n/).forEach(function(line){if(line.indexOf('m=')===0){cur={kind:line.split(' ')[0].slice(2),dir:'?',codecs:[],cand:0};out.push(cur);}else if(cur&&/^a=(sendrecv|recvonly|sendonly|inactive)$/.test(line))cur.dir=line.slice(2);else if(cur&&line.indexOf('a=rtpmap:')===0){var p=line.slice(9).split(' ');cur.codecs.push(p[0]+':'+p[1].split('/')[0]);}else if(cur&&line.indexOf('a=candidate:')===0)cur.cand++;});return out.map(function(m){return m.kind+'/'+m.dir+'['+m.codecs.join(',')+']cand'+m.cand;}).join(' ');}"
            + "async function connect(wantTalkback){"
            + "  var gen=++connectSeq;"
            + "  var state={gen:gen,remoteReady:false,remoteIce:[],remoteAdded:0,remoteFailed:0,localSent:0,localFailed:0,pendingIce:[],since:0,pollTimer:null,myId:null,peer:null,offerSettled:null,offerResolve:null};"
            + "  state.offerSettled=new Promise(function(res){state.offerResolve=res;});"
            + "  activeConnect=state;"
            + "  function stale(){return gen!==connectSeq;}"
            + "  function closeOwn(){if(state.pollTimer)clearInterval(state.pollTimer);if(state.myId)req('POST',base()+'/'+encodeURIComponent(state.myId)+'/close',{});if(state.peer)try{state.peer.close();}catch(e){}if(pendingId===state.myId)pendingId=null;}"
            + "  try{"
            + "  diag('config ICE','richiesta a Home Assistant',state);"
            + "  var cfg=await req('GET',base()+'/config',null);"
            + "  if(stale()){state.offerResolve();return;}"
            + "  if(cfg.status<200||cfg.status>=300||!cfg.json){ev('error',{where:'config',status:cfg.status,message:errText(cfg)});throw new Error('config '+errText(cfg));}"
            + "  if(cfg.json.webrtc_supported===false){ev('error',{where:'config',status:501,message:'camera senza WebRTC'});throw new Error('webrtc not supported');}"
            + "  var conf=cfg.json.configuration||{};"
            + "  var ice=(conf.iceServers&&conf.iceServers.length)?conf.iceServers:[{urls:['stun:stun.l.google.com:19302']}];"
            + "  var schemes=[];"
            + "  ice.forEach(function(s){(Array.isArray(s.urls)?s.urls:[s.urls]).forEach(function(u){if(u)schemes.push(String(u).split(':')[0]);});});"
            + "  diag('config ICE',ice.length+' server ('+schemes.join(',')+')',state);"
            + "  var peer=new RTCPeerConnection({iceServers:ice,iceTransportPolicy:conf.iceTransportPolicy||'all'});state.peer=peer;"
            + "  var video=document.getElementById('v');"
            + "  var frameSent=false;"
            + "  function frameReady(how){if(stale()||frameSent)return;if(!video.videoWidth||!video.videoHeight)return;frameSent=true;diag('frame video',video.videoWidth+'x'+video.videoHeight+' ('+how+')',state);ev('frame',{kind:'video',width:video.videoWidth,height:video.videoHeight});}"
            + "  function watchFrame(){if(stale()||frameSent)return;var q=video.getVideoPlaybackQuality?video.getVideoPlaybackQuality():null;if(q&&q.totalVideoFrames>0){frameReady('totalVideoFrames='+q.totalVideoFrames);return;}if(video.requestVideoFrameCallback&&!state.frameWatchArmed){state.frameWatchArmed=true;video.requestVideoFrameCallback(function(){frameReady('requestVideoFrameCallback');});}if(!video.paused&&video.readyState>=2&&video.currentTime>0&&video.videoWidth>0){frameReady('playing');return;}setTimeout(watchFrame,250);}"
            + "  video.onloadedmetadata=function(){if(stale())return;diag('metadata video',video.videoWidth+'x'+video.videoHeight+', attendo frame',state);watchFrame();};"
            + "  video.onplaying=function(){if(stale())return;diag('video in riproduzione','attendo frame',state);watchFrame();};"
            + "  peer.ontrack=function(e){"
            + "    if(stale())return;"
            + "    diag('track ricevuta',e.track.kind,state);"
            + "    if(e.streams&&e.streams[0]&&video.srcObject!==e.streams[0])video.srcObject=e.streams[0];"
            + "    else if(!video.srcObject){var stream=new MediaStream();stream.addTrack(e.track);video.srcObject=stream;}"
            + "    video.play().catch(function(){video.muted=true;video.play().catch(function(){});if(!stale())ev('autoplay-muted',{});});"
            + "    ev('track',{kind:e.track.kind});"
            + "  };"
            + "  peer.onconnectionstatechange=function(){diag('connessione',peer.connectionState,state);if(pc===peer&&!stale())ev('pc',{state:peer.connectionState});};"
            + "  peer.oniceconnectionstatechange=function(){diag('ICE',peer.iceConnectionState,state);if(peer.iceConnectionState==='failed'&&pc===peer&&!stale())ev('pc',{state:'failed'});};"
            + "  peer.onicegatheringstatechange=function(){diag('raccolta ICE locale',peer.iceGatheringState,state);};"
            + "  peer.onsignalingstatechange=function(){diag('signaling',peer.signalingState,state);};"
            + "  peer.onicecandidate=function(e){"
            + "    if(stale())return;"
            + "    if(!e.candidate){diag('ICE locale completo',state.localSent+' inviati',state);return;}"
            + "    if(state.myId)sendCandidate(state,state.myId,e.candidate);else state.pendingIce.push(e.candidate);"
            + "  };"
            + "  var audioTr=wantTalkback&&micTrack?peer.addTransceiver(micTrack,{direction:'sendrecv'}):peer.addTransceiver('audio',{direction:'recvonly'});"
            + "  var videoTr=peer.addTransceiver('video',{direction:'recvonly'});"
            + "  if(cfg.json.dataChannel)peer.createDataChannel(cfg.json.dataChannel);"
            + "  var offer=await peer.createOffer();"
            + "  await peer.setLocalDescription(offer);"
            + "  if(stale()){state.offerResolve();closeOwn();return;}"
            + "  audioSender=audioTr.sender;audioTransceiver=audioTr;"
            + "  diag('offer',offerSummary(peer.localDescription.sdp),state);"
            + "  diag('offer inviata','attendo sessione camera',state);"
            + "  var r=await req('POST',base()+'/offer',{session_id:SESSION,offer_sdp:peer.localDescription.sdp,client_started_at:clientStartedAt,client_generation:gen,answered:!!wantTalkback});"
            + "  if(r.json&&r.json.webrtc_session_id)state.myId=r.json.webrtc_session_id;"
            + "  state.offerResolve();"
            + "  if(stale()){closeOwn();return;}"
            + "  if(r.status<200||r.status>=300||!r.json||!r.json.webrtc_session_id){"
            + "    peer.close();ev('error',{where:'offer',status:r.status,message:errText(r)});throw new Error('offer '+errText(r));"
            + "  }"
            + "  var myId=state.myId;pendingId=myId;"
            + "  state.since=r.json.next_since||0;"
            + "  diag('sessione camera',r.json.state||'pending',state);"
            + "  for(var i=0;i<state.pendingIce.length;i++)sendCandidate(state,myId,state.pendingIce[i]);"
            + "  state.pendingIce=[];"
            + "  var answer=r.json.answer||null;"
            + "  var fromMessages=await applyMessages(peer,state,r.json.messages);"
            + "  if(stale()){closeOwn();return;}"
            + "  if(!answer)answer=fromMessages;"
            + "  var waits=0,closedReason=null;"
            + "  while(!answer&&waits<50){"
            + "    waits++;"
            + "    await new Promise(function(res){setTimeout(res,500);});"
            + "    if(stale()){closeOwn();return;}"
            + "    var m=await req('GET',base()+'/'+encodeURIComponent(myId)+'/messages?since='+state.since,null);"
            + "    if(stale()){closeOwn();return;}"
            + "    if(m.status<200||m.status>=300||!m.json){diag('attesa answer',errText(m),state);continue;}"
            + "    if(typeof m.json.next_since==='number')state.since=m.json.next_since;"
            + "    if(m.json.diagnostics)diag('attesa risposta citofono','ICE remoti '+m.json.diagnostics.remote_candidates,state);"
            + "    answer=await applyMessages(peer,state,m.json.messages);"
            + "    if(stale()){closeOwn();return;}"
            + "    if(m.json.closed){closedReason=m.json.closed_reason||'closed';break;}"
            + "  }"
            + "  if(!answer){closeOwn();if(closedReason==='superseded')return;ev('error',{where:'offer',status:0,message:closedReason?'sessione video chiusa':'answer timeout'});throw new Error(closedReason?'sessione video chiusa':'answer timeout');}"
            + "  await setAnswer(peer,state,answer);"
            + "  if(stale()){closeOwn();return;}"
            + "  var oldPc=pc,oldId=webrtcId;"
            + "  pc=peer;webrtcId=myId;pendingId=null;talkback=!!wantTalkback;"
            + "  if(oldPc&&oldPc!==peer)oldPc.close();"
            + "  if(oldId&&oldId!==myId)req('POST',base()+'/'+encodeURIComponent(oldId)+'/close',{});"
            + "  pollMessages(peer,state,myId);"
            + "  diag('ICE in verifica','attendo frame video',state);"
            + "  }catch(e){state.offerResolve();if(stale()){closeOwn();return;}throw e;}"
            + "}"
            + "async function start(){diag('avvio','');if(AUTO_MIC){await acquireMic();await connect(true);}else await connect(false);}"
            + "async function acquireMic(){var stream=await navigator.mediaDevices.getUserMedia({audio:{echoCancellation:true,noiseSuppression:true,autoGainControl:true},video:false});micTrack=stream.getAudioTracks()[0];}"
            + "async function enableMic(){"
            + "  try{"
            + "    if(talkback&&micTrack){micTrack.enabled=true;ev('mic',{state:'on'});return;}"
            + "    await acquireMic();"
            + "    diag('talkback','nuova sessione sendrecv');"
            + "    var prev=activeConnect;"
            + "    stopPeer();"
            + "    if(prev&&prev.offerSettled)await Promise.race([prev.offerSettled,new Promise(function(res){setTimeout(res,3000);})]);"
            + "    if(prev&&prev.myId)req('POST',base()+'/'+encodeURIComponent(prev.myId)+'/close',{});"
            + "    await connect(true);"
            + "    ev('mic',{state:'on'});"
            + "  }catch(e){ev('error',{where:'mic',message:String(e)});}"
            + "}"
            + "function setMuted(muted){if(micTrack)micTrack.enabled=!muted;ev('mic',{state:muted?'muted':'unmuted'});}"
            + "function unmuteVideo(){var v=document.getElementById('v');v.muted=false;v.play().catch(function(){});}"
            + "function stopPeer(){connectSeq++;if(activeConnect&&activeConnect.pollTimer)clearInterval(activeConnect.pollTimer);var id=webrtcId||pendingId;if(id)req('POST',base()+'/'+encodeURIComponent(id)+'/close',{});if(pc)pc.close();pc=null;webrtcId=null;pendingId=null;audioSender=null;audioTransceiver=null;talkback=false;}"
            + "function stop(){stopPeer();if(micTrack)micTrack.stop();micTrack=null;}"
            + "window.HabixDoorbell={enableMic:enableMic,setMuted:setMuted,unmuteVideo:unmuteVideo,stop:stop};"
            + "start().catch(function(e){ev('error',{where:'start',message:String(e)});});";
}
