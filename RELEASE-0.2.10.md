# Habix Confirm 0.2.10 + Habix Home 0.5.14

Fix affidabilità citofono, da pubblicare/installare solo su ok esplicito.

- Push squillo ripetuta a +3 s e +8 s finché la sessione è in
  ringing; ripetizioni annullate a chiusura sessione.
- Se il posto interno risponde prima di 25 s dalla suonata, lo
  squillo sugli altri telefoni non viene cancellato subito: sessione
  mantenuta ringing fino a 25 s, poi traccia silenziosa
  «risposto da casa». Risposta da telefono annulla la chiusura
  differita.
- Diagnostica backend ultimo push in `push_diagnostics`
  (kind/session/at/targets/sent/failed/error/attempt), esposta in
  `GET …/phone/doorbell/session`, senza token/credenziali.
- App scheda Citofono/Diagnostica: ultima push FCM ricevuta
  (ora/tipo/sessione), permesso full-screen, ottimizzazione
  batteria e ultimo push backend.
