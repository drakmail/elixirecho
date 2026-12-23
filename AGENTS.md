# Agent Instructions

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
