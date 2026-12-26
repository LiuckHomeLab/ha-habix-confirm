# Habix Confirm 0.2.8

Notifica discreta «risposto da…» (con Habix Home 0.5.12).

- Quando qualcuno risponde al citofono, gli altri utenti sanno
  che qualcuno ha suonato e qualcun altro ha risposto: resta una
  notifica persistente finché viene aperta o scartata, con ora
  della suonata e snapshot se disponibile.
- Risposta da telefono Habix: «Citofono: risposto da <nome>»,
  nome identificato da persona/nome utente Home Assistant (solo
  nome). Chi ha risposto non riceve la notifica.
- Risposta da posto interno, o nome non identificabile:
  semplicemente «Citofono: risposto da casa», a tutti.
- Canale Android silenzioso dedicato: niente suono né vibrazione
  aggiuntivi rispetto allo squillo. Lo squillo si chiude e nessuna
  chiamata persa viene duplicata; una sola traccia per chiamata,
  la prima risposta vince.
- Nuovo endpoint `POST …/doorbell/answer`: Rispondi esplicito
  dall'app, anche se il permesso microfono viene negato. Le app
  precedenti si riconoscono dall'offerta WebRTC con microfono
  (audio sendrecv); il solo live (recvonly) non è più contato
  come risposta e non sopprime la chiamata persa.
- App 0.5.12: schermata chiamata degli altri si chiude con
  «Risposto da <nome>» / «Risposto da casa».
- Pannello allineato a 0.2.8, alias precedenti conservati;
  download app aggiornato a Habix Home 0.5.12.
