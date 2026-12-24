package it.habix.confirm;

import android.content.Context;
import android.content.SharedPreferences;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;

/**
 * Ingresso push citofono e registrazione token FCM.
 *
 * Il codice principale NON dipende a compile-time da Firebase:
 * l'app si compila e funziona senza google-services.json e senza
 * SDK (build attuale intatta). Quando la build include Firebase
 * Messaging (google-services.json presente, vedi build-apk.sh e
 * docs/citofono-android.md), il servizio in app/src/fcm inoltra
 * qui messaggi e token; il recupero del token iniziale avviene
 * per riflessione, cosi' questo file resta compilabile sempre.
 *
 * Senza Firebase non arriva nessuna push: restano deep link
 * habixconfirm://doorbell/{session_id} e apertura manuale.
 */
final class DoorbellPush {

    static final String PREF_FCM_TOKEN = "doorbell_fcm_token";
    private static final String PREF_REGISTERED =
            "doorbell_fcm_registered_for";

    private DoorbellPush() {
    }

    /**
     * Messaggio data FCM citofono -> notifica full-screen.
     *
     * @return true se era una chiamata citofono valida
     */
    static boolean handleData(Context ctx, Map<String, String> data,
                              String fallbackTitle,
                              String fallbackBody) {
        // Esito (aperto/rifiutato/scaduto, magari da un altro
        // telefono): la notifica di squillo si chiude; la
        // schermata chiamata aperta lo vede dal poll di sessione.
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

    /** Nuovo token FCM (primo o ruotato): cache + registrazione. */
    static void onNewToken(Context ctx, String token) {
        if (token == null || token.isEmpty()) {
            return;
        }
        HabixApi.prefs(ctx).edit()
                .putString(PREF_FCM_TOKEN, token).apply();
        registerCachedToken(ctx);
    }

    /**
     * Da chiamare all'apertura app, dopo l'abbinamento e al boot:
     * se c'e' un token in cache lo registra in Home Assistant
     * (una volta per token+istanza), altrimenti prova a chiederlo
     * a Firebase se l'SDK e' presente in questa build.
     */
    static void registerTokenIfPaired(Context ctx) {
        if (!HabixApi.isPaired(ctx)) {
            return;
        }
        String cached = HabixApi.prefs(ctx)
                .getString(PREF_FCM_TOKEN, null);
        if (cached != null && !cached.isEmpty()) {
            registerCachedToken(ctx);
        } else {
            fetchTokenViaReflection(ctx.getApplicationContext());
        }
    }

    private static void registerCachedToken(Context ctx) {
        final Context app = ctx.getApplicationContext();
        if (!HabixApi.isPaired(app)) {
            return;
        }
        SharedPreferences prefs = HabixApi.prefs(app);
        final String token = prefs.getString(PREF_FCM_TOKEN, null);
        if (token == null || token.isEmpty()) {
            return;
        }
        final String registeredFor =
                HabixApi.baseUrl(app) + "|" + token;
        if (registeredFor.equals(prefs.getString(PREF_REGISTERED,
                null))) {
            return;
        }
        new Thread(() -> {
            try {
                HabixApi.doorbellRegisterFcmToken(app, token);
                HabixApi.prefs(app).edit()
                        .putString(PREF_REGISTERED, registeredFor)
                        .apply();
            } catch (Exception ignored) {
                // Backend citofono assente o rete giu': si riprova
                // alla prossima apertura app/boot, senza disturbare.
            }
        }).start();
    }

    /**
     * FirebaseMessaging.getInstance().getToken() per riflessione.
     * Classe assente (build senza Firebase) = nessun effetto.
     */
    private static void fetchTokenViaReflection(final Context ctx) {
        try {
            Class<?> messaging = Class.forName(
                    "com.google.firebase.messaging.FirebaseMessaging");
            Object instance = messaging.getMethod("getInstance")
                    .invoke(null);
            Object task = messaging.getMethod("getToken")
                    .invoke(instance);
            Class<?> listener = Class.forName(
                    "com.google.android.gms.tasks.OnSuccessListener");
            InvocationHandler handler = (proxy, method, args) -> {
                if ("onSuccess".equals(method.getName())
                        && args != null && args.length == 1
                        && args[0] instanceof String) {
                    onNewToken(ctx, (String) args[0]);
                }
                return null;
            };
            Object proxy = Proxy.newProxyInstance(
                    listener.getClassLoader(),
                    new Class<?>[]{listener}, handler);
            Method add = task.getClass()
                    .getMethod("addOnSuccessListener", listener);
            add.invoke(task, proxy);
        } catch (Throwable ignored) {
            // SDK assente o non inizializzato: niente push, il
            // resto dell'app non ne risente.
        }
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
