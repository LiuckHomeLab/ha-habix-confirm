# Habix Citofono — lato Android (Habix Home)

Schermata chiamata full-screen nell'app Habix Home
(`it.habix.confirm`), secondo il render approvato: snapshot/live,
indicatori Snapshot/Video/Audio, Rispondi/Rifiuta/Muto, **Apri
cancelletto sempre visibile** con esito `Invio…` → `Aperto ✓`
oppure `Non confermata, riprova`, fallback `Riprova live` /
`Apri HA`.

Stato: Habix Home 0.5.5 con FCM SDK incluso, codice allineato al backend
`doorbell.py`; APK senza `google-services.json` non riceve push. La push FCM si attiva solo con
`google-services.json` reale (sotto).

## Contratto backend

Contratto completo e fonte di verità: [doorbell-api.md](doorbell-api.md)
(modulo `custom_components/habix_confirm/doorbell.py`). Base
`/api/habix_confirm/phone/doorbell`, Bearer del telefono abbinato.
Come l'app lo usa:

- `POST /fcm/register` `{fcm_token, platform, app_version}` — a
  ogni apertura app e ritorno in primo piano, dopo l'abbinamento,
  al boot, a ogni rotazione token e dal pulsante Registra /
  Riprova nella sezione Citofono. Sempre, senza scorciatoia "gia'
  registrato": se il backend perde il token, la prossima apertura
  lo rimette. Esito sempre visibile nella sezione Citofono
  (versione app, Firebase in build, token, permesso notifiche,
  ultimo tentativo/esito): nessun errore silenzioso. (Bug 0.5.1:
  listener aggiunto via reflection sulla classe runtime di Task,
  package-private, IllegalAccessException ingoiata: token mai
  richiesto, `targets=0`. Bug 0.5.2: merge manifest senza
  registrar Firebase messaging/installations/datatransport,
  "Firebase Messaging component is not present"; corretto in
  0.5.3 unendo i meta-data dei componenti duplicati.)
- `GET /session` — poll ogni 5 s: titolo dal `name` sessione,
  scadenza da `expires_at` (epoch), indicatori da
  `snapshot_available` / `camera_available` / `lock_available`.
  Stato terminale, scadenza o sessione sparita ⇒ schermata chiusa
  con esito. `open_state: opened` aggiorna il pulsante senza
  chiudere la chiamata.
- `GET /snapshot?session_id=&fresh=1` — snapshot subito e refresh
  ogni 8 s finché il live non è connesso; un refresh fallito non
  toglie l'ultima immagine buona.
- `POST /open` `{session_id, idempotency_key}` — pulsante sempre
  visibile. `Aperto ✓` **solo** con
  `session.lock_feedback == "unlocked_observed"`;
  `service_ok_state_unchanged` ⇒ `Non confermata, riprova`
  (comando inviato, stato serratura non osservato). L'apertura è
  una sola volta per sessione lato backend: il secondo tocco
  riceve lo stesso esito con `already_opened`.
- `POST /reject` `{session_id}` — Rifiuta/Termina, anche dopo
  aver aperto il cancelletto.
- WebRTC: `GET /webrtc/config` → ICE server; prima
  `POST /webrtc/offer` `{session_id, offer_sdp}` in sola ricezione
  (video+audio visitatore); answer/candidati da
  `GET /webrtc/{id}/messages?since=N` (poll), candidati locali via
  `POST /webrtc/{id}/candidate`, chiusura `POST /webrtc/{id}/close`.
  **Rispondi** chiede il permesso microfono e crea una nuova peer
  connection con traccia microfono sulla m-line audio `sendrecv` +
  nuova offerta; la vecchia connessione si chiude solo a
  negoziazione riuscita. Se il talkback fallisce si resta in sola
  ricezione e l'app lo dichiara. Muto accende/spegne la traccia.
  `501 webrtc_not_supported` ⇒ fallback snapshot dichiarato.
  I candidati ICE locali partono appena il backend restituisce
  `webrtc_session_id`, senza attendere l'answer; i candidati
  remoti arrivati prima dell'answer vengono messi in coda e
  applicati dopo `setRemoteDescription` (prima venivano scartati
  in silenzio). La schermata mostra una riga diagnostica video
  (config ICE, offer, answer, ICE locale/remoto, track/frame) e
  dopo 18 s senza frame dichiara timeout con l'ultimo stadio,
  lasciando snapshot, Riprova live, Apri HA e Apri cancelletto.
  Aprire non chiude la sessione: una nuova negoziazione talkback
  resta possibile finché la chiamata è `ringing`.

## Push FCM

Messaggi **data-only, priorità alta** dal backend (vedi
doorbell-api.md): suonata `habix_doorbell_ring` con `session_id`,
`title`, `body`, `expires_at`; aggiornamento `habix_doorbell_update` con `state`
`ringing|rejected|expired` e `open_state`; solo gli stati
terminali chiudono notifica/schermata.
La notifica full-screen la costruisce l'app: canale dedicato,
vibrazione, suoneria, azioni Rispondi / Apri cancelletto /
Rifiuta (esito apertura nella notifica stessa). Deep link
equivalente senza push: `habixconfirm://doorbell/{session_id}`.

## Firebase senza Gradle

L'app si compila senza Gradle (aapt2 + javac + d8). Firebase è
**opzionale a build-time**:

- **Senza `google-services.json`** (stato attuale): build identica
  a prima, nessun SDK Firebase nell'APK, nessuna push. Restano
  deep link e apertura manuale. Il codice principale non dipende
  da Firebase a compile-time; il recupero token è per riflessione
  e diventa no-op.
- **Con `google-services.json`** in radice repo, in `app/` oppure
  indicato da `HABIX_GOOGLE_SERVICES_JSON`: `build-apk.sh` chiama
  `tools/firebase_build.py`, che
  1. verifica che il file contenga un client Android per
     `it.habix.confirm` e genera le risorse che il plugin
     google-services genererebbe (`google_app_id`,
     `google_api_key`, `gcm_defaultSenderId`, `project_id`, …);
  2. risolve da Maven (Google Maven / Maven Central) le
     dipendenze di `firebase-messaging` **24.1.2** (fissata;
     override `HABIX_FIREBASE_MESSAGING_VERSION`), scarica
     AAR/JAR in `.firebase-cache/` verificando lo SHA-1
     pubblicato;
  3. estrae `classes.jar` e `res/` dalle AAR, unisce manifest
     principale + `app/src/fcm/AndroidManifest.fragment.xml` +
     manifest delle AAR (sostituisce `${applicationId}`,
     dichiara `android:exported` dove manca);
  4. compila anche `app/src/fcm/java`
     (`DoorbellFirebaseMessagingService`) e passa jar/res/package
     ad aapt2/javac/d8 (multidex nativo, minSdk 28).

`google-services.json` e `.firebase-cache/` sono in `.gitignore`:
**non vanno committati**. Nessuna credenziale è presente nel
repo; il file lo fornisce Luca dalla console Firebase (progetto
suo, app Android package `it.habix.confirm`). Per inviare le push
il backend avrà bisogno anche delle credenziali server FCM
(service account) lato Home Assistant: fuori da questo repo.

Registrazione token: a ogni apertura/ritorno in primo piano,
dopo l'abbinamento, al boot e a ogni rotazione token, l'app
chiede un token fresco a Firebase (listener successo/fallimento/
annullamento via reflection sulla classe pubblica `Task`) e
invia `POST /fcm/register`, sempre. Il merge manifest scarta il
servizio FCM base della libreria: resta solo il nostro
`DoorbellFirebaseMessagingService`, cosi' `onNewToken` e messaggi
non sono ambigui.

### Limiti dichiarati

- Non è Gradle/AGP: risoluzione versioni "la più alta vince",
  niente shrinker. La build con un `google-services.json`
  fittizio è stata verificata (AAR, merge manifest, dex, firma);
  init Firebase e consegna push reali si verificano solo con il
  progetto vero sul telefono.
- Android 14+: `USE_FULL_SCREEN_INTENT` va concesso dall'utente
  nelle impostazioni (app non-telefono/sveglia). Senza, la
  chiamata arriva come notifica heads-up; la schermata citofono
  mostra il pulsante per concederlo. Alcuni produttori
  (MIUI/HyperOS) chiedono anche autostart/batteria senza
  restrizioni per le push tempestive.
- Permesso notifiche negato = niente notifica full-screen.
  Permesso microfono negato = si vede/sente il visitatore ma lui
  non sente noi; l'app lo dichiara. Notifiche, schermata intera e
  microfono vanno concessi una prima volta a telefono sbloccato:
  sopra il blocco schermo Android può non mostrare le richieste.
- Il talkback dipende dal backend/citofono: se la
  ri-negoziazione `talkback:true` viene rifiutata, l'app resta in
  sola ricezione e lo dichiara ("Microfono non attivo").
- **Apri cancelletto è raggiungibile da blocco schermo senza
  sblocco** (scelta del render approvato: sempre visibile). Chi
  ha in mano il telefono durante una chiamata può aprire:
  tenerne conto prima di attivare la push.
- Il token di abbinamento non entra mai nella WebView: le
  chiamate WebRTC passano da un bridge nativo che accetta solo
  percorsi `/api/habix_confirm/phone/doorbell/*` in GET/POST.

## File

- `DoorbellActivity.java` — schermata chiamata + client WebRTC
  inline (WebView) con bridge nativo.
- `DoorbellContract.java` — contratto e logica pura
  (test: `tests/java/DoorbellContractTest.java`).
- `DoorbellNotifications.java` — canale, notifica full-screen,
  azioni.
- `DoorbellActionReceiver.java` — Apri/Rifiuta dalla notifica,
  con esito nella notifica stessa.
- `DoorbellPush.java` — payload FCM → notifica, registrazione
  token (riflessione, nessuna dipendenza compile-time).
- `app/src/fcm/` — servizio Firebase + frammento manifest,
  compilati solo nelle build con `google-services.json`.
- `tools/firebase_build.py` — resolver Maven/merge manifest.
- `HabixApi.java` — endpoint citofono con Bearer di abbinamento.
