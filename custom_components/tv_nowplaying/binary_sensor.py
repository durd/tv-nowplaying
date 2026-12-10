"""Whether the app on the TV has a problem: one it reports itself, or silence while the TV is on."""

from __future__ import annotations

from typing import Any

from homeassistant.components.binary_sensor import BinarySensorDeviceClass, BinarySensorEntity
from homeassistant.const import EntityCategory
from homeassistant.core import HomeAssistant
from homeassistant.helpers.device_registry import DeviceInfo
from homeassistant.helpers.dispatcher import async_dispatcher_connect
from homeassistant.helpers.entity_platform import AddEntitiesCallback

from . import TvNowPlayingConfigEntry
from .const import CONF_CONTROL_ENTITY, DOMAIN, problems_signal


async def async_setup_entry(
    hass: HomeAssistant, entry: TvNowPlayingConfigEntry, async_add_entities: AddEntitiesCallback
) -> None:
    async_add_entities([AppProblem(entry)])


class AppProblem(BinarySensorEntity):
    """On while the app reports a problem or has gone quiet; the app's own words as attributes."""

    _attr_has_entity_name = True
    _attr_translation_key = "problem"
    _attr_device_class = BinarySensorDeviceClass.PROBLEM
    _attr_entity_category = EntityCategory.DIAGNOSTIC
    _attr_should_poll = False

    def __init__(self, entry: TvNowPlayingConfigEntry) -> None:
        self._entry = entry
        self._attr_unique_id = f"{entry.entry_id}_problem"
        self._attr_device_info = DeviceInfo(identifiers={(DOMAIN, entry.entry_id)})

    async def async_added_to_hass(self) -> None:
        await super().async_added_to_hass()
        self.async_on_remove(
            async_dispatcher_connect(self.hass, problems_signal(self._entry.entry_id), self.async_write_ha_state)
        )

    def _not_reporting(self) -> bool:
        return self._entry.runtime_data.not_reporting(self.hass, self._entry.options.get(CONF_CONTROL_ENTITY))

    @property
    def is_on(self) -> bool:
        return bool(self._entry.runtime_data.problems) or self._not_reporting()

    @property
    def extra_state_attributes(self) -> dict[str, Any]:
        data = self._entry.runtime_data
        problems = dict(data.problems)
        if self._not_reporting():
            problems["not_reporting"] = "the TV is on, but the app has sent nothing for over 35 minutes"
        return {
            "problems": problems,
            "last_report": data.last_report.isoformat() if data.last_report else None,
        }
