"""Config flow Habix Confirm.

Oltre all'abbinamento telefoni, le opzioni generiche «Casa» per i
widget dell'app: entità allarme e basculante/garage da mostrare a
colpo d'occhio. Nessun default personale: vuote finché
l'amministratore non le sceglie (qui, nelle opzioni dell'integrazione
o nel pannello Habix Confirm).
"""

from __future__ import annotations

from typing import Any

import voluptuous as vol

from homeassistant.config_entries import (
    ConfigEntry, ConfigFlow, ConfigFlowResult, OptionsFlow,
    OptionsFlowResult,
)
from homeassistant.helpers import selector

from .const import DOMAIN
from .phone_home import (
    OPT_ALARM_ENTITY, OPT_GARAGE_COVER_ENTITY, clean_options,
)


def _home_schema(current: dict[str, Any]) -> vol.Schema:
    opts = clean_options(current)
    return vol.Schema({
        vol.Optional(
            OPT_ALARM_ENTITY,
            description={"suggested_value": opts.get(OPT_ALARM_ENTITY)},
        ): selector.EntitySelector(
            selector.EntitySelectorConfig(
                domain="alarm_control_panel")),
        vol.Optional(
            OPT_GARAGE_COVER_ENTITY,
            description={
                "suggested_value": opts.get(OPT_GARAGE_COVER_ENTITY)},
        ): selector.EntitySelector(
            selector.EntitySelectorConfig(domain="cover")),
    })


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
        if user_input is not None:
            return self.async_create_entry(
                title="Habix Confirm", data={},
                options=clean_options(user_input))
        return self.async_show_form(
            step_id="user", data_schema=_home_schema({}))


class HabixConfirmOptionsFlow(OptionsFlow):
    """Entità Casa per i widget: allarme e basculante (opzionali)."""

    def __init__(self, config_entry: ConfigEntry) -> None:
        self._entry = config_entry

    async def async_step_init(
            self, user_input: dict[str, Any] | None = None,
    ) -> OptionsFlowResult:
        if user_input is not None:
            # Campo svuotato = entità rimossa: clean_options scarta
            # i vuoti, il widget tornerà a «Non configurato».
            merged = {**dict(self._entry.options),
                      **clean_options(user_input)}
            for key in (OPT_ALARM_ENTITY, OPT_GARAGE_COVER_ENTITY):
                if not (user_input.get(key) or "").strip():
                    merged.pop(key, None)
            return self.async_create_entry(title="", data=merged)
        return self.async_show_form(
            step_id="init",
            data_schema=_home_schema(dict(self._entry.options)))
