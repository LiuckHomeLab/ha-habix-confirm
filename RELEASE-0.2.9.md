# Habix Confirm 0.2.9 + Habix Home 0.5.13 (prototipo Android Auto, locale)

**Non pubblicato.** APK 0.5.13 costruito e firmato in locale per la
prova; `app-version.json` e il download dal pannello restano a
0.5.12 finché non si decide la pubblicazione. Integrazione 0.2.9 da
installare in Home Assistant solo su ok esplicito, per le sorgenti
nuove (consumo/cancelletto/temperature); con backend precedente
l'app in auto mostra solo allarme, basculante e rifiuti se
disponibili, senza righe finte.

- Backend: opzioni generiche `power_entity` (sensore potenza,
  consumo normalizzato W/kW), `gate_lock_entity` (serratura
  cancelletto), `temperature_entities` (lista climate/sensor,
  opzionale) in config flow, opzioni, websocket e pannello
  (candidati coerenti: potenza per device_class, temperature
  climate + sensori temperatura). Payload `GET …/phone/home`:
  `home` esteso (gate/power/lights/temperatures) e nuovo `car`
  con le stesse sezioni più rifiuti, ogni sezione con
  `available`/`configured`. Luci accese contate da sole da
  `light.*`, solo se esistono luci.
- App Android Auto, categoria IOT (Car App Library `app` +
  `app-projected` 1.4.0, minCarApiLevel 6, template):
  shortcut scelti (max 6, default primi 6) con schermata di
  conferma, esecuzione ed esito; stato casa (allarme, luci
  accese, consumo, basculante, cancelletto, temperature, rifiuti)
  solo per elementi attivi sul telefono e `available` in Home
  Assistant — elemento senza sorgente non mostrato, niente
  segnaposto. Aggiornamento all'apertura/ritorno e ogni 30 s.
  Shortcut con conferma identità: la richiesta arriva sul
  telefono, in auto si dichiara l'attesa.
- Sezione **Android Auto** in Impostazioni dell'app: interruttori
  elementi di stato (tutti attivi di default) e scelta shortcut
  dal bootstrap, salvati sul telefono.
- Build senza Gradle: `tools/car_build.py` scarica AAR/JAR da
  Maven Google/Central in `.car-cache/` (non committata, SHA-1
  verificato); Firebase, se `google-services.json` è presente,
  viene risolto nello stesso grafo per evitare classi duplicate.
- Prova in auto: app fuori dal Play Store ⇒ serve modalità
  sviluppatore Android Auto con origini sconosciute attive,
  altrimenti Habix non compare sullo schermo dell'auto. Host
  validator aperto (prototipo): per una distribuzione vera serve
  l'allowlist degli host Google.
- Pannello allineato a 0.2.9, alias precedenti conservati.
