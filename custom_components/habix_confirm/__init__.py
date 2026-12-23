"""Habix Confirm: conferma identità dal telefono per Home Assistant."""

from __future__ import annotations

import logging
import os
from typing import Any

import voluptuous as vol
from aiohttp import web

from homeassistant.components.http import HomeAssistantView
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant, ServiceCall, ServiceResponse, SupportsResponse
import homeassistant.helpers.config_validation as cv

from .const import (
    DOMAIN, EVENT_CONFIRMED, EVENT_DENIED, FRONTEND_URL, PANEL_ELEMENT,
    PANEL_ICON, PANEL_TITLE, PANEL_URL, PANEL_URL_PATH, VERSION,
)
from .manager import HabixConfirmManager
from .websocket import async_register_websocket

_LOGGER = logging.getLogger(__name__)
CONFIG_SCHEMA = cv.config_entry_only_config_schema(DOMAIN)


async def _async_register_frontend(hass: HomeAssistant) -> None:
    """Pannello utente in barra laterale, sempre visibile a tutti."""
    if "frontend" not in hass.config.components or \
            "http" not in hass.config.components:
        return
    try:
        from homeassistant.components.frontend import (
            async_register_built_in_panel, async_remove_panel)
        from homeassistant.components.http import StaticPathConfig

        frontend_dir = os.path.join(os.path.dirname(__file__), "frontend")
        await hass.http.async_register_static_paths(
            [StaticPathConfig(FRONTEND_URL, frontend_dir, False)])
        try:
            async_remove_panel(hass, PANEL_URL_PATH)
        except (KeyError, ValueError):
            pass
        async_register_built_in_panel(
            hass, component_name="custom", sidebar_title=PANEL_TITLE,
            sidebar_icon=PANEL_ICON, frontend_url_path=PANEL_URL_PATH,
            config={"_panel_custom": {
                "name": PANEL_ELEMENT,
                "module_url": f"{PANEL_URL}?v={VERSION}",
                "embed_iframe": False, "trust_external": False}},
            require_admin=False)
    except Exception:  # noqa: BLE001
        _LOGGER.exception("Registrazione pannello Habix Confirm fallita")


async def async_setup(hass: HomeAssistant, config: dict) -> bool:
    async_register_websocket(hass)
    await _async_register_frontend(hass)
    return True


def _manager(hass: HomeAssistant) -> HabixConfirmManager:
    return hass.data[DOMAIN]


async def _is_admin(hass: HomeAssistant, call: ServiceCall) -> bool:
    if call.context.user_id is None:
        return False
    user = await hass.auth.async_get_user(call.context.user_id)
    return bool(user and user.is_admin)


async def async_setup_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    manager = HabixConfirmManager(hass)
    await manager.async_load()
    hass.data[DOMAIN] = manager

    hass.http.register_view(PairView())
    hass.http.register_view(AuthKeyView())
    hass.http.register_view(PendingView())
    hass.http.register_view(RespondView())
    hass.http.register_view(RejectView())

    async def create_pairing_code(call: ServiceCall) -> ServiceResponse:
        if not await _is_admin(hass, call):
            raise vol.Invalid("Solo un amministratore può creare codici")
        user_id = call.data.get("user_id") or call.context.user_id
        return {"code": manager.create_pairing_code(user_id)}

    async def request(call: ServiceCall) -> ServiceResponse:
        challenge = manager.create_challenge(
            action_id=call.data["action_id"],
            title=call.data.get("title", "Conferma richiesta"),
            description=call.data.get("description", ""),
            data=call.data.get("data"),
            device_id=call.data.get("device_id"),
            user_id=call.data.get("user_id"),
            # Vuoto = telefono Companion dell'utente riconosciuto da
            # solo; la notifica parte dal manager in ogni caso.
            notify_service=call.data.get("notify_service"),
        )
        if challenge is None:
            raise vol.Invalid("Dispositivo non abbinato o ambiguo")
        return {"challenge_id": challenge["challenge_id"]}

    async def revoke_device(call: ServiceCall) -> None:
        if not await _is_admin(hass, call):
            raise vol.Invalid("Solo un amministratore può revocare dispositivi")
        await manager.async_revoke(call.data["device_id"])

    hass.services.async_register(
        DOMAIN, "create_pairing_code", create_pairing_code,
        schema=vol.Schema({vol.Optional("user_id"): cv.string}),
        supports_response=SupportsResponse.ONLY,
    )
    hass.services.async_register(
        DOMAIN, "request", request,
        schema=vol.Schema({
            vol.Required("action_id"): cv.string,
            vol.Optional("title"): cv.string,
            vol.Optional("description"): cv.string,
            vol.Optional("data"): dict,
            vol.Optional("device_id"): cv.string,
            vol.Optional("user_id"): cv.string,
            vol.Optional("notify_service"): cv.string,
        }),
        supports_response=SupportsResponse.OPTIONAL,
    )
    hass.services.async_register(
        DOMAIN, "revoke_device", revoke_device,
        schema=vol.Schema({vol.Required("device_id"): cv.string}),
    )
    return True


async def async_unload_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    hass.data.pop(DOMAIN, None)
    for service in ("create_pairing_code", "request", "revoke_device"):
        hass.services.async_remove(DOMAIN, service)
    return True


def _bearer(request: web.Request) -> str | None:
    auth = request.headers.get("Authorization", "")
    return auth[7:] if auth.startswith("Bearer ") else None


class _BaseView(HomeAssistantView):
    requires_auth = False

    def _device(self, request: web.Request):
        return _manager(request.app["hass"]).device_for_token(_bearer(request))


class PairView(_BaseView):
    url = "/api/habix_confirm/pair"
    name = "api:habix_confirm:pair"

    async def post(self, request: web.Request) -> web.Response:
        body: dict[str, Any] = await request.json()
        result = await _manager(request.app["hass"]).async_pair(
            body.get("code", ""),
            body.get("device_name", ""),
            body.get("public_key", ""),
            body.get("auth_method", "biometric"),
            body.get("capabilities"),
        )
        if result is None:
            return self.json({"error": "Codice non valido o scaduto"}, 403)
        _LOGGER.info("Habix Confirm: nuovo dispositivo abbinato")
        return self.json(result)


class AuthKeyView(_BaseView):
    """Attiva/cambia metodo su telefono già abbinato.

    Richiede token del telefono E codice monouso generato in HA
    dallo stesso utente: il telefono da solo non può indebolire il
    proprio metodo da impronta a PIN.
    """

    url = "/api/habix_confirm/auth-key"
    name = "api:habix_confirm:auth_key"

    async def post(self, request: web.Request) -> web.Response:
        found = self._device(request)
        if not found:
            return self.json({"error": "Dispositivo non autorizzato"}, 401)
        device_id, _ = found
        body: dict[str, Any] = await request.json()
        result = await _manager(
            request.app["hass"]).async_activate_auth_method(
                device_id,
                body.get("code", ""),
                body.get("public_key", ""),
                body.get("auth_method", ""),
                body.get("capabilities"),
            )
        if result is None:
            return self.json(
                {"error": "Codice non valido o scaduto"}, 403)
        _LOGGER.info(
            "Habix Confirm: metodo di conferma aggiornato per un "
            "telefono (%s)", result["auth_methods"][0])
        return self.json(result)


class PendingView(_BaseView):
    url = "/api/habix_confirm/challenges/pending"
    name = "api:habix_confirm:pending"

    async def get(self, request: web.Request) -> web.Response:
        found = self._device(request)
        if not found:
            return self.json({"error": "Dispositivo non autorizzato"}, 401)
        device_id, _ = found
        manager = _manager(request.app["hass"])
        return self.json({"challenges": manager.pending_for_device(device_id)})


class RespondView(_BaseView):
    url = "/api/habix_confirm/respond"
    name = "api:habix_confirm:respond"

    async def post(self, request: web.Request) -> web.Response:
        found = self._device(request)
        if not found:
            return self.json({"error": "Dispositivo non autorizzato"}, 401)
        device_id, device = found
        body = await request.json()
        hass = request.app["hass"]
        challenge = _manager(hass).respond(
            device_id, body.get("challenge_id", ""),
            body.get("signature", ""),
            body.get("auth_method", "biometric"),
        )
        if challenge is None:
            _LOGGER.warning("Habix Confirm: firma non valida o sfida scaduta")
            return self.json({"error": "Firma non valida o sfida scaduta"}, 403)
        hass.bus.async_fire(EVENT_CONFIRMED, {
            "action_id": challenge["action_id"],
            "device_id": device_id,
            "device_name": device["device_name"],
            "user_id": challenge["user_id"],
            # Metodo provato dalla chiave che ha firmato, per audit.
            "auth_method": challenge.get("auth_method"),
            "data": challenge["data"],
        })
        return self.json({"ok": True,
                          "auth_method": challenge.get("auth_method")})


class RejectView(_BaseView):
    url = "/api/habix_confirm/reject"
    name = "api:habix_confirm:reject"

    async def post(self, request: web.Request) -> web.Response:
        found = self._device(request)
        if not found:
            return self.json({"error": "Dispositivo non autorizzato"}, 401)
        device_id, _ = found
        body = await request.json()
        hass = request.app["hass"]
        challenge = _manager(hass).reject(device_id, body.get("challenge_id", ""))
        if challenge is None:
            return self.json({"error": "Sfida non trovata"}, 404)
        hass.bus.async_fire(EVENT_DENIED, {
            "action_id": challenge["action_id"],
            "device_id": device_id,
            "user_id": challenge["user_id"],
            # Metodo provato dalla chiave che ha firmato, per audit.
            "auth_method": challenge.get("auth_method"),
            "data": challenge["data"],
        })
        return self.json({"ok": True,
                          "auth_method": challenge.get("auth_method")})
