# Habix Confirm 0.2.1

Fix video live Habix Citofono (con Habix Home 0.5.4).

- `POST /doorbell/webrtc/offer` restituisce subito
  `webrtc_session_id` in stato `pending`, come il websocket
  camera di Home Assistant: l'app puo' inviare subito i candidati
  ICE locali mentre BTicino/Netatmo produce l'answer. Prima la
  risposta HTTP attendeva l'answer fino a circa 12 s e i candidati
  locali arrivavano troppo tardi: push, snapshot e pulsante
  apertura funzionavano, ma il video restava in connessione.
- Handler camera eseguito fuori dalla richiesta HTTP; errori
  consegnati come messaggi signaling `error`, non ingoiati.
- Diagnostica WebRTC senza SDP/candidati in risposte e log:
  stato handler, answer ricevuta, conteggi candidati locali/remoti
  e ultimo errore.
- Pannello allineato a 0.2.1, alias tag 0.2.0 conservato.

Installazione/riavvio Home Assistant solo dopo conferma esplicita.
