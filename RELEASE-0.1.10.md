# Habix Confirm 0.1.10

- Nuovo endpoint telefono `POST /api/habix_confirm/phone/reminders`
  per la funzione Condividi dell'app Habix Home 0.4.2: crea un
  promemoria personale delegando al `phone_api` di Reminder Hub
  (`async_create(user_id, title, message, due_at)`). Utente sempre
  quello del telefono abbinato; titolo/nota/data validati; Reminder
  Hub assente o senza `async_create` → errore chiaro 503, nessuna
  creazione simulata.
- App Android Habix Home 0.4.2 (aggiornamento in-app): destinazione
  Condividi per testo e link da altre app, con scelta «Aggiungi a
  spesa» / «Crea promemoria», testo modificabile, quantità e data/ora
  solo suggerite e da confermare. Nessun salvataggio automatico.
