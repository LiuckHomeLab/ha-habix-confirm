"""Habix Confirm: conferma generica con impronta per Home Assistant."""

from __future__ import annotations

import logging
from typing import Any

import voluptuous as vol
from aiohttp import web

from homeassistant.components.http import HomeAssistantView
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant, ServiceCall, ServiceResponse, SupportsResponse
import homeassistant.helpers.config_validation as cv

from .const import DOMAIN, EVENT_CONFIRMED, EVENT_DENIED
from .manager import HabixConfirmManager

_LOGGER = logging.getLogger(__name__)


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
        )
        if challenge is None:
            raise vol.Invalid("Dispositivo non abbinato o ambiguo")
        notify_service = call.data.get("notify_service")
        if notify_service:
            domain, _, service = notify_service.partition(".")
            await hass.services.async_call(
                domain,
                service,
                {
                    "title": challenge["title"],
                    "message": challenge["description"]
                    or "Tocca per confermare con l'impronta",
                    "data": {
                        "clickAction":
                            f"habixconfirm://challenge/{challenge['challenge_id']}",
                        "tag": f"habix-confirm-{challenge['challenge_id']}",
                        # Consegna immediata: la sfida scade in 90 s e il
                        # tocco deve aprire subito l'impronta nell'app.
                        "priority": "high",
                        "ttl": 0,
                    },
                },
                blocking=False,
            )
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
        )
        if result is None:
            return self.json({"error": "Codice non valido o scaduto"}, 403)
        _LOGGER.info("Habix Confirm: nuovo dispositivo abbinato")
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
            device_id, body.get("challenge_id", ""), body.get("signature", "")
        )
        if challenge is None:
            _LOGGER.warning("Habix Confirm: firma non valida o sfida scaduta")
            return self.json({"error": "Firma non valida o sfida scaduta"}, 403)
        hass.bus.async_fire(EVENT_CONFIRMED, {
            "action_id": challenge["action_id"],
            "device_id": device_id,
            "device_name": device["device_name"],
            "user_id": challenge["user_id"],
            "data": challenge["data"],
        })
        return self.json({"ok": True})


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
            "data": challenge["data"],
        })
        return self.json({"ok": True})
