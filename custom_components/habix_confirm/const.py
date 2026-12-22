"""Costanti Habix Confirm."""

DOMAIN = "habix_confirm"
VERSION = "0.1.5"
EVENT_CONFIRMED = "habix_confirm_confirmed"
EVENT_DENIED = "habix_confirm_denied"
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
# (l'app poi si aggiorna da sola dall'interno).
APP_VERSION = "0.2.2"
APP_APK_URL = (
    "https://raw.githubusercontent.com/LiuckHomeLab/ha-habix-confirm"
    f"/main/habix-confirm-{APP_VERSION}.apk"
)
