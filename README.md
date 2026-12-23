# Habix Confirm

Conferma generica con impronta dal telefono per Home Assistant: allarme,
Key Vault e automazioni chiedono conferma, l'app Android nativa chiede
l'impronta e firma crittograficamente una sfida monouso. Home Assistant
verifica la firma ed esegue solo dopo la verifica. Codici allarme e
password non arrivano mai al telefono.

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
  solo i propri telefoni — prova impronta, rinomina, revoca
  immediata. Permessi lato server: nessun dato di altri utenti.
- `app/` — app Android `it.habix.confirm` (Java, solo framework,
  minSdk 28, targetSdk 34): abbinamento, richieste pendenti,
  BiometricPrompt con CryptoObject, chiave privata nell'Android
  Keystore utilizzabile solo dopo impronta forte, invalidata se si
  registra una nuova impronta. Grafica Habix (navy, gradiente
  ciano→viola, accento ambra) e aggiornamenti in-app da GitHub.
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
   dell'abbinamento e mostra il telefono attivo, con prova
   impronta, rinomina e revoca in **Gestisci**.
5. Qualsiasi integrazione/automazione chiama `habix_confirm.request`
   con `action_id`, titolo e descrizione: la notifica Companion
   parte da sola verso il telefono dell'utente (riconosciuto da
   persona e device tracker; `notify_service` opzionale la forza
   su un servizio preciso). Vale anche per chi crea la sfida dal
   manager, come Key Vault. Tocco sulla notifica — o deep link
   diretto da un pannello, come «Sblocca con impronta» di Key
   Vault — apre Habix Confirm in trasparenza sopra la pagina di
   Home Assistant, che resta visibile dietro: niente interfaccia
   dell'app, solo il prompt impronta automatico. A conferma,
   rifiuto o annullamento dell'impronta l'app si chiude proprio e
   si torna a Home Assistant, e la notifica viene rimossa dal
   telefono. Annullare il prompt rifiuta la richiesta in HA, così
   chi attende lo sa subito invece di aspettare la scadenza.
   Aperta invece a mano dall'icona, l'app mostra la UI normale
   (abbinamento, aggiornamenti, prova impronta); anche da lì, a
   richiesta confermata o annullata si chiude del tutto.
   Alla conferma verificata parte l'evento
   `habix_confirm_confirmed`; al rifiuto `habix_confirm_denied`.

## Aggiornamenti app

Niente Play Store: all'apertura manuale l'app legge
`app-version.json` dal repo GitHub; se c'è una versione più recente
mostra «Aggiorna a x.y.z». Al tocco scarica l'APK, verifica SHA-256,
pacchetto, versione e **stessa firma** dell'app installata, poi avvia
l'installer di sistema (conferma finale sempre dell'utente; la prima
volta Android chiede di autorizzare Habix Confirm a installare app).
L'aggiornamento si installa sopra l'app esistente: abbinamento e
chiave impronta restano. Dal deep link di una sfida il controllo
aggiornamenti non parte, per non ritardare la conferma.

## API per altre integrazioni Habix

Le integrazioni Habix possono creare sfide dal manager (`hass.data["habix_confirm"]`): `create_challenge(...)` invia la notifica Companion di default; con `notify=False` non parte nessuna notifica, per richieste già in primo piano sul telefono (es. widget). `notify_service_for_user(user_id)` restituisce il servizio Companion completo dell'utente (`notify.mobile_app_...`) solo con match univoco, altrimenti `None`; `device_for_token(token)` identifica il telefono abbinato dal suo token.

## Sicurezza

- HA custodisce solo la chiave pubblica e l'hash del token dispositivo.
- Sfida monouso legata ad azione e contesto (anti-replay): una firma
  per «disarma» non vale per un'altra azione.
- Senza impronta il telefono non può approvare nulla; il token da
  solo legge solo le sfide.
