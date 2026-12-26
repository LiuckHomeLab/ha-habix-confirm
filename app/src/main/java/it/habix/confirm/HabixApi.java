package it.habix.confirm;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Client telefono per Habix Shortcuts (widget spesa + shortcut).
 * Usa lo stesso abbinamento dell'app Habix Home: prefs "habix_confirm"
 * con ha_url e device_token (Bearer). Nessuna credenziale nuova.
 */
final class HabixApi {

    static final String PREFS = "habix_confirm";

    /** Errore HTTP con codice: 404 = backend Shortcuts assente. */
    static final class ApiException extends Exception {
        final int code;

        ApiException(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    private HabixApi() {
    }

    static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isPaired(Context ctx) {
        SharedPreferences p = prefs(ctx);
        return p.getString("device_token", null) != null
                && p.getString("ha_url", null) != null;
    }

    static String encode(String segment) {
        try {
            return URLEncoder.encode(segment, "UTF-8")
                    .replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            return segment;
        }
    }

    static JSONObject bootstrap(Context ctx) throws Exception {
        return http(ctx, "GET",
                "/api/habix_shortcuts/phone/bootstrap", null);
    }

    static JSONObject suggestions(Context ctx, String query)
            throws Exception {
        return http(ctx, "GET",
                "/api/habix_shortcuts/phone/shopping/suggestions?q="
                        + encode(query == null ? "" : query), null);
    }

    static JSONObject addShopping(Context ctx, String name,
                                  int quantity, String unit)
            throws Exception {
        JSONObject body = new JSONObject()
                .put("name", name)
                .put("quantity", quantity)
                .put("unit", unit);
        return http(ctx, "POST",
                "/api/habix_shortcuts/phone/shopping/add", body);
    }

    static JSONObject runShortcut(Context ctx, String shortcutId)
            throws Exception {
        return http(ctx, "POST",
                "/api/habix_shortcuts/phone/shortcuts/"
                        + encode(shortcutId) + "/run",
                new JSONObject());
    }

    static JSONObject runStatus(Context ctx, String runId)
            throws Exception {
        return http(ctx, "GET",
                "/api/habix_shortcuts/phone/runs/" + encode(runId),
                null);
    }

    // --- Widget Casa (Habix Confirm 0.1.8+): stesso token telefono.
    // 404 = backend HA vecchio: il widget dichiara che serve
    // aggiornare Home Assistant, senza rompersi.

    static JSONObject home(Context ctx) throws Exception {
        return http(ctx, "GET", "/api/habix_confirm/phone/home", null,
                "Aggiorna Home Assistant: per i widget Casa serve "
                        + "Habix Confirm 0.1.8 o successiva.");
    }

    static JSONObject wasteOut(Context ctx) throws Exception {
        return http(ctx, "POST",
                "/api/habix_confirm/phone/waste/out",
                new JSONObject(), HOME_OLD);
    }

    static JSONObject wasteReturned(Context ctx) throws Exception {
        return http(ctx, "POST",
                "/api/habix_confirm/phone/waste/returned",
                new JSONObject(), HOME_OLD);
    }

    static JSONObject reminderDone(Context ctx, String reminderId)
            throws Exception {
        return http(ctx, "POST",
                "/api/habix_confirm/phone/reminders/"
                        + encode(reminderId) + "/done",
                new JSONObject(), HOME_OLD);
    }

    static JSONObject reminderSnooze(Context ctx, String reminderId,
                                     int minutes) throws Exception {
        return http(ctx, "POST",
                "/api/habix_confirm/phone/reminders/"
                        + encode(reminderId) + "/snooze",
                new JSONObject().put("minutes", minutes), HOME_OLD);
    }

    // --- Condividi (app 0.4.2+): creazione promemoria personale.
    // Il backend Confirm delega a Reminder Hub (phone_api); 404 =
    // integrazione Confirm vecchia in Home Assistant.

    static JSONObject createReminder(Context ctx, String title,
                                     String message, String dueAtIso)
            throws Exception {
        JSONObject body = new JSONObject()
                .put("title", title)
                .put("message", message == null ? "" : message)
                .put("due_at", dueAtIso);
        return http(ctx, "POST", "/api/habix_confirm/phone/reminders",
                body,
                "Aggiorna Home Assistant: per creare promemoria da "
                        + "Condividi serve Habix Confirm 0.1.10 o "
                        + "successiva.");
    }

    private static final String HOME_OLD =
            "Aggiorna Home Assistant: per i widget Casa serve "
                    + "Habix Confirm 0.1.8 o successiva.";

    // --- Habix Citofono: contratto in DoorbellContract. Stesso
    // Bearer del telefono abbinato; 404 = backend citofono assente
    // in Home Assistant (aggiornare Habix Confirm), mai un finto ok.

    private static final String DOORBELL_OLD =
            "Citofono non disponibile in Home Assistant: aggiorna "
                    + "Habix Confirm e riprova.";

    static JSONObject doorbellRegisterFcmToken(Context ctx,
                                               String token)
            throws Exception {
        String appVersion = "";
        try {
            appVersion = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0)
                    .versionName;
        } catch (Exception ignored) {
            // Versione solo informativa per il backend.
        }
        JSONObject body = new JSONObject()
                .put("fcm_token", token)
                .put("platform", "android")
                .put("app_version", appVersion == null
                        ? "" : appVersion);
        return http(ctx, "POST",
                DoorbellContract.API_PREFIX + "/fcm/register", body,
                DOORBELL_OLD);
    }

    /** Stato chiamata: {session|null, last_session, ...}. */
    static JSONObject doorbellSession(Context ctx) throws Exception {
        return http(ctx, "GET",
                DoorbellContract.API_PREFIX + "/session", null,
                DOORBELL_OLD);
    }

    /** Snapshot come byte immagine (JPEG/PNG), non JSON. */
    static byte[] doorbellSnapshot(Context ctx, String sessionId)
            throws Exception {
        Raw raw = rawHttp(ctx, "GET",
                DoorbellContract.API_PREFIX + "/snapshot"
                        + "?session_id=" + encode(sessionId)
                        + "&fresh=1", null, 15000);
        if (raw.code < 200 || raw.code >= 300) {
            throw errorFor(raw, DOORBELL_OLD);
        }
        return raw.bytes;
    }

    static JSONObject doorbellOpen(Context ctx, String sessionId)
            throws Exception {
        return http(ctx, "POST",
                DoorbellContract.API_PREFIX + "/open",
                new JSONObject().put("session_id", sessionId)
                        .put("idempotency_key",
                                sessionId + "-open"),
                DOORBELL_OLD, 20000);
    }

    static JSONObject doorbellAnswer(Context ctx, String sessionId)
            throws Exception {
        return http(ctx, "POST",
                DoorbellContract.API_PREFIX + "/answer",
                new JSONObject().put("session_id", sessionId),
                DOORBELL_OLD);
    }

    static JSONObject doorbellReject(Context ctx, String sessionId)
            throws Exception {
        return http(ctx, "POST",
                DoorbellContract.API_PREFIX + "/reject",
                new JSONObject().put("session_id", sessionId),
                DOORBELL_OLD);
    }

    /**
     * Richiesta grezza per il bridge WebView WebRTC: il token resta
     * nel codice nativo, la pagina inline non lo vede mai. Solo
     * percorsi citofono, solo GET/POST.
     *
     * @return {status:int, body:String}
     */
    static JSONObject doorbellBridgeRequest(Context ctx,
                                            String method,
                                            String path,
                                            String bodyJson)
            throws Exception {
        if (!DoorbellContract.isDoorbellApiPath(path)
                || !("GET".equals(method) || "POST".equals(method))) {
            throw new ApiException(400, "Percorso non consentito.");
        }
        JSONObject body = null;
        if (bodyJson != null && !bodyJson.isEmpty()) {
            body = new JSONObject(bodyJson);
        }
        Raw raw = rawHttp(ctx, method, path, body, 20000);
        return new JSONObject()
                .put("status", raw.code)
                .put("body", new String(raw.bytes,
                        StandardCharsets.UTF_8));
    }

    static String baseUrl(Context ctx) {
        String base = prefs(ctx).getString("ha_url", "");
        return base == null ? "" : base;
    }

    private static JSONObject http(Context ctx, String method,
                                   String path, JSONObject body)
            throws Exception {
        return http(ctx, method, path, body,
                "Habix Shortcuts non disponibile in "
                        + "Home Assistant.");
    }

    private static JSONObject http(Context ctx, String method,
                                   String path, JSONObject body,
                                   String notFoundMessage)
            throws Exception {
        return http(ctx, method, path, body, notFoundMessage, 15000);
    }

    private static JSONObject http(Context ctx, String method,
                                   String path, JSONObject body,
                                   String notFoundMessage,
                                   int readTimeoutMs)
            throws Exception {
        Raw raw = rawHttp(ctx, method, path, body, readTimeoutMs);
        if (raw.code < 200 || raw.code >= 300) {
            throw errorFor(raw, notFoundMessage);
        }
        try {
            String text = new String(raw.bytes,
                    StandardCharsets.UTF_8);
            return text.isEmpty()
                    ? new JSONObject() : new JSONObject(text);
        } catch (Exception parseError) {
            return new JSONObject();
        }
    }

    private static ApiException errorFor(Raw raw,
                                         String notFoundMessage) {
        String detail = "";
        try {
            JSONObject json = new JSONObject(new String(raw.bytes,
                    StandardCharsets.UTF_8));
            detail = json.optString("error",
                    json.optString("message", ""));
        } catch (Exception ignored) {
            // Corpo non JSON: resta il solo codice HTTP.
        }
        if (raw.code == 404) {
            return new ApiException(raw.code, notFoundMessage);
        }
        return new ApiException(raw.code,
                "Home Assistant ha risposto " + raw.code
                        + (detail.isEmpty() ? "." : ": " + detail));
    }

    private static final class Raw {
        final int code;
        final byte[] bytes;

        Raw(int code, byte[] bytes) {
            this.code = code;
            this.bytes = bytes;
        }
    }

    private static Raw rawHttp(Context ctx, String method,
                               String path, JSONObject body,
                               int readTimeoutMs) throws Exception {
        SharedPreferences p = prefs(ctx);
        String base = p.getString("ha_url", "");
        if (base == null || base.isEmpty()
                || p.getString("device_token", null) == null) {
            throw new ApiException(0, "Telefono non abbinato.");
        }
        HttpURLConnection conn = (HttpURLConnection)
                new URL(base + path).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(readTimeoutMs);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Authorization",
                "Bearer " + p.getString("device_token", ""));
        if (body != null) {
            conn.setDoOutput(true);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString()
                        .getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 300
                ? conn.getInputStream() : conn.getErrorStream();
        java.io.ByteArrayOutputStream out =
                new java.io.ByteArrayOutputStream();
        if (in != null) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            in.close();
        }
        return new Raw(code, out.toByteArray());
    }
}
