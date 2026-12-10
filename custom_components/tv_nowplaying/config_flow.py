"""Config flow for TV Now Playing."""

from __future__ import annotations

import re
from typing import Any

import voluptuous as vol

from homeassistant.components import webhook
from homeassistant.components.media_player import DOMAIN as MEDIA_PLAYER_DOMAIN
from homeassistant.config_entries import ConfigEntry, ConfigFlow, ConfigFlowResult, OptionsFlowWithReload
from homeassistant.const import CONF_NAME, CONF_PIN, CONF_WEBHOOK_ID
from homeassistant.core import HomeAssistant, callback
from homeassistant.helpers import entity_registry as er
from homeassistant.helpers.selector import BooleanSelector, EntitySelector, EntitySelectorConfig

from .const import (
    CONF_ADB_ENTITY,
    CONF_ARTWORK_ENTITY,
    CONF_CONTROL_ENTITY,
    CONF_PLEX_ENTITY,
    CONF_VOLUME_STEPS_ONLY,
    DOMAIN,
)

PIN = re.compile(r"\d{4,8}")
MEDIA_PLAYER = EntitySelector(EntitySelectorConfig(domain=MEDIA_PLAYER_DOMAIN))


def _first(hass: HomeAssistant, platform: str) -> str | None:
    """The first media player of an integration, as a suggestion (Philips TV, ADB, Plex)."""
    for entry in er.async_get(hass).entities.values():
        if entry.domain == MEDIA_PLAYER_DOMAIN and entry.platform == platform and not entry.disabled:
            return entry.entity_id
    return None


def _entities_schema(hass: HomeAssistant, current: dict[str, Any]) -> dict:
    """Entity fields, suggested from the current settings or else from what is installed."""

    def suggest(key: str, platform: str) -> dict:
        value = current.get(key) if current else _first(hass, platform)
        return {"suggested_value": value} if value else {}

    return {
        vol.Required(CONF_CONTROL_ENTITY, description=suggest(CONF_CONTROL_ENTITY, "philips_js")): MEDIA_PLAYER,
        vol.Optional(CONF_ADB_ENTITY, description=suggest(CONF_ADB_ENTITY, "androidtv")): MEDIA_PLAYER,
        vol.Optional(CONF_ARTWORK_ENTITY, description=suggest(CONF_ARTWORK_ENTITY, "androidtv")): MEDIA_PLAYER,
        vol.Optional(CONF_PLEX_ENTITY, description=suggest(CONF_PLEX_ENTITY, "plex")): MEDIA_PLAYER,
        vol.Optional(CONF_VOLUME_STEPS_ONLY, default=current.get(CONF_VOLUME_STEPS_ONLY, False)): BooleanSelector(),
    }


class TvNowPlayingConfigFlow(ConfigFlow, domain=DOMAIN):
    """Add a TV: its name, the webhook id the app on it posts to, and the entities it works with."""

    VERSION = 1

    async def async_step_user(self, user_input: dict[str, Any] | None = None) -> ConfigFlowResult:
        if user_input is not None:
            await self.async_set_unique_id(user_input[CONF_WEBHOOK_ID])
            self._abort_if_unique_id_configured()
            return self.async_create_entry(
                title=user_input[CONF_NAME],
                data={CONF_WEBHOOK_ID: user_input[CONF_WEBHOOK_ID]},
                options={k: v for k, v in user_input.items() if k not in (CONF_NAME, CONF_WEBHOOK_ID)},
            )
        schema = vol.Schema(
            {
                vol.Required(CONF_NAME, default="TV"): str,
                # Prefilled with a new random id. The app gets it when installed from here; for an app
                # installed from a computer, use the same id there.
                vol.Required(CONF_WEBHOOK_ID, default=webhook.async_generate_id()): str,
                **_entities_schema(self.hass, {}),
            }
        )
        return self.async_show_form(step_id="user", data_schema=schema)

    @staticmethod
    @callback
    def async_get_options_flow(config_entry: ConfigEntry) -> TvNowPlayingOptionsFlow:
        return TvNowPlayingOptionsFlow()


class TvNowPlayingOptionsFlow(OptionsFlowWithReload):
    """Change the entities, or pair the app with the TV's own API for playback keys."""

    async def async_step_init(self, user_input: dict[str, Any] | None = None) -> ConfigFlowResult:
        return self.async_show_menu(step_id="init", menu_options=["entities", "pair"])

    async def async_step_entities(self, user_input: dict[str, Any] | None = None) -> ConfigFlowResult:
        """The webhook id is shown for reference: it is what the app is set up with."""
        if user_input is not None:
            return self.async_create_entry(data=user_input)
        return self.async_show_form(
            step_id="entities",
            data_schema=vol.Schema(_entities_schema(self.hass, dict(self.config_entry.options))),
            description_placeholders={"webhook_id": self.config_entry.data[CONF_WEBHOOK_ID]},
        )

    async def async_step_pair(self, user_input: dict[str, Any] | None = None) -> ConfigFlowResult:
        """The app asks the TV to pair, and the TV shows a PIN."""
        errors: dict[str, str] = {}
        placeholders = {"error": ""}
        if user_input is not None:
            data = self.config_entry.runtime_data
            if not data.takes("pair"):
                errors["base"] = "not_listening"
            elif (remote := await data.pair({"type": "pair", "action": "start"})) is None:
                errors["base"] = "no_answer"
            elif remote.get("state") != "pin":
                errors["base"] = "pair_failed"
                placeholders["error"] = str(remote.get("error") or "")
            else:
                return await self.async_step_pin()
        return self.async_show_form(
            step_id="pair", data_schema=vol.Schema({}), errors=errors, description_placeholders=placeholders
        )

    async def async_step_pin(self, user_input: dict[str, Any] | None = None) -> ConfigFlowResult:
        """The PIN the TV shows, passed to the app; it keeps the credentials, Home Assistant never sees them."""
        errors: dict[str, str] = {}
        placeholders = {"error": ""}
        if user_input is not None:
            pin = str(user_input[CONF_PIN]).strip()
            data = self.config_entry.runtime_data
            if not PIN.fullmatch(pin):
                errors[CONF_PIN] = "invalid_pin"
            elif (remote := await data.pair({"type": "pair", "action": "grant", "pin": pin})) is None:
                errors["base"] = "no_answer"
            elif remote.get("state") == "paired":
                # Nothing in the options changes, so no reload: the app's open request isn't cut.
                return self.async_abort(reason="paired")
            else:
                # A refused PIN ends the TV's pairing: it starts again from the first step.
                return self.async_show_form(
                    step_id="pair",
                    data_schema=vol.Schema({}),
                    errors={"base": "pair_failed"},
                    description_placeholders={"error": str(remote.get("error") or "")},
                )
        return self.async_show_form(
            step_id="pin",
            data_schema=vol.Schema({vol.Required(CONF_PIN): str}),
            errors=errors,
            description_placeholders=placeholders,
        )
