## Habix Confirm 0.1.6 — supporto Habix Shortcuts (retrocompatibile)

- `create_challenge(..., notify=False)`: nessuna notifica Companion
  per richieste già in primo piano sul telefono (widget Habix
  Shortcuts, che mostra subito il prompt impronta). La sfida resta
  monouso, con stessa scadenza e verifica firma; a chiusura non
  parte nemmeno la pulizia notifica. Default `notify=True`
  invariato: Key Vault, Fracarro e pannello si comportano come
  prima.
- Nuovo metodo pubblico `notify_service_for_user(user_id)`: servizio
  Companion completo (`notify.mobile_app_...`) dell'utente, solo
  con match univoco persona → telefono, altrimenti `None`. Per le
  altre integrazioni Habix, senza duplicare la risoluzione.
  `device_for_token` resta pubblico e invariato.
- Nessun cambio ad app Android: `APP_VERSION` resta 0.2.2,
  `app-version.json` e APK intatti.
- Versioni allineate: manifest, `VERSION`, banner e tag pannello
  (`habix-confirm-panel-0-1-6`) a 0.1.6.
