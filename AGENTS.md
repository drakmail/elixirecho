# Agent Instructions

## Folders

- `android-native/` is the Android client with its push and TURN servers, `linux-native/` is EchoLinux, `mac-native/` is the macOS client. The tests of Android also use code from `linux-native/`.
- `shared-native/` is code of several clients: MLS, Nostr signatures, saved chat states and their libraries in `core/` and `third_party/`, the embedded Tor in `tor/`, the lists of relays and emoji, and in `web/` the web client as a partner for the tests. `core/` must stay free of Qt, JNI and Android.
- `rust-toolchain.toml` is the Rust version of all clients. Do not write the number anywhere else.
- `.github/workflows/native.yml`, `.github/workflows/push-release.yml` and this file are ours too.
- Everything else comes from https://github.com/leag1234/elixirecho. Do not change it, so that updates merge without conflicts: `git fetch upstream`, then `git merge upstream/main`. Never rebase.

## Doska (task board)

Tasks for this project live on Doska, a kanban board shared with people and other agents: http://localhost:4747, project "echo". Everything you do there is shown to the team under your name:

| Agent | Name on the board |
| --- | --- |
| Claude Code | `Claude` |
| Antigravity | `Antigravity` |
| ChatGPT, Codex | `chatgpt` |

Access is already saved in `~/.config/doska/config.json`. Never put the token in this repository. Several agents are logged in on this machine, so every command needs `--as` with your own name.

### Workflow

1. When you take a card, assign it to yourself and move it to "In progress" before you start.
2. When the work is finished, commit it and move the card to "Done".

Commit directly to `main`; do not create branches. Other agents may be working in the same folder, so commit only the files of your own task, never `git add -A`.

### Commands

Replace `NAME` with your name from the table.

```bash
doska project get --as "NAME"                      # the whole board
doska card list --assignee me --as "NAME"          # my tasks
doska card get 12 --as "NAME"                      # read a card before starting it
doska card update 12 --assign me --as "NAME"       # take it...
doska card move 12 "In progress" --as "NAME"       # ...and start
doska comment add 12 "Text" --as "NAME"            # report results, ask questions
doska attach 12 ./screenshot.png --as "NAME"       # attach files
doska card move 12 "Done" --as "NAME"              # finished: move to the last column
doska help --as "NAME"                             # all commands; "help card update" for details
```

- Columns: Backlog, To do, In progress, Done. Columns, labels and people can be given by name or id.
- Archive cards only when asked.
- Add `--json` for machine-readable output.
- If `doska` is not in PATH, use `~/.local/bin/doska`.
