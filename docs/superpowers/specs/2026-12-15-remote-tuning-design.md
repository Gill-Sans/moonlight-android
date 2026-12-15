# Remote tuning: design

Date: 2026-12-15. Status: approved to build (the user said "go ahead, start").

## Why

Gill streams from the home PC (Sunshine, 192.168.0.199) to a Galaxy Tab running Artemis Gill, often away from home over WireGuard. During a test session, Claude (running on the home PC) should be able to change the app's settings (global settings and per-profile settings) and see how the stream behaves, without Gill touching any settings screen. It must work at home (LAN) and away (VPN).

## Goals
- From the PC, change any global setting or any profile's options on the tablet, create a profile, or pick the active profile.
- A change applies by itself: the app restarts the stream with the new settings (a couple of seconds of black, no taps).
- The app sends its live stream numbers to the PC every 2 s, plus a full snapshot of its current settings, plus an acknowledgement of each change (what applied, what was rejected and why).
- A safety net: the app snapshots the user's settings before the first remote change, and one command restores them.

## Non-goals
- No UI on the PC (Claude edits a JSON file and reads JSON files).
- No changes while not streaming. The client runs only inside a stream.
- No live changes without a restart.

## Anti-goals (a failure even if it works)
- Anything listening for connections on the tablet.
- Polling or network traffic when the feature is off (default off).
- A remote change that crashes the app or leaves it unusable with no way back.
- Any effect on stream quality from the client (it must never block the UI or video threads).

## Approaches considered
1. **App polls a small HTTP service on the PC (chosen).** The tablet already reaches the PC at the stream host address over the LAN or VPN. Python is already allowed through the Windows firewall. Works at home and away with no tablet setup.
2. Home Assistant as a mailbox: needs a long-lived token in the app, and its text helpers are too small for a settings file. Rejected.
3. A cloud relay (GitHub gist and similar): adds an outside service and a token, for no gain, since streaming needs the VPN anyway. Rejected.
4. The PC pushes to a server in the app: opens a port on the tablet, and PC-to-tablet reachability over WireGuard is unknown. Rejected.

## Protocol
HTTP/1.1 and JSON (UTF-8), port **47900** on the stream host, path prefix `/tuning`. All app requests use 2 s connect and read timeouts. Network errors are logged and ignored.

- `GET /tuning/config` → 200 with:
  ```json
  {"rev": "<opaque string, empty = nothing to do>",
   "restore": false,
   "global":   {"<pref key>": <value or null>},
   "profiles": {"<profile name>": {"<pref key>": <value or null>}},
   "activeProfile": "<profile name>" }
  ```
  Every field except `rev` is optional. A null value removes the key (global: back to its default; profile: stop overriding). `activeProfile` set to `""` means no active profile; leaving it out means don't change it. A profile name that doesn't exist is created. The server computes `rev` from the content of `config.json`, so Claude only edits that file.
- `POST /tuning/state` with the app's current settings: `{"device", "appVersion", "lastAppliedRev", "global": {all default prefs}, "profiles": [{"name", "uuid", "active", "options"}], "activeProfile", "awayProfileId", "effectiveProfile"}`. Sent when the client starts and after each apply. The server keeps the latest copy as `state.json`.
- `POST /tuning/ack` with `{"rev", "ok", "applied": [keys], "rejected": {"key": "reason"}, "restoredBackup": bool, "error": "..."}`. The server appends it to `events.jsonl` with a server timestamp.
- `POST /tuning/stats` with one sample: `{"t" (epoch ms), "rev", "width", "height", "decoder", "rxFps", "renderFps", "netDropPct", "decodeMs", "rttMs", "rttVarMs", "bandwidthKBps", "framesTotal", "framesLost"}` (fields may be missing when unknown). The server appends it to `stats.jsonl`.

## App side

Package `com.limelight.tuning`.

### Setting
- `checkbox_remote_tuning` (boolean, default false) in the Advanced settings. Title "Remote tuning". Summary: "While streaming, take setting changes from the host PC and send it stream stats (port 47900). Off when not testing."
- `PreferenceConfiguration.remoteTuning` reads it.

### TuningApplier (pure logic, unit tested)
- `ApplyResult apply(Context, JSONObject config)` runs on the main thread.
- Backup: before the first change ever (no backup file yet), write `files/remote_tuning_backup.json` with every default pref (value and type) and a copy of the profiles data. It is never overwritten.
- `restore: true` puts back the default prefs and profiles from the backup (all keys cleared, then restored with their types) and keeps the backup file.
- Global values: the type comes from the currently stored value of that key when there is one. A number becomes a String if the stored value is a String, and a numeric string becomes an int if the stored value is an int. "true" and "false" become a boolean. A JSON array of strings becomes a StringSet. With no stored value, the JSON type decides: boolean, string, an integral number (int), or another number (float). A value that can't be converted is rejected with a reason and the rest still apply.
- Profile options use the same rule, with the type taken from the global pref of the same key (as stored, or from the JSON type). This matters because `OverlaySharedPreferences` casts (String) for getString, Number for getInt and (Boolean) for getBoolean.
- Writes go through `commit()` (synchronous), and profiles through `ProfilesManager` with `save()`.
- `ApplyResult` gives `ok`, `applied` keys (profile keys as `profile/<name>/<key>`), `rejected` with reasons, and whether anything changed.

### RemoteTuningClient
```java
public class RemoteTuningClient {
    public static final int PORT = 47900;
    public interface Listener { void onTuningApplied(String rev); }    // main thread
    public interface StatsSource { org.json.JSONObject getStats(); }  // may return null; any thread
    public RemoteTuningClient(Context context, String host, Listener listener, StatsSource stats);
    public void start();   // idempotent
    public void stop();    // idempotent; no callbacks after it returns
}
```
- One background `ScheduledExecutorService`. On start it posts state. Every 3 s it fetches the config. Every 2 s it posts stats, when the source gives some.
- The last applied rev is stored in a separate SharedPreferences file (`remote_tuning`), so the restarted stream doesn't apply the same rev again. The rev of the very first fetch after the feature is switched on is applied only if it is non-empty and different from the stored one.
- On a new rev it hands the config to the main thread (`Handler(Looper.getMainLooper())`), applies it with TuningApplier, stores the rev, and posts the ack and then the state. If anything changed, it calls `listener.onTuningApplied(rev)`. A config with nothing in it (or only rejects) is acked without a restart.
- Host strings that are IPv6 literals are bracketed in the URL. OkHttp (already a dependency) or HttpURLConnection can be used.
- It never throws into the caller, and never runs network work on the main thread.

### Stats
In `MediaCodecDecoderRenderer`, the once-per-second stats block is gated on `prefs.enablePerfOverlay || prefs.enablePerfLogging`. Add `public void setStatsWanted(boolean)` (a volatile flag) and widen the gate with it. The block builds a `JSONObject` with the stats fields above and stores it in a volatile field that `getTuningStats()` returns. The overlay text callback still fires only when the overlay or logging is on.

### Game integration
- When the connection starts (not when it is up), if `prefConfig.remoteTuning` is on, call `decoderRenderer.setStatsWanted(true)` and create and start a `RemoteTuningClient(this, host, ...)` with `decoderRenderer::getTuningStats`, so a change that keeps the stream from starting can be undone remotely. Stop it when the stream stops or the activity is destroyed. A failed stage and a dropped stream are sent as events (`{"t", "event", "code", "rev"}` on `/tuning/stats`).
- `onTuningApplied`: show a short toast ("Remote tuning: new settings, restarting stream"), stop the connection, and call `recreate()` 8 s later. (Found in live tests: Sunshine resets the display 3 to 4 s after a disconnect, which takes up to 2.5 s. Restarts at 0.3 s and 3 s stalled, while every later reconnect worked. Each connection step is sent as an event too, so a stall shows where it stopped. Also, nothing set `connecting`, so leaving a stream that was still starting never stopped it, and its lock hung every later stream at "Starting Desktop". `connecting` is now set at start, and `NvConnection.stop()` only gives back a lock its start took.) Game is `singleTask`, so starting a copy of its intent would only reach `onNewIntent`. `recreate()` runs the normal stop (onStop stops the connection) and a fresh `onCreate`, which re-reads the settings and re-applies the Away profile from the intent. moonlight-common-c already keeps a new connection from starting while the old one is stopping.

## PC side

`tools/remote-tuning/tuning_server.py`, Python 3 standard library only.
- `ThreadingHTTPServer` on 0.0.0.0:47900. Data directory `--dir` (default `artemis-research/tuning` next to the repo, created when missing).
- It serves the endpoints above. `rev` is the SHA-1 of `config.json`'s bytes, or `""` when the file is missing or empty. Invalid JSON in `config.json` gives a 500 and a log line, and the app keeps its settings.
- It refuses clients that aren't private, loopback or CGNAT (403), and bodies over 1 MB (413).
- It prints a one-line summary per stats sample and per ack.
- It has tests with `unittest` (a real server on an ephemeral port).

## How Claude uses it
1. Start `python tools/remote-tuning/tuning_server.py` in the background.
2. Gill turns on Remote tuning once and starts a stream. `state.json` shows the current settings and profiles.
3. Claude edits `config.json`. Within about 3 s the app applies it and restarts the stream. `events.jsonl` confirms it, and `stats.jsonl` shows the effect.
4. A `config.json` of `{"restore": true}` puts the original settings back.

## Left to the builder
Exact UI wording beyond the above, the logging tags, and how the restart waits for teardown (verify with the existing connection stop path).
