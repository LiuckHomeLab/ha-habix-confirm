# Habix Confirm 0.2.6

Chiamata citofono persa persistente (con Habix Home 0.5.10).

- Caso reale 26/12 09:09: suonata registrata in Home Assistant e
  risposta dal posto interno, ma sul telefono non restava traccia:
  la notifica di squillo veniva cancellata alla scadenza della
  sessione (120 s) e i successi FCM non erano loggati, quindi la
  consegna non era verificabile a posteriori.
- Backend: alla scadenza senza risposta da telefono, apertura o
  rifiuto invia una push `habix_doorbell_missed` una sola volta,
  con ora suonata e snapshot disponibile. Se qualcuno risponde,
  apre o rifiuta, resta solo l'esito che chiude lo squillo.
- Log diagnostici senza credenziali/token: suonata, esito e
  chiamata persa con targets/sent/failed FCM; `last_session`
  conserva ora, risposta/apertura/rifiuto ed esito push.
- App 0.5.10: la persa sostituisce lo squillo con notifica
  persistente (ora, snapshot se disponibile, Apri Home Assistant),
  che resta finche' l'utente la apre o la scarta.
- Pannello allineato a 0.2.6, alias precedenti conservati;
  download app aggiornato a Habix Home 0.5.10.
