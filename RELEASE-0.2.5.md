# Habix Confirm 0.2.5

Fix compatibilita' ICE BTicino e stato live onesto Habix Citofono
(con Habix Home 0.5.9).

- Test reale 25/12: l'answer BTicino arrivava, ma elaborandola
  l'integrazione BTicino andava in errore in
  `_flush_pending_candidates`: legge `candidate.sdp_m_line_index`
  (campo canonico Home Assistant) e il nostro candidato esponeva
  solo `sdp_mline_index`. I candidati ICE locali in attesa non
  venivano inoltrati e il frame video non arrivava.
- Backend: `_make_ice_candidate` usa il nome canonico
  `sdp_m_line_index` nel costruttore `RTCIceCandidateInit`; il
  fallback `_IceCandidate` espone entrambe le proprieta' sincronizzate.
  Regressione con camera fake in stile BTicino: candidato in attesa
  prima dell'answer, flush all'answer senza AttributeError.
- App 0.5.9: chip "Video live" solo a frame realmente ricevuto
  (`requestVideoFrameCallback` / frame decodificati), non piu' a
  track o connessione ICE. Fino al primo frame resta lo snapshot:
  niente icona play gigante del player WebView.
- Pannello allineato a 0.2.5, alias 0.2.4/0.2.3/0.2.2/0.2.1
  conservati; download app dal pannello aggiornato a Habix Home 0.5.9.
