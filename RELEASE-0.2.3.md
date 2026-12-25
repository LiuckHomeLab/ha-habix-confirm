# Habix Confirm 0.2.3

Fix video live Habix Citofono (con Habix Home 0.5.7).

Dal confronto con il client HA (live funzionante) e Doorbell
Companion: la nostra offerta iniziale deviava in tre punti —
audio `sendrecv` con traccia silenziosa, preferenze codec
forzate (`setCodecPreferences` cambia i payload type Chrome che
il firmware BTicino si aspetta; l'app ufficiale non li tocca) e
opzioni legacy `offerToReceive*`. BTicino non rispondeva
all'offerta (nessuna answer SDP).

- App 0.5.7: offerta iniziale identica a HA — audio/video
  `recvonly`, data channel solo se configurato, nessuna traccia
  locale, nessuna preferenza codec, `createOffer()` senza opzioni.
- Rispondi apre una nuova sessione `sendrecv` con microfono vero
  (come il toggle microfono HA), chiudendo prima la precedente.
- Diagnostica offer sanitizzata in app e backend: m-line,
  direzioni, codec con payload type, mid, msid/ssrc, bundle,
  tipi candidato — mai SDP, candidati o credenziali ICE.
- Pannello allineato a 0.2.3, alias 0.2.2/0.2.1 conservati;
  download app dal pannello aggiornato a Habix Home 0.5.7.
