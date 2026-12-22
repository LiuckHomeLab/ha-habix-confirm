# Habix Confirm 0.1.2

La notifica di conferma arriva davvero sul telefono.

- Fix: chi creava la sfida dal manager (Key Vault) saltava l'invio
  della notifica Companion, che partiva solo dal servizio
  `habix_confirm.request` con `notify_service` esplicito. Ora la
  notifica parte sempre alla creazione della sfida, con deep link
  `habixconfirm://challenge/<id>`, priorità alta e consegna immediata:
  tocchi la notifica, si apre Habix Confirm e il prompt impronta.
- Il telefono destinatario viene riconosciuto da solo: utente HA ->
  persona -> device tracker -> servizio `notify.mobile_app_*` del
  dispositivo (citofono Companion escluso, solo match univoci).
  `notify_service` resta disponibile per forzare un servizio preciso.
- Se nessun telefono Companion viene riconosciuto, l'integrazione lo
  scrive nei log invece di restare in silenzio.
