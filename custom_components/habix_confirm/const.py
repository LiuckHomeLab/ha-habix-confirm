"""Costanti Habix Confirm."""

DOMAIN = "habix_confirm"
VERSION = "0.2.9"
EVENT_CONFIRMED = "habix_confirm_confirmed"
EVENT_DENIED = "habix_confirm_denied"
# Citofono (modulo doorbell): suonata e chiusura sessione chiamata.
EVENT_DOORBELL_RING = "habix_confirm_doorbell_ring"
EVENT_DOORBELL_ENDED = "habix_confirm_doorbell_ended"
PAIRING_TTL_SECONDS = 600
CHALLENGE_TTL_SECONDS = 90

# Pannello utente: voce in barra laterale sempre visibile, anche per
# chi non è amministratore (ognuno scarica, abbina e gestisce solo i
# propri telefoni). Il Profilo di Home Assistant non è estendibile.
FRONTEND_URL = "/habix_confirm"
PANEL_URL_PATH = "habix-confirm"
PANEL_ELEMENT = f"habix-confirm-panel-{VERSION.replace('.', '-')}"
PANEL_TITLE = "Habix Confirm"
PANEL_ICON = "mdi:fingerprint"
PANEL_URL = "/habix_confirm/habix-confirm-panel.js"

# App Android: versione disponibile per il primo download dal
# pannello. Va allineata ad app-version.json a ogni release dell'app
# (l'app poi si aggiorna da sola dall'interno). App 0.5.13 (Android
# Auto) e' un prototipo locale non pubblicato: finche' non esce,
# download e app-version.json restano a 0.5.12.
APP_VERSION = "0.5.13"
APP_APK_URL = (
    "https://raw.githubusercontent.com/LiuckHomeLab/ha-habix-confirm"
    f"/main/habix-confirm-{APP_VERSION}.apk"
)

# Metodi di conferma identità registrati per telefono. Un telefono
# ha un solo metodo attivo: impronta forte se disponibile, altrimenti
# PIN/segno/password del telefono. Cambiarlo richiede un codice HA.
AUTH_BIOMETRIC = "biometric"
AUTH_DEVICE_CREDENTIAL = "device_credential"
AUTH_METHODS = (AUTH_BIOMETRIC, AUTH_DEVICE_CREDENTIAL)
