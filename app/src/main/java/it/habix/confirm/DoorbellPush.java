package it.habix.confirm;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.PowerManager;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ingresso push citofono e registrazione token FCM.
 *
 * Il codice principale NON dipende a compile-time da Firebase:
 * l'app si compila e funziona senza google-services.json e senza
 * SDK (build attuale intatta). Quando la build include Firebase
 * Messaging (google-services.json presente, vedi build-apk.sh e
 * docs/citofono-android.md), il servizio in app/src/fcm inoltra
 * qui messaggi e token; il recupero del token avviene per
 * riflessione, cosi' questo file resta compilabile sempre.
 *
 * Registrazione (app 0.5.2): a OGNI apertura/ritorno in primo
 * piano, dopo l'abbinamento, al boot e a ogni rotazione token
 * l'app chiede un token fresco a Firebase e lo registra in Home
 * Assistant, senza scorciatoie "gia' registrato": se il backend
 * perde il token (reinstallazione, pulizia, prune) la prossima
 * apertura lo rimette. Nessun errore silenzioso: ogni esito
 * finisce nelle prefs di stato e nella scheda Citofono dell'app
 * (versione, Firebase presente, token, ultimo tentativo/esito).
 *
 * Bug 0.5.1 corretto qui: il listener veniva aggiunto con
 * task.getClass().getMethod(...), ma l'implementazione di Task
 * (com.google.android.gms.tasks.zzw) e' package-private, quindi
 * invoke() lanciava IllegalAccessException e il token non veniva
 * mai chiesto davvero; l'eccezione era ingoiata in silenzio.
 * Ora i metodi si prendono dalla classe pubblica Task e ci sono
 * listener di successo, fallimento e annullamento.
 *
 * Senza Firebase non arriva nessuna push: restano deep link
 * habixconfirm://doorbell/{session_id} e apertura manuale, e la
 * scheda Citofono lo dichiara.
 */
final class DoorbellPush {

    static final String PREF_FCM_TOKEN = "doorbell_fcm_token";
    private static final String PREF_REGISTERED =
            "doorbell_fcm_registered_for";
    private static final String PREF_STATUS = "doorbell_fcm_status";
    private static final String PREF_STATUS_OK =
            "doorbell_fcm_status_ok";
    private static final String PREF_STATUS_AT =
            "doorbell_fcm_status_at";
    private static final String PREF_LAST_FCM_AT =
            "doorbell_last_fcm_at";
    private static final String PREF_LAST_FCM_TYPE =
            "doorbell_last_fcm_type";
    private static final String PREF_LAST_FCM_SESSION =
            "doorbell_last_fcm_session";

    private static final AtomicBoolean IN_FLIGHT =
            new AtomicBoolean(false);
    private static volatile Runnable statusListener;

    private DoorbellPush() {
    }

    /** UI in primo piano: richiamata a ogni cambio di stato. */
    static void setStatusListener(Runnable listener) {
        statusListener = listener;
    }

    /**
     * Messaggio data FCM citofono -> notifica full-screen.
     *
     * @return true se era una chiamata citofono valida
     */
    static boolean handleData(Context ctx, Map<String, String> data,
                              String fallbackTitle,
                              String fallbackBody) {
        recordLastFcm(ctx, data);
        // Esito (aperto/rifiutato/scaduto, magari da un altro
        // telefono): la notifica di squillo si chiude; la
        // schermata chiamata aperta lo vede dal poll di sessione.
        if (DoorbellContract.isMissedCallData(data)) {
            showMissed(ctx, data);
            return true;
        }
        if (DoorbellContract.isAnsweredCallData(data)) {
            showAnswered(ctx, data);
            return true;
        }
        String updateState =
                DoorbellContract.updateStateFromFcmData(data);
        if (updateState != null) {
            DoorbellNotifications.cancel(ctx,
                    data.get("session_id"));
            return true;
        }
        String sessionId = DoorbellContract.sessionIdFromFcmData(data);
        if (sessionId == null) {
            return false;
        }
        String title = firstNonEmpty(
                data.get("title"), fallbackTitle, "Citofono");
        String caller = data.get("caller_name");
        String body = firstNonEmpty(data.get("body"), fallbackBody,
                caller != null && !caller.isEmpty()
                        ? caller + " e' al cancelletto"
                        : "Qualcuno e' al cancelletto");
        DoorbellNotifications.showIncoming(ctx, sessionId, title,
                body, data.get("ha_path"));
        return true;
    }

    private static void recordLastFcm(Context ctx,
                                      Map<String, String> data) {
        try {
            String type = data == null ? null : data.get("type");
            String session = data == null
                    ? null : data.get("session_id");
            HabixApi.prefs(ctx).edit()
                    .putLong(PREF_LAST_FCM_AT,
                            System.currentTimeMillis())
                    .putString(PREF_LAST_FCM_TYPE,
                            type == null ? "sconosciuto" : type)
                    .putString(PREF_LAST_FCM_SESSION,
                            session == null ? "" : session)
                    .apply();
        } catch (Throwable ignored) {
        }
        Runnable listener = statusListener;
        if (listener != null) {
            try { listener.run(); } catch (Throwable ignored) { }
        }
    }

    private static void showMissed(Context ctx,
                                   Map<String, String> data) {
        final Context app = ctx.getApplicationContext();
        final String sessionId = data.get("session_id");
        String title = firstNonEmpty(data.get("title"),
                "Chiamata citofono persa");
        long created = 0;
        try {
            created = Long.parseLong(data.get("created_at")) * 1000L;
        } catch (Exception badTimestamp) {
            created = 0;
        }
        String time = created > 0 ? new SimpleDateFormat(
                "HH:mm", Locale.ITALY).format(new Date(created)) : "";
        String body = firstNonEmpty(data.get("body"), "Citofono")
                + (time.isEmpty() ? "" : " · " + time);
        final long createdMs = created;
        DoorbellNotifications.showMissed(app, sessionId, title, body,
                data.get("ha_path"), createdMs, null);
        if (!"true".equals(data.get("snapshot_available"))) return;
        new Thread(() -> {
            try {
                byte[] bytes = HabixApi.doorbellSnapshot(app, sessionId);
                Bitmap bitmap = BitmapFactory.decodeByteArray(
                        bytes, 0, bytes.length);
                if (bitmap != null) {
                    DoorbellNotifications.showMissed(app, sessionId,
                            title, body, data.get("ha_path"),
                            createdMs, bitmap);
                }
            } catch (Exception snapshotError) {
                // La notifica testuale resta: snapshot best-effort.
            }
        }).start();
    }

    private static void showAnswered(Context ctx,
                                     Map<String, String> data) {
        final Context app = ctx.getApplicationContext();
        final String sessionId = data.get("session_id");
        String label = DoorbellContract.answeredLabel(
                data.get("answered_by_name"),
                data.get("answered_from"));
        final String title = firstNonEmpty(data.get("title"),
                "Citofono: " + label.toLowerCase(Locale.ITALY));
        long created = 0;
        try {
            created = Long.parseLong(data.get("created_at")) * 1000L;
        } catch (Exception badTimestamp) {
            created = 0;
        }
        String time = created > 0 ? new SimpleDateFormat(
                "HH:mm", Locale.ITALY).format(new Date(created)) : "";
        final String body = firstNonEmpty(data.get("body"),
                "Citofono")
                + (time.isEmpty() ? "" : " · " + time);
        final long createdMs = created;
        DoorbellNotifications.showAnswered(app, sessionId, title,
                body, data.get("ha_path"), createdMs, null);
        if (!"true".equals(data.get("snapshot_available"))) return;
        new Thread(() -> {
            try {
                byte[] bytes = HabixApi.doorbellSnapshot(app, sessionId);
                Bitmap bitmap = BitmapFactory.decodeByteArray(
                        bytes, 0, bytes.length);
                if (bitmap != null) {
                    DoorbellNotifications.showAnswered(app, sessionId,
                            title, body, data.get("ha_path"),
                            createdMs, bitmap);
                }
            } catch (Exception snapshotError) {
                // La notifica testuale resta: snapshot best-effort.
            }
        }).start();
    }

    /** Nuovo token FCM (primo o ruotato): cache + registrazione. */
    static void onNewToken(Context ctx, String token) {
        if (token == null || token.isEmpty()) {
            setStatus(ctx, false,
                    "Firebase ha consegnato un token vuoto.");
            return;
        }
        HabixApi.prefs(ctx).edit()
                .putString(PREF_FCM_TOKEN, token).apply();
        registerTokenWithHa(ctx.getApplicationContext(), token,
                "Token nuovo da Firebase");
    }

    /**
     * Apertura app, ritorno in primo piano, dopo l'abbinamento,
     * boot e pulsante Registra/Riprova: chiede SEMPRE un token
     * fresco a Firebase e lo registra in Home Assistant. Se
     * Firebase non risponde ma c'e' un token in cache, prova a
     * registrare quello e dichiara entrambi gli esiti.
     */
    static void registerTokenIfPaired(Context ctx) {
        final Context app = ctx.getApplicationContext();
        if (!HabixApi.isPaired(app)) {
            setStatus(app, false, "Telefono non abbinato: abbinalo "
                    + "qui sotto, poi tocca Registra / Riprova.");
            return;
        }
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            // Una registrazione e' gia' in corso (apertura +
            // ritorno in primo piano ravvicinati): il suo esito
            // aggiornera' la scheda.
            return;
        }
        setStatus(app, false, "Registrazione token FCM in corso…");
        fetchTokenViaReflection(app, new TokenCallback() {
            @Override
            public void onToken(String token) {
                HabixApi.prefs(app).edit()
                        .putString(PREF_FCM_TOKEN, token).apply();
                registerTokenWithHa(app, token,
                        "Token ottenuto da Firebase");
            }

            @Override
            public void onError(String error) {
                String cached = HabixApi.prefs(app)
                        .getString(PREF_FCM_TOKEN, null);
                if (cached != null && !cached.isEmpty()) {
                    registerTokenWithHa(app, cached, error
                            + " Provo col token in cache");
                } else {
                    IN_FLIGHT.set(false);
                    setStatus(app, false, error);
                }
            }
        });
    }

    /** POST del token in HA, sempre (niente "gia' registrato"). */
    private static void registerTokenWithHa(final Context app,
            final String token, final String prefix) {
        if (!HabixApi.isPaired(app)) {
            IN_FLIGHT.set(false);
            setStatus(app, false, prefix
                    + ", ma il telefono non e' abbinato.");
            return;
        }
        new Thread(() -> {
            try {
                HabixApi.doorbellRegisterFcmToken(app, token);
                HabixApi.prefs(app).edit().putString(
                        PREF_REGISTERED,
                        HabixApi.baseUrl(app) + "|" + token).apply();
                setStatus(app, true, "Token FCM registrato in Home "
                        + "Assistant ✓ (…" + suffix(token) + ")");
            } catch (Exception e) {
                setStatus(app, false, prefix + ", ma Home Assistant "
                        + "non ha accettato la registrazione: "
                        + describe(e) + ". Tocca Registra / Riprova.");
            } finally {
                IN_FLIGHT.set(false);
            }
        }).start();
    }

    private interface TokenCallback {
        void onToken(String token);
        void onError(String error);
    }

    /**
     * FirebaseMessaging.getInstance().getToken() per riflessione,
     * con listener di successo/fallimento/annullamento presi
     * dalla classe pubblica Task (l'implementazione zzw e'
     * package-private: da li' invoke() e' vietato, era il bug
     * della 0.5.1). Classe assente = build senza Firebase,
     * dichiarato, mai silenzioso.
     */
    private static void fetchTokenViaReflection(final Context ctx,
            final TokenCallback callback) {
        final AtomicBoolean answered = new AtomicBoolean(false);
        try {
            ensureFirebaseInitialized(ctx);
            Class<?> messaging = Class.forName(
                    "com.google.firebase.messaging.FirebaseMessaging");
            Object instance = messaging.getMethod("getInstance")
                    .invoke(null);
            // Auto-init esplicito: token generato anche se in
            // passato era stato spento da qualche impostazione.
            try {
                messaging.getMethod("setAutoInitEnabled",
                        boolean.class).invoke(instance, true);
            } catch (Throwable ignored) {
                // Solo rafforzativo: getToken resta la prova vera.
            }
            Object task = messaging.getMethod("getToken")
                    .invoke(instance);
            Class<?> taskClass = Class.forName(
                    "com.google.android.gms.tasks.Task");
            addListener(taskClass, task,
                    "com.google.android.gms.tasks.OnSuccessListener",
                    "addOnSuccessListener", (proxy, method, args) -> {
                        if ("onSuccess".equals(method.getName())
                                && args != null && args.length == 1
                                && answered.compareAndSet(
                                        false, true)) {
                            Object value = args[0];
                            if (value instanceof String
                                    && !((String) value).isEmpty()) {
                                callback.onToken((String) value);
                            } else {
                                callback.onError("Firebase ha "
                                        + "restituito un token vuoto.");
                            }
                        }
                        return null;
                    });
            addListener(taskClass, task,
                    "com.google.android.gms.tasks.OnFailureListener",
                    "addOnFailureListener", (proxy, method, args) -> {
                        if ("onFailure".equals(method.getName())
                                && answered.compareAndSet(
                                        false, true)) {
                            Object value = args != null
                                    && args.length == 1
                                    ? args[0] : null;
                            callback.onError("Firebase non ha dato "
                                    + "il token: " + describe(
                                            value instanceof Throwable
                                                    ? (Throwable) value
                                                    : null) + ".");
                        }
                        return null;
                    });
            addListener(taskClass, task,
                    "com.google.android.gms.tasks.OnCanceledListener",
                    "addOnCanceledListener", (proxy, method, args) -> {
                        if ("onCanceled".equals(method.getName())
                                && answered.compareAndSet(
                                        false, true)) {
                            callback.onError("Richiesta token a "
                                    + "Firebase annullata.");
                        }
                        return null;
                    });
        } catch (ClassNotFoundException e) {
            if (answered.compareAndSet(false, true)) {
                callback.onError("Questa build di Habix Home non "
                        + "include Firebase: aggiorna l'app "
                        + "(serve la build con FCM) per ricevere "
                        + "le chiamate citofono.");
            }
        } catch (Throwable e) {
            if (answered.compareAndSet(false, true)) {
                callback.onError("Errore chiedendo il token a "
                        + "Firebase: " + describe(unwrap(e)) + ".");
            }
        }
    }

    private static void addListener(Class<?> taskClass, Object task,
            String listenerName, String adderName,
            InvocationHandler handler) throws Exception {
        Class<?> listener = Class.forName(listenerName);
        Object proxy = Proxy.newProxyInstance(
                listener.getClassLoader(),
                new Class<?>[]{listener}, handler);
        Method add = taskClass.getMethod(adderName, listener);
        add.invoke(task, proxy);
    }

    /**
     * FirebaseInitProvider dovrebbe aver gia' inizializzato
     * Firebase; se per qualche motivo non l'ha fatto (provider
     * rimosso dal merge, risorse assenti) prova esplicitamente e
     * lascia che l'errore vero emerga da getInstance/getToken.
     */
    private static void ensureFirebaseInitialized(Context ctx) {
        try {
            Class<?> firebaseApp = Class.forName(
                    "com.google.firebase.FirebaseApp");
            Object apps = firebaseApp
                    .getMethod("getApps", Context.class)
                    .invoke(null, ctx);
            if (apps instanceof List && ((List<?>) apps).isEmpty()) {
                firebaseApp.getMethod("initializeApp", Context.class)
                        .invoke(null, ctx);
            }
        } catch (Throwable ignored) {
            // getInstance() sotto dara' l'errore vero da mostrare.
        }
    }

    // -------------------------------------------------- diagnostica

    /** True se questa build include l'SDK Firebase Messaging. */
    static boolean firebasePresent() {
        try {
            Class.forName(
                    "com.google.firebase.messaging.FirebaseMessaging");
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    static boolean registrationInFlight() {
        return IN_FLIGHT.get();
    }

    /**
     * Righe di stato per la scheda Citofono: tutto cio' che serve
     * per capire perche' targets puo' essere 0, senza logcat.
     */
    static String diagnosticText(Context ctx, String appVersion,
            boolean notificationsGranted) {
        SharedPreferences prefs = HabixApi.prefs(ctx);
        String token = prefs.getString(PREF_FCM_TOKEN, null);
        boolean hasToken = token != null && !token.isEmpty();
        String registeredFor = prefs.getString(PREF_REGISTERED, null);
        boolean registeredCurrent = hasToken && registeredFor != null
                && registeredFor.equals(
                        HabixApi.baseUrl(ctx) + "|" + token);
        StringBuilder sb = new StringBuilder();
        sb.append("Versione app: ").append(appVersion).append('\n');
        sb.append("Telefono abbinato: ")
                .append(HabixApi.isPaired(ctx) ? "sì" : "no")
                .append('\n');
        sb.append("Firebase in questa build: ")
                .append(firebasePresent()
                        ? "sì" : "NO (aggiorna l'app)")
                .append('\n');
        sb.append("Token FCM sul telefono: ")
                .append(hasToken
                        ? "sì (…" + suffix(token) + ")" : "no")
                .append('\n');
        sb.append("Ultima registrazione riuscita per questo token: ")
                .append(registeredCurrent ? "sì" : "no").append('\n');
        sb.append("Permesso notifiche: ")
                .append(notificationsGranted
                        ? "concesso" : "NON concesso")
                .append('\n');
        sb.append("Schermo intero (full-screen): ")
                .append(DoorbellNotifications
                        .canUseFullScreenIntent(ctx)
                        ? "consentito" : "NON consentito")
                .append('\n');
        boolean batteryExempt = false;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(
                    Context.POWER_SERVICE);
            batteryExempt = pm != null
                    && pm.isIgnoringBatteryOptimizations(
                            ctx.getPackageName());
        } catch (Throwable ignored) {
        }
        sb.append("Ottimizzazione batteria: ")
                .append(batteryExempt
                        ? "esclusa (ok)"
                        : "ATTIVA (può ritardare le push)")
                .append('\n');
        long lastFcmAt = prefs.getLong(PREF_LAST_FCM_AT, 0);
        sb.append("Ultima push FCM ricevuta: ");
        if (lastFcmAt <= 0) {
            sb.append("mai");
        } else {
            sb.append(new SimpleDateFormat(
                    "dd/MM HH:mm:ss", Locale.ITALY)
                    .format(new Date(lastFcmAt)));
            String type = prefs.getString(PREF_LAST_FCM_TYPE, null);
            if (type != null && !type.isEmpty()) {
                sb.append(" · ").append(type);
            }
            String sess = prefs.getString(
                    PREF_LAST_FCM_SESSION, null);
            if (sess != null && sess.length() >= 8) {
                sb.append(" · sessione ")
                        .append(sess.substring(0, 8));
            }
        }
        sb.append('\n');
        String status = prefs.getString(PREF_STATUS, null);
        long at = prefs.getLong(PREF_STATUS_AT, 0);
        sb.append("Ultimo esito: ");
        if (status == null || status.isEmpty()) {
            sb.append("nessun tentativo registrato");
        } else {
            sb.append(status);
            if (at > 0) {
                sb.append(" (").append(new SimpleDateFormat(
                        "dd/MM HH:mm:ss", Locale.ITALY)
                        .format(new Date(at))).append(')');
            }
        }
        return sb.toString();
    }

    static boolean lastStatusOk(Context ctx) {
        return HabixApi.prefs(ctx).getBoolean(PREF_STATUS_OK, false);
    }

    private static void setStatus(Context ctx, boolean ok,
            String message) {
        try {
            HabixApi.prefs(ctx).edit()
                    .putString(PREF_STATUS, message)
                    .putBoolean(PREF_STATUS_OK, ok)
                    .putLong(PREF_STATUS_AT,
                            System.currentTimeMillis())
                    .apply();
        } catch (Throwable ignored) {
            // Lo stato e' diagnostica: mai far cadere il flusso.
        }
        Runnable listener = statusListener;
        if (listener != null) {
            try {
                listener.run();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String suffix(String token) {
        return token.length() <= 4
                ? token : token.substring(token.length() - 4);
    }

    private static Throwable unwrap(Throwable e) {
        if (e instanceof InvocationTargetException
                && ((InvocationTargetException) e)
                        .getTargetException() != null) {
            return ((InvocationTargetException) e)
                    .getTargetException();
        }
        return e;
    }

    private static String describe(Throwable e) {
        if (e == null) {
            return "errore sconosciuto";
        }
        String message = e.getMessage();
        String name = e.getClass().getSimpleName();
        return message == null || message.isEmpty()
                ? name : name + ": " + message;
    }

    private static String firstNonEmpty(String... values) {
        for (String value : values) {
            if (value != null && !value.isEmpty()) {
                return value;
            }
        }
        return "";
    }
}
