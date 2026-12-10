"""TV Now Playing: what an Android TV is playing, pushed by the tv-nowplaying app on the TV."""

from __future__ import annotations

import asyncio
from dataclasses import dataclass, field
from datetime import datetime, timedelta
import logging
import secrets
from typing import Any

from aiohttp import web

from homeassistant.components import webhook
from homeassistant.config_entries import ConfigEntry
from homeassistant.const import CONF_WEBHOOK_ID, STATE_OFF, STATE_UNAVAILABLE, STATE_UNKNOWN, Platform
from homeassistant.core import HomeAssistant, callback
from homeassistant.helpers import issue_registry as ir
from homeassistant.helpers.dispatcher import async_dispatcher_send
from homeassistant.helpers.event import async_track_time_interval
from homeassistant.util import dt as dt_util

from .const import APK, CONF_CONTROL_ENTITY, DOMAIN, problems_signal, signal

_LOGGER = logging.getLogger(__name__)
PLATFORMS = [Platform.BINARY_SENSOR, Platform.MEDIA_PLAYER, Platform.UPDATE]

# The app sends its report again every 15 minutes while the TV is on (app 0.7.0 and later): silence for
# twice that, and a bit, means it has stopped.
NOT_REPORTING_AFTER = timedelta(minutes=35)
# Problems the app reports that only ADB can fix: raised as repairs too.
REPAIRS = {"dump", "overlay", "remote"}
# How long the app's request for commands is held open when there are none; it asks again at once.
POLL_TIMEOUT = 25
# The gap between one request for commands and the next, while the app still counts as listening.
LISTENING_GAP = timedelta(seconds=5)
# A command not picked up by then (the screen went off meanwhile) is dropped, not run later.
COMMAND_EXPIRES = timedelta(seconds=10)
# How long a step of pairing with the TV's own API waits for the app's answer.
PAIR_TIMEOUT = 20
# How long an update by the app itself may take: the TV asks "Install?", answered with the remote.
UPDATE_TIMEOUT = 300

type TvNowPlayingConfigEntry = ConfigEntry[TvData]


@dataclass
class TvData:
    """What the app last told Home Assistant beyond what plays: its problems and its last log lines."""

    last_report: datetime | None = None
    report: dict[str, Any] = field(default_factory=dict)
    problems: dict[str, str] = field(default_factory=dict)
    log: list[str] = field(default_factory=list)
    # Commands for the app (0.7.0 and later), picked up by its waiting request.
    pending: list[tuple[datetime, dict[str, Any]]] = field(default_factory=list)
    waiting: int = 0
    last_wait: datetime | None = None
    new_command: asyncio.Event = field(default_factory=asyncio.Event)
    reported: asyncio.Event = field(default_factory=asyncio.Event)

    def takes(self, kind: str) -> bool:
        """Whether the app does this kind of command and is waiting for one now."""
        # After "off" the app's last request may still be open, but a command must go to the control entity.
        if kind not in (self.report.get("commands") or []) or self.report.get("state") == "off":
            return False
        return self.waiting > 0 or (self.last_wait is not None and dt_util.utcnow() - self.last_wait < LISTENING_GAP)

    def send(self, command: dict[str, Any]) -> None:
        self.pending.append((dt_util.utcnow(), command))
        self.new_command.set()

    async def pair(self, command: dict[str, Any]) -> dict[str, Any] | None:
        """Sends a pairing command and returns the app's `remote` once a report says it handled it."""
        command = command | {"id": secrets.randbelow(2**31)}
        self.send(command)
        try:
            async with asyncio.timeout(PAIR_TIMEOUT):
                while (remote := self.report.get("remote") or {}).get("done") != command["id"]:
                    self.reported.clear()
                    await self.reported.wait()
        except TimeoutError:
            return None
        return remote

    async def update(self, sha256: str, version: str) -> str | None:
        """Has the app update itself; None once it reports `version`, else why it failed."""
        command = {"type": "update", "sha256": sha256, "id": secrets.randbelow(2**31)}
        self.send(command)
        try:
            async with asyncio.timeout(UPDATE_TIMEOUT):
                while True:
                    if self.report.get("version") == version:
                        return None
                    answer = self.report.get("update") or {}
                    if answer.get("done") == command["id"] and answer.get("error"):
                        return str(answer["error"])
                    self.reported.clear()
                    await self.reported.wait()
        except TimeoutError:
            return f"no new version reported within {UPDATE_TIMEOUT} s: was the install confirmed on the TV?"

    async def wait_for_commands(self) -> list[dict[str, Any]]:
        """The app's request for commands: answered as soon as there are some, else empty after a while."""
        self.waiting += 1
        try:
            if not self.pending:
                self.new_command.clear()
                try:
                    async with asyncio.timeout(POLL_TIMEOUT):
                        await self.new_command.wait()
                except TimeoutError:
                    pass
            fresh = dt_util.utcnow() - COMMAND_EXPIRES
            commands = [command for at, command in self.pending if at >= fresh]
            self.pending = []
            return commands
        finally:
            self.waiting -= 1
            self.last_wait = dt_util.utcnow()

    def not_reporting(self, hass: HomeAssistant, control_entity: str | None) -> bool:
        """Whether the TV is on but the app has sent nothing, not even its heartbeat, for a while.

        Only an app known to send a heartbeat can be missed: one that has reported since Home Assistant
        started, with `problems` (0.7.0 and later). Older apps can stay quiet for hours.
        """
        if self.last_report is None or "problems" not in self.report:
            return False
        now = dt_util.utcnow()
        control = hass.states.get(control_entity) if control_entity else None
        control_on = control is not None and control.state not in (STATE_OFF, STATE_UNAVAILABLE, STATE_UNKNOWN)
        if self.report.get("state") == "off":
            # Screen off: the app stops checking, so silence is expected, unless the TV has come on since
            # (by the control entity, which a lag can't turn into a false alarm: it must change after "off").
            return (
                control_on
                and control.last_changed > self.last_report
                and now - control.last_changed >= NOT_REPORTING_AFTER
            )
        if now - self.last_report < NOT_REPORTING_AFTER:
            return False
        # No control entity to ask: go by the app's own last word, which isn't "off".
        return control_on if control is not None else True


async def async_setup_entry(hass: HomeAssistant, entry: TvNowPlayingConfigEntry) -> bool:
    """Receive the TV's reports on the entry's webhook and set up its entities."""
    entry.runtime_data = data = TvData()

    @callback
    def update_problems(*_: Any) -> None:
        _issue(hass, entry, "not_reporting", data.not_reporting(hass, entry.options.get(CONF_CONTROL_ENTITY)))
        for code in REPAIRS:
            _issue(hass, entry, code, code in data.problems)
        async_dispatcher_send(hass, problems_signal(entry.entry_id))

    async def handle(hass: HomeAssistant, webhook_id: str, request: web.Request) -> web.Response | None:
        if request.method == "GET":
            if request.query.get("file") == "apk":
                # The app bundled here, for the app to update itself (behind the same webhook id).
                if not APK.exists():
                    return web.Response(status=404)
                body = await hass.async_add_executor_job(APK.read_bytes)
                return web.Response(body=body, content_type="application/vnd.android.package-archive")
            return web.json_response({"commands": await data.wait_for_commands()})
        try:
            report = await request.json()
        except ValueError:
            return web.Response(status=400)
        if not isinstance(report, dict) or "state" not in report:
            return web.Response(status=400)
        # The artwork is large and the log holds titles: neither goes into Home Assistant's own log.
        data.report = {k: v for k, v in report.items() if k not in ("artwork", "log")}
        _LOGGER.debug("Report: %s", data.report)
        data.last_report = dt_util.utcnow()
        data.problems = _problems(report.get("problems"))
        if isinstance(log := report.get("log"), list):
            data.log = [str(line) for line in log]
        data.reported.set()
        async_dispatcher_send(hass, signal(entry.entry_id), report)
        update_problems()
        return None

    # The TV posts from the LAN; local_only keeps the webhook unreachable through Nabu Casa or a proxy.
    webhook.async_register(
        hass, DOMAIN, entry.title, entry.data[CONF_WEBHOOK_ID], handle, local_only=True, allowed_methods=["GET", "POST"]
    )
    entry.async_on_unload(async_track_time_interval(hass, update_problems, timedelta(minutes=1)))
    await hass.config_entries.async_forward_entry_setups(entry, PLATFORMS)
    return True


async def async_unload_entry(hass: HomeAssistant, entry: TvNowPlayingConfigEntry) -> bool:
    """Stop listening and remove the entities."""
    webhook.async_unregister(hass, entry.data[CONF_WEBHOOK_ID])
    return await hass.config_entries.async_unload_platforms(entry, PLATFORMS)


async def async_remove_entry(hass: HomeAssistant, entry: TvNowPlayingConfigEntry) -> None:
    """Take this TV's repairs with it."""
    for code in REPAIRS | {"not_reporting"}:
        ir.async_delete_issue(hass, DOMAIN, f"{entry.entry_id}_{code}")


def _problems(problems: Any) -> dict[str, str]:
    """The app's problems as code -> message; none from apps before 0.7.0."""
    if not isinstance(problems, list):
        return {}
    return {str(p["code"]): str(p.get("message") or "") for p in problems if isinstance(p, dict) and p.get("code")}


@callback
def _issue(hass: HomeAssistant, entry: ConfigEntry, code: str, active: bool) -> None:
    """Raises or clears one of the TV's repairs."""
    issue_id = f"{entry.entry_id}_{code}"
    if not active:
        ir.async_delete_issue(hass, DOMAIN, issue_id)
        return
    ir.async_create_issue(
        hass,
        DOMAIN,
        issue_id,
        is_fixable=False,
        severity=ir.IssueSeverity.ERROR,
        translation_key=code,
        translation_placeholders={"name": entry.title},
    )
