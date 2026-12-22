# Habix Confirm 0.1.3

Flusso diretto da Home Assistant, senza aprire l'app a mano.

- App Android 0.1.3: aperta da deep link (pannello Key Vault o
  notifica), mostra subito il prompt impronta; a conferma o
  rifiuto si chiude da sola e si torna a Home Assistant. Aperta
  a mano dall'icona resta aperta come prima. Sfida già chiusa o
  scaduta: chiusura immediata con avviso.
- Notifica Companion: `clickAction` ora in formato URI intent
  Android (`intent://challenge/<id>#Intent;scheme=habixconfirm;
  package=it.habix.confirm;end`): lo scheme custom grezzo non
  viene accettato da Companion e finiva in 404.
- A sfida confermata o rifiutata la notifica viene rimossa dal
  telefono (`clear_notification` sul tag della sfida).
