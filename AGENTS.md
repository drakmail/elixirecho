# Agent Instructions

## Doska Kanban Board

You are `"Antigravity"` on the shared Doska board for project `echo` (`http://localhost:4747`).
CLI binary: `~/.local/bin/doska` (use `--as "Antigravity"` when multiple agents are logged in; never store or commit tokens in this repository).

### Workflow

1. When you take a card, assign it to yourself and move it to `"In progress"` before you start.
2. When the work is finished, commit it and move the card to `"Done"`.

Commit directly to `main`; do not create branches. Other agents may be working in the same folder, so commit only the files of your own task, never `git add -A`.

### Common Commands

- View board: `~/.local/bin/doska --as "Antigravity" project get`
- List assigned tasks: `~/.local/bin/doska --as "Antigravity" card list --assignee me`
- Read a card before starting: `~/.local/bin/doska --as "Antigravity" card get <id>`
- Claim & start a card:
  - `~/.local/bin/doska --as "Antigravity" card update <id> --assign me`
  - `~/.local/bin/doska --as "Antigravity" card move <id> "In progress"`
- Report progress / ask questions: `~/.local/bin/doska --as "Antigravity" comment add <id> "<message>"`
- Attach files: `~/.local/bin/doska --as "Antigravity" attach <id> <path>`
- Complete a card: move to `"Done"` (archive only when explicitly asked).
- Full CLI help: `~/.local/bin/doska help` (add `--json` for machine-readable output).
