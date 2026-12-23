"""Comandi websocket del pannello Habix Confirm.

Pannello per tutti gli utenti, non solo admin: ognuno scarica l'app,
genera da solo il codice di abbinamento per il proprio utente e
gestisce (prova identità, rinomina, revoca) solo i propri telefoni. Nessun
comando restituisce o tocca dispositivi di un altro utente; i servizi
admin (codice per altri, revoca qualsiasi) restano separati.
"""

from __future__ import annotations

import voluptuous as vol
from homeassistant.components import websocket_api
from homeassistant.core import HomeAssistant, callback

from .const import APP_APK_URL, APP_VERSION, DOMAIN, PAIRING_TTL_SECONDS
from .phone_home import (
    OPT_ALARM_ENTITY, OPT_GARAGE_COVER_ENTITY, clean_options,
)


def _home_status(hass, user) -> dict:
    """Entità Casa correnti; candidati solo per l'amministratore."""
    manager = hass.data.get(DOMAIN)
    options = clean_options(getattr(manager, "home_options", {}))
    out = {
        "is_admin": bool(getattr(user, "is_admin", False)),
        OPT_ALARM_ENTITY: options.get(OPT_ALARM_ENTITY),
        OPT_GARAGE_COVER_ENTITY: options.get(OPT_GARAGE_COVER_ENTITY),
    }
    if out["is_admin"]:
        for key, domain in (("alarm_candidates", "alarm_control_panel"),
                            ("garage_candidates", "cover")):
            try:
                states = hass.states.async_all(domain)
            except Exception:  # noqa: BLE001
                states = []
            out[key] = sorted(
                ({"entity_id": st.entity_id,
                  "name": str((st.attributes or {}).get(
                      "friendly_name") or st.entity_id)}
                 for st in states),
                key=lambda item: item["name"].lower())
    return out


def _set_home_entities(hass, payload) -> dict:
    """Salva entità Casa nelle opzioni entry (admin, validato)."""
    entries = hass.config_entries.async_entries(DOMAIN)
    if not entries:
        raise ConfirmError("Habix Confirm non è configurata")
    entry = entries[0]
    options = dict(entry.options)
    for key, domain in ((OPT_ALARM_ENTITY, "alarm_control_panel"),
                        (OPT_GARAGE_COVER_ENTITY, "cover")):
        value = payload.get(key)
        if value is None or (isinstance(value, str)
                             and not value.strip()):
            options.pop(key, None)
        elif isinstance(value, str) and value.startswith(domain + "."):
            options[key] = value.strip()
        else:
            raise ConfirmError(f"Entità non valida per {key}")
    hass.config_entries.async_update_entry(entry, options=options)
    manager = hass.data.get(DOMAIN)
    if manager is not None:
        manager.home_options = clean_options(options)
    return options


class ConfirmError(Exception):
    """Errore mostrato all'utente nel pannello."""


def _handler(method: str):
    async def _run(hass, connection, msg):
        manager = hass.data.get(DOMAIN)
        if manager is None:
            connection.send_error(
                msg["id"], "not_configured",
                "Habix Confirm non è ancora configurata: un "
                "amministratore deve aggiungerla in Impostazioni → "
                "Dispositivi e servizi.")
            return
        user = connection.user
        if not user:
            connection.send_error(msg["id"], "not_allowed",
                                  "Utente non autenticato")
            return
        payload = {k: v for k, v in msg.items() if k not in ("id", "type")}
        try:
            if method == "status":
                result = {
                    "user_name": user.name or "",
                    "devices": manager.devices_for_user(user.id),
                    "app_version": APP_VERSION,
                    "apk_url": APP_APK_URL,
                    "home": _home_status(hass, user),
                }
            elif method == "set_home_entities":
                if not getattr(user, "is_admin", False):
                    raise ConfirmError(
                        "Solo un amministratore può scegliere le "
                        "entità Casa dei widget")
                _set_home_entities(hass, payload)
                result = {"home": _home_status(hass, user)}
            elif method == "pairing_code":
                # Self-service: il codice è sempre e solo per sé stessi.
                result = {
                    "code": manager.create_pairing_code(user.id),
                    "expires_in": PAIRING_TTL_SECONDS,
                }
            elif method == "rename":
                if not await manager.async_rename_own(
                        user.id, payload.get("device_id") or "",
                        payload.get("name") or ""):
                    raise ConfirmError(
                        "Telefono non trovato o nome vuoto")
                result = {"devices": manager.devices_for_user(user.id)}
            elif method == "revoke":
                if not await manager.async_revoke_own(
                        user.id, payload.get("device_id") or ""):
                    raise ConfirmError("Telefono non trovato")
                result = {"devices": manager.devices_for_user(user.id)}
            elif method == "test":
                device_id = payload.get("device_id") or None
                own = {d["device_id"]
                       for d in manager.devices_for_user(user.id)}
                if not own:
                    raise ConfirmError(
                        "Nessun telefono abbinato: abbinalo prima")
                if device_id is not None and device_id not in own:
                    raise ConfirmError("Telefono non trovato")
                methods = next(
                    (d["auth_methods"] for d in
                     manager.devices_for_user(user.id)
                     if device_id is None
                     or d["device_id"] == device_id), [])
                how = ("con il PIN del telefono"
                       if methods == ["device_credential"]
                       else "con l'impronta")
                challenge = manager.create_challenge(
                    action_id="habix_confirm.test",
                    title="Prova conferma identità",
                    description=f"Conferma {how} per verificare "
                                "che Habix Confirm funzioni.",
                    data={},
                    device_id=device_id,
                    user_id=user.id,
                )
                if challenge is None:
                    raise ConfirmError("Telefono non abbinato")
                result = {"challenge_id": challenge["challenge_id"]}
            elif method == "test_result":
                outcome = manager.challenge_result(
                    user.id, payload.get("challenge_id") or "")
                result = outcome or {"state": "expired",
                                     "auth_method": None}
            else:  # pragma: no cover
                raise ConfirmError("Comando sconosciuto")
        except ConfirmError as err:
            connection.send_error(msg["id"], "confirm_error", str(err))
            return
        connection.send_result(msg["id"], result)

    # async_response: senza, HA non awaita mai l'handler e il
    # pannello resta in caricamento (lezione Key Vault 0.1.0).
    return websocket_api.async_response(_run)


_COMMANDS = ("status", "pairing_code", "rename", "revoke",
             "test", "test_result", "set_home_entities")


@callback
def async_register_websocket(hass: HomeAssistant) -> None:
    for name in _COMMANDS:
        websocket_api.async_register_command(
            hass, f"{DOMAIN}/{name}", _handler(name),
            websocket_api.BASE_COMMAND_MESSAGE_SCHEMA.extend({
                vol.Required("type"): f"{DOMAIN}/{name}",
                vol.Optional("device_id"): str,
                vol.Optional("name"): str,
                vol.Optional("challenge_id"): str,
                vol.Optional(OPT_ALARM_ENTITY): vol.Any(str, None),
                vol.Optional(OPT_GARAGE_COVER_ENTITY): vol.Any(str, None),
            }))
