# Habix Confirm — piano e architettura (prototipo 0.1.0)

App Android nativa generica di conferma con impronta per Home Assistant.
Distribuzione: APK diretto (niente Play Store). Un'unica app, usabile da
qualsiasi integrazione/automazione HA: allarme, Key Vault, azioni future.

## Principio

HA non si fida mai di un "sì" dichiarato dal telefono. Il telefono firma
crittograficamente una sfida monouso con una chiave privata che:

- nasce nell'Android Keystore del telefono e non ne esce mai;
- è utilizzabile solo dopo autenticazione biometrica forte (impronta),
  a ogni singola firma (niente finestra di validità);
- viene invalidata se sul telefono si registra una nuova impronta.

HA verifica la firma con la chiave pubblica registrata in fase di
abbinamento. Solo dopo la verifica HA esegue l'azione richiesta.
Codici allarme e password del vault non arrivano mai al telefono.

## Componenti

1. **App Android `it.habix.confirm`** (Java, solo framework Android,
   minSdk 28): abbinamento, elenco richieste pendenti, schermata di
   conferma con contesto (cosa stai approvando), BiometricPrompt con
   CryptoObject, firma ECDSA P-256/SHA-256.
2. **Integrazione HA `habix_confirm`**: abbinamento dispositivi,
   creazione sfide, verifica firme, evento `habix_confirm_confirmed`.
   Generica: non sa nulla di allarme o vault.
3. **Consumatori** (fase 2): Fracarro Defender (disarmo), Key Vault
   (sblocco), automazioni. Ascoltano l'evento verificato o chiamano il
   servizio e attendono l'esito.

## Flusso di abbinamento (una tantum per telefono)

1. In HA, l'admin chiama `habix_confirm.create_pairing_code`
   (in futuro: pulsante/QR nel pannello Habix). Codice monouso, 10 minuti,
   legato all'utente HA scelto.
2. Nell'app: URL HA + codice + nome dispositivo → "Abbina".
3. L'app genera la coppia di chiavi nel Keystore (impronta obbligatoria
   per firmare) e invia a HA solo la chiave pubblica.
4. HA restituisce `device_id` + token dispositivo (in HA salvato solo
   l'hash). Il token serve solo a leggere le sfide e inviare la firma:
   da solo non può approvare nulla, serve l'impronta.

## Flusso di conferma

1. Un'integrazione/automazione chiama
   `habix_confirm.request` con `action_id`, titolo, descrizione, dati
   di contesto e dispositivo/utente destinatario.
2. HA crea una sfida: nonce casuale 32 byte, scadenza 90 secondi,
   hash del contesto. Opzionalmente invia notifica Companion con
   deep link `habixconfirm://challenge/<id>` (il link non contiene
   segreti: senza token + impronta è inutile).
3. L'app si apre (da notifica o manualmente), scarica la sfida e
   mostra esattamente cosa si sta approvando.
4. Tocco "Conferma con impronta" → BiometricPrompt → firma di:
   `habix-confirm-v1 / challenge_id / nonce / action_id / context_hash / scadenza`
5. HA verifica firma, scadenza, nonce monouso, corrispondenza azione e
   contesto. Se tutto torna: evento `habix_confirm_confirmed` con
   `action_id`, utente, dispositivo e dati. Il consumatore esegue.
6. Rifiuto dall'app → evento `habix_confirm_denied`. Scadenza → la
   sfida muore, nessuna azione.

Anti-replay: nonce monouso + scadenza breve + firma legata ad azione e
contesto (una firma per "disarma" non vale per "apri cancelletto").

## Trasporto notifiche

Niente Firebase/FCM (niente account Google, niente Play Store): si usa
la notifica Companion già esistente con `clickAction` deep link verso
l'app. Se la notifica non arriva, l'app in apertura controlla comunque
le richieste pendenti. Limite noto: senza FCM non c'è push proprio
dell'app; per allarme/vault (azione avviata dall'utente) va bene così.

## Allarme (fase 2)

Card/pulsante "Disarma con impronta" → `habix_confirm.request`
(action_id `fracarro.disarm`) → notifica/deep link → impronta → HA
verifica e disarma lato server col codice già custodito in HA.
Il codice allarme non transita mai sul telefono. Tastierino resta
come alternativa. Ogni disarmo via impronta viene loggato/notificato.

## Key Vault (fase 2, da decidere)

La conferma da sola non decifra il vault: serve rilasciare una chiave.
Due strade:

- **A. Rilascio lato server**: HA custodisce una copia di sblocco
  (come la copia di recupero admin già esistente) e la rilascia al
  pannello solo dopo firma biometrica verificata. Comodo, ma la
  sicurezza del vault dipende anche dal server HA/backup.
- **B. Codice custodito nell'app**: l'app conserva il codice vault
  cifrato con chiave Keystore legata all'impronta; dopo l'impronta
  apre il pannello Key Vault in WebView e compila il codice.
  Il server non impara nulla di nuovo; più lavoro nell'app.

Consiglio B per non indebolire il modello attuale del vault.

## Sicurezza e limiti dichiarati

- Telefono rubato sbloccato: senza impronta la chiave non firma.
  Nuova impronta registrata sul telefono → chiave invalidata, serve
  riabbinare (voluto).
- Token dispositivo rubato: può leggere le sfide e rifiutarle, non
  approvarle. Revoca dispositivo in HA = chiave pubblica rimossa.
- APK fuori Play Store: aggiornamenti manuali; firma APK con chiave
  nostra da custodire (perdere la chiave = reinstallare da zero).
  Android chiederà conferma per installare da sorgente sconosciuta.
- iOS non coperto (servirebbe app separata + distribuzione Apple).
- L'app non sostituisce il blocco schermo: impronta forte richiesta
  a ogni firma, niente fallback PIN dell'app.

## Stato prototipo 0.1.0

- App Android compilata in APK debug firmato, installabile.
- Integrazione HA scritta ma **non pubblicata né installata**:
  serve ok di Luca, poi repo `ha-habix-confirm` + catalogo Habix.
- Da provare sul telefono reale: abbinamento, firma con impronta,
  deep link da notifica Companion, revoca.


## Aggiornamento: fallback PIN del telefono

Un telefono ha un solo metodo attivo, con chiavi Keystore separate:

- impronta forte disponibile → chiave `AUTH_BIOMETRIC_STRONG`, prompt
  solo impronta, nessuna chiave PIN registrata;
- impronta assente/non registrata e PIN/segno/password impostato →
  chiave `AUTH_DEVICE_CREDENTIAL` (Android 11+, validità 0: PIN a
  ogni firma), prompt solo PIN del telefono;
- né impronta né PIN → nessuna conferma possibile finché l'utente
  non imposta un metodo; l'app lo dice prima dell'abbinamento.

HA registra il metodo consentito per telefono e verifica la firma
con la chiave di quel metodo: `auth_method` in evento/audit è quindi
provato dalla chiave, non dichiarato dal client. Cambiare metodo su
telefono già abbinato richiede token del telefono **e** codice
monouso generato in HA dallo stesso utente, e sostituisce la chiave
precedente. I telefoni storici con sola `public_key` restano
impronta: nessuna migrazione silenziosa a PIN.
