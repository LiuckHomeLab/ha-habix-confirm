package it.habix.confirm;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.hardware.biometrics.BiometricPrompt;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.concurrent.Executor;

/**
 * Habix Confirm - conferma generica con impronta per Home Assistant.
 *
 * La chiave privata nasce nell'Android Keystore, richiede autenticazione
 * biometrica forte a ogni firma e non lascia mai il telefono. HA verifica
 * la firma della sfida monouso con la chiave pubblica registrata.
 */
public class MainActivity extends Activity {

    private static final String KEY_ALIAS = "habix_confirm";
    private static final String PREFS = "habix_confirm";
    private static final int BG = Color.parseColor("#0B0F14");
    private static final int CARD = Color.parseColor("#141D28");
    private static final int TEXT = Color.parseColor("#F4F6F8");
    private static final int MUTED = Color.parseColor("#9FB3C8");
    private static final int AMBER = Color.parseColor("#F5B301");
    private static final int CYAN = Color.parseColor("#0091C9");

    private final Handler main = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    private EditText urlField;
    private EditText codeField;
    private EditText nameField;
    private TextView statusView;
    private TextView challengeView;
    private Button confirmButton;
    private Button rejectButton;

    private JSONObject currentChallenge;
    private boolean resumed;
    private boolean promptShowing;
    private boolean fetchInFlight;
    private String wantedChallengeId;
    /** Aperta da deep link (HA/notifica): a sfida chiusa si
     *  chiude da sola e si torna all'app chiamante. */
    private boolean returnToCaller;
    private String autoPromptedChallengeId;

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
        buildUi();
        handleIntent(getIntent());
        refreshStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        refreshStatus();
        // Apertura, ritorno in primo piano o deep link: controlla subito
        // e, se c'è una richiesta, apri l'impronta da sola.
        fetchPending(true, true);
        main.removeCallbacks(pollRunnable);
        main.postDelayed(pollRunnable, 3000);
    }

    @Override
    protected void onPause() {
        resumed = false;
        main.removeCallbacks(pollRunnable);
        super.onPause();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
        fetchPending(true, false);
    }

    // ---------------------------------------------------------------- UI

    private TextView label(String text, int size, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(size);
        v.setTextColor(color);
        if (bold) {
            v.setTypeface(v.getTypeface(), android.graphics.Typeface.BOLD);
        }
        v.setPadding(0, 18, 0, 6);
        return v;
    }

    private EditText field(String hint, String value) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value == null ? "" : value);
        e.setTextColor(TEXT);
        e.setHintTextColor(MUTED);
        e.setBackgroundColor(CARD);
        e.setPadding(28, 24, 28, 24);
        e.setSingleLine(true);
        return e;
    }

    private Button button(String text, int bg, int fg) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(fg);
        b.setBackgroundColor(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 14, 0, 0);
        b.setLayoutParams(lp);
        b.setPadding(0, 26, 0, 26);
        return b;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(44, 44, 44, 44);

        root.addView(label("Habix Confirm", 28, TEXT, true));
        root.addView(label("Conferma con impronta per Home Assistant", 15, MUTED, false));

        statusView = label("", 15, AMBER, false);
        root.addView(statusView);

        root.addView(label("Richiesta da confermare", 18, TEXT, true));
        challengeView = label("Nessuna richiesta in attesa.", 16, MUTED, false);
        challengeView.setBackgroundColor(CARD);
        challengeView.setPadding(28, 28, 28, 28);
        root.addView(challengeView);

        confirmButton = button("Conferma con impronta", AMBER, Color.BLACK);
        confirmButton.setOnClickListener(v -> confirmCurrent());
        root.addView(confirmButton);

        rejectButton = button("Rifiuta", CARD, TEXT);
        rejectButton.setOnClickListener(v -> rejectCurrent());
        root.addView(rejectButton);

        Button refresh = button("Controlla richieste", CYAN, Color.WHITE);
        refresh.setOnClickListener(v -> fetchPending(true, false));
        root.addView(refresh);

        root.addView(label("Abbinamento", 18, TEXT, true));
        urlField = field("URL Home Assistant (https://…)",
                prefs.getString("ha_url", ""));
        root.addView(urlField);
        nameField = field("Nome dispositivo",
                prefs.getString("device_name", Build.MODEL));
        root.addView(nameField);
        codeField = field("Codice di abbinamento", "");
        root.addView(codeField);

        Button pair = button("Abbina questo telefono", CYAN, Color.WHITE);
        pair.setOnClickListener(v -> pair());
        root.addView(pair);

        Button test = button("Prova impronta (test locale)", CARD, TEXT);
        test.setOnClickListener(v -> localTest());
        root.addView(test);

        Button unpair = button("Scollega dispositivo", CARD, MUTED);
        unpair.setOnClickListener(v -> {
            prefs.edit().clear().apply();
            deleteKey();
            currentChallenge = null;
            refreshStatus();
            showChallenge(null);
            toast("Dispositivo scollegato. Revoca anche in Home Assistant.");
        });
        root.addView(unpair);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.addView(root);
        setContentView(scroll);
        showChallenge(null);
    }

    private void toast(String msg) {
        main.post(() -> statusView.setText(msg));
    }

    private boolean isPaired() {
        return prefs.getString("device_token", null) != null
                && prefs.getString("ha_url", null) != null;
    }

    private void refreshStatus() {
        if (isPaired()) {
            statusView.setText("Abbinato come "
                    + prefs.getString("device_name", "telefono")
                    + " a " + prefs.getString("ha_url", ""));
        } else {
            statusView.setText("Non abbinato: genera un codice in Home Assistant.");
        }
    }

    private void showChallenge(JSONObject ch) {
        currentChallenge = ch;
        main.post(() -> {
            if (ch == null) {
                challengeView.setText("Nessuna richiesta in attesa.");
                confirmButton.setEnabled(false);
                rejectButton.setEnabled(false);
            } else {
                challengeView.setText(
                        ch.optString("title", "Conferma richiesta")
                        + "\n\n" + ch.optString("description", "")
                        + "\n\nAzione: " + ch.optString("action_id", ""));
                confirmButton.setEnabled(true);
                rejectButton.setEnabled(true);
            }
        });
    }

    private void handleIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        Uri data = intent.getData();
        if (data != null && "habixconfirm".equals(data.getScheme())) {
            // Deep link dalla notifica: ricorda quale richiesta aprire e
            // accendi/mostra la schermata anche da telefono bloccato;
            // la firma resta protetta dall'impronta.
            wantedChallengeId = data.getLastPathSegment();
            returnToCaller = true;
            setShowWhenLocked(true);
            setTurnScreenOn(true);
            toast("Richiesta ricevuta: controllo…");
        }
    }

    // ------------------------------------------------------------- Keystore

    private void ensureKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            return;
        }
        KeyGenParameterSpec.Builder spec = new KeyGenParameterSpec.Builder(
                KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(true)
                .setInvalidatedByBiometricEnrollment(true);
        if (Build.VERSION.SDK_INT >= 30) {
            spec.setUserAuthenticationParameters(
                    0, KeyProperties.AUTH_BIOMETRIC_STRONG);
        } else {
            spec.setUserAuthenticationValidityDurationSeconds(-1);
        }
        KeyPairGenerator gen = KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
        gen.initialize(spec.build());
        gen.generateKeyPair();
    }

    private void deleteKey() {
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(KEY_ALIAS)) {
                ks.deleteEntry(KEY_ALIAS);
            }
        } catch (Exception ignored) {
        }
    }

    private String publicKeyBase64() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        PublicKey pub = ks.getCertificate(KEY_ALIAS).getPublicKey();
        return Base64.encodeToString(pub.getEncoded(), Base64.NO_WRAP);
    }

    private PrivateKey privateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        return (PrivateKey) ks.getKey(KEY_ALIAS, null);
    }

    /** Chiede l'impronta e firma il payload; callback su thread principale. */
    private interface SignCallback {
        void onSigned(String signatureBase64);
        void onError(String message);
    }

    private void signWithBiometric(String title, byte[] payload, SignCallback cb) {
        if (promptShowing) {
            return;
        }
        promptShowing = true;
        try {
            ensureKey();
            Signature signature = Signature.getInstance("SHA256withECDSA");
            signature.initSign(privateKey());
            Executor executor = r -> main.post(r);
            BiometricPrompt prompt = new BiometricPrompt.Builder(this)
                    .setTitle(title)
                    .setSubtitle("Tocca il sensore di impronta")
                    .setNegativeButton("Annulla", executor,
                            (dialog, which) -> {
                                promptShowing = false;
                                cb.onError("Annullato.");
                            })
                    .build();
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
                                Signature s = result.getCryptoObject().getSignature();
                                s.update(payload);
                                cb.onSigned(Base64.encodeToString(
                                        s.sign(), Base64.NO_WRAP));
                            } catch (Exception e) {
                                cb.onError("Firma fallita: " + e.getMessage());
                            }
                        }

                        @Override
                        public void onAuthenticationError(int code, CharSequence msg) {
                            promptShowing = false;
                            cb.onError("Impronta non confermata: " + msg);
                        }
                    });
        } catch (Exception e) {
            promptShowing = false;
            cb.onError("Chiave non disponibile (nuova impronta registrata? "
                    + "riabbina il telefono): " + e.getMessage());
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
        prefs.edit().putString("ha_url", url)
                .putString("device_name", name).apply();
        toast("Abbinamento in corso…");
        inBackground(() -> {
            try {
                deleteKey();
                ensureKey();
                JSONObject body = new JSONObject()
                        .put("code", code)
                        .put("device_name", name)
                        .put("public_key", publicKeyBase64());
                JSONObject res = http("POST", "/api/habix_confirm/pair",
                        body, false);
                prefs.edit()
                        .putString("device_id", res.getString("device_id"))
                        .putString("device_token", res.getString("device_token"))
                        .apply();
                codeField.post(() -> codeField.setText(""));
                main.post(this::refreshStatus);
                toast("Telefono abbinato. Ora puoi confermare con l'impronta.");
                fetchPending(true, true);
            } catch (Exception e) {
                toast("Abbinamento fallito: " + e.getMessage());
            }
        });
    }

    /**
     * Controlla le richieste pendenti.
     *
     * @param autoPrompt se true e c'è una richiesta nuova, apre subito
     *                   il prompt impronta senza toccare "Conferma"
     * @param quiet      se true (controlli automatici) non disturba con
     *                   messaggi di stato a ogni giro
     */
    private void fetchPending(boolean autoPrompt, boolean quiet) {
        if (!isPaired()) {
            if (!quiet) {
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
                        // Una sola apertura automatica per richiesta: se
                        // l'utente annulla, resta il pulsante manuale e
                        // il controllo periodico non riapre il prompt.
                        autoPromptedChallengeId = id;
                        toast("Conferma con l'impronta…");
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
                if (!quiet) {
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

    /** Sfida chiusa da deep link: breve conferma visiva, poi
     *  chiusura e ritorno a Home Assistant. */
    private void closeAndReturn(String message) {
        toast(message);
        main.postDelayed(() -> {
            if (!isFinishing()) {
                finish();
            }
        }, 600);
    }

    private void confirmCurrent() {
        JSONObject ch = currentChallenge;
        if (ch == null) {
            return;
        }
        signWithBiometric(ch.optString("title", "Conferma richiesta"),
                canonicalPayload(ch), new SignCallback() {
                    @Override
                    public void onSigned(String signatureBase64) {
                        inBackground(() -> {
                            try {
                                JSONObject body = new JSONObject()
                                        .put("challenge_id",
                                                ch.optString("challenge_id"))
                                        .put("signature", signatureBase64);
                                http("POST", "/api/habix_confirm/respond",
                                        body, true);
                                showChallenge(null);
                                if (returnToCaller) {
                                    closeAndReturn(
                                            "Confermato con impronta ✓");
                                } else {
                                    toast("Confermato con impronta ✓");
                                    fetchPending(true, true);
                                }
                            } catch (Exception e) {
                                toast("Invio conferma fallito: "
                                        + e.getMessage());
                            }
                        });
                    }

                    @Override
                    public void onError(String message) {
                        toast(message);
                    }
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
                if (returnToCaller) {
                    closeAndReturn("Richiesta rifiutata.");
                } else {
                    toast("Richiesta rifiutata.");
                    fetchPending(true, true);
                }
            } catch (Exception e) {
                toast("Rifiuto fallito: " + e.getMessage());
            }
        });
    }

    private void localTest() {
        signWithBiometric("Prova impronta",
                "habix-confirm-test".getBytes(StandardCharsets.UTF_8),
                new SignCallback() {
                    @Override
                    public void onSigned(String signatureBase64) {
                        toast("Impronta OK: firma generata sul telefono ✓");
                    }

                    @Override
                    public void onError(String message) {
                        toast(message);
                    }
                });
    }
}
