# Remote tuning server

PC-side half of the app's "Remote tuning" feature (see `docs/superpowers/specs/2026-12-15-remote-tuning-design.md`). Python 3, standard library only.

Start it (leave it running while testing):

    python tools/remote-tuning/tuning_server.py [--host 0.0.0.0] [--port 47900] [--dir <path>]

The default data dir is `../artemis-research/tuning` next to the repo (or `./tuning-data` if that parent is missing). It is created if needed. Only private, loopback, link-local and CGNAT (VPN) clients are accepted.

Files in the data dir:

- `config.json`: you edit this. The app applies it within about 3 s. The server sets `rev` to the SHA-1 of the file.
- `state.json`: the app's latest settings and profiles.
- `events.jsonl`: one line per ack (what applied, what was rejected).
- `stats.jsonl`: one line per stats sample (every 2 s).

`config.json` examples (key names are the app's preference keys; check `state.json` for the real ones):

Change a global setting (null resets it to the default):

    {"global": {"seekbar_bitrate_kbps": 30000}}

Override a setting in a profile (created if missing) and make it active:

    {"profiles": {"Away": {"list_fps": "60", "seekbar_bitrate_kbps": 8000}}, "activeProfile": "Away"}

Put the original settings back:

    {"restore": true}
