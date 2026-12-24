# Habix Citofono — Firebase e confronto BTicino

## Passi manuali Firebase indispensabili

Servono due file diversi. Nessuno dei due va incollato in chat.

### 1. `google-services.json` per l'app Android

1. Apri [Firebase Console](https://console.firebase.google.com/) con
   l'account Google che dovrà restare proprietario del progetto.
2. Crea un progetto dedicato, ad esempio **Habix Home**. Il piano
   Spark gratuito basta per FCM; Analytics è facoltativo.
3. Nel progetto scegli **Aggiungi app → Android**.
4. Package name esatto: `it.habix.confirm`. Nickname suggerito:
   `Habix Home`. SHA-1/SHA-256 non servono per FCM base.
5. Scarica `google-services.json`.
6. Consegna il file a Jarvis come allegato/file locale, oppure
   mettilo nella radice del repo locale: è in `.gitignore` e non
   verrà pubblicato. Serve per costruire l'APK Habix Home con SDK
   Firebase; l'APK pubblicato senza questo file non riceve push.

### 2. Chiave service account per Home Assistant

1. In Firebase Console apri **Impostazioni progetto → Cloud
   Messaging** e abilita **Firebase Cloud Messaging API (V1)** se
   non è già attiva.
2. In Google Cloud Console crea un service account dedicato, ad
   esempio `habix-fcm-sender`. Non usare Owner/Editor/Firebase
   Admin: ruolo custom con solo
   `cloudmessaging.messages.create`, oppure in alternativa
   `roles/firebasecloudmessaging.admin`.
3. Crea una chiave JSON per quel service account e scaricala.
4. Inseriscila solo in Home Assistant, nelle opzioni Habix Confirm:
   percorso file nella cartella config HA (consigliato) oppure
   contenuto JSON write-only nel form. Non metterla nel repo,
   nell'APK o in chat. Dopo l'importazione elimina la copia sul PC.
   I backup HA vanno cifrati: contengono la configurazione.

### 3. Configurazione e prova

1. Installa/aggiorna Habix Confirm in HA solo dopo ok esplicito e
   riavvia HA una volta.
2. Opzioni Habix Confirm → attiva Citofono e scegli entità suonata,
   camera, snapshot, serratura, servizio rifiuto opzionale e utenti
   autorizzati. Per BTicino il servizio rifiuto tipico è quello
   esposto dall'integrazione citofono installata, se presente.
3. Aggiorna Habix Home con l'APK costruito con
   `google-services.json`, aprila una volta e concedi notifiche,
   schermata intera e microfono. Su Xiaomi/HyperOS possono servire
   anche autostart, batteria senza restrizioni e popup in background.
4. Chiama il servizio admin `habix_confirm.doorbell_test_ring`:
   deve arrivare la schermata di prova. Solo dopo prova una suonata
   vera, bloccato/silenzioso/Wi-Fi/dati mobili.

Limite distribuzione: per altre case non si distribuisce lo stesso
service account a ogni HA; servirà relay Habix o progetto Firebase
per household.

## Confronto Home + Security BTicino

| Funzione | BTicino Home + Security | Habix via HA |
| --- | --- | --- |
| Suonata, snapshot, live | Sì | Sì, FCM + camera HA/WebRTC |
| Ascolto e parlare | Sì | Prototipo: da verificare su EOS reale |
| Apri cancelletto | Sì | Sì, pulsante sempre visibile e feedback |
| Rifiuta, persa, risposta altrove | Sì | Sì via sessione/eventi HA, da verificare |
| Storico | Timeline cloud completa | Solo ultima sessione nel prototipo |
| Segreteria videocitofonica | Sì | Resta BTicino |
| Chiama casa/intercom | Sì | Solo se entità HA presente e funzionante |
| Account, inviti, più case | Sì | Restano BTicino/Netatmo |
| Profili/volti, sicurezza Netatmo | Sì | Restano BTicino/Netatmo |
| Wi-Fi, firmware, impostazioni EOS | Sì | Restano BTicino |
| Automazioni casa | Limitate | Vantaggio HA/Habix |

Habix replica il percorso quotidiano; non sostituisce account,
segreteria, impostazioni dispositivo e gestione sicurezza BTicino.
