package it.habix.confirm;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;

/**
 * Servizio Firebase Cloud Messaging per le chiamate citofono.
 *
 * Questo file NON fa parte del sorgente principale: viene
 * compilato solo quando la build include Firebase Messaging,
 * cioe' quando google-services.json e' presente (vedi
 * build-apk.sh, tools/firebase_build.py e
 * docs/citofono-android.md). Senza quel file l'app si compila
 * come prima e questo servizio semplicemente non esiste
 * nell'APK: nessuna credenziale inventata, nessun crash.
 *
 * Contratto push (docs/doorbell-api.md): messaggio data-only ad
 * alta priorita' {type:"habix_doorbell_ring", session_id, title,
 * body, ...} per la suonata e {type:"habix_doorbell_update",
 * session_id, state} per l'esito. La notifica full-screen la
 * costruisce DoorbellPush.
 */
public class DoorbellFirebaseMessagingService
        extends FirebaseMessagingService {

    @Override
    public void onMessageReceived(RemoteMessage message) {
        String title = null;
        String body = null;
        if (message.getNotification() != null) {
            title = message.getNotification().getTitle();
            body = message.getNotification().getBody();
        }
        DoorbellPush.handleData(this, message.getData(), title, body);
    }

    @Override
    public void onNewToken(String token) {
        DoorbellPush.onNewToken(this, token);
    }
}
