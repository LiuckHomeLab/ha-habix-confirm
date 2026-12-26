# Habix Confirm 0.2.7

Risposta dal posto interno riconosciuta (con Habix Home 0.5.11).

- Caso reale 26/12 09:09: BTicino Intercom 2.0.4 aveva già
  registrato in Home Assistant `accepted_call` sul sensore ultimo
  evento, con messaggio di chiamata accettata dal Classe 300EOS,
  ma Habix non lo ascoltava e alla scadenza avrebbe lasciato una
  chiamata persa.
- Backend generico/configurabile: nuova entità esito opzionale e
  stati "risposto altrove"/"persa" configurabili. Se l'entità
  esito non è scelta, viene rilevato il sensore
  `_last_event_type` sullo stesso dispositivo dell'entità suonata
  (BTicino: `accepted_call`/`missed_call`), senza credenziali
  aggiuntive e senza configurazione manuale nel caso comune.
- Risposta dal posto interno o da un altro dispositivo: sessione
  `answered_elsewhere`, push di chiusura dello squillo e nessuna
  notifica di chiamata persa. Esito `missed_call` esplicito:
  chiusura immediata con persa, senza attendere il TTL.
- Protezioni: esiti allo startup, timestamp precedenti alla
  suonata e poll senza nuovo evento ignorati; se la risposta è
  già partita da Habix Home, l'esito esterno non chiude la
  conversazione in corso.
- App 0.5.11: riconosce `answered_elsewhere`, chiude notifica e
  schermata con "Risposto dal posto interno o da un altro
  dispositivo".
- Pannello allineato a 0.2.7, alias precedenti conservati;
  download app aggiornato a Habix Home 0.5.11.
