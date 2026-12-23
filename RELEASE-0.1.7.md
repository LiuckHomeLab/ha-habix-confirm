# Habix Confirm 0.1.7 — fallback PIN del telefono

Conferma identità con impronta oppure, solo se l'impronta non è
disponibile, PIN/segno/password del telefono.

- **Chiavi separate per metodo** (`biometric` / `device_credential`):
  un telefono ha un solo metodo attivo. Chi ha l'impronta continua a
  usarla e non conserva una chiave PIN più debole; chi non ha
  impronta ma ha PIN del telefono può confermare shortcut sensibili
  da widget e in generale le richieste Habix Confirm.
- **Nessuna migrazione silenziosa**: i telefoni già abbinati restano
  impronta. Cambiare metodo richiede un codice monouso generato nel
  pannello HA dallo stesso utente (endpoint
  `/api/habix_confirm/auth-key`, token telefono + codice) e
  sostituisce la chiave precedente.
- **Policy e audit lato HA**: il pannello mostra metodo consentito e
  ultima conferma con metodo; la firma deve verificare con la
  chiave registrata per il metodo dichiarato, quindi una firma PIN
  non può spacciarsi per impronta. Evento `habix_confirm_confirmed`
  e prova pannello includono `auth_method` verificato.
- Pannello/testi aggiornati a «conferma identità / impronta o PIN
  del telefono», con guida per attivare PIN o impronta con codice.
- Retrocompatibilità: app vecchia senza `auth_method` = impronta
  storica; sfide, eventi e servizi esistenti invariati a parte il
  nuovo campo `auth_method`.
- App Android 0.3.1 (sorgente in repo): rilevamento capacità,
  prompt solo PIN se impronta assente/non registrata, attivazione
  metodo con codice. **Aggiornamento app non attivato**:
  `app-version.json` e `APP_VERSION` restano 0.2.2 finché il backend
  non è installato.
- Versioni allineate: manifest, `VERSION`, banner e tag pannello
  (`habix-confirm-panel-0-1-7`) a 0.1.7.
