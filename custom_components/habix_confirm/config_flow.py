"""Config flow Habix Confirm.

Oltre all'abbinamento telefoni:
- opzioni generiche «Casa» per widget e Android Auto dell'app
  (allarme, basculante, consumo, cancelletto, temperature);
- opzioni generiche «Citofono» (modulo doorbell): entità suonata/
  camera/snapshot/serratura, servizio rifiuto opzionale, utenti
  autorizzati e credenziale Firebase per le push FCM.

Nessun default personale: tutto vuoto finché l'amministratore non
sceglie. La credenziale service account Firebase è write-only nel
form (campo password, mai riproposta): vuoto = conserva quella
salvata, rimozione solo con la casella dedicata. In alternativa,
consigliata, il percorso di un file JSON nella cartella di
configurazione HA: la credenziale resta fuori dalle opzioni.
"""

from __future__ import annotations

import re
from typing import Any

import voluptuous as vol

from homeassistant.config_entries import (
    ConfigEntry, ConfigFlow, ConfigFlowResult, OptionsFlow,
)
from homeassistant.helpers import selector

from .const import DOMAIN
from .doorbell import (
    DEFAULT_SESSION_TTL_SECONDS, MAX_SESSION_TTL_SECONDS,
    MIN_SESSION_TTL_SECONDS, OPT_DOORBELL_ANSWERED_STATES,
    OPT_DOORBELL_AUTHORIZED_USERS,
    OPT_DOORBELL_CAMERA_ENTITY, OPT_DOORBELL_ENABLED,
    OPT_DOORBELL_EVENT_ENTITY, OPT_DOORBELL_LOCK_ENTITY,
    OPT_DOORBELL_MISSED_STATES, OPT_DOORBELL_OUTCOME_ENTITY,
    OPT_DOORBELL_REJECT_SERVICE, OPT_DOORBELL_RING_EVENT_TYPES,
    OPT_DOORBELL_SESSION_TTL, OPT_DOORBELL_SNAPSHOT_ENTITY,
    OPT_FIREBASE_PROJECT_ID, OPT_FIREBASE_SA_JSON,
    OPT_FIREBASE_SA_JSON_CLEAR, OPT_FIREBASE_SA_PATH,
    DoorbellError, clean_doorbell_options,
)
from .phone_home import (
    OPT_ALARM_ENTITY, OPT_GARAGE_COVER_ENTITY, OPT_GATE_LOCK_ENTITY,
    OPT_POWER_ENTITY, OPT_TEMPERATURE_ENTITIES, clean_options,
)

_SERVICE_RE = re.compile(r"^[a-z_]+\.[a-z0-9_]+$")
_PROJECT_RE = re.compile(r"^[a-z][a-z0-9-]{4,62}$")


def _entity_field(current: dict[str, Any], key: str, domains: Any,
                  **config: Any):
    return (
        vol.Optional(
            key, description={"suggested_value": current.get(key)}),
        selector.EntitySelector(
            selector.EntitySelectorConfig(domain=domains, **config)),
    )


def _text_field(current: dict[str, Any], key: str, **kwargs: Any):
    return (
        vol.Optional(
            key, description={"suggested_value": current.get(key)}),
        selector.TextSelector(selector.TextSelectorConfig(**kwargs)),
    )


def _schema(
        current: dict[str, Any],
        user_options: list[dict[str, str]],
        *, options_flow: bool) -> vol.Schema:
    """Form unico Casa + Citofono; valori correnti come suggeriti."""
    fields: dict[Any, Any] = {}
    for key, domain in ((OPT_ALARM_ENTITY, "alarm_control_panel"),
                        (OPT_GARAGE_COVER_ENTITY, "cover"),
                        (OPT_GATE_LOCK_ENTITY, "lock")):
        marker, sel = _entity_field(current, key, domain)
        fields[marker] = sel
    # Consumo per Android Auto: solo sensori potenza (W/kW).
    marker, sel = _entity_field(
        current, OPT_POWER_ENTITY, "sensor", device_class="power")
    fields[marker] = sel
    # Temperature per Android Auto: lista opzionale climate/sensor.
    marker, sel = _entity_field(
        current, OPT_TEMPERATURE_ENTITIES, ["climate", "sensor"],
        multiple=True)
    fields[marker] = sel
    fields[vol.Optional(
        OPT_DOORBELL_ENABLED,
        description={"suggested_value": bool(
            current.get(OPT_DOORBELL_ENABLED))},
    )] = selector.BooleanSelector()
    for key, domains in (
            (OPT_DOORBELL_EVENT_ENTITY, ["event", "binary_sensor"]),
            (OPT_DOORBELL_OUTCOME_ENTITY,
             ["sensor", "event", "binary_sensor"]),
            (OPT_DOORBELL_CAMERA_ENTITY, "camera"),
            (OPT_DOORBELL_SNAPSHOT_ENTITY, ["camera", "image"]),
            (OPT_DOORBELL_LOCK_ENTITY, "lock")):
        marker, sel = _entity_field(current, key, domains)
        fields[marker] = sel
    for key in (OPT_DOORBELL_REJECT_SERVICE,
                OPT_DOORBELL_RING_EVENT_TYPES,
                OPT_DOORBELL_ANSWERED_STATES,
                OPT_DOORBELL_MISSED_STATES,
                OPT_FIREBASE_PROJECT_ID, OPT_FIREBASE_SA_PATH):
        marker, sel = _text_field(current, key)
        value = current.get(key)
        if key in (OPT_DOORBELL_RING_EVENT_TYPES,
                   OPT_DOORBELL_ANSWERED_STATES,
                   OPT_DOORBELL_MISSED_STATES) \
                and isinstance(value, list):
            marker = vol.Optional(
                key, description={
                    "suggested_value": ", ".join(value)})
        fields[marker] = sel
    known_users = {option["value"] for option in user_options}
    suggested_users = [
        user_id for user_id in (
            current.get(OPT_DOORBELL_AUTHORIZED_USERS) or [])
        if not known_users or user_id in known_users]
    fields[vol.Optional(
        OPT_DOORBELL_AUTHORIZED_USERS,
        description={"suggested_value": suggested_users},
    )] = selector.SelectSelector(selector.SelectSelectorConfig(
        options=user_options, multiple=True,
        mode=selector.SelectSelectorMode.DROPDOWN))
    fields[vol.Optional(
        OPT_DOORBELL_SESSION_TTL,
        description={"suggested_value": current.get(
            OPT_DOORBELL_SESSION_TTL, DEFAULT_SESSION_TTL_SECONDS)},
    )] = selector.NumberSelector(selector.NumberSelectorConfig(
        min=MIN_SESSION_TTL_SECONDS, max=MAX_SESSION_TTL_SECONDS,
        step=10, mode=selector.NumberSelectorMode.BOX,
        unit_of_measurement="s"))
    # Write-only: mai suggested_value, la credenziale salvata non
    # torna nel frontend.
    fields[vol.Optional(OPT_FIREBASE_SA_JSON)] = selector.TextSelector(
        selector.TextSelectorConfig(
            type=selector.TextSelectorType.PASSWORD, multiline=True))
    if options_flow:
        fields[vol.Optional(
            OPT_FIREBASE_SA_JSON_CLEAR,
            description={"suggested_value": False},
        )] = selector.BooleanSelector()
    return vol.Schema(fields)


async def _async_user_options(hass: Any) -> list[dict[str, str]]:
    try:
        users = await hass.auth.async_get_users()
    except Exception:  # noqa: BLE001 - form resta usabile senza elenco
        return []
    return [
        {"value": user.id, "label": user.name or user.id}
        for user in users
        if getattr(user, "is_active", True)
        and not getattr(user, "system_generated", False)
    ]


def _clean_all(
        user_input: dict[str, Any],
        existing: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """Opzioni Casa + Citofono validate; DoorbellError se invalide."""
    service = user_input.get(OPT_DOORBELL_REJECT_SERVICE)
    if isinstance(service, str) and service.strip() \
            and not _SERVICE_RE.match(service.strip().lower()):
        raise DoorbellError(
            400, "Servizio rifiuto non valido (formato dominio.servizio).",
            "invalid_doorbell_options")
    project = user_input.get(OPT_FIREBASE_PROJECT_ID)
    if isinstance(project, str) and project.strip() \
            and not _PROJECT_RE.match(project.strip().lower()):
        raise DoorbellError(
            400, "Project ID Firebase non valido.",
            "invalid_doorbell_options")
    return {
        **clean_options(user_input),
        **clean_doorbell_options(user_input, existing=existing),
    }


class HabixConfirmConfigFlow(ConfigFlow, domain=DOMAIN):
    VERSION = 1

    @staticmethod
    def async_get_options_flow(
            config_entry: ConfigEntry) -> OptionsFlow:
        return HabixConfirmOptionsFlow(config_entry)

    async def async_step_user(
            self, user_input: dict[str, Any] | None = None,
    ) -> ConfigFlowResult:
        if self._async_current_entries():
            return self.async_abort(reason="already_configured")
        errors: dict[str, str] = {}
        if user_input is not None:
            try:
                options = _clean_all(user_input)
            except DoorbellError as err:
                errors["base"] = err.code
            else:
                return self.async_create_entry(
                    title="Habix Confirm", data={}, options=options)
        current = {
            key: value for key, value in (user_input or {}).items()
            if key != OPT_FIREBASE_SA_JSON}
        return self.async_show_form(
            step_id="user",
            data_schema=_schema(
                current, await _async_user_options(self.hass),
                options_flow=False),
            errors=errors)


class HabixConfirmOptionsFlow(OptionsFlow):
    """Widget Casa + Citofono: campi vuoti rimuovono la scelta."""

    def __init__(self, config_entry: ConfigEntry) -> None:
        self._entry = config_entry

    async def async_step_init(
            self, user_input: dict[str, Any] | None = None,
    ) -> ConfigFlowResult:
        errors: dict[str, str] = {}
        if user_input is not None:
            try:
                cleaned = _clean_all(
                    user_input, existing=dict(self._entry.options))
            except DoorbellError as err:
                errors["base"] = err.code
            else:
                # Ricostruisce le opzioni gestite dal form: ciò che
                # è stato svuotato sparisce, il resto (eventuali
                # chiavi future) resta.
                merged = {
                    key: value
                    for key, value in dict(self._entry.options).items()
                    if key not in cleaned
                    and not key.startswith(("doorbell_", "firebase_"))
                    and key not in (OPT_ALARM_ENTITY,
                                    OPT_GARAGE_COVER_ENTITY,
                                    OPT_POWER_ENTITY,
                                    OPT_GATE_LOCK_ENTITY,
                                    OPT_TEMPERATURE_ENTITIES)}
                merged.update(cleaned)
                return self.async_create_entry(title="", data=merged)
        current = dict(self._entry.options)
        if user_input:
            current.update({
                key: value for key, value in user_input.items()
                if key != OPT_FIREBASE_SA_JSON})
        return self.async_show_form(
            step_id="init",
            data_schema=_schema(
                current, await _async_user_options(self.hass),
                options_flow=True),
            errors=errors)
