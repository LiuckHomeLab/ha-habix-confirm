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
from homeassistant.helpers.storage import Store

from .doorbell import DoorbellError, DoorbellManager
from .manager import HabixConfirmManager
from .phone_home import (
    REMINDER_CREATE_METHODS, REMINDER_DONE_METHODS, REMINDER_DOMAIN,
    REMINDER_SNOOZE_METHODS, WASTE_DOMAIN, WASTE_OUT_METHODS,
    WASTE_RETURNED_METHODS, PhoneHomeError, async_home_payload,
    clean_options, clean_reminder_create, module_action,
    module_summary, reminder_create_values, reminder_values,
)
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
    # Opzioni «Casa» (entità allarme/basculante per i widget):
    # aggiornate a caldo da opzioni integrazione e pannello, senza
    # riavvio né ricaricamento dell'entry.
    manager.home_options = clean_options(dict(entry.options))
    hass.data[DOMAIN] = manager
    # Citofono: modulo separato, token FCM in store dedicato.
    # manager.doorbell è il riferimento stabile per viste/servizi;
    # le altre integrazioni Habix continuano a vedere il manager.
    doorbell = DoorbellManager(
        hass, manager, dict(entry.options),
        store=Store(hass, 1, f"{DOMAIN}_doorbell"))
    await doorbell.async_load()
    manager.doorbell = doorbell
    hass.data[f"{DOMAIN}_doorbell"] = doorbell

    async def _options_updated(
            hass_: HomeAssistant, entry_: ConfigEntry) -> None:
        manager.home_options = clean_options(dict(entry_.options))
        await doorbell.async_update_options(dict(entry_.options))

    entry.async_on_unload(entry.add_update_listener(_options_updated))

    hass.http.register_view(PairView())
    hass.http.register_view(AuthKeyView())
    hass.http.register_view(PendingView())
    hass.http.register_view(RespondView())
    hass.http.register_view(RejectView())
    hass.http.register_view(PhoneHomeView())
    hass.http.register_view(PhoneWasteOutView())
    hass.http.register_view(PhoneWasteReturnedView())
    hass.http.register_view(PhoneReminderDoneView())
    hass.http.register_view(PhoneReminderSnoozeView())
    hass.http.register_view(PhoneReminderCreateView())
    hass.http.register_view(PhoneDoorbellFcmRegisterView())
    hass.http.register_view(PhoneDoorbellFcmUnregisterView())
    hass.http.register_view(PhoneDoorbellSessionView())
    hass.http.register_view(PhoneDoorbellSnapshotView())
    hass.http.register_view(PhoneDoorbellOpenView())
    hass.http.register_view(PhoneDoorbellRejectView())
    hass.http.register_view(PhoneDoorbellAnswerView())
    hass.http.register_view(PhoneDoorbellWebRtcConfigView())
    hass.http.register_view(PhoneDoorbellWebRtcOfferView())
    hass.http.register_view(PhoneDoorbellWebRtcMessagesView())
    hass.http.register_view(PhoneDoorbellWebRtcCandidateView())
    hass.http.register_view(PhoneDoorbellWebRtcCloseView())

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

    async def doorbell_test_ring(call: ServiceCall) -> ServiceResponse:
        if not await _is_admin(hass, call):
            raise vol.Invalid(
                "Solo un amministratore può provare la suonata")
        try:
            return await doorbell.async_test_ring()
        except DoorbellError as err:
            raise vol.Invalid(err.message) from err

    hass.services.async_register(
        DOMAIN, "doorbell_test_ring", doorbell_test_ring,
        schema=vol.Schema({}),
        supports_response=SupportsResponse.OPTIONAL,
    )
    return True


async def async_unload_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    doorbell = hass.data.pop(f"{DOMAIN}_doorbell", None)
    if doorbell is not None:
        await doorbell.async_unload()
    hass.data.pop(DOMAIN, None)
    for service in ("create_pairing_code", "request", "revoke_device",
                    "doorbell_test_ring"):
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


# ------------------------------------------------------ widget Casa
# Endpoint telefono autenticati con lo stesso token del telefono
# abbinato: l'utente è quello del device, mai un parametro. Rifiuti
# e promemoria sono delegati ai phone_api dei moduli Habix; moduli
# assenti => sezioni available False (GET) o 503 onesto (azioni).


class _PhoneView(_BaseView):
    def _user_id(self, request: web.Request) -> str | None:
        found = self._device(request)
        if not found:
            return None
        _, device = found
        user_id = device.get("user_id")
        return user_id if isinstance(user_id, str) and user_id else ""

    async def _body(self, request: web.Request) -> dict[str, Any]:
        try:
            body = await request.json()
        except Exception:  # noqa: BLE001 - corpo vuoto/non JSON
            return {}
        return body if isinstance(body, dict) else {}

    def _auth_error(self, user_id: str | None) -> web.Response | None:
        if user_id is None:
            return self.json(
                {"error": "Dispositivo non autorizzato"}, 401)
        if not user_id:
            return self.json(
                {"error": "Telefono senza utente associato"}, 403)
        return None


class PhoneHomeView(_PhoneView):
    """GET riepilogo Casa: rifiuti, promemoria, allarme, basculante."""

    url = "/api/habix_confirm/phone/home"
    name = "api:habix_confirm:phone_home"

    async def get(self, request: web.Request) -> web.Response:
        user_id = self._user_id(request)
        error = self._auth_error(user_id)
        if error is not None:
            return error
        hass = request.app["hass"]
        manager = _manager(hass)
        payload = await async_home_payload(
            hass, getattr(manager, "home_options", {}), user_id)
        payload["version"] = VERSION
        return self.json(payload)


class _PhoneWasteView(_PhoneView):
    _methods: tuple[str, ...] = ()

    async def post(self, request: web.Request) -> web.Response:
        user_id = self._user_id(request)
        error = self._auth_error(user_id)
        if error is not None:
            return error
        hass = request.app["hass"]
        try:
            result = await module_action(
                hass, WASTE_DOMAIN, self._methods,
                {"user_id": user_id}, "Rifiuti")
        except PhoneHomeError as err:
            return self.json({"error": err.message}, err.status)
        return self.json({
            **result,
            "waste": await module_summary(
                hass, WASTE_DOMAIN, user_id, "Rifiuti"),
        })


class PhoneWasteOutView(_PhoneWasteView):
    url = "/api/habix_confirm/phone/waste/out"
    name = "api:habix_confirm:phone_waste_out"
    _methods = WASTE_OUT_METHODS


class PhoneWasteReturnedView(_PhoneWasteView):
    url = "/api/habix_confirm/phone/waste/returned"
    name = "api:habix_confirm:phone_waste_returned"
    _methods = WASTE_RETURNED_METHODS


class _PhoneReminderView(_PhoneView):
    _methods: tuple[str, ...] = ()
    _snooze = False

    async def post(self, request: web.Request,
                   reminder_id: str) -> web.Response:
        user_id = self._user_id(request)
        error = self._auth_error(user_id)
        if error is not None:
            return error
        if not reminder_id:
            return self.json({"error": "Promemoria non trovato"}, 404)
        hass = request.app["hass"]
        minutes = None
        if self._snooze:
            body = await self._body(request)
            raw = body.get("minutes", 60)
            try:
                minutes = int(raw)
            except (TypeError, ValueError):
                return self.json(
                    {"error": "Minuti di rinvio non validi"}, 400)
            if minutes <= 0 or minutes > 7 * 24 * 60:
                return self.json(
                    {"error": "Minuti di rinvio non validi"}, 400)
        try:
            result = await module_action(
                hass, REMINDER_DOMAIN, self._methods,
                reminder_values(reminder_id, user_id, minutes),
                "Promemoria")
        except PhoneHomeError as err:
            return self.json({"error": err.message}, err.status)
        return self.json({
            **result,
            "reminders": await module_summary(
                hass, REMINDER_DOMAIN, user_id, "Promemoria"),
        })


class PhoneReminderDoneView(_PhoneReminderView):
    url = "/api/habix_confirm/phone/reminders/{reminder_id}/done"
    name = "api:habix_confirm:phone_reminder_done"
    _methods = REMINDER_DONE_METHODS


class PhoneReminderSnoozeView(_PhoneReminderView):
    url = "/api/habix_confirm/phone/reminders/{reminder_id}/snooze"
    name = "api:habix_confirm:phone_reminder_snooze"
    _methods = REMINDER_SNOOZE_METHODS
    _snooze = True


class PhoneReminderCreateView(_PhoneView):
    """POST crea promemoria personale (Condividi da altre app).

    L'utente è quello del telefono abbinato, mai un parametro del
    corpo. La creazione è delegata al phone_api di Reminder Hub
    (``async_create``): modulo assente o vecchio => 503 onesto.
    """

    url = "/api/habix_confirm/phone/reminders"
    name = "api:habix_confirm:phone_reminder_create"

    async def post(self, request: web.Request) -> web.Response:
        user_id = self._user_id(request)
        error = self._auth_error(user_id)
        if error is not None:
            return error
        body = await self._body(request)
        try:
            cleaned = clean_reminder_create(body)
        except PhoneHomeError as err:
            return self.json({"error": err.message}, err.status)
        hass = request.app["hass"]
        try:
            result = await module_action(
                hass, REMINDER_DOMAIN, REMINDER_CREATE_METHODS,
                reminder_create_values(cleaned, user_id),
                "Promemoria", value_error_status=400)
        except PhoneHomeError as err:
            message = err.message
            if err.status == 503:
                message = (
                    "Creazione promemoria non disponibile: aggiorna "
                    "Reminder Hub in Home Assistant e riprova.")
            return self.json({"error": message}, err.status)
        return self.json({
            **result,
            "reminders": await module_summary(
                hass, REMINDER_DOMAIN, user_id, "Promemoria"),
        })


# ------------------------------------------------------ citofono (telefono)
# Stesso token del telefono abbinato degli endpoint Casa; utente e
# dispositivo vengono dal pairing, mai dal corpo. Autorizzazione
# citofono (utenti scelti nelle opzioni) verificata nel modulo
# doorbell. Contratto app: vedi report/docs del modulo doorbell.py.


class _PhoneDoorbellView(_PhoneView):
    def _doorbell(self, request: web.Request) -> DoorbellManager | None:
        hass = request.app["hass"]
        return hass.data.get(f"{DOMAIN}_doorbell")

    def _auth(self, request: web.Request):
        """(device_id, user_id, errore): errore pronto da ritornare."""
        found = self._device(request)
        if not found:
            return None, None, self.json(
                {"error": "Dispositivo non autorizzato",
                 "code": "unauthorized"}, 401)
        device_id, device = found
        user_id = device.get("user_id")
        if not isinstance(user_id, str) or not user_id:
            return None, None, self.json(
                {"error": "Telefono senza utente associato",
                 "code": "no_user"}, 403)
        if self._doorbell(request) is None:
            return None, None, self.json(
                {"error": "Citofono non disponibile",
                 "code": "doorbell_unavailable"}, 503)
        return device_id, user_id, None

    def _error(self, err: DoorbellError) -> web.Response:
        return self.json(
            {"error": err.message, "code": err.code, **err.extra},
            err.status)


class PhoneDoorbellFcmRegisterView(_PhoneDoorbellView):
    """POST registra/aggiorna il token FCM di questo telefono."""

    url = "/api/habix_confirm/phone/doorbell/fcm/register"
    name = "api:habix_confirm:phone_doorbell_fcm_register"

    async def post(self, request: web.Request) -> web.Response:
        device_id, user_id, error = self._auth(request)
        if error is not None:
            return error
        body = await self._body(request)
        try:
            result = await self._doorbell(request).async_register_fcm(
                device_id, user_id,
                body.get("fcm_token") or body.get("token"),
                body.get("platform", "android"),
                body.get("app_version"))
        except DoorbellError as err:
            return self._error(err)
        return self.json(result)


class PhoneDoorbellFcmUnregisterView(_PhoneDoorbellView):
    url = "/api/habix_confirm/phone/doorbell/fcm/unregister"
    name = "api:habix_confirm:phone_doorbell_fcm_unregister"

    async def post(self, request: web.Request) -> web.Response:
        device_id, user_id, error = self._auth(request)
        if error is not None:
            return error
        return self.json(await self._doorbell(
            request).async_unregister_fcm(device_id, user_id))


class PhoneDoorbellSessionView(_PhoneDoorbellView):
    """GET stato chiamata corrente (polling schermata citofono)."""

    url = "/api/habix_confirm/phone/doorbell/session"
    name = "api:habix_confirm:phone_doorbell_session"

    async def get(self, request: web.Request) -> web.Response:
        _, user_id, error = self._auth(request)
        if error is not None:
            return error
        try:
            return self.json(
                self._doorbell(request).session_state(user_id))
        except DoorbellError as err:
            return self._error(err)


class PhoneDoorbellSnapshotView(_PhoneDoorbellView):
    """GET snapshot proxy: byte immagine, mai URL/token camera HA."""

    url = "/api/habix_confirm/phone/doorbell/snapshot"
    name = "api:habix_confirm:phone_doorbell_snapshot"

    async def get(self, request: web.Request) -> web.Response:
        _, user_id, error = self._auth(request)
        if error is not None:
            return error
        try:
            content, content_type = await self._doorbell(
                request).async_snapshot(
                    user_id,
                    session_id=request.query.get("session_id"),
                    fresh=request.query.get("fresh") in ("1", "true"))
        except DoorbellError as err:
            return self._error(err)
        return web.Response(
            body=content, content_type=content_type,
            headers={"Cache-Control": "no-store"})


class PhoneDoorbellOpenView(_PhoneDoorbellView):
    """POST apri cancello/porta: idempotente per sessione."""

    url = "/api/habix_confirm/phone/doorbell/open"
    name = "api:habix_confirm:phone_doorbell_open"

    async def post(self, request: web.Request) -> web.Response:
        device_id, user_id, error = self._auth(request)
        if error is not None:
            return error
        body = await self._body(request)
        try:
            result = await self._doorbell(request).async_open(
                body.get("session_id"), device_id, user_id,
                body.get("idempotency_key"))
        except DoorbellError as err:
            return self._error(err)
        return self.json(result)


class PhoneDoorbellRejectView(_PhoneDoorbellView):
    url = "/api/habix_confirm/phone/doorbell/reject"
    name = "api:habix_confirm:phone_doorbell_reject"

    async def post(self, request: web.Request) -> web.Response:
        device_id, user_id, error = self._auth(request)
        if error is not None:
            return error
        body = await self._body(request)
        try:
            result = await self._doorbell(request).async_reject(
                body.get("session_id"), device_id, user_id)
        except DoorbellError as err:
            return self._error(err)
        return self.json(result)


class PhoneDoorbellAnswerView(_PhoneDoorbellView):
    """POST rispondi esplicito: avvisa gli altri utenti."""

    url = "/api/habix_confirm/phone/doorbell/answer"
    name = "api:habix_confirm:phone_doorbell_answer"

    async def post(self, request: web.Request) -> web.Response:
        device_id, user_id, error = self._auth(request)
        if error is not None:
            return error
        body = await self._body(request)
        try:
            result = await self._doorbell(request).async_answer(
                body.get("session_id"), device_id, user_id)
        except DoorbellError as err:
            return self._error(err)
        return self.json(result)


class PhoneDoorbellWebRtcConfigView(_PhoneDoorbellView):
    """GET config WebRTC camera (ICE server) formato frontend HA."""

    url = "/api/habix_confirm/phone/doorbell/webrtc/config"
    name = "api:habix_confirm:phone_doorbell_webrtc_config"

    async def get(self, request: web.Request) -> web.Response:
        _, user_id, error = self._auth(request)
        if error is not None:
            return error
        try:
            result = await self._doorbell(
                request).async_webrtc_config(user_id)
        except DoorbellError as err:
            return self._error(err)
        return self.json(result)


class PhoneDoorbellWebRtcOfferView(_PhoneDoorbellView):
    """POST offer SDP; risposta con answer o stato pending+polling."""

    url = "/api/habix_confirm/phone/doorbell/webrtc/offer"
    name = "api:habix_confirm:phone_doorbell_webrtc_offer"

    async def post(self, request: web.Request) -> web.Response:
        device_id, user_id, error = self._auth(request)
        if error is not None:
            return error
        body = await self._body(request)
        try:
            result = await self._doorbell(
                request).async_webrtc_offer(
                    body.get("session_id"), device_id, user_id,
                    body.get("offer_sdp") or body.get("offer"),
                    client_started_at=body.get("client_started_at"),
                    client_generation=body.get("client_generation"),
                    answered=body.get("answered"))
        except DoorbellError as err:
            return self._error(err)
        return self.json(result)


class PhoneDoorbellWebRtcMessagesView(_PhoneDoorbellView):
    """GET messaggi signaling (answer/candidate/error) da seq `since`."""

    url = ("/api/habix_confirm/phone/doorbell/webrtc/"
           "{webrtc_session_id}/messages")
    name = "api:habix_confirm:phone_doorbell_webrtc_messages"

    async def get(self, request: web.Request,
                  webrtc_session_id: str) -> web.Response:
        device_id, user_id, error = self._auth(request)
        if error is not None:
            return error
        try:
            result = self._doorbell(request).webrtc_messages(
                webrtc_session_id, device_id, user_id,
                request.query.get("since", 0))
        except DoorbellError as err:
            return self._error(err)
        return self.json(result)


class PhoneDoorbellWebRtcCandidateView(_PhoneDoorbellView):
    url = ("/api/habix_confirm/phone/doorbell/webrtc/"
           "{webrtc_session_id}/candidate")
    name = "api:habix_confirm:phone_doorbell_webrtc_candidate"

    async def post(self, request: web.Request,
                   webrtc_session_id: str) -> web.Response:
        device_id, user_id, error = self._auth(request)
        if error is not None:
            return error
        body = await self._body(request)
        try:
            result = await self._doorbell(
                request).async_webrtc_candidate(
                    webrtc_session_id, device_id, user_id,
                    body.get("candidate", body))
        except DoorbellError as err:
            return self._error(err)
        return self.json(result)


class PhoneDoorbellWebRtcCloseView(_PhoneDoorbellView):
    url = ("/api/habix_confirm/phone/doorbell/webrtc/"
           "{webrtc_session_id}/close")
    name = "api:habix_confirm:phone_doorbell_webrtc_close"

    async def post(self, request: web.Request,
                   webrtc_session_id: str) -> web.Response:
        device_id, user_id, error = self._auth(request)
        if error is not None:
            return error
        try:
            result = self._doorbell(request).webrtc_close(
                webrtc_session_id, device_id, user_id)
        except DoorbellError as err:
            return self._error(err)
        return self.json(result)
