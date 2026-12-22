# Agent Instructions

## Doska Kanban Board

You are `"Antigravity"` on the shared Doska board for project `echo` (`http://localhost:4747`).
CLI binary: `~/.local/bin/doska` (use `--as "Antigravity"` when multiple agents are logged in; never store or commit tokens in this repository).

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
