# Habix Confirm 0.2.0 — Habix Citofono (prototipo)

- Nuovo modulo generico Citofono, disattivato finché non configurato:
  entità suonata/camera/snapshot/serratura, servizio rifiuto
  opzionale, utenti autorizzati, nessun default personale.
- Push FCM data-only ad alta priorità ai telefoni abbinati,
  sessione chiamata con TTL, snapshot proxy, apertura cancelletto
  idempotente con feedback onesto, rifiuto e servizio di prova
  `habix_confirm.doorbell_test_ring`.
- Signaling WebRTC proxy verso la camera Home Assistant senza token
  HA sul telefono; live/audio restano da verificare sul citofono
  reale. Aprire il cancelletto non chiude la chiamata.
- App Habix Home 0.5.0: schermata chiamata full-screen, snapshot/live,
  Rispondi/Muto/Rifiuta e Apri cancelletto sempre visibile. La push
  richiede APK costruito con `google-services.json` del progetto
  Firebase dell'utente; senza, nessuna push.
- Istruzioni Firebase e confronto BTicino Home + Security in
  `docs/citofono-firebase-bticino.md`. Segreteria, account/inviti,
  impostazioni dispositivo e sicurezza Netatmo restano BTicino.
