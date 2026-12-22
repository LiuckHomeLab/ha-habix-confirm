## Habix Confirm 0.1.5 — design system Habix + app Android 0.2.2

- **Design system Habix approvato** applicato al pannello utente:
  base neutra come la Home (sfondo `#101112`, card `#1B1C1E`,
  tile `#232527`, bordo bianco 9%, testo `#F5F5F5`/`#A8ADB3`),
  niente più sfondo navy né aloni ciano/viola.
- **Gradiente sobrio** petrolio → blu → viola
  (`#1F4E5F → #2F4F74 → #4B3F6E`) solo su logo, anello impronta
  e pulsante primario (uno per schermata: «Scarica app Android»,
  «Abbina un altro telefono», «Riprova»). Le altre azioni sono
  pulsanti neutri; ambra solo per attesa/scadenza, verde/rosso
  solo per gli stati. Pulsante ambra di download rimosso.
- Raggi e campi allineati: card 18, pulsanti 14, chip tondi,
  input `#141516` raggio 12 con focus petrolio tenue.
- **App Android 0.2.2** (versionCode 7): stessi token nella UI
  manuale e nel tema, primario con gradiente sobrio, chip e tile
  neutri, ambra solo per attenzione (non abbinato, aggiornamento
  disponibile, messaggi). Logo invariato. Apertura da Home
  Assistant invariata: activity trasparente sopra la pagina HA,
  prompt impronta automatico, chiusura totale; aggiornamenti
  in-app invariati e stessa firma (aggiornamento sopra la 0.2.1
  senza reinstallare). Il pannello scarica la v0.2.2.
- Nessun cambio a layout, testi, funzionalità, permessi o logica
  (abbinamento, prova impronta, rinomina, revoca invariati).
- Versioni allineate: manifest, `VERSION`, banner e tag pannello
  (`habix-confirm-panel-0-1-5`) a 0.1.5; `APP_VERSION` 0.2.2.
