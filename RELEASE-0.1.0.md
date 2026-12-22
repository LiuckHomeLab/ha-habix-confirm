# Habix Confirm 0.1.0

Prima versione: conferma generica con impronta per Home Assistant.

- Integrazione HA `habix_confirm`: abbinamento con codice monouso,
  sfide monouso 90 s, verifica firma ECDSA P-256, eventi
  `habix_confirm_confirmed`/`habix_confirm_denied`, revoca dispositivo.
- App Android nativa `it.habix.confirm` 0.1.1 (codice in `app/`,
  APK diretto, niente Play Store): impronta forte obbligatoria a
  ogni firma, chiave privata nell'Android Keystore.
- Notifica Companion con deep link `habixconfirm://challenge/<id>`.
