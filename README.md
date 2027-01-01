# Habix Confirm

Conferma identità dal telefono per Home Assistant: allarme, Key Vault,
shortcut e automazioni chiedono conferma, l'app Android nativa chiede
l'impronta oppure — solo se l'impronta non è disponibile — il
PIN/segno/password del telefono, e firma crittograficamente una sfida
monouso. Home Assistant verifica la firma ed esegue solo dopo la
verifica. Codici allarme e password non arrivano mai al telefono.

Distribuzione APK diretto (niente Play Store), dedicata alla suite Habix.

![Icona Habix Confirm](custom_components/habix_confirm/brand/icon.png)

![Pannello utente Habix Confirm](docs/pannello.png)

## Componenti

- `custom_components/habix_confirm/` — integrazione Home Assistant:
  abbinamento dispositivi con codice monouso, sfide monouso (90 s),
  verifica firma ECDSA P-256, eventi `habix_confirm_confirmed` /
  `habix_confirm_denied`, revoca dispositivo. Pannello utente
  **Habix Confirm** in barra laterale, sempre visibile a tutti (non
  solo admin): ognuno scarica l'app (con QR da computer), genera da
  solo il codice di abbinamento per il proprio utente e gestisce
  solo i propri telefoni — metodo consentito (impronta o PIN del
  telefono), prova conferma, rinomina, revoca immediata e codice per
  cambiare metodo. Permessi lato server: nessun dato di altri utenti.
- `app/` — app Android **Habix Home**, package invariato
  `it.habix.confirm` (Java, solo framework,
  minSdk 28, targetSdk 34): abbinamento, richieste pendenti,
  BiometricPrompt con CryptoObject e chiavi private separate
  nell'Android Keystore per impronta forte e PIN del telefono.
  Un solo metodo attivo per telefono: impronta se disponibile,
  altrimenti PIN (Android 11+ per legarlo a ogni firma). La chiave
  impronta si invalida se si registra una nuova impronta.
  Grafica Habix e aggiornamenti in-app da GitHub. Schermata
  principale in quattro sezioni con navigazione in basso (app
  0.5.6): **Casa** (stato, richiesta da confermare, tessere
  Citofono/Widget/Spesa/Identità), **Citofono** (stato chiamate,
  registrazione telefono, diagnostica richiudibile), **Widget**
  (stato, shortcut, widget disponibili) e **Impostazioni**
  (metodo identità, aggiornamenti, abbinamento). Widget Home:
  lista spesa, shortcut singolo **1×1 tipo icona** (ridimensionabile),
  griglia fino a quattro shortcut, **Rifiuti 4×2** (tipi colorati,
  pannolini, Segna fuori/ritirato), **Promemoria 4×2** (propri,
  Fatto, Rimanda 1h, Nuovo apre Reminder Hub in HA) e **Casa a
  colpo d'occhio 4×2** (allarme, basculante, rifiuti, promemoria),
  tutti ridimensionabili, aggiornamento periodico 30 minuti + tocco;
  il tocco apre app Home Assistant Companion (browser solo se
  app assente),
  cache ultimo dato. **I widget Rifiuti/Promemoria/Casa funzionano
  dopo l'installazione in HA di Habix Confirm 0.1.8 con Waste
  Collection Calendar e Reminder Hub aggiornati**; con backend
  vecchio dichiarano che serve aggiornare Home Assistant.
  **Condividi** (app 0.4.2): Habix Home è destinazione di condivisione
  per testo e link (`ACTION_SEND text/plain`, niente foto): card con
  testo modificabile e scelta «Aggiungi a spesa» (Smart Basket via
  Habix Shortcuts, quantità/unità suggerite dal testo) o «Crea
  promemoria» (personale, data/ora suggerite da espressioni come
  «domani alle 18:30» e sempre modificabili). Nulla viene salvato
  senza conferma; telefono non abbinato o backend vecchio danno un
  errore chiaro senza perdere il testo. La creazione promemoria usa
  `POST /api/habix_confirm/phone/reminders` (integrazione 0.1.10),
  che delega al `phone_api` di Reminder Hub (`async_create`):
  senza quel metodo risponde 503 dichiarato.
- `app-version.json` — canale di aggiornamento dell'app: versione,
  URL APK e SHA-256 letti dall'app all'apertura. La versione
  dell'app è indipendente da quella dell'integrazione HA: un
  aggiornamento solo-app non richiede installazione né riavvio HA.
- `docs/piano-architettura.md` — architettura e limiti dichiarati.
- `build-apk.sh` — build APK senza Gradle (toolchain JDK 17 +
  Android SDK 34 e chiave di firma fuori dal repo, via
  `HABIX_TOOLCHAIN` / `HABIX_KEYSTORE`; chiave mai pubblicata).
  Dopo la build aggiorna `app-version.json` con versione, URL e
  SHA-256 del nuovo APK.
- `tests/test_flow.py` — flusso completo simulato fuori da HA.
- `tests/test_phone_home.py` — backend Casa/widget: aggregazione,
  moduli mancanti, delega azioni, errori, opzioni, creazione
  promemoria da Condividi.
- `tests/java/ShareParserTest.java` — parsing Condividi su JVM
  (quantità spesa, data/ora promemoria), senza Android.

## Uso

1. Installa l'integrazione (Marketplace/HACS o copia manuale) e
   aggiungila in **Impostazioni → Dispositivi e servizi**
   (passaggio da amministratore, una volta sola).
2. Ogni utente apre il pannello **Habix Confirm** in barra laterale
   e scarica l'app Android da lì (da computer: QR da inquadrare).
   Android chiederà conferma perché non viene dal Play Store:
   **Installa comunque**.
3. Nello stesso pannello tocca **Abbina telefono**: codice monouso
   (10 minuti) generato da solo, legato al proprio utente HA, senza
   chiedere all'amministratore. Generarne uno nuovo invalida il
   precedente. (Resta anche il servizio admin
   `habix_confirm.create_pairing_code` per creare codici per altri.)
4. Nell'app inserisci URL HA (https), nome telefono e codice →
   **Abbina questo telefono**. Il pannello si accorge da solo
   dell'abbinamento e mostra il telefono attivo, con metodo
   consentito, prova conferma, rinomina e revoca in **Gestisci**.
   Se il telefono non ha impronta disponibile ma ha PIN/segno/
   password, all'abbinamento viene registrata la chiave PIN; senza
   né impronta né PIN l'app chiede di impostarne uno prima di
   abbinare.
5. Qualsiasi integrazione/automazione chiama `habix_confirm.request`
   con `action_id`, titolo e descrizione: la notifica Companion
   parte da sola verso il telefono dell'utente (riconosciuto da
   persona e device tracker; `notify_service` opzionale la forza
   su un servizio preciso). Vale anche per chi crea la sfida dal
   manager, come Key Vault. Tocco sulla notifica — o deep link
   diretto da un pannello, come «Sblocca con impronta» di Key
   Vault — apre Habix Home in trasparenza sopra la pagina di
   Home Assistant, che resta visibile dietro: niente interfaccia
   dell'app, solo il prompt automatico (impronta o PIN del telefono
   secondo il metodo registrato). A conferma, rifiuto o
   annullamento l'app si chiude proprio e
   si torna a Home Assistant, e la notifica viene rimossa dal
   telefono. Annullare il prompt rifiuta la richiesta in HA, così
   chi attende lo sa subito invece di aspettare la scadenza.
   Aperta invece a mano dall'icona, l'app mostra la UI normale
   (abbinamento, aggiornamenti, prova conferma); anche da lì, a
   richiesta confermata o annullata si chiude del tutto.
   Alla conferma verificata parte l'evento
   `habix_confirm_confirmed` con `auth_method` (`biometric` o
   `device_credential`, provato dalla chiave che ha firmato); al
   rifiuto `habix_confirm_denied`.

## Aggiornamenti app

Niente Play Store: all'apertura manuale l'app legge
`app-version.json` dal repo GitHub; se c'è una versione più recente
mostra «Aggiorna a x.y.z». Al tocco scarica l'APK, verifica SHA-256,
pacchetto, versione e **stessa firma** dell'app installata, poi avvia
l'installer di sistema (conferma finale sempre dell'utente; la prima
volta Android chiede di autorizzare Habix Home a installare app).
L'aggiornamento si installa sopra l'app esistente: abbinamento e
chiave di conferma restano. Dal deep link di una sfida il controllo
aggiornamenti non parte, per non ritardare la conferma.

In più l'app controlla gli aggiornamenti **in background circa una
volta al giorno** (JobScheduler di sistema, nessuna dipendenza:
periodo 24 ore con finestra flessibile 6 ore, solo con rete,
persistente tra riavvii; Android può rimandarlo per risparmio
batteria, quindi cadenza reale circa giornaliera, non a orario
esatto). Se c'è una versione nuova arriva una notifica locale
**una sola volta per versione** («Habix Home aggiornamento
disponibile»); il tocco apre l'app sulla sezione Aggiornamenti.
Mai durante una conferma impronta (controllo rimandato di 15
minuti). Permesso notifiche Android 13+ chiesto una volta senza
bloccare l'app: se negato, niente notifica ma controllo manuale
invariato.

## Widget Casa e Android Auto: backend telefono

Opzioni generiche dell'integrazione (config flow, opzioni o card
«Widget Casa e Android Auto» del pannello, solo amministratore):
`alarm_entity` (allarme), `garage_cover_entity` (basculante),
`power_entity` (sensore potenza per il consumo in auto),
`gate_lock_entity` (serratura cancelletto) e
`temperature_entities` (lista climate/sensori temperatura,
opzionale), nessun default personale. Le luci accese in auto sono
contate da sole (`light.*`), solo se esistono luci in Home
Assistant.

Endpoint autenticati con il token del telefono abbinato (utente dal
device, mai un parametro):

- `GET /api/habix_confirm/phone/home` — aggrega `waste` da
  `hass.data["serit_rifiuti"]["phone_api"].async_summary(user_id)`,
  `reminders` da
  `hass.data["reminder_hub"]["phone_api"].async_summary(user_id)` e
  `home.alarm`/`home.garage`/`home.gate`/`home.power`/
  `home.lights`/`home.temperatures`
  (`available/configured/entity_id/name/state/label/tone`, etichette
  italiane; consumo normalizzato in W/kW, temperature in °C) e
  `car` con le stesse sezioni più `waste`, per Android Auto.
  Moduli assenti o entità non configurate ⇒ sezione
  `available: false` / «Non configurato», mai rotture: in auto un
  elemento senza sorgente non viene proprio mostrato.

**Android Auto (app 0.5.13, prototipo locale non pubblicato)**:
categoria IOT via Car App Library (`app` + `app-projected` 1.4.0,
build senza Gradle con `tools/car_build.py`, cache `.car-cache/`
non committata; Firebase, se presente, risolto nello stesso grafo).
Schermata auto a template: shortcut scelti sul telefono (sezione
**Android Auto** in Impostazioni: interruttori elementi di stato,
tutti attivi di default, e scelta shortcut max 6, default i primi
6) con conferma prima dell'esecuzione ed esito, più stato casa
solo per le sezioni `available`. Aggiornamento all'apertura e ogni
30 secondi. Finché il prototipo non viene pubblicato,
`app-version.json` e il download dal pannello restano a 0.5.12.
Prova in auto reale: app installata a mano fuori dal Play Store,
serve modalità sviluppatore Android Auto con «origini sconosciute»
attive, altrimenti l'app non compare sullo schermo dell'auto.
- `POST /api/habix_confirm/phone/waste/out` e `.../waste/returned`
  — delegano al `phone_api` Rifiuti (idempotenti lato modulo).
- `POST /api/habix_confirm/phone/reminders/{id}/done` e
  `.../reminders/{id}/snooze` (minuti, default 60) — delegano al
  `phone_api` Reminder Hub, che verifica proprietà dell'utente.

Errori onesti: 401 token assente/non valido, 403 non consentito,
404 non trovato, 503 modulo assente/non disponibile.

## Citofono: backend telefono (prototipo FCM)

Modulo separato `doorbell.py`, generico e senza default personali:
dalle opzioni dell'integrazione (solo amministratore) entità
suonata (`event`/`binary_sensor`), entità esito opzionale, camera,
snapshot, serratura, servizio rifiuto opzionale, utenti
autorizzati (vuoto = tutti i telefoni abbinati), TTL chiamata e
credenziale Firebase (percorso
file JSON service account consigliato, oppure contenuto write-only
nelle opzioni; mai loggata né restituita all'app).

La suonata crea una sessione chiamata con TTL e manda push FCM
HTTP v1 data-only ad alta priorità ai telefoni abbinati autorizzati
(token FCM registrati dall'app, persistenti in store dedicato).
Se l'entità esito — configurata, oppure sensore
`_last_event_type` sullo stesso dispositivo, come BTicino
Intercom — segnala `accepted_call`/`answered_elsewhere`, la
risposta dal posto interno o da un altro dispositivo chiude lo
squillo senza notifica di chiamata persa; `missed_call` chiude
subito con la persa. Stati esito configurabili nelle opzioni.
Chi non ha risposto riceve una traccia discreta e persistente
(senza suono/vibrazione aggiuntivi, con ora e snapshot): «risposto
da <nome>» se risponde un utente Habix identificabile, altrimenti
semplicemente «risposto da casa»; chi risponde non la riceve.
Endpoint telefono con lo stesso token del pairing: registrazione
token FCM, stato sessione, snapshot proxy, apertura idempotente con
feedback stato serratura, rifiuto, signaling WebRTC inoltrato alla
camera HA (provider go2rtc o nativo; 501 onesto se la camera non
supporta WebRTC, ripiego snapshot). Servizio admin
`habix_confirm.doorbell_test_ring` per la suonata di prova; eventi
`habix_confirm_doorbell_ring` / `_ended` per automazioni.
Contratto completo app: [docs/doorbell-api.md](docs/doorbell-api.md);
lato Android (schermata chiamata, WebRTC in WebView, build
Firebase senza Gradle): [docs/citofono-android.md](docs/citofono-android.md).

## API per altre integrazioni Habix

Le integrazioni Habix possono creare sfide dal manager (`hass.data["habix_confirm"]`): `create_challenge(...)` invia la notifica Companion di default; con `notify=False` non parte nessuna notifica, per richieste già in primo piano sul telefono (es. widget). `notify_service_for_user(user_id)` restituisce il servizio Companion completo dell'utente (`notify.mobile_app_...`) solo con match univoco, altrimenti `None`; `device_for_token(token)` identifica il telefono abbinato dal suo token.

## Sicurezza

- HA custodisce solo la chiave pubblica e l'hash del token dispositivo.
- Sfida monouso legata ad azione e contesto (anti-replay): una firma
  per «disarma» non vale per un'altra azione.
- Senza il metodo registrato (impronta o PIN del telefono) il
  telefono non può approvare nulla; il token da solo legge solo le
  sfide.
- Un telefono ha **un solo metodo attivo**: chi ha l'impronta non
  conserva anche una chiave PIN più debole, e il PIN viene chiesto
  solo se l'impronta non è disponibile. Passare da impronta a PIN o
  viceversa richiede un codice monouso generato nel pannello HA
  dallo stesso utente e sostituisce la chiave: mai in silenzio.
  I telefoni abbinati prima del fallback PIN restano impronta finché
  l'utente non attiva esplicitamente il PIN con quel codice.
- Il metodo in evento/audit è verificato lato server: la firma deve
  valere con la chiave registrata per quel metodo, quindi una firma
  PIN non può dichiararsi impronta.
- Citofono: endpoint solo per telefoni abbinati di utenti
  autorizzati nelle opzioni; credenziale Firebase mai in log,
  risposte app o repository; apertura serratura una sola volta per
  sessione di chiamata.
