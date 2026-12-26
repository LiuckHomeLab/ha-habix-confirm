package it.habix.confirm;

import java.util.HashMap;
import java.util.Map;

/**
 * Test JVM del contratto Habix Citofono, senza Android ne' JUnit.
 * Esecuzione (toolchain locale fuori dal repo):
 *   javac -encoding UTF-8 -d /tmp/doorbell-test \
 *     app/src/main/java/it/habix/confirm/DoorbellContract.java \
 *     tests/java/DoorbellContractTest.java
 *   java -cp /tmp/doorbell-test it.habix.confirm.DoorbellContractTest
 */
public final class DoorbellContractTest {

    private static int checks;

    private DoorbellContractTest() {
    }

    private static void eq(Object expected, Object actual,
                           String label) {
        checks++;
        if (expected == null ? actual != null
                : !expected.equals(actual)) {
            throw new AssertionError(label + ": atteso <" + expected
                    + "> ottenuto <" + actual + ">");
        }
    }

    private static void isTrue(boolean value, String label) {
        checks++;
        if (!value) {
            throw new AssertionError(label);
        }
    }

    public static void main(String[] args) {
        // Session id: solo caratteri sicuri in URL.
        isTrue(DoorbellContract.isValidSessionId("call-2026_12.24"),
                "session id valido");
        isTrue(!DoorbellContract.isValidSessionId("a/b"),
                "slash rifiutato");
        isTrue(!DoorbellContract.isValidSessionId(".."),
                "dotdot rifiutato");
        isTrue(!DoorbellContract.isValidSessionId(""),
                "vuoto rifiutato");
        isTrue(!DoorbellContract.isValidSessionId(null),
                "null rifiutato");

        // Deep link.
        eq("abc-123", DoorbellContract.sessionIdFromDeepLink(
                "habixconfirm://doorbell/abc-123"), "deep link path");
        eq("abc-123", DoorbellContract.sessionIdFromDeepLink(
                "habixconfirm://doorbell/abc-123?x=1"),
                "deep link con query");
        eq("abc-123", DoorbellContract.sessionIdFromDeepLink(
                "habixconfirm://doorbell?session_id=abc-123"),
                "deep link query session_id");
        eq(null, DoorbellContract.sessionIdFromDeepLink(
                "habixconfirm://challenge/abc-123"),
                "deep link challenge non e' citofono");
        eq(null, DoorbellContract.sessionIdFromDeepLink(
                "habixconfirm://doorbell/a%2Fb"),
                "session id con slash codificato rifiutato");
        eq(null, DoorbellContract.sessionIdFromDeepLink(null),
                "deep link null");

        // Payload FCM data.
        Map<String, String> data = new HashMap<>();
        data.put("type", "habix_doorbell_ring");
        data.put("session_id", "call-1");
        eq("call-1", DoorbellContract.sessionIdFromFcmData(data),
                "fcm citofono");
        data.put("type", "altro_tipo");
        eq(null, DoorbellContract.sessionIdFromFcmData(data),
                "fcm altro tipo ignorato");
        data.remove("type");
        eq("call-1", DoorbellContract.sessionIdFromFcmData(data),
                "fcm senza tipo ma con session_id");
        eq(null, DoorbellContract.sessionIdFromFcmData(null),
                "fcm null");

        // Stati terminali.
        isTrue(DoorbellContract.isTerminalState("ended"), "ended");
        isTrue(DoorbellContract.isTerminalState("expired"),
                "expired");
        isTrue(DoorbellContract.isTerminalState("rejected"),
                "rejected");
        isTrue(DoorbellContract.isTerminalState(
                "answered_elsewhere"), "answered_elsewhere");
        isTrue(!DoorbellContract.isTerminalState("ringing"),
                "ringing non terminale");
        isTrue(!DoorbellContract.isTerminalState("answered"),
                "answered non terminale");

        // Push di esito.
        Map<String, String> update = new HashMap<>();
        update.put("type", "habix_doorbell_update");
        update.put("session_id", "call-1");
        update.put("state", "rejected");
        eq("rejected",
                DoorbellContract.updateStateFromFcmData(update),
                "update rejected");
        update.put("state", "answered_elsewhere");
        eq("answered_elsewhere",
                DoorbellContract.updateStateFromFcmData(update),
                "update answered_elsewhere");
        eq(null, DoorbellContract.sessionIdFromFcmData(update),
                "update non e' una suonata");
        update.put("state", "ringing");
        eq(null, DoorbellContract.updateStateFromFcmData(update),
                "update ringing non valido");

        // Traccia discreta risposto: nome o semplicemente da casa.
        Map<String, String> answered = new HashMap<>();
        answered.put("type", "habix_doorbell_answered");
        answered.put("session_id", "call-1");
        isTrue(DoorbellContract.isAnsweredCallData(answered),
                "push answered valida");
        eq(null, DoorbellContract.sessionIdFromFcmData(answered),
                "answered non e' una suonata");
        eq("Risposto da Giulia", DoorbellContract.answeredLabel(
                "Giulia", "phone"), "nome rispondente");
        eq("Risposto da casa", DoorbellContract.answeredLabel(
                "", "home"), "posto interno = da casa");
        eq("Risposto da casa", DoorbellContract.answeredLabel(
                null, "phone"), "nome ignoto = da casa");

        // Esito apertura: "aperto" solo con sblocco osservato.
        eq(DoorbellContract.OPEN_CONFIRMED,
                DoorbellContract.openOutcome(
                        true, "unlocked_observed"),
                "sblocco osservato = aperto");
        eq(DoorbellContract.OPEN_UNCONFIRMED,
                DoorbellContract.openOutcome(
                        true, "service_ok_state_unchanged"),
                "servizio ok senza osservazione = non confermata");
        eq(DoorbellContract.OPEN_UNCONFIRMED,
                DoorbellContract.openOutcome(true, ""),
                "feedback assente = non confermata");
        eq(DoorbellContract.OPEN_FAILED,
                DoorbellContract.openOutcome(
                        false, "unlocked_observed"),
                "ok false = fallita");

        // Bridge WebView: solo percorsi citofono.
        isTrue(DoorbellContract.isDoorbellApiPath(
                "/api/habix_confirm/phone/doorbell/webrtc/offer"),
                "percorso webrtc consentito");
        isTrue(!DoorbellContract.isDoorbellApiPath(
                "/api/habix_confirm/phone/home"),
                "percorso non citofono rifiutato");
        isTrue(!DoorbellContract.isDoorbellApiPath(
                "/api/habix_confirm/phone/doorbell/../respond"),
                "path traversal rifiutato");
        isTrue(!DoorbellContract.isDoorbellApiPath(null),
                "percorso null rifiutato");

        System.out.println("DoorbellContractTest: " + checks
                + " controlli ok");
    }
}
