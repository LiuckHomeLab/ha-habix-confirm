# Habix Confirm 0.1.8 — backend Casa per i widget + app 0.3.6

Backend «Casa» per i nuovi widget dell'app Habix Home e app Android
0.3.6 nello stesso commit. **I widget nuovi funzionano dopo
l'installazione in Home Assistant di Habix Confirm 0.1.8 insieme a
Waste Collection Calendar e Reminder Hub aggiornati** (con il loro
`phone_api`): con backend vecchio i widget dichiarano che serve
aggiornare Home Assistant, senza rompersi. L'aggiornamento app
in-app è attivo (`app-version.json` 0.3.6).

## Integrazione 0.1.8

- Opzioni generiche **Entità allarme** (`alarm_entity`, selettore
  `alarm_control_panel`) e **Basculante / garage**
  (`garage_cover_entity`, selettore `cover`), nessun default
  personale: si scelgono nel config flow, nelle opzioni
  dell'integrazione o nella card «Widget Casa» del pannello (solo
  amministratore, candidati reali, scelte conservate in caso di
  errore). Aggiornamento a caldo, senza riavvio.
- `GET /api/habix_confirm/phone/home` (token telefono abbinato,
  utente dal device): aggrega `waste` da
  `hass.data["serit_rifiuti"]["phone_api"].async_summary(user_id)`,
  `reminders` da
  `hass.data["reminder_hub"]["phone_api"].async_summary(user_id)` e
  `home.alarm` / `home.garage` con
  `available/configured/entity_id/name/state/label/tone` ed
  etichette italiane (Disarmato, Inserito · fuori casa, Aperta,
  Chiusa, …). Moduli assenti o entità non configurate ⇒ sezione
  `available: false` / «Non configurato», mai un errore che rompe
  l'aggregazione.
- Azioni delegate ai moduli (idempotenti lato modulo):
  `POST /phone/waste/out`, `POST /phone/waste/returned`,
  `POST /phone/reminders/{id}/done`,
  `POST /phone/reminders/{id}/snooze` (minuti, default 60).
  Errori onesti: 401 token assente/non valido, 403 azione non
  consentita per l'utente, 404 elemento non trovato, 503 modulo
  assente o non disponibile. La risposta include il riepilogo
  aggiornato della sezione.
- Endpoint esistenti (abbinamento, sfide, conferma/rifiuto, cambio
  metodo) invariati. Pannello: download app allineato a 0.3.6
  (`APP_VERSION`), banner/tag `habix-confirm-panel-0-1-8`.

## App Habix Home 0.3.6 (versionCode 14, stessa firma/package)

- **Widget Rifiuti 2×2** ridimensionabile: raccolta oggi/domani con
  tipi colorati e pannolini, **Segna fuori / Segna ritirato**.
- **Widget Promemoria 2×2** ridimensionabile: promemoria propri da
  gestire, **Fatto**, **Rimanda 1h**, **+** apre il pannello
  Reminder Hub in Home Assistant.
- **Widget Casa a colpo d'occhio 4×2** ridimensionabile: quattro
  riquadri allarme / basculante / rifiuti / promemoria con stato
  colorato; tocco sul riquadro apre app o pannello HA.
- Tema nero/design system Habix, logo originale non modificato.
  Stati caricamento, errore, non configurato e backend vecchio
  dichiarati; cache ultimo dato con ora; aggiornamento periodico
  30 minuti, al tocco sul titolo e dopo ogni azione, con feedback.
- **Controllo aggiornamenti in background circa una volta al
  giorno** (JobScheduler di sistema, nessuna dipendenza: periodo
  24 ore con finestra flessibile 6 ore, solo con rete, persistente
  tra riavvii; Android può rimandarlo per risparmio batteria, quindi
  cadenza reale circa giornaliera, non a orario esatto). Notifica
  locale **una sola volta per versione** («Habix Home aggiornamento
  disponibile»), tocco apre l'app sulla sezione Aggiornamenti;
  stessa versione mai rinotificata; mai durante una conferma
  impronta (rimandato di 15 minuti). Permesso notifiche Android
  13+ chiesto una volta senza bloccare l'app: se negato, niente
  notifica ma controllo manuale invariato.
