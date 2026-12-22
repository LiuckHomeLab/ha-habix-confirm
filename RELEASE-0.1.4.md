## Habix Confirm 0.1.4 — pannello utente self-service

- Nuovo pannello **Habix Confirm** in barra laterale, sempre visibile
  a tutti gli utenti (non solo admin), titolo a destra del logo.
- Primo download da Home Assistant: pulsante **Scarica app Android**
  (v0.2.1) e QR locale per chi è su computer, con i 3 passi spiegati
  in parole semplici («Installa comunque»).
- Abbinamento fai-da-te: ogni utente genera da solo il codice
  monouso (10 minuti, countdown, nuovo codice invalida il vecchio)
  legato al proprio utente; il pannello si accorge da solo quando il
  telefono è abbinato. Niente più codice chiesto all'amministratore
  (il servizio admin resta per creare codici per altri).
- Telefono attivo: stato, data abbinamento, ultima conferma,
  **Prova impronta ora** (app in trasparenza sopra HA, esito nel
  pannello), altro telefono.
- **Gestisci**: rinomina e revoca immediata con conferma, solo i
  propri telefoni. Permessi lato server: nessun comando del pannello
  restituisce o tocca dispositivi di un altro utente.
- Più telefoni dello stesso utente: la sfida generica va a quello
  usato/abbinato più di recente.
- App Android invariata (0.2.1): nessun aggiornamento APK.
