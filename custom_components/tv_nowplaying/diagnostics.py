"""Diagnostics for a TV: what the app last sent, its problems and its last log lines, in place of logcat."""

from __future__ import annotations

import json
from typing import Any

from homeassistant.components.diagnostics import REDACTED, async_redact_data
from homeassistant.const import CONF_WEBHOOK_ID
from homeassistant.core import HomeAssistant

from . import TvNowPlayingConfigEntry

# Anyone with it can set what the TV reports.
TO_REDACT = {CONF_WEBHOOK_ID}


async def async_get_config_entry_diagnostics(hass: HomeAssistant, entry: TvNowPlayingConfigEntry) -> dict[str, Any]:
    data = entry.runtime_data
    webhook_id = entry.data[CONF_WEBHOOK_ID]

    def scrub(value: Any) -> Any:
        # Diagnostics get attached to public issues: the id must not ride along in an error's text.
        return json.loads(json.dumps(value).replace(webhook_id, REDACTED)) if webhook_id else value

    return {
        "entry": async_redact_data({"data": dict(entry.data), "options": dict(entry.options)}, TO_REDACT),
        "last_report": data.last_report.isoformat() if data.last_report else None,
        "report": scrub(data.report),
        "problems": scrub(data.problems),
        "log": scrub(data.log),
    }
