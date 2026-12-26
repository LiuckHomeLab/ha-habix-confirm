package it.habix.confirm;

import java.util.Map;

/**
 * Contratto Habix Citofono lato telefono, logica pura senza Android
 * (testabile su JVM, vedi tests/java/DoorbellContractTest.java).
 *
 * Contratto backend completo in docs/doorbell-api.md (modulo
 * custom_components/habix_confirm/doorbell.py). Base endpoint:
 * /api/habix_confirm/phone/doorbell, autenticazione Bearer con lo
 * stesso token del telefono abbinato. In sintesi:
 *
 *   POST .../fcm/register   {fcm_token, platform, app_version}
 *   GET  .../session        -> {session|null, last_session,
 *                               capabilities, server_time}
 *   GET  .../snapshot?session_id=&fresh=1 -> byte immagine
 *   POST .../open           {session_id, idempotency_key}
 *        -> {ok, already_opened, session{lock_feedback}}:
 *        "aperto" fisico solo con lock_feedback
 *        "unlocked_observed"; "service_ok_state_unchanged" =
 *        comando inviato, apertura non confermata.
 *   POST .../reject         {session_id}
 *   POST .../answer         {session_id}  (Rispondi esplicito:
 *        gli altri utenti ricevono traccia discreta con nome)
 *   GET  .../webrtc/config  -> {configuration:{iceServers,
 *                               iceTransportPolicy},
 *                               webrtc_supported}
 *   POST .../webrtc/offer   {session_id, offer_sdp}
 *        -> {webrtc_session_id, state:answered|pending, answer,
 *            messages, next_since}
 *   GET  .../webrtc/{id}/messages?since=N
 *        -> {messages:[{seq,type:answer|candidate|error,...}],
 *            next_since, closed}
 *   POST .../webrtc/{id}/candidate
 *        {candidate:{candidate, sdpMid, sdpMLineIndex}}
 *   POST .../webrtc/{id}/close
 *
 * Stati sessione: ringing | rejected | expired |
 * answered_elsewhere; open_state separato idle|opened. Aprire
 * non chiude la chiamata: live e audio restano negoziabili.
 * answered_elsewhere = risposta dal posto interno o da un altro
 * dispositivo: squillo chiuso, nessuna chiamata persa.
 *
 * Push FCM data-only ad alta priorita': suonata
 * {type:"habix_doorbell_ring", session_id, title, body,
 * expires_at(epoch), ...}; esito {type:"habix_doorbell_update",
 * session_id, state:"ringing|rejected|expired|answered_elsewhere",
 * open_state:"idle|opened"}.
 * Deep link equivalente: habixconfirm://doorbell/{session_id}
 */
final class DoorbellContract {

    static final String API_PREFIX =
            "/api/habix_confirm/phone/doorbell";
    static final String FCM_TYPE_RING = "habix_doorbell_ring";
    static final String FCM_TYPE_UPDATE =
            "habix_doorbell_update";
    static final String FCM_TYPE_MISSED =
            "habix_doorbell_missed";
    static final String FCM_TYPE_ANSWERED =
            "habix_doorbell_answered";

    // Esiti apertura cancelletto mostrati all'utente.
    static final String OPEN_CONFIRMED = "confirmed";
    static final String OPEN_UNCONFIRMED = "unconfirmed";
    static final String OPEN_FAILED = "failed";

    private DoorbellContract() {
    }

    /** Session id accettabile in URL/percorso: niente separatori. */
    static boolean isValidSessionId(String id) {
        if (id == null || id.isEmpty() || id.length() > 128) {
            return false;
        }
        boolean hasAlphanumeric = false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean alphanumeric = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9');
            hasAlphanumeric = hasAlphanumeric || alphanumeric;
            if (!alphanumeric && c != '-' && c != '_' && c != '.') {
                return false;
            }
        }
        // "." e ".." non sono sessioni (e sarebbero traversal).
        return hasAlphanumeric;
    }

    /**
     * Estrae la sessione da un deep link
     * habixconfirm://doorbell/{id} oppure
     * habixconfirm://doorbell?session_id={id}. Null se non valido.
     */
    static String sessionIdFromDeepLink(String uri) {
        if (uri == null) {
            return null;
        }
        String prefix = "habixconfirm://doorbell";
        if (!uri.startsWith(prefix)) {
            return null;
        }
        String rest = uri.substring(prefix.length());
        String id = null;
        if (rest.startsWith("/")) {
            id = rest.substring(1);
            int cut = id.length();
            int q = id.indexOf('?');
            if (q >= 0) {
                cut = Math.min(cut, q);
            }
            int slash = id.indexOf('/');
            if (slash >= 0) {
                cut = Math.min(cut, slash);
            }
            id = id.substring(0, cut);
        } else if (rest.startsWith("?")) {
            for (String pair : rest.substring(1).split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && "session_id".equals(pair.substring(0, eq))) {
                    id = pair.substring(eq + 1);
                }
            }
        }
        if (id != null) {
            try {
                id = java.net.URLDecoder.decode(id, "UTF-8");
            } catch (Exception ignored) {
                // Resta l'id grezzo: la validazione sotto decide.
            }
        }
        return isValidSessionId(id) ? id : null;
    }

    /**
     * Sessione da un payload data FCM. Accetta solo il tipo
     * citofono (o tipo assente con session_id, per backend
     * minimali); altri tipi vengono ignorati, mai aperti a caso.
     */
    static String sessionIdFromFcmData(Map<String, String> data) {
        if (data == null) {
            return null;
        }
        String type = data.get("type");
        if (type != null && !type.isEmpty()
                && !FCM_TYPE_RING.equals(type)
                && !"habix_doorbell".equals(type)
                && !"doorbell_call".equals(type)) {
            return null;
        }
        String id = data.get("session_id");
        if (id == null) {
            id = data.get("call_id");
        }
        if (id == null) {
            id = data.get("id");
        }
        return isValidSessionId(id) ? id : null;
    }

    /** Stati in cui la chiamata e' finita per tutti. */
    static boolean isTerminalState(String state) {
        return "rejected".equals(state)
                || "answered_elsewhere".equals(state)
                || "ended".equals(state)
                || "expired".equals(state)
                || "cancelled".equals(state)
                || "canceled".equals(state);
    }

    /**
     * Interpreta la risposta di /open del backend. "Aperto" fisico
     * si dichiara solo con lock_feedback "unlocked_observed"
     * (sblocco osservato nello stato serratura): servizio riuscito
     * senza cambio stato osservato e' "comando inviato, apertura
     * non confermata", mai un successo inventato.
     */
    static String openOutcome(boolean ok, String lockFeedback) {
        if (!ok) {
            return OPEN_FAILED;
        }
        return "unlocked_observed".equals(lockFeedback)
                ? OPEN_CONFIRMED : OPEN_UNCONFIRMED;
    }

    /**
     * Stato da un push di esito (habix_doorbell_update), oppure
     * null se non e' un update citofono valido.
     */
    static String updateStateFromFcmData(Map<String, String> data) {
        if (data == null
                || !FCM_TYPE_UPDATE.equals(data.get("type"))
                || !isValidSessionId(data.get("session_id"))) {
            return null;
        }
        String state = data.get("state");
        return isTerminalState(state)
                ? state : null;
    }

    static boolean isAnsweredCallData(Map<String, String> data) {
        return data != null
                && FCM_TYPE_ANSWERED.equals(data.get("type"))
                && isValidSessionId(data.get("session_id"));
    }

    /** "Risposto da Giulia" oppure semplicemente "Risposto da casa". */
    static String answeredLabel(String name, String from) {
        if ("phone".equals(from) && name != null
                && !name.trim().isEmpty()) {
            return "Risposto da " + name.trim();
        }
        return "Risposto da casa";
    }

    static boolean isMissedCallData(Map<String, String> data) {
        return data != null
                && FCM_TYPE_MISSED.equals(data.get("type"))
                && isValidSessionId(data.get("session_id"));
    }

    /** Solo percorsi citofono possono passare dal bridge WebView. */
    static boolean isDoorbellApiPath(String path) {
        return path != null
                && (path.equals(API_PREFIX)
                || path.startsWith(API_PREFIX + "/"))
                && !path.contains("..");
    }
}
