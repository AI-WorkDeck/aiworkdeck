# Clean build: outbound network audit (dev-board#1941, A3)

What a clean-edition desktop (`awdBuildProfile: clean`) sends over the network when nobody signs in, and how to re-run the check.

## Method

- Source build at the A3 SHA (`ce70322dc` + the model-manager fix in this PR), started hidden with the clean profile (`AWD_BUILD_PROFILE=clean`, or the `awdBuildProfile` stamp in `desktop/package.json`).
- Each run used its own home (`HOME`, `AWD_HOME`, `-Duser.home`, Electron `--user-data-dir`), so it never touched a real `~/.aiworkdeck`.
- All traffic was forced through a log-only forward proxy (Electron `--proxy-server`, Java `https.proxyHost`, `HTTPS_PROXY` for child processes). The proxy records every CONNECT host.
- A once-a-second `lsof` sampler over the whole app process tree logs any non-loopback peer, which catches traffic that bypasses the proxy.
- Attribution was done three ways:
  - Chromium `--log-net-log`
  - `-Djdk.httpclient.HttpClient.log=requests` for the JDK client
  - a JFR recording of `jdk.SocketWrite` with stack traces, to name the Java caller of every proxy connection
- Update checks are off in this rig (`AWD_HOME` disables the updater: `update.log` says `disabled`), so the update feed is not covered here. See the clean manifest item in A3 (d).

## Results (2026-12-10, macOS, signed out)

| Phase | What happened | Outbound |
|---|---|---|
| A | First launch, no site chosen, 5 min idle | none |
| B | Tried to install the excluded parts: `kokoro-runtime` pack, `litigation-visual` pack, the DPIA market entry, `model.download(kokoro-models)` | all refused, none |
| C | Site set to cn, 5 min idle | none (syncs run at startup or daily, not on site select) |
| C2 | Relaunch with site = cn | 5–6 TLS connections, all to `www.aiworkdeck.com:443`, within ~12 s of startup |

The sampler never saw a non-loopback peer in any run, so nothing went around the proxy.

### Where the C2 connections come from

Every one comes from the Java backend. JFR shows no connection from Chromium or the Electron main process, and Chromium's netlog has no request to an external host.

| Request | Caller | Trigger | Carries |
|---|---|---|---|
| `GET /api/registry/packs/revoked` | `PluginRevocationService.sync()` | backend startup | nothing (anonymous GET) |
| `POST /api/telemetry/rollup` | telemetry upload | backend startup; in the clean build only when the user turns telemetry on (**off by default** since #2237) | the anonymous daily rollup described in PRIVACY Part 2 / 六 |
| `GET` plugin registry (+ revoked list again) | `PluginController.listMarket` → `PluginMarketService` | UI load asks for the market list | nothing (anonymous GET, no bearer for the list) |
| `GET` skill registry | `SkillController.listMarket` → `SkillMarketService` | UI load asks for the skill market | nothing (anonymous GET) |

## Open points

1. Resolved: telemetry is off by default in the clean build (lead decision 2026-12-10, #2237). The rollup is sent only if the user turns it on.
2. `legal/PRIVACY.md` declares the telemetry channel. It does not mention the anonymous marketplace catalog fetches or the revoked-packs list. Those requests carry no user data, but the "no undeclared outbound request" rule asks for them to be listed.
3. Windows spellcheck (lane Q, db#2225): the native Windows checker covers languages Windows has installed (no request). For any other spellcheck language Chromium downloaded a Hunspell `.bdic` from Google's CDN (`redirector.gvt1.com`), proven with a de-DE control on clean build 48517782996. Fixed: the clean build points every session's dictionary download at a dead loopback URL (`build-profile.js` `guardSpellcheckDictionaryDownloads`), so the download fails locally and native spellcheck keeps working. Re-check with Q's `q/win-spell` harness on a clean build that includes the fix.

## Re-running

Scripts are under `_scratch/b-clean-net/` on the audit Mac:
- `env.sh`: isolated homes and proxy settings
- `proxy.mjs`: log-only proxy
- `sampler.sh`: lsof sampler
- `launch3.sh` / `launch5.sh`: relaunch with netlog / JFR

To attribute the Java callers:

```
-XX:StartFlightRecording=filename=sock.jfr,settings=sock.jfc   # jfc: jdk.SocketWrite, stackTrace=true, threshold=0 ms
jcmd <pid> JFR.dump filename=sock.jfr
jfr print --events jdk.SocketWrite --stack-depth 40 sock.jfr   # keep the events with port = <proxy port>
```
