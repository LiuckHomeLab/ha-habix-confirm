# Habix Confirm

Conferma generica con impronta dal telefono per Home Assistant: allarme,
Key Vault e automazioni chiedono conferma, l'app Android nativa chiede
l'impronta e firma crittograficamente una sfida monouso. Home Assistant
verifica la firma ed esegue solo dopo la verifica. Codici allarme e
password non arrivano mai al telefono.

Distribuzione APK diretto (niente Play Store), dedicata alla suite Habix.

![Icona Habix Confirm](custom_components/habix_confirm/brand/icon.png)

## Componenti

- `custom_components/habix_confirm/` — integrazione Home Assistant:
  abbinamento dispositivi con codice monouso, sfide monouso (90 s),
  verifica firma ECDSA P-256, eventi `habix_confirm_confirmed` /
  `habix_confirm_denied`, revoca dispositivo.
- `app/` — app Android `it.habix.confirm` (Java, solo framework,
  minSdk 28, targetSdk 34): abbinamento, richieste pendenti,
  BiometricPrompt con CryptoObject, chiave privata nell'Android
  Keystore utilizzabile solo dopo impronta forte, invalidata se si
  registra una nuova impronta.
- `docs/piano-architettura.md` — architettura e limiti dichiarati.
- `build-apk.sh` — build APK senza Gradle (richiede toolchain locale
  JDK 17 + Android SDK 34 in `toolchain/`, non versionata; chiave di
  firma prototipo locale, mai pubblicata).
- `tests/test_flow.py` — flusso completo simulato fuori da HA.

## Uso

1. Installa l'integrazione (Marketplace/HACS o copia manuale) e
   aggiungila in **Impostazioni → Dispositivi e servizi**.
2. Installa l'APK sul telefono.
3. Da amministratore chiama `habix_confirm.create_pairing_code`:
   codice monouso, 10 minuti, legato al tuo utente HA.
4. Nell'app inserisci URL HA (https), nome telefono e codice →
   **Abbina questo telefono**.
5. Qualsiasi integrazione/automazione chiama `habix_confirm.request`
   con `action_id`, titolo e descrizione: la notifica Companion
   parte da sola verso il telefono dell'utente (riconosciuto da
   persona e device tracker; `notify_service` opzionale la forza
   su un servizio preciso). Vale anche per chi crea la sfida dal
   manager, come Key Vault. Tocco sulla notifica — o deep link
   diretto da un pannello, come «Sblocca con impronta» di Key
   Vault — apre Habix Confirm con prompt impronta automatico; a
   conferma o rifiuto l'app si chiude e si torna a Home Assistant,
   e la notifica viene rimossa dal telefono.
   Alla conferma verificata parte l'evento
   `habix_confirm_confirmed`; al rifiuto `habix_confirm_denied`.

## Sicurezza

- HA custodisce solo la chiave pubblica e l'hash del token dispositivo.
- Sfida monouso legata ad azione e contesto (anti-replay): una firma
  per «disarma» non vale per un'altra azione.
- Senza impronta il telefono non può approvare nulla; il token da
  solo legge solo le sfide.
