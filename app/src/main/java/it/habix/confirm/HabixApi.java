package it.habix.confirm;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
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
        conn.setReadTimeout(15000);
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
        JSONObject json;
        try {
            json = sb.length() == 0
                    ? new JSONObject() : new JSONObject(sb.toString());
        } catch (Exception parseError) {
            json = new JSONObject();
        }
        if (code < 200 || code >= 300) {
            String detail = json.optString("error",
                    json.optString("message", ""));
            if (code == 404) {
                throw new ApiException(code, notFoundMessage);
            }
            throw new ApiException(code, "Home Assistant ha risposto "
                    + code + (detail.isEmpty() ? "." : ": " + detail));
        }
        return json;
    }
}
