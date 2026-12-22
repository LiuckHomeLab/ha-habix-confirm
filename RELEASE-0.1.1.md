# Habix Confirm 0.1.1

Meno passaggi per confermare con l'impronta.

- App Android `it.habix.confirm` 0.1.2 (`habix-confirm-0.1.2.apk`):
  la richiesta compare da sola senza chiudere/riaprire l'app
  (controllo all'apertura, al ritorno in primo piano e ogni 3 s
  mentre l'app è aperta) e il prompt impronta si apre
  automaticamente all'apertura e dal deep link della notifica.
  Se annulli, resta il pulsante manuale e il prompt non si riapre
  da solo per la stessa richiesta.
- Notifica Companion a priorità alta con consegna immediata
  (la sfida scade in 90 s).
