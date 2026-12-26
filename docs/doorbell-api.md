# Habix Citofono — contratto backend ↔ app Habix Home

Prototipo fasi 1–3 (push FCM, schermata chiamata, WebRTC). Backend
generico nel modulo `custom_components/habix_confirm/doorbell.py`:
nessuna entità personale di default, tutto dalle opzioni
dell'integrazione (amministratore): entità suonata (`event` o
`binary_sensor`), entità esito opzionale, camera, snapshot
(vuoto = camera), serratura, servizio rifiuto opzionale, tipi
evento suonata e stati esito opzionali, utenti
autorizzati (vuoto = tutti gli utenti con telefono abbinato),
durata chiamata TTL (30–600 s, default 120) e credenziale Firebase.

## Credenziale Firebase

Due alternative, in ordine di preferenza:

1. **Percorso file** JSON service account nella cartella di
   configurazione HA (relativo = relativo a quella cartella): la
   credenziale resta fuori dalle opzioni/backup config entry.
2. **Contenuto JSON** incollato nelle opzioni: write-only, mai
   riproposto nel form, mai loggato o restituito all'app; campo
   vuoto conserva, casella dedicata rimuove.

Project ID opzionale: vuoto = `project_id` del service account.
Push via FCM HTTP v1 (`POST
https://fcm.googleapis.com/v1/projects/{project}/messages:send`)
con OAuth2 service account (JWT RS256, scope
`https://www.googleapis.com/auth/firebase.messaging`, access token
in cache). Nessuna dipendenza nuova (`cryptography` + sessione
aiohttp HA).

## Autenticazione endpoint telefono

Stesso token del telefono abbinato degli altri endpoint
`phone/*`: header `Authorization: Bearer <device_token>`. Utente e
dispositivo vengono dal pairing, mai dal corpo. In più l'utente
deve essere autorizzato al citofono nelle opzioni. Errori JSON
`{error, code}`: 401 token, 403 non autorizzato, 404 sessione,
409 sessione terminata, 501 WebRTC non supportato, 503 non
configurato/non disponibile.

## Push FCM (data-only, priorità HIGH)

Suonata — l'app costruisce notifica/schermata chiamata:

```json
{"type": "habix_doorbell_ring", "session_id": "…", "state": "ringing",
 "title": "<nome citofono>", "body": "Qualcuno sta suonando",
 "expires_at": "<epoch>", "ring_count": "1",
 "snapshot_available": "true", "camera_available": "true",
 "lock_available": "true"}
```

TTL FCM = tempo residuo sessione, `collapse_key =
habix-doorbell-{session_id}` (suonata ripetuta sostituisce la
precedente, stessa sessione, TTL esteso).

Aggiornamento apertura/rifiuto/scadenza/risposta altrove agli
altri telefoni (apertura non chiude la chiamata: `state: ringing`,
`open_state: opened`): `{"type": "habix_doorbell_update",
"session_id": "…",
"state": "ringing|rejected|expired|answered_elsewhere",
"open_state": "idle|opened", "ended_at": "<epoch>"}` (TTL 60 s,
stessa collapse key).

Esito esterno: entità esito configurabile
(`doorbell_outcome_entity`) e stati configurabili
(`doorbell_answered_states`, `doorbell_missed_states`; default
`accepted_call, answered_elsewhere, accepted, answered` e
`missed_call, missed`). Se l'entità esito non è configurata, il
backend cerca un sensore fratello sullo stesso dispositivo HA con
suffisso `_last_event_type` (caso BTicino Intercom:
`incoming_call` → `accepted_call` quando risponde il posto
interno, `missed_call` se nessuno risponde). Transizioni allo
startup, esiti con timestamp precedente alla suonata e semplici
poll senza cambio evento vengono ignorati. Risposta esterna:
sessione `answered_elsewhere`, nessuna chiamata persa e traccia
discreta `habix_doorbell_answered` a tutti (vedi sotto). Se la risposta è già partita da Habix
Home, l'esito esterno non chiude la conversazione. Esito
`missed_call` esplicito: sessione chiusa subito con persa, senza
attendere il TTL.

Scadenza senza risposta da telefono, apertura o rifiuto: push
`habix_doorbell_missed` una sola volta (TTL 24 h) con
`created_at`, `ended_at` e `snapshot_available`; l'app sostituisce
lo squillo con notifica persistente di chiamata persa.

Prima risposta (da telefono con `POST …/doorbell/answer` o offerta
WebRTC con microfono, oppure da posto interno via esito esterno):
push `habix_doorbell_answered` una sola volta (TTL 24 h) con
`title` («Citofono: risposto da <nome>» se l'utente Habix è
identificabile da persona/nome utente HA, altrimenti «Citofono:
risposto da casa»), `answered_by_name`, `answered_from`
(`phone|home`), `created_at`, `answered_at` e
`snapshot_available`. Chi ha risposto da telefono non la riceve.
L'app la mostra su canale silenzioso (niente suono/vibrazione
aggiuntivi), persistente finché aperta o scartata, con ora e
snapshot; lo squillo si chiude e nessuna persa viene duplicata.
Il solo live (audio recvonly) non è una risposta.

Token FCM morti (`UNREGISTERED`) vengono rimossi dallo store.
Suonata/esito/persa sono loggati con targets/sent/failed (mai token
o credenziali) per diagnosticare mancate consegne.

## Endpoint

| Metodo | Percorso | Corpo / query | Risposta |
| --- | --- | --- | --- |
| POST | `/api/habix_confirm/phone/doorbell/fcm/register` | `{fcm_token, platform?, app_version?}` | `{ok, registered, platform, updated_at, capabilities}` (mai eco token) |
| POST | `…/doorbell/fcm/unregister` | — | `{ok, registered: false}` |
| GET | `…/doorbell/session` | — | `{ok, active, server_time, capabilities, session\|null, last_session}` |
| GET | `…/doorbell/snapshot?session_id=&fresh=1` | — | byte immagine (`Cache-Control: no-store`); cache server 8 s salvo `fresh` |
| POST | `…/doorbell/open` | `{session_id, idempotency_key?}` | `{ok, already_opened, session}` |
| POST | `…/doorbell/reject` | `{session_id}` | `{ok, already_rejected, session}` |
| POST | `…/doorbell/answer` | `{session_id}` | `{ok, already_answered, session}` |
| GET | `…/doorbell/webrtc/config` | — | `{ok, entity_id, webrtc_supported, configuration: {iceServers, iceTransportPolicy}, dataChannel}` |
| POST | `…/doorbell/webrtc/offer` | `{session_id, offer_sdp}` | `{ok, webrtc_session_id, state: answered\|pending, answer, messages, next_since}` |
| GET | `…/doorbell/webrtc/{id}/messages?since=N` | — | `{ok, closed, messages: [{seq, type: answer\|candidate\|error, …}], next_since}` |
| POST | `…/doorbell/webrtc/{id}/candidate` | `{candidate: {candidate, sdpMid, sdpMLineIndex}}` | `{ok}` |
| POST | `…/doorbell/webrtc/{id}/close` | — | `{ok, closed: true}` |

`capabilities`: `{enabled, event_configured, outcome_configured,
camera_configured,
snapshot_configured, lock_configured, reject_configured,
firebase_configured, session_ttl_seconds}`.

`session`: `{session_id,
state: ringing|rejected|expired|answered_elsewhere,
source: entity|test, event_type, created_at, last_ring_at,
expires_at, ended_at, end_reason, ring_count, name,
snapshot_available, camera_available, lock_available,
reject_available, reject_service_configured, open_state,
lock_state, lock_feedback, opened_by_user_id, rejected_by_user_id,
answered_by_user_ids, answered_elsewhere, answered_by_name,
answered_from, answered_at, external_outcome_state}`. Sessione terminata resta visibile fino a
`expires_at`; poi `session: null` e `last_session` con l'esito.

### Apertura idempotente e feedback

`open` chiama `lock.unlock` **una sola volta per sessione**:
doppio tocco, retry e secondo telefono ricevono lo stesso esito
con `already_opened: true`. `session.lock_feedback` è onesto:
`unlocked_observed` se lo stato serratura è passato da
unlocked/unlocking/open entro ~3 s, altrimenti
`service_ok_state_unchanged` (servizio riuscito, stato non cambiato
o serratura momentanea già tornata `locked`): l'app non deve
dichiarare «aperto» fisico nel secondo caso, ma «comando inviato».
Servizio fallito ⇒ 503 `doorbell_open_failed`, sessione ancora
`ringing`, riprovabile.

### Rifiuto

Senza servizio configurato il rifiuto è locale (chiude sessione,
push update). Con servizio (es. uno script) viene chiamato senza
dati; `session.reject_state`: `local_only | service_ok |
service_failed` (la sessione si chiude comunque).

### WebRTC (best effort, limiti dichiarati)

Signaling inoltrato alla camera HA con la stessa API interna del
frontend (`camera/webrtc/get_client_config`, `offer`, `candidate`):
handler dell'entita' camera come il websocket HA (l'entita' delega
al provider registrato, es. go2rtc; le camere native come BTicino
gestiscono offer mode per la vista live e answer mode sulla
suonata reale); messaggi in arrivo bufferizzati con `seq` per il
polling HTTP dell'app (che non ha una websocket HA). `POST /offer`
restituisce **subito** `webrtc_session_id` con `state: pending`
(come il websocket HA restituisce subito la sessione): l'app puo'
cosi' inviare i candidati ICE locali mentre la camera produce
l'answer. Bloccare la risposta fino all'answer ritardava i
candidati locali di oltre 12 s e con BTicino/Netatmo il live
restava in connessione (fix backend 0.2.1 / app 0.5.4). Answer,
candidati remoti ed errori arrivano da
`messages?since=next_since`; offer/messages/candidate includono
`diagnostics` senza SDP/candidati (handler, answer ricevuta,
conteggi ICE locali/remoti, ultimo errore, riepilogo offer:
byte, m-line/direzioni/codec/conteggi candidati).

Fix backend 0.2.2 / app 0.5.6 dal test reale BTicino (answer mai
arrivata, handler terminato, 0 ICE remoti): una sola peer
connection app con audio sendrecv silenzioso dall'inizio e
microfono sostituito sulla stessa sessione con Rispondi (niente
seconda offerta sull'unico peer slot), ordine m-line audio,
video, data channel da config, codec preferiti Opus/H264,
chiusura sessione anche pending, backend che chiude le vecchie
sessioni dello stesso telefono e a fine chiamata senza
cancellare l'handler in attesa ack, timeout app 25 s.

Limiti: funziona solo se la camera supporta WebRTC nativo o un
provider da stream RTSP; **niente transcodifica né fallback HLS**
nel backend (501 `webrtc_not_supported`: l'app ripiega su snapshot
con polling `fresh`). Audio bidirezionale solo se offer/provider
lo negoziano (m-line audio sendrecv): il backend non lo garantisce.
Da verificare sul campo con la camera reale configurata: supporto
WebRTC, latenza answer, audio in uscita.

## Servizio ed eventi HA

- Servizio admin `habix_confirm.doorbell_test_ring`: suonata di
  prova (sessione + push) senza suonare davvero; risposta con
  sessione e riepilogo push `{configured, targets, sent, failed,
  unregistered_removed}`.
- Eventi `habix_confirm_doorbell_ring` `{session_id, source,
  event_type, expires_at}` e `habix_confirm_doorbell_ended`
  `{session_id, state, reason, user_id}` per automazioni.
