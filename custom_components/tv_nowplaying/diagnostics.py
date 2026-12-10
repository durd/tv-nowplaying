"""Diagnostics for a TV: what the app last sent, its problems and its last log lines, in place of logcat."""

from __future__ import annotations

from typing import Any

from homeassistant.components.diagnostics import async_redact_data
from homeassistant.const import CONF_WEBHOOK_ID
from homeassistant.core import HomeAssistant

from . import TvNowPlayingConfigEntry

# Anyone with it can set what the TV reports.
TO_REDACT = {CONF_WEBHOOK_ID}


async def async_get_config_entry_diagnostics(hass: HomeAssistant, entry: TvNowPlayingConfigEntry) -> dict[str, Any]:
    data = entry.runtime_data
    return {
        "entry": async_redact_data({"data": dict(entry.data), "options": dict(entry.options)}, TO_REDACT),
        "last_report": data.last_report.isoformat() if data.last_report else None,
        "report": data.report,
        "problems": data.problems,
        "log": data.log,
    }
