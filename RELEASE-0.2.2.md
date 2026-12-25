# Habix Confirm 0.2.2

Fix video live Habix Citofono (con Habix Home 0.5.6).

Diagnosi test reale BTicino (app 0.5.4 / backend 0.2.1): push,
schermata a tutto schermo, vibrazione, snapshot e pulsante
«Apri cancelletto» funzionavano; il live restava in attesa
answer con handler terminato e 0 candidati ICE remoti.
L'handler BTicino che termina senza answer e' normale in offer
mode (invia l'offer a Netatmo e attende answer/candidati via
callback), ma la vecchia sequenza lasciava sessioni pending non
chiuse e Rispondi creava una seconda offerta sullo stesso unico
peer slot della camera.

- Backend: chiama l'handler dell'entita' camera come il
  websocket HA (il provider go2rtc resta delegato dall'entita';
  BTicino nativo gestisce offer/answer mode), chiude le vecchie
  sessioni WebRTC dello stesso telefono prima di una nuova
  offerta e a fine chiamata, non cancella piu' l'handler in
  attesa dell'ack Netatmo (la chiusura pulita libera il peer
  slot), diagnostica offer senza SDP/candidati (byte, m-line,
  direzioni, codec, conteggi) in log/risposte.
- App Habix Home 0.5.6: una sola peer connection con audio
  sendrecv dall'inizio tramite traccia silenziosa (il microfono
  vero si apre solo con Rispondi, che sostituisce la traccia
  sulla stessa sessione: niente seconda offerta), ordine
  m-line audio, video, data channel da configurazione HA come
  il frontend HA, codec preferiti Opus/H264, chiusura della
  sessione anche in attesa answer, timeout 25 s (oltre il
  watchdog BTicino di 20 s) e messaggi utente semplici
  («il citofono non ha risposto al video») con dettaglio tecnico
  solo nella riga diagnostica.
- Pannello allineato a 0.2.2, alias tag 0.2.1 conservato;
  download app dal pannello aggiornato a Habix Home 0.5.6.

Da verificare sul telefono con suonata di prova e poi reale:
live, audio visitatore, Rispondi/microfono/muto, apertura,
rifiuto. Installazione/riavvio Home Assistant solo dopo
conferma esplicita.
