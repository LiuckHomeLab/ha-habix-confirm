package it.habix.confirm;

import android.app.Activity;
import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.hardware.fingerprint.FingerprintManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.Enumeration;
import java.util.concurrent.Executor;

/**
 * Habix Home - app telefono per Home Assistant.
 *
 * La chiave privata nasce nell'Android Keystore e non lascia mai il
 * telefono. Un solo metodo attivo per telefono: impronta forte se
 * disponibile, altrimenti PIN/segno/password del telefono (Android
 * 11+ per legare il PIN a ogni firma). Chiavi separate per metodo:
 * HA verifica la firma con la chiave del metodo registrato, quindi
 * un telefono con impronta non conserva anche una chiave PIN più
 * debole e il metodo in audit è provato dalla chiave. Cambiare
 * metodo richiede un codice monouso generato in Home Assistant.
 *
 * Aggiornamenti: distribuzione APK diretto (niente Play Store). L'app
 * controlla app-version.json nel repo GitHub Habix, scarica l'APK,
 * ne verifica SHA-256, pacchetto, versione e firma (deve coincidere
 * con quella dell'app installata) e avvia l'installer di sistema:
 * la conferma finale resta sempre all'utente sul telefono.
 */
public class MainActivity extends Activity {

    private static final String KEY_ALIAS = "habix_confirm";
    private static final String METHOD_BIOMETRIC = "biometric";
    private static final String METHOD_DEVICE_CREDENTIAL =
            "device_credential";
    private static final String PREFS = "habix_confirm";
    private static final String ACTION_INSTALL_RESULT =
            "it.habix.confirm.INSTALL_RESULT";
    private static final String UPDATE_INFO_URL =
            "https://raw.githubusercontent.com/LiuckHomeLab/"
            + "ha-habix-confirm/main/app-version.json";

    // Design system Habix: base neutra Home, gradiente sobrio
    // petrolio -> blu -> viola solo su pulsante primario (e logo).
    // Ambra solo per gli stati di attenzione.
    private static final int BG = Color.parseColor("#101112");
    private static final int CARD = Color.parseColor("#1B1C1E");
    private static final int TILE = Color.parseColor("#232527");
    private static final int INPUT = Color.parseColor("#141516");
    private static final int BORDER = Color.parseColor("#17FFFFFF");
    private static final int TEXT = Color.parseColor("#F5F5F5");
    private static final int MUTED = Color.parseColor("#A8ADB3");
    private static final int FAINT = Color.parseColor("#7D838A");
    private static final int WARN = Color.parseColor("#FBBF24");
    private static final int INFO = Color.parseColor("#6FA8BB");
    private static final int GRAD_PETROL = Color.parseColor("#1F4E5F");
    private static final int GRAD_BLUE = Color.parseColor("#2F4F74");
    private static final int GRAD_VIOLET = Color.parseColor("#4B3F6E");
    private static final int GREEN = Color.parseColor("#34D399");
    private static final int RED = Color.parseColor("#F87171");

    private final Handler main = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    private EditText urlField;
    private EditText codeField;
    private EditText nameField;
    private TextView statusTitle;
    private TextView statusSub;
    private View statusDot;
    private TextView messageView;
    private TextView challengeTitle;
    private TextView challengeDesc;
    private TextView actionChip;
    private Button confirmButton;
    private Button rejectButton;
    private LinearLayout pairingBody;
    private TextView pairingToggle;
    private TextView updateStatus;
    private Button updateButton;
    private Button notificationButton;
    private TextView widgetStatus;
    private LinearLayout widgetShortcutsBox;
    private TextView carStatus;
    private LinearLayout carStateBox;
    private LinearLayout carShortcutsBox;
    private TextView doorbellStatus;
    private volatile String doorbellBackendDiag = "";
    private volatile boolean doorbellBackendDiagInFlight;
    private Button doorbellRegisterButton;
    private Button doorbellNotificationButton;
    private TextView identityStatus;
    // Navigazione principale: Casa / Citofono / Widget / Impostazioni.
    private final LinearLayout[] tabPages = new LinearLayout[4];
    private final TextView[] tabLabels = new TextView[4];
    private final ImageView[] tabIcons = new ImageView[4];
    private int currentTab;
    private TextView homeDoorbellState;
    private TextView homeIdentityState;
    private TextView doorbellSummary;
    private LinearLayout doorbellDiagBody;
    private TextView doorbellDiagToggle;
    private EditText identityCodeField;
    private Button identityButton;

    protected JSONObject currentChallenge;
    private boolean resumed;
    protected boolean promptShowing;
    private boolean fetchInFlight;
    protected String wantedChallengeId;
    /** Aperta da deep link (HA/notifica): niente controllo
     *  aggiornamenti (non ritardare la conferma) e chiusura immediata
     *  se la sfida è già chiusa/scaduta. A richiesta conclusa l'app
     *  si chiude sempre, anche aperta a mano. Da HA l'activity è
     *  trasparente (ConfirmActivity): pagina HA visibile dietro,
     *  solo prompt identità; a mano dall'icona UI normale. */
    protected boolean returnToCaller;

    /** True solo in ConfirmActivity: niente UI, solo prompt. */
    protected boolean isTransparentConfirm() {
        return false;
    }

    /**
     * Errore durante una richiesta. UI normale: messaggio e si resta
     * aperti per riprovare/rifiutare. ConfirmActivity lo sovrascrive:
     * avviso breve, eventuale rifiuto in HA e chiusura totale.
     */
    protected void handleFlowError(String message,
                                   JSONObject challengeToReject) {
        toast(message);
    }
    private String autoPromptedChallengeId;

    // Aggiornamenti
    private boolean updateCheckInFlight;
    private boolean updateDownloadInFlight;
    private JSONObject availableUpdate;
    private File pendingInstallApk;

    /** Mentre l'app è in primo piano ricontrolla le richieste da sola:
     *  niente chiudi/riapri per vedere una richiesta appena arrivata. */
    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!resumed) {
                return;
            }
            fetchPending(true, true);
            main.postDelayed(this, 3000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        buildUi();
        handleIntent(getIntent());
        // Ogni attività opzionale è isolata: widget, job giornaliero
        // o controlli di stato non devono mai impedire l'apertura
        // dell'app, soprattutto su MIUI/HyperOS con permessi
        // background/autostart bloccati.
        runOptional(this::refreshStatus);
        // Controllo aggiornamenti solo all'apertura manuale: dal deep
        // link di una sfida non deve mai ritardare la conferma.
        if (!returnToCaller) {
            runOptional(() -> checkForUpdates(false));
        }
        if (!isTransparentConfirm()) {
            runOptional(this::refreshWidgetSection);
            runOptional(() -> UpdateCheckJobService.schedule(this));
            // Niente richiesta permesso notifiche automatica in
            // onCreate: su alcuni telefoni il controller permessi
            // chiudeva l'app. Si chiede solo dal pulsante esplicito
            // nella scheda Aggiornamenti.
            runOptional(this::refreshNotificationButton);
            // Citofono: a ogni apertura chiede un token fresco a
            // Firebase e lo registra in Home Assistant; esito
            // sempre visibile nella scheda Citofono.
            DoorbellPush.setStatusListener(
                    this::refreshDoorbellStatus);
            runOptional(this::refreshDoorbellStatus);
            runOptional(() -> DoorbellPush
                    .registerTokenIfPaired(this));
        }
    }

    private void runOptional(Runnable task) {
        try {
            task.run();
        } catch (Exception ignored) {
            // Funzione opzionale: l'interfaccia deve restare aperta.
        }
    }

    private boolean notificationPermissionGranted() {
        return android.os.Build.VERSION.SDK_INT < 33
                || checkSelfPermission(
                        android.Manifest.permission.POST_NOTIFICATIONS)
                        == android.content.pm.PackageManager
                                .PERMISSION_GRANTED;
    }

    private void refreshNotificationButton() {
        if (notificationButton == null) {
            return;
        }
        notificationButton.setVisibility(
                notificationPermissionGranted()
                        ? View.GONE : View.VISIBLE);
        if (doorbellNotificationButton != null) {
            doorbellNotificationButton.setVisibility(
                    notificationPermissionGranted()
                            ? View.GONE : View.VISIBLE);
        }
        refreshDoorbellStatus();
    }

    /** Scheda Citofono: diagnostica FCM leggibile senza logcat. */
    private void refreshDoorbellStatus() {
        if (doorbellStatus == null) {
            return;
        }
        main.post(() -> {
            if (doorbellStatus == null) {
                return;
            }
            doorbellStatus.setText(DoorbellPush.diagnosticText(
                    this, appVersionName(),
                    notificationPermissionGranted())
                    + doorbellBackendDiag);
            refreshDoorbellBackendDiag();
            boolean ok = DoorbellPush.lastStatusOk(this);
            doorbellStatus.setTextColor(ok ? GREEN : MUTED);
            if (doorbellSummary != null) {
                doorbellSummary.setText(!isPaired()
                        ? "Telefono non abbinato: abbinalo in "
                                + "Impostazioni per ricevere le chiamate."
                        : ok
                        ? "Chiamate attive ✓\n"
                                + "Notifiche: "
                                + (notificationPermissionGranted()
                                        ? "concesse" : "da attivare")
                                + " · Telefono registrato in "
                                + "Home Assistant."
                        : "Registrazione da verificare: tocca "
                                + "Registra / Riprova, poi apri "
                                + "Diagnostica se resta l'errore.");
                doorbellSummary.setTextColor(ok ? GREEN : MUTED);
            }
            if (homeDoorbellState != null) {
                homeDoorbellState.setText(ok
                        ? "Chiamate attive ✓" : "Da verificare");
                homeDoorbellState.setTextColor(ok ? GREEN : WARN);
            }
            boolean inFlight = DoorbellPush.registrationInFlight();
            doorbellRegisterButton.setEnabled(!inFlight);
            doorbellRegisterButton.setAlpha(inFlight ? 0.45f : 1f);
            doorbellRegisterButton.setText(inFlight
                    ? "Registrazione in corso…"
                    : "Registra / Riprova token citofono");
        });
    }

    private void refreshDoorbellBackendDiag() {
        if (!isPaired() || doorbellBackendDiagInFlight) return;
        doorbellBackendDiagInFlight = true;
        new Thread(() -> {
            String text;
            try {
                JSONObject session = HabixApi.doorbellSession(this);
                JSONObject diag = session.optJSONObject(
                        "push_diagnostics");
                if (diag == null) {
                    text = "\nUltimo push backend: non disponibile "
                            + "(aggiorna Habix Confirm in HA)";
                } else {
                    long at = diag.optLong("at", 0);
                    String when = at > 0 ? new java.text
                            .SimpleDateFormat("dd/MM HH:mm:ss",
                                    java.util.Locale.ITALY)
                            .format(new java.util.Date(at * 1000L))
                            : "mai";
                    String error = diag.optString("error", "");
                    text = "\nUltimo push backend: " + when
                            + " · " + diag.optString("kind", "-")
                            + " · destinatari "
                            + diag.optInt("targets", 0)
                            + " · inviati " + diag.optInt("sent", 0)
                            + " · falliti "
                            + diag.optInt("failed", 0)
                            + (error.isEmpty() || "null".equals(error)
                                    ? "" : " · errore " + error);
                }
            } catch (Exception e) {
                text = "\nUltimo push backend: non leggibile ("
                        + e.getClass().getSimpleName() + ")";
            }
            doorbellBackendDiagInFlight = false;
            if (!text.equals(doorbellBackendDiag)) {
                doorbellBackendDiag = text;
                refreshDoorbellStatus();
            }
        }).start();
    }

    /** Permesso notifiche (Android 13+) per l'avviso aggiornamento:
     *  solo su azione esplicita dell'utente, mai in onCreate. */
    private void requestNotificationPermission() {
        if (notificationPermissionGranted()) {
            refreshNotificationButton();
            return;
        }
        try {
            requestPermissions(new String[]{
                    android.Manifest.permission.POST_NOTIFICATIONS}, 4105);
        } catch (Exception ignored) {
            toast("Permesso notifiche non richiesto: abilitalo da "
                    + "Impostazioni → App → Habix Home → Notifiche.");
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions,
                grantResults);
        if (requestCode == 4105) {
            refreshNotificationButton();
            toast(notificationPermissionGranted()
                    ? "Notifiche aggiornamenti attive."
                    : "Senza permesso mancherà solo la notifica di "
                            + "aggiornamento.");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        runOptional(this::refreshStatus);
        runOptional(this::refreshNotificationButton);
        if (!isTransparentConfirm()) {
            // Citofono: anche se l'app era rimasta aperta in
            // background, a ogni ritorno in primo piano il token
            // FCM viene richiesto e registrato di nuovo.
            DoorbellPush.setStatusListener(
                    this::refreshDoorbellStatus);
            runOptional(this::refreshDoorbellStatus);
            runOptional(() -> DoorbellPush
                    .registerTokenIfPaired(this));
        }
        // Apertura, ritorno in primo piano o deep link: controlla subito
        // e, se c'è una richiesta, apri la conferma da sola.
        fetchPending(true, true);
        main.removeCallbacks(pollRunnable);
        main.postDelayed(pollRunnable, 3000);
        // Ritorno dalle impostazioni "installa app sconosciute":
        // riprendi l'installazione dell'aggiornamento già scaricato.
        if (pendingInstallApk != null
                && getPackageManager().canRequestPackageInstalls()) {
            File apk = pendingInstallApk;
            pendingInstallApk = null;
            installApk(apk);
        }
    }

    @Override
    protected void onPause() {
        if (!isTransparentConfirm()) {
            DoorbellPush.setStatusListener(null);
        }
        resumed = false;
        main.removeCallbacks(pollRunnable);
        super.onPause();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
        if (!ACTION_INSTALL_RESULT.equals(intent.getAction())) {
            fetchPending(true, false);
        }
    }

    // ---------------------------------------------------------------- UI

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable rounded(int bg, int radiusDp, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            d.setStroke(Math.max(1, dp(1)), strokeColor);
        }
        return d;
    }

    private GradientDrawable gradient(int radiusDp) {
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{GRAD_PETROL, GRAD_BLUE, GRAD_VIOLET});
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private TextView text(String value, int sizeSp, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(value);
        v.setTextSize(sizeSp);
        v.setTextColor(color);
        if (bold) {
            v.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return v;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(rounded(CARD, 18, BORDER));
        c.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(14), 0, 0);
        c.setLayoutParams(lp);
        return c;
    }

    private TextView sectionLabel(String value) {
        TextView v = text(value.toUpperCase(), 12, MUTED, true);
        v.setLetterSpacing(0.12f);
        return v;
    }

    private EditText field(String hint, String value) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value == null ? "" : value);
        e.setTextColor(TEXT);
        e.setHintTextColor(FAINT);
        e.setTextSize(16);
        e.setBackground(rounded(INPUT, 12, BORDER));
        e.setPadding(dp(16), dp(14), dp(16), dp(14));
        e.setSingleLine(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(8), 0, 0);
        e.setLayoutParams(lp);
        return e;
    }

    private TextView fieldLabel(String value) {
        TextView v = text(value, 13, MUTED, false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(14), 0, 0);
        v.setLayoutParams(lp);
        return v;
    }

    private Button primaryButton(String label) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(Color.WHITE);
        b.setBackground(gradient(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(54));
        lp.setMargins(0, dp(16), 0, 0);
        b.setLayoutParams(lp);
        return b;
    }

    private Button ghostButton(String label, int fg) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTextColor(fg);
        b.setBackground(rounded(TILE, 14, BORDER));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48));
        lp.setMargins(0, dp(10), 0, 0);
        b.setLayoutParams(lp);
        return b;
    }

    private Button smallGhostButton(String label) {
        Button b = ghostButton(label, TEXT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, dp(48), 1f);
        b.setLayoutParams(lp);
        return b;
    }

    /** Pagina di una sezione: scroll proprio, niente unica lunga lista. */
    private LinearLayout tabPage(LinearLayout pages) {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(20), dp(6), dp(20), dp(28));
        scroll.addView(page);
        pages.addView(scroll);
        return page;
    }

    private void selectTab(int tab) {
        currentTab = tab;
        for (int i = 0; i < tabPages.length; i++) {
            if (tabPages[i] == null) {
                continue;
            }
            // tabPages contiene le pagine; la visibilita' sta sullo
            // ScrollView genitore.
            View scroll = (View) tabPages[i].getParent();
            scroll.setVisibility(i == tab ? View.VISIBLE : View.GONE);
            int color = i == tab ? TEXT : FAINT;
            tabLabels[i].setTextColor(color);
            tabLabels[i].setTypeface(i == tab
                    ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            tabIcons[i].setColorFilter(color);
        }
        if (!isTransparentConfirm()) {
            prefs.edit().putInt("ui_tab", tab).apply();
            if (tab == 1) {
                runOptional(this::refreshDoorbellStatus);
            } else if (tab == 2 || tab == 3) {
                // Widget e sezione Auto (in Impostazioni) leggono
                // bootstrap shortcut e payload Casa aggiornati.
                runOptional(this::refreshWidgetSection);
            }
        }
    }

    /** Tessera di sintesi in Casa: tocco = sezione o azione. */
    private LinearLayout homeTile(int iconRes, String title,
                                  TextView state, Runnable action) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setBackground(rounded(CARD, 18, BORDER));
        tile.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tile.setLayoutParams(lp);
        ImageView icon = new ImageView(this);
        icon.setImageResource(iconRes);
        icon.setColorFilter(INFO);
        icon.setLayoutParams(new LinearLayout.LayoutParams(dp(28), dp(28)));
        tile.addView(icon);
        TextView t = text(title, 16, TEXT, true);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        tLp.setMargins(0, dp(8), 0, 0);
        t.setLayoutParams(tLp);
        tile.addView(t);
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        sLp.setMargins(0, dp(3), 0, 0);
        state.setLayoutParams(sLp);
        tile.addView(state);
        tile.setOnClickListener(v -> action.run());
        return tile;
    }

    private LinearLayout tileRow(LinearLayout left, LinearLayout right) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(12), 0, 0);
        row.setLayoutParams(lp);
        row.addView(left);
        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(dp(12), 1));
        row.addView(spacer);
        row.addView(right);
        return row;
    }

    protected void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        // --- Testata: logo, titolo, versione (sempre visibile)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(20), dp(24), dp(20), dp(10));
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_launcher_foreground);
        logo.setLayoutParams(new LinearLayout.LayoutParams(dp(54), dp(54)));
        header.addView(logo);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams titlesLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titlesLp.setMargins(dp(14), 0, 0, 0);
        titles.setLayoutParams(titlesLp);
        titles.addView(text("Habix Home", 24, TEXT, true));
        titles.addView(text("Casa, citofono e widget", 14, MUTED, false));
        header.addView(titles);
        TextView versionChip = text("v" + appVersionName(), 13, MUTED, true);
        versionChip.setBackground(rounded(TILE, 999, BORDER));
        versionChip.setPadding(dp(12), dp(6), dp(12), dp(6));
        header.addView(versionChip);
        root.addView(header);

        // Messaggi transitori (esiti, errori): sopra le sezioni,
        // visibili da qualunque scheda.
        messageView = text("", 14, WARN, false);
        LinearLayout.LayoutParams msgLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        msgLp.setMargins(dp(24), dp(2), dp(24), dp(8));
        messageView.setLayoutParams(msgLp);
        messageView.setVisibility(View.GONE);
        root.addView(messageView);

        LinearLayout pages = new LinearLayout(this);
        pages.setOrientation(LinearLayout.VERTICAL);
        pages.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(pages);
        LinearLayout homePage = tabPage(pages);
        LinearLayout doorbellPage = tabPage(pages);
        LinearLayout widgetPage = tabPage(pages);
        LinearLayout settingsPage = tabPage(pages);
        tabPages[0] = homePage;
        tabPages[1] = doorbellPage;
        tabPages[2] = widgetPage;
        tabPages[3] = settingsPage;

        // ================= Casa =================
        // --- Stato abbinamento
        LinearLayout statusCard = card();
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = new View(this);
        statusDot.setLayoutParams(
                new LinearLayout.LayoutParams(dp(12), dp(12)));
        statusRow.addView(statusDot);
        LinearLayout statusTexts = new LinearLayout(this);
        statusTexts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        stLp.setMargins(dp(12), 0, 0, 0);
        statusTexts.setLayoutParams(stLp);
        statusTitle = text("", 17, TEXT, true);
        statusSub = text("", 14, MUTED, false);
        statusTexts.addView(statusTitle);
        statusTexts.addView(statusSub);
        statusRow.addView(statusTexts);
        statusCard.addView(statusRow);
        homePage.addView(statusCard);

        // --- Richiesta da confermare: protagonista solo quando c'e'
        LinearLayout challengeCard = card();
        LinearLayout chHeader = new LinearLayout(this);
        chHeader.setOrientation(LinearLayout.HORIZONTAL);
        chHeader.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout iconTile = new LinearLayout(this);
        iconTile.setGravity(Gravity.CENTER);
        iconTile.setBackground(rounded(TILE, 14, BORDER));
        iconTile.setLayoutParams(
                new LinearLayout.LayoutParams(dp(46), dp(46)));
        ImageView finger = new ImageView(this);
        finger.setImageResource(R.drawable.ic_fingerprint);
        finger.setLayoutParams(new LinearLayout.LayoutParams(dp(30), dp(30)));
        iconTile.addView(finger);
        chHeader.addView(iconTile);
        TextView chLabel = sectionLabel("Richiesta da confermare");
        LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        chLp.setMargins(dp(12), 0, 0, 0);
        chLabel.setLayoutParams(chLp);
        chHeader.addView(chLabel);
        challengeCard.addView(chHeader);

        challengeTitle = text("Nessuna richiesta in attesa.", 19, TEXT, true);
        LinearLayout.LayoutParams ctLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        ctLp.setMargins(0, dp(14), 0, 0);
        challengeTitle.setLayoutParams(ctLp);
        challengeCard.addView(challengeTitle);

        challengeDesc = text(
                "Quando Home Assistant chiede una conferma, arriva qui "
                + "e il prompt di identità si apre da solo.", 15, MUTED, false);
        LinearLayout.LayoutParams cdLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        cdLp.setMargins(0, dp(6), 0, 0);
        challengeDesc.setLayoutParams(cdLp);
        challengeCard.addView(challengeDesc);

        actionChip = text("", 12, MUTED, false);
        actionChip.setBackground(rounded(TILE, 999, BORDER));
        actionChip.setPadding(dp(12), dp(5), dp(12), dp(5));
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        chipLp.setMargins(0, dp(12), 0, 0);
        actionChip.setLayoutParams(chipLp);
        actionChip.setVisibility(View.GONE);
        challengeCard.addView(actionChip);

        confirmButton = primaryButton("Conferma identità");
        confirmButton.setOnClickListener(v -> confirmCurrent());
        challengeCard.addView(confirmButton);

        rejectButton = ghostButton("Rifiuta", RED);
        rejectButton.setOnClickListener(v -> rejectCurrent());
        challengeCard.addView(rejectButton);
        homePage.addView(challengeCard);

        // --- Azioni rapide
        LinearLayout actionsRow = new LinearLayout(this);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        arLp.setMargins(0, dp(14), 0, 0);
        actionsRow.setLayoutParams(arLp);
        Button refresh = smallGhostButton("Controlla richieste");
        refresh.setOnClickListener(v -> fetchPending(true, false));
        actionsRow.addView(refresh);
        View spacer = new View(this);
        spacer.setLayoutParams(new LinearLayout.LayoutParams(dp(12), 1));
        actionsRow.addView(spacer);
        Button test = smallGhostButton("Prova conferma");
        test.setOnClickListener(v -> localTest());
        actionsRow.addView(test);
        homePage.addView(actionsRow);

        // --- Tessere di sintesi verso le sezioni
        homeDoorbellState = text("Stato chiamate", 13, MUTED, false);
        homeIdentityState = text("Impronta o PIN", 13, MUTED, false);
        homePage.addView(tileRow(
                homeTile(R.drawable.ic_bell, "Citofono",
                        homeDoorbellState, () -> selectTab(1)),
                homeTile(R.drawable.ic_grid, "Widget",
                        text("Spesa, rifiuti, promemoria", 13, MUTED, false),
                        () -> selectTab(2))));
        homePage.addView(tileRow(
                homeTile(R.drawable.ic_cart, "Spesa",
                        text("Aggiungi alla lista", 13, MUTED, false),
                        () -> {
                            try {
                                startActivity(new Intent(this,
                                        ShoppingAddActivity.class));
                            } catch (Exception e) {
                                toast("Lista spesa non disponibile.");
                            }
                        }),
                homeTile(R.drawable.ic_fingerprint, "Identità",
                        homeIdentityState, () -> selectTab(3))));

        // ================= Citofono =================
        LinearLayout doorbellCard = card();
        doorbellCard.addView(sectionLabel("Citofono"));
        doorbellSummary = text("", 15, MUTED, false);
        LinearLayout.LayoutParams dsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        dsLp.setMargins(0, dp(10), 0, 0);
        doorbellSummary.setLayoutParams(dsLp);
        doorbellCard.addView(doorbellSummary);
        doorbellRegisterButton = primaryButton(
                "Registra / Riprova token citofono");
        doorbellRegisterButton.setOnClickListener(v -> {
            DoorbellPush.setStatusListener(
                    this::refreshDoorbellStatus);
            DoorbellPush.registerTokenIfPaired(this);
            refreshDoorbellStatus();
        });
        doorbellCard.addView(doorbellRegisterButton);
        doorbellNotificationButton = ghostButton(
                "Attiva notifiche citofono", TEXT);
        doorbellNotificationButton.setOnClickListener(
                v -> requestNotificationPermission());
        doorbellCard.addView(doorbellNotificationButton);
        doorbellPage.addView(doorbellCard);

        // Diagnostica tecnica: richiudibile, chiusa di default.
        LinearLayout diagCard = card();
        LinearLayout diagHeader = new LinearLayout(this);
        diagHeader.setOrientation(LinearLayout.HORIZONTAL);
        diagHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView diagLabel = sectionLabel("Diagnostica");
        diagLabel.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        diagHeader.addView(diagLabel);
        doorbellDiagToggle = text("Mostra", 14, INFO, true);
        diagHeader.addView(doorbellDiagToggle);
        diagHeader.setOnClickListener(v -> setDoorbellDiagExpanded(
                doorbellDiagBody.getVisibility() != View.VISIBLE));
        diagCard.addView(diagHeader);
        doorbellDiagBody = new LinearLayout(this);
        doorbellDiagBody.setOrientation(LinearLayout.VERTICAL);
        doorbellStatus = text("", 15, MUTED, false);
        LinearLayout.LayoutParams dbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        dbLp.setMargins(0, dp(10), 0, 0);
        doorbellStatus.setLayoutParams(dbLp);
        doorbellDiagBody.addView(doorbellStatus);
        diagCard.addView(doorbellDiagBody);
        doorbellPage.addView(diagCard);
        setDoorbellDiagExpanded(false);

        // ================= Widget =================
        LinearLayout widgetCard = card();
        widgetCard.addView(sectionLabel("Widget e shortcut"));
        widgetStatus = text(
                "Widget lista spesa, shortcut, Rifiuti, Promemoria e "
                        + "Casa a colpo d'occhio da mettere in home. "
                        + "Rifiuti/Promemoria/Casa richiedono Habix "
                        + "Confirm 0.1.8 in Home Assistant, con "
                        + "Rifiuti e Promemoria installati. "
                + "Gli shortcut si creano in Home Assistant.",
                15, MUTED, false);
        LinearLayout.LayoutParams wsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        wsLp.setMargins(0, dp(10), 0, 0);
        widgetStatus.setLayoutParams(wsLp);
        widgetCard.addView(widgetStatus);
        widgetShortcutsBox = new LinearLayout(this);
        widgetShortcutsBox.setOrientation(LinearLayout.VERTICAL);
        widgetCard.addView(widgetShortcutsBox);
        Button refreshWidgets = ghostButton("Aggiorna widget", TEXT);
        refreshWidgets.setOnClickListener(v -> refreshWidgetSection());
        widgetCard.addView(refreshWidgets);
        widgetPage.addView(widgetCard);

        LinearLayout widgetListCard = card();
        widgetListCard.addView(sectionLabel("Widget disponibili"));
        TextView widgetList = text(
                "• Shortcut (1×1) e Griglia shortcut\n"
                + "• Spesa\n"
                + "• Rifiuti (4×2)\n"
                + "• Promemoria (4×2)\n"
                + "• Casa a colpo d'occhio (4×2)\n\n"
                + "Per aggiungerli: tieni premuto su uno spazio vuoto "
                + "della schermata Home del telefono → Widget → "
                + "Habix Home.",
                15, MUTED, false);
        LinearLayout.LayoutParams wlLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        wlLp.setMargins(0, dp(10), 0, 0);
        widgetList.setLayoutParams(wlLp);
        widgetListCard.addView(widgetList);
        widgetPage.addView(widgetListCard);

        // ================= Impostazioni =================
        // --- Metodo di conferma identità (impronta o PIN telefono)
        LinearLayout identityCard = card();
        identityCard.addView(sectionLabel("Conferma identità"));
        identityStatus = text("", 15, MUTED, false);
        LinearLayout.LayoutParams idLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        idLp.setMargins(0, dp(10), 0, 0);
        identityStatus.setLayoutParams(idLp);
        identityCard.addView(identityStatus);
        identityCodeField = field(
                "Codice dal pannello Habix Confirm in HA", "");
        identityCard.addView(identityCodeField);
        identityButton = primaryButton("Attiva metodo");
        identityButton.setOnClickListener(v -> activateAuthMethod());
        identityCard.addView(identityButton);
        settingsPage.addView(identityCard);

        // --- Android Auto: cosa mostrare sullo schermo dell'auto
        LinearLayout carCard = card();
        carCard.addView(sectionLabel("Android Auto"));
        carStatus = text(
                "Shortcut e stato casa sullo schermo dell'auto. "
                        + "Un elemento compare solo se Home Assistant "
                        + "ha la sorgente: allarme, basculante, "
                        + "consumo, cancelletto e temperature si "
                        + "scelgono in Home Assistant (pannello Habix "
                        + "Confirm), le luci accese sono contate da "
                        + "sole, i rifiuti arrivano da Rifiuti.",
                15, MUTED, false);
        LinearLayout.LayoutParams carLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        carLp.setMargins(0, dp(10), 0, 0);
        carStatus.setLayoutParams(carLp);
        carCard.addView(carStatus);
        carStateBox = new LinearLayout(this);
        carStateBox.setOrientation(LinearLayout.VERTICAL);
        carCard.addView(carStateBox);
        TextView carShortcutsLabel = sectionLabel(
                "Shortcut in auto (max " + CarPrefs.MAX_SHORTCUTS + ")");
        LinearLayout.LayoutParams cslLp =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        cslLp.setMargins(0, dp(16), 0, 0);
        carShortcutsLabel.setLayoutParams(cslLp);
        carCard.addView(carShortcutsLabel);
        carShortcutsBox = new LinearLayout(this);
        carShortcutsBox.setOrientation(LinearLayout.VERTICAL);
        carCard.addView(carShortcutsBox);
        Button refreshCar = ghostButton("Aggiorna elenco shortcut", TEXT);
        refreshCar.setOnClickListener(v -> refreshWidgetSection());
        carCard.addView(refreshCar);
        settingsPage.addView(carCard);
        refreshCarSection(Widgets.cachedBootstrap(this), "");

        // --- Aggiornamenti
        LinearLayout updateCard = card();
        updateCard.addView(sectionLabel("Aggiornamenti"));
        updateStatus = text("Versione installata " + appVersionName()
                + ". Controllo automatico all'apertura.", 15, MUTED, false);
        LinearLayout.LayoutParams usLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        usLp.setMargins(0, dp(10), 0, 0);
        updateStatus.setLayoutParams(usLp);
        updateCard.addView(updateStatus);
        updateButton = ghostButton("Controlla aggiornamenti", TEXT);
        updateButton.setOnClickListener(v -> {
            if (availableUpdate != null) {
                downloadAndInstallUpdate();
            } else {
                checkForUpdates(true);
            }
        });
        updateCard.addView(updateButton);
        notificationButton = ghostButton(
                "Attiva notifiche aggiornamenti", TEXT);
        notificationButton.setOnClickListener(
                v -> requestNotificationPermission());
        updateCard.addView(notificationButton);
        settingsPage.addView(updateCard);

        // --- Abbinamento (collassato se già abbinato)
        LinearLayout pairingCard = card();
        LinearLayout pairingHeader = new LinearLayout(this);
        pairingHeader.setOrientation(LinearLayout.HORIZONTAL);
        pairingHeader.setGravity(Gravity.CENTER_VERTICAL);
        TextView pairingLabel = sectionLabel("Abbinamento");
        pairingLabel.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        pairingHeader.addView(pairingLabel);
        pairingToggle = text("", 14, INFO, true);
        pairingHeader.addView(pairingToggle);
        pairingHeader.setOnClickListener(v -> setPairingExpanded(
                pairingBody.getVisibility() != View.VISIBLE));
        pairingCard.addView(pairingHeader);

        pairingBody = new LinearLayout(this);
        pairingBody.setOrientation(LinearLayout.VERTICAL);
        pairingBody.addView(fieldLabel("URL Home Assistant"));
        urlField = field("https://…", prefs.getString("ha_url", ""));
        pairingBody.addView(urlField);
        pairingBody.addView(fieldLabel("Nome telefono"));
        nameField = field("Nome dispositivo",
                prefs.getString("device_name", Build.MODEL));
        pairingBody.addView(nameField);
        pairingBody.addView(fieldLabel("Codice di abbinamento"));
        codeField = field("Codice monouso da Home Assistant", "");
        pairingBody.addView(codeField);
        Button pair = primaryButton("Abbina questo telefono");
        pair.setOnClickListener(v -> pair());
        pairingBody.addView(pair);
        pairingCard.addView(pairingBody);
        settingsPage.addView(pairingCard);
        setPairingExpanded(!isPaired());

        // --- Scollega + piè di pagina
        Button unpair = ghostButton("Scollega dispositivo", RED);
        unpair.setOnClickListener(v -> {
            prefs.edit().clear().apply();
            deleteAllKeys();
            currentChallenge = null;
            refreshStatus();
            // Prefs azzerate: anche i widget devono dire "non abbinato".
            Widgets.updateAllViews(this);
            refreshWidgetSection();
            refreshDoorbellStatus();
            showChallenge(null);
            setPairingExpanded(true);
            selectTab(3);
            toast("Dispositivo scollegato. Revoca anche in Home Assistant.");
        });
        settingsPage.addView(unpair);

        TextView footer = text("Habix Home " + appVersionName()
                + " · APK diretto Habix, aggiornamenti verificati per firma",
                12, FAINT, false);
        footer.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams ftLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        ftLp.setMargins(0, dp(20), 0, 0);
        footer.setLayoutParams(ftLp);
        settingsPage.addView(footer);

        // --- Navigazione inferiore
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setBackgroundColor(CARD);
        nav.setPadding(dp(8), dp(8), dp(8), dp(10));
        String[] labels = {"Casa", "Citofono", "Widget", "Impostazioni"};
        int[] icons = {R.drawable.ic_home, R.drawable.ic_bell,
                R.drawable.ic_grid, R.drawable.ic_settings};
        for (int i = 0; i < labels.length; i++) {
            final int tab = i;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            item.setLayoutParams(new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            item.setPadding(0, dp(4), 0, dp(2));
            ImageView icon = new ImageView(this);
            icon.setImageResource(icons[i]);
            icon.setLayoutParams(
                    new LinearLayout.LayoutParams(dp(26), dp(26)));
            item.addView(icon);
            TextView label = text(labels[i], 12, FAINT, false);
            label.setGravity(Gravity.CENTER);
            item.addView(label);
            tabIcons[i] = icon;
            tabLabels[i] = label;
            item.setOnClickListener(v -> selectTab(tab));
            nav.addView(item);
        }
        root.addView(nav);

        setContentView(root);
        int initial = prefs.getInt("ui_tab", 0);
        selectTab(initial >= 0 && initial < 4 ? initial : 0);
        showChallenge(null);
    }

    private void setDoorbellDiagExpanded(boolean expanded) {
        if (doorbellDiagBody == null) {
            return;
        }
        doorbellDiagBody.setVisibility(
                expanded ? View.VISIBLE : View.GONE);
        doorbellDiagToggle.setText(expanded ? "Nascondi" : "Mostra");
    }

    private void setPairingExpanded(boolean expanded) {
        if (pairingBody == null) {
            return;
        }
        pairingBody.setVisibility(expanded ? View.VISIBLE : View.GONE);
        pairingToggle.setText(expanded ? "Nascondi" : "Mostra");
    }

    protected void toast(String msg) {
        main.post(() -> {
            if (messageView == null) {
                return;
            }
            messageView.setText(msg);
            messageView.setVisibility(
                    msg == null || msg.isEmpty() ? View.GONE : View.VISIBLE);
        });
    }

    protected boolean isPaired() {
        return prefs.getString("device_token", null) != null
                && prefs.getString("ha_url", null) != null;
    }

    private String haHost() {
        String url = prefs.getString("ha_url", "");
        try {
            String host = Uri.parse(url).getHost();
            return host == null ? url : host;
        } catch (Exception e) {
            return url;
        }
    }

    private void refreshStatus() {
        refreshIdentity();
        main.post(() -> {
            if (statusDot == null) {
                return;
            }
            if (isPaired()) {
                statusDot.setBackground(rounded(GREEN, 999, 0));
                statusTitle.setText("Telefono abbinato");
                statusSub.setText(prefs.getString("device_name", "Telefono")
                        + " · " + haHost());
            }
            if (homeIdentityState != null) {
                String method = registeredAuthMethod();
                homeIdentityState.setText(method == null
                        ? "Da abbinare"
                        : methodLabel(method) + " attiva");
            }
            if (!isPaired()) {
                statusDot.setBackground(rounded(WARN, 999, 0));
                statusTitle.setText("Non abbinato");
                statusSub.setText(
                        "Genera un codice in Home Assistant e abbina in Impostazioni.");
            }
        });
    }

    private void showChallenge(JSONObject ch) {
        currentChallenge = ch;
        main.post(() -> {
            if (challengeTitle == null) {
                return;
            }
            if (ch == null) {
                challengeTitle.setText("Nessuna richiesta in attesa.");
                challengeDesc.setText(
                        "Quando Home Assistant chiede una conferma, arriva "
                        + "qui e il prompt di identità si apre da solo.");
                actionChip.setVisibility(View.GONE);
                confirmButton.setEnabled(false);
                confirmButton.setAlpha(0.45f);
                rejectButton.setEnabled(false);
                rejectButton.setAlpha(0.45f);
            } else {
                if (!isTransparentConfirm()) {
                    selectTab(0);
                }
                challengeTitle.setText(
                        ch.optString("title", "Conferma richiesta"));
                String desc = ch.optString("description", "");
                challengeDesc.setText(desc.isEmpty()
                        ? "Conferma la tua identità per approvare." : desc);
                String action = ch.optString("action_id", "");
                actionChip.setText(action);
                actionChip.setVisibility(
                        action.isEmpty() ? View.GONE : View.VISIBLE);
                confirmButton.setEnabled(true);
                confirmButton.setAlpha(1f);
                rejectButton.setEnabled(true);
                rejectButton.setAlpha(1f);
            }
        });
    }

    private void handleIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        if (ACTION_INSTALL_RESULT.equals(intent.getAction())) {
            handleInstallResult(intent);
            return;
        }
        if (intent.getBooleanExtra(
                UpdateCheckJobService.EXTRA_OPEN_UPDATE, false)
                && !isTransparentConfirm()) {
            // Tocco sulla notifica aggiornamento: controllo subito e
            // sezione Aggiornamenti in evidenza.
            returnToCaller = false;
            checkForUpdates(true);
            if (!isTransparentConfirm()) {
                selectTab(3);
            }
        }
        Uri data = intent.getData();
        if (Intent.ACTION_MAIN.equals(intent.getAction())) {
            returnToCaller = false;
            wantedChallengeId = null;
        }
        if (data != null && "habixconfirm".equals(data.getScheme())) {
            // Deep link dalla notifica: ricorda quale richiesta aprire e
            // accendi/mostra la schermata anche da telefono bloccato;
            // la firma resta protetta dal metodo registrato.
            wantedChallengeId = data.getLastPathSegment();
            returnToCaller = true;
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
    }

    // ------------------------------------------------- identità e Keystore

    private String biometricStatus() {
      try {
        if (Build.VERSION.SDK_INT >= 29) {
            BiometricManager manager = getSystemService(BiometricManager.class);
            if (manager == null) {
                return "unknown";
            }
            int result = manager.canAuthenticate(
                    BiometricManager.Authenticators.BIOMETRIC_STRONG);
            switch (result) {
                case BiometricManager.BIOMETRIC_SUCCESS:
                    return "available";
                case BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED:
                    return "none_enrolled";
                case BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE:
                    return "no_hardware";
                case BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE:
                case BiometricManager.BIOMETRIC_ERROR_SECURITY_UPDATE_REQUIRED:
                    return "unavailable";
                default:
                    return "unknown";
            }
        }
        // Android 9: niente BiometricManager, usa FingerprintManager.
        try {
            FingerprintManager manager =
                    getSystemService(FingerprintManager.class);
            if (manager == null || !manager.isHardwareDetected()) {
                return "no_hardware";
            }
            return manager.hasEnrolledFingerprints()
                    ? "available" : "none_enrolled";
        } catch (Exception e) {
            return "unknown";
        }
      } catch (Exception e) {
        return "unknown";
      }
    }

    private boolean deviceCredentialUsable() {
        // Il PIN legato a ogni firma (AUTH_DEVICE_CREDENTIAL con
        // validità 0) esiste da Android 11: su Android 9/10 una
        // chiave con validità temporale potrebbe firmare senza
        // chiedere il PIN a ogni conferma, quindi non la usiamo.
        if (Build.VERSION.SDK_INT < 30) {
            return false;
        }
        KeyguardManager keyguard = getSystemService(KeyguardManager.class);
        return keyguard != null && keyguard.isDeviceSecure();
    }

    /**
     * Metodo da usare ora: impronta se disponibile; PIN solo se
     * l'impronta è assente o non registrata. Se la biometria è
     * temporaneamente non disponibile/sconosciuta non si degrada a
     * PIN: si resta sul metodo già registrato (o nessuno, prima
     * dell'abbinamento) e il prompt/guida dirà di riprovare.
     */
    private String preferredAuthMethod() {
        String status = biometricStatus();
        if ("available".equals(status)) {
            return METHOD_BIOMETRIC;
        }
        if (("none_enrolled".equals(status)
                || "no_hardware".equals(status))
                && deviceCredentialUsable()) {
            return METHOD_DEVICE_CREDENTIAL;
        }
        if ("unavailable".equals(status) || "unknown".equals(status)) {
            return registeredAuthMethod();
        }
        return null;
    }

    private JSONObject authCapabilities() throws Exception {
        return new JSONObject()
                .put("biometric_status", biometricStatus())
                .put("device_credential_available",
                        deviceCredentialUsable())
                .put("app_version", appVersionName());
    }

    private String methodLabel(String method) {
        return METHOD_DEVICE_CREDENTIAL.equals(method)
                ? "PIN del telefono" : "Impronta";
    }

    /** Metodo registrato in HA; telefoni vecchi = impronta storica. */
    private String registeredAuthMethod() {
        if (!isPaired()) {
            return null;
        }
        String method = prefs.getString("auth_method", METHOD_BIOMETRIC);
        return METHOD_DEVICE_CREDENTIAL.equals(method)
                ? METHOD_DEVICE_CREDENTIAL : METHOD_BIOMETRIC;
    }

    private String registeredKeyAlias() {
        return prefs.getString("auth_key_alias", KEY_ALIAS);
    }

    private void refreshIdentity() {
        if (identityStatus == null) {
            return;
        }
        main.post(() -> {
          try {
            if (identityStatus == null) {
                return;
            }
            String preferred = preferredAuthMethod();
            String registered = registeredAuthMethod();
            boolean showActivation = false;
            if (!isPaired()) {
                identityStatus.setText(preferred == null
                        ? "Nessun metodo disponibile: registra "
                                + "un'impronta oppure imposta PIN, segno "
                                + "o password del telefono, poi abbina."
                        : "All'abbinamento verrà registrato: "
                                + methodLabel(preferred) + ".");
            } else if (preferred == null) {
                identityStatus.setText("Metodo registrato: "
                        + methodLabel(registered)
                        + ", ma ora non è disponibile. Registra "
                        + "un'impronta oppure imposta PIN/segno/password"
                        + (Build.VERSION.SDK_INT < 30
                                ? " (il PIN richiede Android 11+)" : "")
                        + ", poi genera un codice nel pannello Habix "
                        + "Confirm in HA e attiva il metodo qui.");
                showActivation = true;
            } else if (preferred.equals(registered)) {
                identityStatus.setText("Metodo attivo: "
                        + methodLabel(registered) + ".");
            } else {
                identityStatus.setText("Metodo attivo: "
                        + methodLabel(registered)
                        + ", ma ora è disponibile "
                        + methodLabel(preferred)
                        + ". Genera un codice nel pannello Habix Confirm "
                        + "in HA e attivalo qui: la vecchia chiave verrà "
                        + "sostituita, mai in silenzio.");
                showActivation = true;
            }
            identityCodeField.setVisibility(
                    showActivation && preferred != null
                            ? View.VISIBLE : View.GONE);
            identityButton.setVisibility(
                    showActivation && preferred != null
                            ? View.VISIBLE : View.GONE);
            if (preferred != null) {
                identityButton.setText("Attiva " + methodLabel(preferred));
            }
            if (confirmButton != null) {
                confirmButton.setText(registered == null
                        ? "Conferma identità"
                        : "Conferma con " + methodLabel(registered)
                                .toLowerCase());
            }
          } catch (Exception ignored) {
            // Stato identità non leggibile: UI resta aperta.
          }
        });
    }

    private void generateKey(String alias, String method) throws Exception {
        KeyGenParameterSpec.Builder spec = new KeyGenParameterSpec.Builder(
                alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(true)
                // Solo la chiave impronta si invalida con una nuova
                // impronta registrata; la chiave PIN viene sostituita
                // esplicitamente con codice HA quando l'impronta
                // diventa disponibile (l'app blocca il PIN da allora).
                .setInvalidatedByBiometricEnrollment(
                        METHOD_BIOMETRIC.equals(method));
        if (Build.VERSION.SDK_INT >= 30) {
            spec.setUserAuthenticationParameters(0,
                    METHOD_DEVICE_CREDENTIAL.equals(method)
                            ? KeyProperties.AUTH_DEVICE_CREDENTIAL
                            : KeyProperties.AUTH_BIOMETRIC_STRONG);
        } else if (METHOD_BIOMETRIC.equals(method)) {
            spec.setUserAuthenticationValidityDurationSeconds(-1);
        } else {
            throw new Exception(
                    "PIN del telefono richiede Android 11 o successivo");
        }
        KeyPairGenerator gen = KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
        gen.initialize(spec.build());
        gen.generateKeyPair();
    }

    private String candidateAlias(String method) {
        return "habix_confirm_" + method + "_"
                + System.currentTimeMillis();
    }

    private void deleteKeyAlias(String alias) {
        if (alias == null) {
            return;
        }
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(alias)) {
                ks.deleteEntry(alias);
            }
        } catch (Exception ignored) {
        }
    }

    private void deleteOtherKeys(String keepAlias) {
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            Enumeration<String> aliases = ks.aliases();
            while (aliases.hasMoreElements()) {
                String alias = aliases.nextElement();
                if (alias.startsWith("habix_confirm")
                        && !alias.equals(keepAlias)) {
                    ks.deleteEntry(alias);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void deleteAllKeys() {
        deleteOtherKeys(null);
    }

    private String publicKeyBase64(String alias) throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        PublicKey pub = ks.getCertificate(alias).getPublicKey();
        return Base64.encodeToString(pub.getEncoded(), Base64.NO_WRAP);
    }

    private PrivateKey privateKey(String alias) throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        return (PrivateKey) ks.getKey(alias, null);
    }

    private boolean keyExists(String alias) {
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            return ks.containsAlias(alias);
        } catch (Exception e) {
            return false;
        }
    }

    /** Attiva il metodo ora disponibile su telefono già abbinato. */
    private void activateAuthMethod() {
        if (!isPaired()) {
            toast("Prima abbina il telefono.");
            return;
        }
        String method = preferredAuthMethod();
        String code = identityCodeField.getText().toString().trim();
        if (method == null) {
            toast("Registra un'impronta oppure imposta PIN/segno/"
                    + "password del telefono, poi riprova.");
            return;
        }
        if (code.isEmpty()) {
            toast("Genera un codice nel pannello Habix Confirm in HA "
                    + "e inseriscilo qui.");
            return;
        }
        toast("Attivazione " + methodLabel(method) + "…");
        inBackground(() -> {
            String alias = candidateAlias(method);
            try {
                generateKey(alias, method);
                JSONObject body = new JSONObject()
                        .put("code", code)
                        .put("public_key", publicKeyBase64(alias))
                        .put("auth_method", method)
                        .put("capabilities", authCapabilities());
                http("POST", "/api/habix_confirm/auth-key", body, true);
                prefs.edit().putString("auth_method", method)
                        .putString("auth_key_alias", alias).apply();
                deleteOtherKeys(alias);
                identityCodeField.post(() -> identityCodeField.setText(""));
                refreshIdentity();
                toast(methodLabel(method) + " attivo ✓");
            } catch (Exception e) {
                deleteKeyAlias(alias);
                toast("Attivazione fallita: " + e.getMessage());
            }
        });
    }

    /** Firma dopo conferma identità; callback su thread principale. */
    private interface SignCallback {
        void onSigned(String signatureBase64, String authMethod);
        /** userCancelled: annullamento dal prompt di sistema. */
        void onError(String message, boolean userCancelled);
    }

    private void signWithIdentity(String title, byte[] payload,
                                  JSONArray allowedMethods,
                                  SignCallback cb) {
        String registered = registeredAuthMethod();
        String preferred = preferredAuthMethod();
        if (registered == null) {
            cb.onError("Telefono non abbinato: apri Habix Home "
                    + "e abbinalo.", false);
            return;
        }
        if (preferred == null) {
            cb.onError("Nessun metodo disponibile: registra "
                    + "un'impronta oppure imposta PIN/segno/password "
                    + "del telefono, poi attiva il metodo in Habix "
                    + "Confirm con un codice dal pannello HA.", false);
            return;
        }
        if (!preferred.equals(registered)) {
            cb.onError("Metodo da aggiornare: ora è disponibile "
                    + methodLabel(preferred)
                    + ". Apri Habix Home, genera un codice nel "
                    + "pannello HA e attiva "
                    + methodLabel(preferred) + ".", false);
            return;
        }
        if (allowedMethods != null) {
            boolean allowed = false;
            for (int i = 0; i < allowedMethods.length(); i++) {
                if (registered.equals(allowedMethods.optString(i))) {
                    allowed = true;
                }
            }
            if (!allowed) {
                cb.onError("Home Assistant non consente il metodo "
                        + methodLabel(registered)
                        + " per questo telefono: attivalo di nuovo "
                        + "con un codice dal pannello HA.", false);
                return;
            }
        }
        String alias = registeredKeyAlias();
        if (!keyExists(alias)) {
            cb.onError("Chiave di conferma non disponibile: apri "
                    + "Habix Home e attiva di nuovo il metodo con "
                    + "un codice dal pannello HA.", false);
            return;
        }
        signWithMethod(title, payload, registered, alias, cb);
    }

    private void signWithMethod(String title, byte[] payload,
                                String method, String alias,
                                SignCallback cb) {
        if (promptShowing) {
            return;
        }
        promptShowing = true;
        try {
            Signature signature = Signature.getInstance("SHA256withECDSA");
            signature.initSign(privateKey(alias));
            Executor executor = r -> main.post(r);
            BiometricPrompt.Builder builder =
                    new BiometricPrompt.Builder(this)
                            .setTitle(title)
                            .setSubtitle(METHOD_DEVICE_CREDENTIAL
                                    .equals(method)
                                    ? "Inserisci PIN, segno o password "
                                            + "del telefono"
                                    : "Tocca il sensore di impronta");
            if (Build.VERSION.SDK_INT >= 30) {
                builder.setAllowedAuthenticators(
                        METHOD_DEVICE_CREDENTIAL.equals(method)
                                ? BiometricManager.Authenticators
                                        .DEVICE_CREDENTIAL
                                : BiometricManager.Authenticators
                                        .BIOMETRIC_STRONG);
            }
            if (METHOD_BIOMETRIC.equals(method)) {
                // Con DEVICE_CREDENTIAL Android vieta il pulsante
                // negativo: annullamento da sistema/indietro.
                builder.setNegativeButton("Annulla", executor,
                        (dialog, which) -> {
                            promptShowing = false;
                            cb.onError("Annullato.", true);
                        });
            }
            BiometricPrompt prompt = builder.build();
            prompt.authenticate(
                    new BiometricPrompt.CryptoObject(signature),
                    new CancellationSignal(),
                    executor,
                    new BiometricPrompt.AuthenticationCallback() {
                        @Override
                        public void onAuthenticationSucceeded(
                                BiometricPrompt.AuthenticationResult result) {
                            try {
                                promptShowing = false;
                                Signature s = result.getCryptoObject()
                                        .getSignature();
                                s.update(payload);
                                cb.onSigned(Base64.encodeToString(
                                        s.sign(), Base64.NO_WRAP), method);
                            } catch (Exception e) {
                                cb.onError("Firma fallita: "
                                        + e.getMessage(), false);
                            }
                        }

                        @Override
                        public void onAuthenticationError(
                                int code, CharSequence msg) {
                            promptShowing = false;
                            boolean cancelled = code
                                    == BiometricPrompt
                                            .BIOMETRIC_ERROR_USER_CANCELED
                                    || code == BiometricPrompt
                                            .BIOMETRIC_ERROR_CANCELED;
                            if (cancelled) {
                                cb.onError("Annullato.", true);
                            } else if (code == BiometricPrompt
                                            .BIOMETRIC_ERROR_NO_BIOMETRICS
                                    || code == BiometricPrompt
                                            .BIOMETRIC_ERROR_HW_NOT_PRESENT
                                    || code == BiometricPrompt
                                            .BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL) {
                                cb.onError("Metodo non disponibile: "
                                        + "registra un'impronta oppure "
                                        + "imposta PIN/segno/password del "
                                        + "telefono, poi attiva il metodo "
                                        + "in Habix Home con un codice "
                                        + "dal pannello HA.", false);
                            } else if (code == BiometricPrompt
                                            .BIOMETRIC_ERROR_LOCKOUT
                                    || code == BiometricPrompt
                                            .BIOMETRIC_ERROR_LOCKOUT_PERMANENT) {
                                cb.onError("Troppi tentativi: aspetta "
                                        + "oppure sblocca il telefono e "
                                        + "riprova.", false);
                            } else {
                                cb.onError("Conferma non riuscita: "
                                        + msg, false);
                            }
                        }
                    });
        } catch (Exception e) {
            promptShowing = false;
            cb.onError("Chiave non disponibile (nuova impronta "
                    + "registrata? attiva di nuovo il metodo in Habix "
                    + "Confirm con un codice dal pannello HA): "
                    + e.getMessage(), false);
        }
    }

    // ---------------------------------------------------------------- HTTP

    private JSONObject http(String method, String path, JSONObject body,
                            boolean withToken) throws Exception {
        String base = prefs.getString("ha_url", "");
        URL url = new URL(base + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("Content-Type", "application/json");
        if (withToken) {
            conn.setRequestProperty("Authorization",
                    "Bearer " + prefs.getString("device_token", ""));
        }
        if (body != null) {
            conn.setDoOutput(true);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 300
                ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder sb = new StringBuilder();
        if (in != null) {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line);
                }
            }
        }
        JSONObject json = sb.length() == 0
                ? new JSONObject() : new JSONObject(sb.toString());
        if (code < 200 || code >= 300) {
            throw new Exception("HA ha risposto " + code + ": "
                    + json.optString("error", sb.toString()));
        }
        return json;
    }

    private void inBackground(Runnable r) {
        new Thread(r).start();
    }

    // -------------------------------------------------------------- Azioni

    private void pair() {
        String url = urlField.getText().toString().trim()
                .replaceAll("/+$", "");
        String code = codeField.getText().toString().trim();
        String name = nameField.getText().toString().trim();
        if (url.isEmpty() || code.isEmpty()) {
            toast("Inserisci URL Home Assistant e codice di abbinamento.");
            return;
        }
        String method = preferredAuthMethod();
        if (method == null) {
            toast("Nessun metodo disponibile: registra un'impronta "
                    + "oppure imposta PIN/segno/password del telefono"
                    + (Build.VERSION.SDK_INT < 30
                            ? " (il PIN richiede Android 11+)" : "")
                    + ", poi abbina.");
            return;
        }
        prefs.edit().putString("ha_url", url)
                .putString("device_name", name).apply();
        toast("Abbinamento in corso…");
        inBackground(() -> {
            String alias = candidateAlias(method);
            try {
                // Chiave candidata: se il codice è sbagliato/scaduto,
                // l'eventuale abbinamento precedente resta intatto.
                generateKey(alias, method);
                JSONObject body = new JSONObject()
                        .put("code", code)
                        .put("device_name", name)
                        .put("public_key", publicKeyBase64(alias))
                        .put("auth_method", method)
                        .put("capabilities", authCapabilities());
                JSONObject res = http("POST", "/api/habix_confirm/pair",
                        body, false);
                prefs.edit()
                        .putString("device_id", res.getString("device_id"))
                        .putString("device_token",
                                res.getString("device_token"))
                        .putString("auth_method", method)
                        .putString("auth_key_alias", alias)
                        .apply();
                deleteOtherKeys(alias);
                codeField.post(() -> codeField.setText(""));
                main.post(() -> {
                    refreshStatus();
                    setPairingExpanded(false);
                });
                runOptional(() -> DoorbellPush
                        .registerTokenIfPaired(this));
                toast("Telefono abbinato. Conferma con "
                        + methodLabel(method).toLowerCase() + ".");
                refreshWidgetSection();
                fetchPending(true, true);
            } catch (Exception e) {
                deleteKeyAlias(alias);
                toast("Abbinamento fallito: " + e.getMessage());
            }
        });
    }

    /**
     * Controlla le richieste pendenti.
     *
     * @param autoPrompt se true e c'è una richiesta nuova, apre subito
     *                   il prompt identità senza toccare "Conferma"
     * @param quiet      se true (controlli automatici) non disturba con
     *                   messaggi di stato a ogni giro
     */
    private void fetchPending(boolean autoPrompt, boolean quiet) {
        if (!isPaired()) {
            if (isTransparentConfirm()) {
                handleFlowError("Telefono non abbinato: apri Habix "
                        + "Confirm e abbinalo.", null);
            } else if (!quiet) {
                toast("Prima abbina il telefono.");
            }
            return;
        }
        synchronized (this) {
            if (fetchInFlight) {
                return;
            }
            fetchInFlight = true;
        }
        inBackground(() -> {
            try {
                JSONObject res = http("GET",
                        "/api/habix_confirm/challenges/pending", null, true);
                JSONArray list = res.optJSONArray("challenges");
                JSONObject chosen = null;
                if (list != null) {
                    for (int i = 0; i < list.length(); i++) {
                        JSONObject item = list.getJSONObject(i);
                        if (chosen == null) {
                            chosen = item;
                        }
                        if (wantedChallengeId != null && wantedChallengeId
                                .equals(item.optString("challenge_id"))) {
                            chosen = item;
                            break;
                        }
                    }
                }
                if (chosen != null) {
                    showChallenge(chosen);
                    String id = chosen.optString("challenge_id");
                    if (autoPrompt && resumed && !promptShowing
                            && !id.equals(autoPromptedChallengeId)) {
                        // Una sola apertura automatica per richiesta:
                        // se l'utente annulla, la richiesta viene
                        // rifiutata in HA e l'app si chiude.
                        autoPromptedChallengeId = id;
                        if (!isTransparentConfirm()) {
                            toast("Conferma la tua identità…");
                        }
                        main.postDelayed(this::confirmCurrent, 350);
                    } else if (!quiet) {
                        toast("Richiesta in attesa di conferma.");
                    }
                } else {
                    showChallenge(null);
                    autoPromptedChallengeId = null;
                    boolean wantedGone = returnToCaller
                            && wantedChallengeId != null;
                    wantedChallengeId = null;
                    if (wantedGone) {
                        // Aperta per una sfida già chiusa/scaduta:
                        // torna subito all'app chiamante.
                        closeAndReturn(
                                "Richiesta non più attiva.");
                    } else if (!quiet) {
                        toast("Nessuna richiesta in attesa.");
                    }
                }
            } catch (Exception e) {
                if (isTransparentConfirm()) {
                    handleFlowError("Controllo richieste fallito: "
                            + e.getMessage(), null);
                } else if (!quiet) {
                    toast("Controllo fallito: " + e.getMessage());
                }
            } finally {
                synchronized (this) {
                    fetchInFlight = false;
                }
            }
        });
    }

    private byte[] canonicalPayload(JSONObject ch) {
        String payload = "habix-confirm-v1\n"
                + ch.optString("challenge_id") + "\n"
                + ch.optString("nonce") + "\n"
                + ch.optString("action_id") + "\n"
                + ch.optString("context_hash") + "\n"
                + ch.optString("expires_at");
        return payload.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Richiesta conclusa (confermata, rifiutata o annullata): breve
     * conferma visiva, poi l'app si chiude proprio — rimossa anche
     * dalle recenti — e si torna a Home Assistant o all'app che era
     * sotto, sia che Habix Home sia stata aperta da deep link
     * (pannello/notifica) sia a mano dall'icona.
     */
    protected void closeAndReturn(String message) {
        // Da HA (trasparente) niente messaggio in-app: si chiude
        // subito e l'esito lo mostra Home Assistant. A mano, breve
        // conferma visiva prima della chiusura.
        if (!isTransparentConfirm()) {
            toast(message);
        }
        resumed = false;
        main.removeCallbacks(pollRunnable);
        main.postDelayed(() -> {
            if (!isFinishing() && !isDestroyed()) {
                finishAndRemoveTask();
            }
        }, isTransparentConfirm() ? 200 : 600);
    }

    private void confirmCurrent() {
      try {
        JSONObject ch = currentChallenge;
        if (ch == null) {
            return;
        }
        signWithIdentity(ch.optString("title", "Conferma richiesta"),
                canonicalPayload(ch),
                ch.optJSONArray("auth_methods"), new SignCallback() {
                    @Override
                    public void onSigned(String signatureBase64,
                                         String authMethod) {
                        inBackground(() -> {
                            try {
                                JSONObject body = new JSONObject()
                                        .put("challenge_id",
                                                ch.optString("challenge_id"))
                                        .put("signature", signatureBase64)
                                        .put("auth_method", authMethod);
                                http("POST", "/api/habix_confirm/respond",
                                        body, true);
                                showChallenge(null);
                                closeAndReturn("Confermato con "
                                        + methodLabel(authMethod)
                                                .toLowerCase() + " ✓");
                            } catch (Exception e) {
                                handleFlowError(
                                        "Invio conferma fallito: "
                                        + e.getMessage(), null);
                            }
                        });
                    }

                    @Override
                    public void onError(String message,
                                        boolean userCancelled) {
                        if (userCancelled) {
                            // Annullata la conferma: rifiuta la richiesta
                            // in HA (così il pannello non resta in attesa
                            // fino a scadenza e la notifica sparisce) e
                            // chiuditi, tornando a Home Assistant.
                            rejectAndClose(ch, "Conferma annullata.");
                        } else {
                            handleFlowError(message, ch);
                        }
                    }
                });
      } catch (Exception e) {
        handleFlowError("Conferma non avviata: " + e.getMessage(),
                currentChallenge);
      }
    }

    /** Rifiuta la richiesta in HA e chiude l'app in ogni caso:
     *  se la rete non risponde, la sfida scade da sola in HA. */
    protected void rejectAndClose(JSONObject ch, String message) {
        inBackground(() -> {
            try {
                JSONObject body = new JSONObject()
                        .put("challenge_id", ch.optString("challenge_id"));
                http("POST", "/api/habix_confirm/reject", body, true);
            } catch (Exception ignored) {
            }
            showChallenge(null);
            closeAndReturn(message);
        });
    }

    private void rejectCurrent() {
        JSONObject ch = currentChallenge;
        if (ch == null) {
            return;
        }
        inBackground(() -> {
            try {
                JSONObject body = new JSONObject()
                        .put("challenge_id", ch.optString("challenge_id"));
                http("POST", "/api/habix_confirm/reject", body, true);
                showChallenge(null);
                closeAndReturn("Richiesta rifiutata.");
            } catch (Exception e) {
                handleFlowError("Rifiuto fallito: " + e.getMessage(),
                        null);
            }
        });
    }

    private void localTest() {
        String payload = "habix-confirm-test";
        if (isPaired()) {
            signWithIdentity("Prova conferma identità",
                    payload.getBytes(StandardCharsets.UTF_8), null,
                    new SignCallback() {
                        @Override
                        public void onSigned(String signatureBase64,
                                             String authMethod) {
                            toast(methodLabel(authMethod)
                                    + " OK: firma generata sul telefono ✓");
                        }

                        @Override
                        public void onError(String message,
                                            boolean userCancelled) {
                            toast(message);
                        }
                    });
            return;
        }
        String method = preferredAuthMethod();
        if (method == null) {
            toast("Nessun metodo disponibile: registra un'impronta "
                    + "oppure imposta PIN/segno/password del telefono.");
            return;
        }
        String alias = candidateAlias(method);
        try {
            generateKey(alias, method);
        } catch (Exception e) {
            toast("Prova non riuscita: " + e.getMessage());
            return;
        }
        signWithMethod("Prova conferma identità",
                payload.getBytes(StandardCharsets.UTF_8), method, alias,
                new SignCallback() {
                    @Override
                    public void onSigned(String signatureBase64,
                                         String authMethod) {
                        deleteKeyAlias(alias);
                        toast(methodLabel(authMethod)
                                + " OK: firma generata sul telefono ✓");
                    }

                    @Override
                    public void onError(String message,
                                        boolean userCancelled) {
                        deleteKeyAlias(alias);
                        toast(message);
                    }
                });
    }

    // ------------------------------------------------- Widget e shortcut

    /**
     * Stato backend Habix Shortcuts + shortcut disponibili, e
     * aggiornamento dei widget. Backend assente o rete giù: lo dice
     * onestamente e mostra gli ultimi dati noti, senza disturbare
     * abbinamento, conferma identità e aggiornamenti.
     */
    private void refreshWidgetSection() {
        if (widgetStatus == null) {
            return;
        }
        Widgets.updateAllViews(this);
        if (!isPaired()) {
            widgetStatus.setText("Abbina il telefono per usare i widget "
                    + "lista spesa e shortcut.");
            widgetShortcutsBox.removeAllViews();
            refreshCarSection(null, "Telefono non abbinato.");
            return;
        }
        inBackground(() -> {
            try {
                try {
                    HomeWidgets.storeHome(this, HabixApi.home(this));
                } catch (HabixApi.ApiException homeError) {
                    HomeWidgets.storeHomeError(this, homeError.code);
                } catch (Exception homeError) {
                    HomeWidgets.storeHomeError(this, 0);
                }
                JSONObject boot = HabixApi.bootstrap(this);
                Widgets.storeBootstrap(this, boot);
                Widgets.updateAllViews(this);
                main.post(() -> showWidgetSection(boot, ""));
            } catch (HabixApi.ApiException e) {
                prefs.edit().putString("shortcuts_bootstrap_error",
                        e.code == 404 ? "unavailable" : "stale").apply();
                Widgets.updateAllViews(this);
                JSONObject cached = Widgets.cachedBootstrap(this);
                main.post(() -> showWidgetSection(cached,
                        e.code == 404
                                ? "Habix Shortcuts non disponibile in "
                                + "Home Assistant."
                                : "Home Assistant non raggiungibile: "
                                + e.getMessage()));
            } catch (Exception e) {
                prefs.edit().putString("shortcuts_bootstrap_error",
                        "stale").apply();
                Widgets.updateAllViews(this);
                JSONObject cached = Widgets.cachedBootstrap(this);
                main.post(() -> showWidgetSection(cached,
                        "Home Assistant non raggiungibile: "
                                + e.getMessage()));
            }
        });
    }

    // ------------------------------------------------------ Android Auto

    /** Riga con interruttore per la sezione Auto. */
    private LinearLayout carToggleRow(String label, boolean checked,
                                      java.util.function.Consumer<Boolean>
                                              onChange) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(8), 0, 0);
        row.setLayoutParams(lp);
        TextView text = text(label, 15, TEXT, false);
        text.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(text);
        Switch toggle = new Switch(this);
        toggle.setChecked(checked);
        toggle.setOnCheckedChangeListener(
                (button, isChecked) -> onChange.accept(isChecked));
        row.addView(toggle);
        row.setOnClickListener(v -> toggle.setChecked(!toggle.isChecked()));
        return row;
    }

    /**
     * Sezione Auto in Impostazioni: interruttori elementi di stato
     * (tutti attivi di default, mostrati in auto solo se la sorgente
     * esiste in Home Assistant) e scelta shortcut dal bootstrap
     * (default: primi 6; scelta salvata sul telefono).
     */
    private void refreshCarSection(JSONObject boot, String problem) {
        if (carStateBox == null || carShortcutsBox == null) {
            return;
        }
        main.post(() -> {
            if (carStateBox == null) {
                return;
            }
            String[][] stateLabels = {
                    {CarPrefs.ALARM, "Allarme"},
                    {CarPrefs.LIGHTS, "Luci accese"},
                    {CarPrefs.POWER, "Consumo"},
                    {CarPrefs.GARAGE, "Basculante"},
                    {CarPrefs.GATE, "Cancelletto"},
                    {CarPrefs.TEMPERATURES, "Temperature"},
                    {CarPrefs.WASTE, "Rifiuti"},
            };
            carStateBox.removeAllViews();
            for (String[] entry : stateLabels) {
                String key = entry[0];
                carStateBox.addView(carToggleRow(entry[1],
                        CarPrefs.showState(this, key),
                        checked -> CarPrefs.setShowState(
                                this, key, checked)));
            }
            carShortcutsBox.removeAllViews();
            JSONArray shortcuts = boot == null ? null
                    : boot.optJSONArray("shortcuts");
            if (!isPaired()) {
                carShortcutsBox.addView(text(
                        "Abbina il telefono per scegliere gli shortcut.",
                        14, MUTED, false));
                return;
            }
            if (shortcuts == null || shortcuts.length() == 0) {
                carShortcutsBox.addView(text(
                        problem.isEmpty()
                                ? "Nessuno shortcut ancora: creane uno "
                                        + "in Home Assistant."
                                : problem,
                        14, MUTED, false));
                return;
            }
            int selected = CarPrefs.selectedShortcutIds(
                    this, shortcuts).size();
            TextView summary = text(
                    selected + " di " + CarPrefs.MAX_SHORTCUTS
                            + " scelti per l'auto."
                            + (problem.isEmpty() ? ""
                                    : " " + problem
                                            + " Ultimi dati noti."),
                    14, MUTED, false);
            LinearLayout.LayoutParams sumLp =
                    new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT);
            sumLp.setMargins(0, dp(8), 0, 0);
            summary.setLayoutParams(sumLp);
            carShortcutsBox.addView(summary);
            for (int i = 0; i < shortcuts.length(); i++) {
                JSONObject item = shortcuts.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                String id = item.optString("id", "");
                if (id.isEmpty()) {
                    continue;
                }
                String label = item.optString("name", "Shortcut")
                        + (item.optBoolean(
                                "requires_fingerprint", false)
                                ? " · conferma identità" : "");
                carShortcutsBox.addView(carToggleRow(label,
                        CarPrefs.isShortcutSelected(this, id, shortcuts),
                        checked -> {
                            if (!CarPrefs.toggleShortcut(
                                    this, id, shortcuts)) {
                                toast("Massimo " + CarPrefs.MAX_SHORTCUTS
                                        + " shortcut in auto: "
                                        + "deselezionane uno prima.");
                            }
                            refreshCarSection(boot, problem);
                        }));
            }
        });
    }

    private void showWidgetSection(JSONObject boot, String problem) {
        refreshCarSection(boot, problem);
        if (widgetStatus == null) {
            return;
        }
        widgetShortcutsBox.removeAllViews();
        if (boot == null) {
            widgetStatus.setText(problem.isEmpty()
                    ? "Nessun dato dai widget finora."
                    : problem);
            return;
        }
        StringBuilder sb = new StringBuilder();
        if (!problem.isEmpty()) {
            sb.append(problem).append(" Ultimi dati noti:\n");
        }
        JSONObject shopping = boot.optJSONObject("shopping");
        if (shopping != null
                && shopping.optBoolean("available", false)) {
            String title = shopping.optString("title", "Lista spesa");
            sb.append(title.isEmpty() ? "Lista spesa" : title)
                    .append(": ").append(shopping.optInt("count", 0))
                    .append(" da prendere.");
        } else {
            sb.append("Lista spesa non disponibile.");
        }
        JSONArray shortcuts = boot.optJSONArray("shortcuts");
        int count = shortcuts == null ? 0 : shortcuts.length();
        sb.append("\n").append(count == 0
                ? "Nessuno shortcut ancora: creane uno in Home Assistant."
                : count == 1 ? "1 shortcut disponibile:"
                : count + " shortcut disponibili:");
        String homeNote = HomeWidgets.homeNote(this);
        if (!homeNote.isEmpty()) {
            sb.append("\nWidget Casa: ").append(homeNote);
        } else {
            sb.append("\nWidget Casa aggiornati (Rifiuti, "
                    + "Promemoria, Casa a colpo d'occhio).");
        }
        widgetStatus.setText(sb.toString());
        if (shortcuts != null) {
            for (int i = 0; i < shortcuts.length(); i++) {
                JSONObject item = shortcuts.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                StringBuilder line = new StringBuilder("• ")
                        .append(item.optString("name", "Shortcut"));
                int steps = item.optInt("steps_count", 0);
                if (steps > 0) {
                    line.append(" · ").append(steps)
                            .append(steps == 1 ? " passo" : " passi");
                }
                if (item.optBoolean("requires_fingerprint", false)) {
                    line.append(" · conferma identità richiesta");
                }
                TextView row = text(line.toString(), 14, TEXT, false);
                LinearLayout.LayoutParams lp =
                        new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT);
                lp.setMargins(0, dp(6), 0, 0);
                row.setLayoutParams(lp);
                widgetShortcutsBox.addView(row);
            }
        }
    }

    // --------------------------------------------------------- Aggiornamenti

    private String appVersionName() {
        try {
            return getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    private long appVersionCode() {
        try {
            return getPackageManager()
                    .getPackageInfo(getPackageName(), 0).getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    private void setUpdateUi(String status, String buttonLabel,
                             boolean buttonEnabled) {
        main.post(() -> {
            if (updateStatus == null) {
                return;
            }
            updateStatus.setText(status);
            updateButton.setText(buttonLabel);
            updateButton.setEnabled(buttonEnabled);
            updateButton.setAlpha(buttonEnabled ? 1f : 0.45f);
            if (availableUpdate != null) {
                updateButton.setBackground(rounded(TILE, 14, WARN));
                updateButton.setTextColor(WARN);
                updateButton.setTypeface(Typeface.DEFAULT_BOLD);
            } else {
                updateButton.setBackground(rounded(TILE, 14, BORDER));
                updateButton.setTextColor(TEXT);
                updateButton.setTypeface(Typeface.DEFAULT);
            }
        });
    }

    /** Legge app-version.json dal repo GitHub Habix (canale APK diretto). */
    private void checkForUpdates(boolean manual) {
        synchronized (this) {
            if (updateCheckInFlight || updateDownloadInFlight) {
                return;
            }
            updateCheckInFlight = true;
        }
        if (manual) {
            setUpdateUi("Controllo aggiornamenti…",
                    "Controlla aggiornamenti", false);
        }
        inBackground(() -> {
            try {
                // Query anti-cache: raw.githubusercontent ha CDN ~5 minuti.
                String body = httpGetText(UPDATE_INFO_URL
                        + "?t=" + System.currentTimeMillis());
                JSONObject info = new JSONObject(body);
                long remoteCode = info.optLong("version_code", 0);
                String remoteName = info.optString("version_name", "");
                if (remoteCode > appVersionCode()
                        && !info.optString("apk_url", "").isEmpty()
                        && !info.optString("sha256", "").isEmpty()) {
                    availableUpdate = info;
                    String notes = info.optString("notes", "");
                    setUpdateUi("Aggiornamento disponibile: "
                            + remoteName + " (installata "
                            + appVersionName() + ")."
                            + (notes.isEmpty() ? "" : "\n" + notes),
                            "Aggiorna a " + remoteName, true);
                    if (manual) {
                        toast("Aggiornamento " + remoteName + " disponibile.");
                    }
                } else {
                    availableUpdate = null;
                    setUpdateUi("Sei aggiornato: versione "
                            + appVersionName() + ".",
                            "Controlla aggiornamenti", true);
                    if (manual) {
                        toast("Nessun aggiornamento: sei alla "
                                + appVersionName() + ".");
                    }
                }
            } catch (Exception e) {
                setUpdateUi("Controllo aggiornamenti non riuscito. "
                        + "Versione installata " + appVersionName() + ".",
                        "Controlla aggiornamenti", true);
                if (manual) {
                    toast("Controllo aggiornamenti fallito: "
                            + e.getMessage());
                }
            } finally {
                synchronized (this) {
                    updateCheckInFlight = false;
                }
            }
        });
    }

    private String httpGetText(String urlText) throws Exception {
        HttpURLConnection conn = openFollowingRedirects(urlText);
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new Exception("GitHub ha risposto " + code);
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                sb.append(line);
            }
        }
        return sb.toString();
    }

    private HttpURLConnection openFollowingRedirects(String urlText)
            throws Exception {
        String current = urlText;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn =
                    (HttpURLConnection) new URL(current).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("User-Agent", "HabixConfirm/"
                    + appVersionName());
            conn.setRequestProperty("Cache-Control", "no-cache");
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303
                    || code == 307 || code == 308) {
                String location = conn.getHeaderField("Location");
                conn.disconnect();
                if (location == null) {
                    throw new Exception("Redirect senza destinazione");
                }
                current = new URL(new URL(current), location).toString();
                continue;
            }
            return conn;
        }
        throw new Exception("Troppi redirect");
    }

    /** Scarica l'APK, lo verifica e avvia l'installer di sistema. */
    private void downloadAndInstallUpdate() {
        JSONObject info = availableUpdate;
        if (info == null) {
            checkForUpdates(true);
            return;
        }
        synchronized (this) {
            if (updateDownloadInFlight) {
                return;
            }
            updateDownloadInFlight = true;
        }
        String remoteName = info.optString("version_name", "");
        setUpdateUi("Scarico aggiornamento " + remoteName + "…",
                "Download in corso…", false);
        inBackground(() -> {
            try {
                File dir = new File(getCacheDir(), "updates");
                if (!dir.exists() && !dir.mkdirs()) {
                    throw new Exception("Cartella download non creata");
                }
                File apk = new File(dir, "habix-confirm-"
                        + remoteName + ".apk");
                HttpURLConnection conn = openFollowingRedirects(
                        info.getString("apk_url"));
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new Exception("Download fallito: HTTP " + code);
                }
                long total = conn.getContentLengthLong();
                long done = 0;
                int lastPercent = -1;
                try (InputStream in = conn.getInputStream();
                     OutputStream out = new FileOutputStream(apk)) {
                    byte[] buffer = new byte[16384];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                        done += read;
                        if (total > 0) {
                            int percent = (int) (done * 100 / total);
                            if (percent != lastPercent) {
                                lastPercent = percent;
                                setUpdateUi("Scarico aggiornamento "
                                        + remoteName + "… " + percent + "%",
                                        "Download in corso…", false);
                            }
                        }
                    }
                }
                verifyUpdateApk(apk, info);
                setUpdateUi("Aggiornamento " + remoteName
                        + " scaricato e verificato (firma Habix).",
                        "Aggiorna a " + remoteName, true);
                main.post(() -> installApk(apk));
            } catch (Exception e) {
                setUpdateUi("Aggiornamento non riuscito: " + e.getMessage(),
                        "Riprova aggiornamento", true);
                toast("Aggiornamento fallito: " + e.getMessage());
            } finally {
                synchronized (this) {
                    updateDownloadInFlight = false;
                }
            }
        });
    }

    /**
     * Verifica prima dell'installazione: SHA-256 dichiarato, stesso
     * pacchetto, versione più recente e stessa firma dell'app
     * installata. Un APK manomesso o firmato da altri viene rifiutato
     * qui, prima ancora dell'installer di sistema.
     */
    private void verifyUpdateApk(File apk, JSONObject info) throws Exception {
        String expectedSha = info.getString("sha256").trim().toLowerCase();
        String actualSha = sha256Hex(new FileInputStream(apk));
        if (!expectedSha.equals(actualSha)) {
            throw new Exception("SHA-256 non coincide, APK scartato");
        }
        PackageManager pm = getPackageManager();
        PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(),
                PackageManager.GET_SIGNING_CERTIFICATES);
        if (archive == null) {
            throw new Exception("APK non leggibile");
        }
        if (!getPackageName().equals(archive.packageName)) {
            throw new Exception("Pacchetto diverso: " + archive.packageName);
        }
        if (archive.getLongVersionCode() <= appVersionCode()) {
            throw new Exception("Versione non più recente");
        }
        if (archive.getLongVersionCode() != info.optLong("version_code", -1)) {
            throw new Exception("Versione diversa da quella dichiarata");
        }
        String archiveCert = signingCertSha256(archive);
        String installedCert = signingCertSha256(
                pm.getPackageInfo(getPackageName(),
                        PackageManager.GET_SIGNING_CERTIFICATES));
        if (archiveCert == null || !archiveCert.equals(installedCert)) {
            throw new Exception("Firma diversa da Habix Home, APK scartato");
        }
    }

    private String signingCertSha256(PackageInfo info) throws Exception {
        if (info == null || info.signingInfo == null
                || info.signingInfo.getApkContentsSigners() == null
                || info.signingInfo.getApkContentsSigners().length == 0) {
            return null;
        }
        byte[] cert = info.signingInfo.getApkContentsSigners()[0].toByteArray();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return toHex(digest.digest(cert));
    }

    private String sha256Hex(InputStream in) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = in) {
            byte[] buffer = new byte[16384];
            int read;
            while ((read = input.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return toHex(digest.digest());
    }

    private String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /** Installazione via PackageInstaller: conferma finale di sistema. */
    private void installApk(File apk) {
        if (!getPackageManager().canRequestPackageInstalls()) {
            // Prima volta: Android chiede di autorizzare Habix Home
            // a installare app. Al ritorno si riprende da onResume.
            pendingInstallApk = apk;
            toast("Autorizza Habix Home a installare aggiornamenti, "
                    + "poi torna qui: l'installazione riprende da sola.");
            Intent settings = new Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName()));
            startActivity(settings);
            return;
        }
        try {
            PackageInstaller installer =
                    getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(
                            PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(getPackageName());
            int sessionId = installer.createSession(params);
            PackageInstaller.Session session =
                    installer.openSession(sessionId);
            try (OutputStream out = session.openWrite(
                    "habix-confirm.apk", 0, apk.length());
                 InputStream in = new FileInputStream(apk)) {
                byte[] buffer = new byte[16384];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
                session.fsync(out);
            }
            Intent result = new Intent(this, MainActivity.class);
            result.setAction(ACTION_INSTALL_RESULT);
            PendingIntent pending = PendingIntent.getActivity(
                    this, sessionId, result,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_MUTABLE);
            session.commit(pending.getIntentSender());
            session.close();
            setUpdateUi("Installazione avviata: conferma sul telefono.",
                    "Controlla aggiornamenti", true);
        } catch (Exception e) {
            toast("Installazione non avviata: " + e.getMessage());
            setUpdateUi("Installazione non avviata: " + e.getMessage(),
                    "Riprova aggiornamento", true);
        }
    }

    private void handleInstallResult(Intent intent) {
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm;
            if (Build.VERSION.SDK_INT >= 33) {
                confirm = intent.getParcelableExtra(
                        Intent.EXTRA_INTENT, Intent.class);
            } else {
                confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
            }
            if (confirm != null) {
                startActivity(confirm);
            }
        } else if (status == PackageInstaller.STATUS_SUCCESS) {
            availableUpdate = null;
            toast("Habix Home aggiornata ✓");
            setUpdateUi("Sei aggiornato: versione " + appVersionName() + ".",
                    "Controlla aggiornamenti", true);
        } else if (status != -999) {
            String message = intent.getStringExtra(
                    PackageInstaller.EXTRA_STATUS_MESSAGE);
            toast("Installazione non completata"
                    + (message == null ? "." : ": " + message));
            setUpdateUi("Installazione non completata. Versione installata "
                    + appVersionName() + ".",
                    "Controlla aggiornamenti", true);
        }
    }
}
