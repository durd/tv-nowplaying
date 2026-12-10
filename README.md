# TV Now Playing

What a Philips Android TV is playing, in Home Assistant: playing, paused or idle, the app, the title
and channel (where the app tells Android), the position, and which HDMI source is on screen.

This is a **workaround for one TV**, a Philips 65OLED706 (2021/22, Android TV 11). Its Home Assistant
integration can control the TV but never says whether anything is playing: the TV's own API has no
playback state. It may well work on other Philips Android TVs of that era, and parts of it on other
Android TVs, but nothing else has been tested. Issues and pull requests are welcome; no promises.

It has two parts:

- **An app on the TV** (`app/`), with no UI, that reads the TV's media sessions and HDMI input and posts
  any change to a Home Assistant webhook. While the screen is on it also takes commands from Home
  Assistant: switch HDMI ports, open apps, play/pause/stop/next/previous, volume steps and mute.
- **A Home Assistant integration** (`custom_components/tv_nowplaying/`) that receives those reports and
  makes one media player of them. Its sources are the TV's HDMI ports and the apps on its home screen.
  Commands go to the app while it listens; power, a volume level, and everything while the screen is
  off go on to the TV's own integration (Philips TV). Artwork comes from the app, where the playing app gives its media session a picture;
  else from the Android Debug Bridge integration's screenshot; and while Plex plays, from the Plex
  client's poster. The integration also installs and updates the app on the TV.

## What it reports

| On screen | State | Title | Artist / details |
|---|---|---|---|
| SmartTube (YouTube) | playing / paused | video title | channel |
| Netflix | playing / paused | — (Netflix doesn't say) | — |
| Plex | playing / paused | episode or movie title | the show, as the series title |
| Plex, with the Plex client entity set | playing / paused | episode or movie title | series, season, episode, poster |
| An HDMI source | `on` | input, e.g. `HDMI 1` | the device's HDMI-CEC name as the app name |
| Home screen, menus | idle | | |
| Standby | off | | |

A set-top box on HDMI never tells the TV its channel, so an HDMI source is only ever `on`. Other apps
work as far as they publish a media session; what they put in it varies, artwork included. Of the apps
tested, SVT Play, Plex (a few seconds after playback starts) and SmartTube give artwork; Netflix, Disney+
and Max don't, so for them it comes from the artwork entity, if one is set.

**SmartTube's artwork** needs its setting *Disable playback notifications* off (Settings → Player →
Developer options; off by default). On the 65OLED706 turning it off shows no notifications. With it on, SmartTube never marks its media session active, and the
app can still read the title and channel but not the artwork.

## Setup

### Before you start

1. **Turn on USB debugging on the TV.** Android TV settings → Device Preferences → About: select *Build*
   seven times to unlock Developer options. Then Device Preferences → Developer options → *USB
   debugging* on. On the 65OLED706 this also opens ADB over the network (port 5555).
2. **Set up the TV in Home Assistant** with these integrations (Settings → Devices & services):
   - **Philips TV**: the TV's own integration, for power, volume, inputs and play/pause.
   - **Android Debug Bridge**: for installing the app, and for screenshots as artwork. When it first
     connects, the TV asks *Allow USB debugging?*: tick *Always allow from this computer* and accept.
   - **Plex** (optional): for posters and episode details while Plex plays.
3. **Install [HACS](https://hacs.xyz/)** if you don't have it.

### A. Set up from Home Assistant (recommended)

1. In HACS, open the menu (⋮) → **Custom repositories**. Add `https://github.com/durd/tv-nowplaying`
   with type **Integration**.
2. Search HACS for **TV Now Playing**, **Download** it, and **restart Home Assistant**.
3. Settings → Devices & services → **Add integration** → **TV Now Playing**:
   - **Name**: what the TV is called, e.g. *Living Room TV*. The media player is named after it.
   - **Webhook id**: leave the random one.
   - **TV media player to control**: the Philips TV entity. The ADB entity works too, for power, volume
     and play/pause.
   - **Android Debug Bridge entity**: the TV's ADB entity. Needed for step 4. Before app 0.7.0, it is
     what switches the TV's HDMI ports (HDMI 1, HDMI 2, …); from 0.7.0 the app does that itself.
   - **Artwork from** (optional): the same ADB entity, for screenshots as artwork when the playing app
     gives none of its own.
   - **Plex client on this TV** (optional): the Plex entity for the Plex app on this TV.
   - **Volume in steps only**: turn on for a sound bar on HDMI ARC. Its volume follows up/down steps
     reliably, but a level set from a slider lands a step or two off and then jumps back.
4. **Turn the TV on**, open the new device's **App** update entity and press **Install**. It takes about
   15 seconds and finishes when the app's first report arrives.
5. **Pair the app with the TV for playback keys** (app 0.7.0 and later, optional but recommended): TV Now
   Playing → **Configure** → *Pair with the TV for playback keys* → **Submit**. The TV shows a PIN: type
   it into the next form. Play, pause and stop then reach every app the way the remote's keys do. Without
   pairing they go through Android's media sessions, which SVT Play and Plex ignore.

That's it: the media player shows what the TV is playing within a few seconds of any change.

### B. Set up the app from a computer

Instead of step 4 above, for example without the Android Debug Bridge integration:

1. Do steps 1–3 of A. Copy the **webhook id** (later: TV Now Playing → *Configure* shows it).
2. On a computer with Python 3 on the same network:
   ```sh
   git clone https://github.com/durd/tv-nowplaying.git
   cd tv-nowplaying
   ./install.sh <webhook id>
   ```
   It downloads the latest release, installs it over ADB, grants what the app needs and gives it the
   webhook id. The TV is found over mDNS; with more than one TV, or to use a host name, set `TV_HOST` (or
   `tv.host=` in `local.properties`).
3. The first time, the TV asks *Allow USB debugging?* for this computer: tick *Always allow* and accept.
4. Pair the app for playback keys as in step 5 of A.

`./install.sh <webhook id> --build` builds the app instead (needs JDK 17 and the Android SDK; by default
Homebrew's `openjdk@17` and `android-commandlinetools`, else set `JAVA_HOME` and `ANDROID_HOME`).

## Updating

1. Update **TV Now Playing** in HACS and restart Home Assistant.
2. The **App** update entity then offers the new app version: press **Install** with the TV's screen on.
   From app 0.8.0 the app updates itself: the TV asks *Install?*; confirm it with the remote. This needs
   no USB debugging. Without the app's self-update (before 0.8.0, or a screen that is off) it goes through
   the Android Debug Bridge entity, if one is set.

From 0.7.x to 0.8.0, update once from a computer (with USB debugging on), since 0.7.x can't update itself
and lacks the grant to: `./install.sh <webhook id>`. The same works for any version.

## Troubleshooting

- **The App problem sensor** (on the TV's device, under Diagnostic) turns on when the app reports a problem
  or, from app 0.7.0, when the TV is on and the app has sent nothing for 35 minutes (it reports at least
  every 15 minutes while the screen is on). Its attributes say what's wrong; the ones only ADB can fix also
  show under Settings → Repairs. **Download diagnostics** on the TV's device gives the app's last 30 log
  lines, without USB debugging.
- **"The TV must be on"**: installing through the Android Debug Bridge needs the TV on and its entity
  connected.
- **"The app can't update itself now"**: the TV's screen must be on, and the app must be 0.8.0 or later and
  allowed to install apps, which `./install.sh` grants once. **"The install was cancelled on the TV"**:
  press Install again and confirm on the TV.
- **"Installed but has not reported"**: check the app's log from the cloned repo,
  `./tv 'timeout 45 logcat -v time -s NowPlaying:I'` (the TV's log only keeps seconds, so this watches it
  live). `no webhook id yet` means the id didn't arrive: install again. If Home Assistant isn't
  found over mDNS, give its address (it must be the address the TV can reach directly, not a reverse
  proxy):
  ```sh
  ./tv 'am broadcast -n io.github.durd.nowplaying/.ConfigReceiver --es ha_url http://192.0.2.10:8123'
  ```
- **A build of your own and a release**: they are signed with different keys, so the TV won't update one
  with the other. Both install paths replace the app when that happens and set it up again.
- **Pause stops working in SVT Play or Plex**: the app has lost its pairing with the TV, e.g. after it was
  replaced as above, which clears it. Pair again (step 5 of setup A).
- **No artwork with Netflix**: Netflix blocks screenshots.
- **The App entity says "not reported"**: the app hasn't reported its version yet (or is an older build
  that didn't); press Install.

## How it works

- The app runs as a notification listener, which Android binds at boot and keeps bound. It doesn't read
  notifications.
- It reads every media session from `dumpsys media_session`. Android's own API for other apps' sessions
  (`getActiveSessions`) only lists sessions an app marks active, which SmartTube doesn't while its
  *Disable playback notifications* setting is on. That needs
  `android.permission.DUMP`, granted over ADB. The same dump access gives `dumpsys tv_input` (the input on
  screen) and `dumpsys window displays` (the app in front). HDMI-CEC itself is closed to apps (SELinux); a
  CEC device's name comes from Android's TV input framework instead.
- It checks every 5 s while the screen is on, and right after any audio player starts or stops, and sends
  only when the state, app or title changes or the position jumps. Screen off sends `off`.
- Artwork comes from the playing session's `MediaController`, which notification access opens: through
  `getActiveSessions`, or through the session token a media notification carries. The app matches it to
  the session it reports, downloads a linked picture itself, and sends a JPEG of at most 512 px. When the
  session has no picture, it takes the picture of the media notification that carries that session (Plex
  leaves some titles' pictures out of its session but not out of its notification).
- It finds Home Assistant over mDNS (`_home-assistant._tcp`) and posts to the address and port Home
  Assistant advertises, at `/api/webhook/<id>`. The webhook only accepts requests from the local network.
- For commands, the app keeps a GET request open to the same webhook while the screen is on. Home
  Assistant answers it the moment a command is queued, or after 25 s with none, and the app asks again:
  commands arrive at once, and nothing listens on the TV. The app runs only its fixed commands, with
  ports and apps checked against what is on the TV. HDMI ports open the way the TV's own source menu
  does; volume goes through Android, which passes it on to a sound bar on ARC.
- Playback goes as the remote's keys (Play, Pause, Stop, Next, Previous) through the TV's own API, the one
  the Philips TV integration uses (JointSpace), called on the TV itself at `127.0.0.1:1926`. Apps take
  these as they take the remote's keys, so Stop does whatever the app does with the remote's stop key.
  Unpaired, or if a key fails, playback goes to the playing app's media session (or as a media key),
  which only some apps obey (SmartTube does; SVT Play and Plex don't).
- Pairing with that API is Philips' own: the app asks to pair, the TV shows a PIN, Home Assistant passes
  the PIN to the app as a command, and the app signs it with Philips' shared key (a public constant,
  published in open-source clients). The credentials it gets back stay in the app.
- Android only lets a background app open a screen (a port, an app) if it may display over other apps.
  The app never draws anything; the grant (`appops set … SYSTEM_ALERT_WINDOW allow`) is given over ADB
  by both install paths.
- Its settings (the webhook id, optionally Home Assistant's URL) arrive over ADB as a broadcast to
  `ConfigReceiver`, which only accepts senders holding DUMP: ADB's shell, not other apps.
- Each release bundles the app with the integration, so they always match. From 0.8.0 the app updates
  itself: Home Assistant sends it the bundled app's SHA-256, the app downloads the app from its own webhook
  (`?file=apk`), checks the hash, that it is this app and that it is newer, and hands it to Android's
  package installer. Android 11 asks to confirm every install, and only installs an update signed with the
  same key as the installed app. The app shows the prompt from the background because it may display over
  other apps. Otherwise the integration installs it through the Android Debug Bridge integration's
  `adb_command` service.

## Security

- **ADB stays on.** Anyone on your network whose key the TV has accepted gets a shell on it, including
  Home Assistant (through the Android Debug Bridge integration) and, with setup B, `tools/adbkey/` on your
  computer: keep that private (it is gitignored and only readable by you).
- **Display over other apps** lets the app open HDMI ports and apps from the background; it opens only
  those, when Home Assistant asks.
- **DUMP** lets the app read Android's system diagnostics. It only ever sends the fields above and the
  artwork of what plays, and only to your Home Assistant.
- **The pairing with the TV's API** lets the app send remote-control keys. Its credentials stay in the
  app's private storage on the TV: they are never sent to Home Assistant or logged. The app reaches the
  API only at `127.0.0.1`, accepting the TV's self-signed certificate for that address alone. If the TV
  stops accepting the pairing, a repair asks you to pair again.
- **Install unknown apps** lets the app install apps. It only installs its own update, when Home
  Assistant asks, and the TV asks you to confirm each time. The app and its hash both come over Home
  Assistant's plain HTTP on the LAN, so the hash only guards against a damaged download; what stops a
  tampered app is Android refusing an update not signed with the installed app's key, and your confirming
  it on screen.
- **The webhook id** is the only thing that stands between the local network and setting what the TV
  reports, or taking the commands meant for it. Treat it like a password.

## Remove

In Home Assistant, delete the TV Now Playing integration and remove it in HACS. On the TV, uninstall the
app (with setup B: `./tv 'pm uninstall io.github.durd.nowplaying'`), which also removes its permissions.

## Also here: waking a DALI Sound Hub

[`hub-wake/`](hub-wake/) is a separate workaround for the same TV: a Raspberry Pi service that turns a
DALI Sound Hub on over HDMI-CEC when the TV turns on, because after standby the hub stops answering the
TV properly and the TV gives up on it. It has nothing to do with the app or the integration. See
[hub-wake/README.md](hub-wake/README.md).

## Licence

MIT, see [LICENSE](LICENSE).
