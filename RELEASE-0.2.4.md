# Habix Confirm 0.2.4

Fix ciclo di vita sessione video Habix Citofono (con Habix Home 0.5.8).

- Causa: toccando Rispondi mentre la prima negoziazione era ancora
  in corso, le due sessioni si chiudevano a vicenda e il polling
  della precedente riceveva "Sessione video non trovata", che
  spegneva anche la sessione corrente.
- App 0.5.8: ogni negoziazione ha una generazione; quella
  sostituita viene ignorata in silenzio (niente diagnostica, errori
  o chiusure sulla corrente), stato di polling per connessione, e
  Rispondi attende che la POST dell'offerta precedente si sia
  conclusa prima di avviare la sessione microfono. Il timeout live
  riparte da Rispondi.
- Backend: le sessioni chiuse/sostituite restano interrogabili per
  qualche minuto (tombstone): il polling tardivo riceve
  `closed: true` con motivo, non 404. Una vecchia offerta con
  generazione client minore arrivata dopo la nuova viene rifiutata
  con 409 `webrtc_session_superseded` senza chiudere la corrente.
- Pannello allineato a 0.2.4, alias 0.2.3/0.2.2/0.2.1 conservati;
  download app dal pannello aggiornato a Habix Home 0.5.8.
