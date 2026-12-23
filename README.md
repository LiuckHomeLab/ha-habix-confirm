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
- `app/` — app Android **Habix Home Suite**, package invariato
  `it.habix.confirm` (Java, solo framework,
  minSdk 28, targetSdk 34): abbinamento, richieste pendenti,
  BiometricPrompt con CryptoObject e chiavi private separate
  nell'Android Keystore per impronta forte e PIN del telefono.
  Un solo metodo attivo per telefono: impronta se disponibile,
  altrimenti PIN (Android 11+ per legarlo a ogni firma). La chiave
  impronta si invalida se si registra una nuova impronta.
  Grafica Habix e aggiornamenti in-app da GitHub. Widget Home:
  lista spesa, shortcut singolo **1×1 tipo icona** (ridimensionabile)
  e griglia fino a quattro shortcut.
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
   Vault — apre Habix Home Suite in trasparenza sopra la pagina di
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
volta Android chiede di autorizzare Habix Home Suite a installare app).
L'aggiornamento si installa sopra l'app esistente: abbinamento e
chiave di conferma restano. Dal deep link di una sfida il controllo
aggiornamenti non parte, per non ritardare la conferma.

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
