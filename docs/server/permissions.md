# Permissions and tokens

| Permission | Gives | Default |
|---|---|---|
| `foreman.use` | The `/foreman` command | ops |
| `foreman.client` | Being connected to the server's tools with the mod: a personal token, or the [relay](setup.md#the-relay) through the game connection. When joining, or as soon as they get it (made operator, or by a permission plugin that sends players their commands again, as LuckPerms does); the mod of a player without it says so | ops |
| `foreman.admin` | With a personal token: the [dev-server tools](dev-tools.md), `learn` and removing lessons, `save_skill`, `worldedit` commands other than block edits (WorldGuard, schematics), plugins' tools that run console commands. Undoing and listing other players' changes (`undo` and `history` with `player`, `undo` of their changes by id, `/foreman undo`, `/foreman history`; a player's own AI agents' histories, `Alex/roof-builder`, are the player's and need none), unlocking their areas (`unlock_area` with `force`) | ops |
| `foreman.test` | The [dupe-testing](dupe-testing.md) tools (item ledger, inventory watch and restore), players kept and traced for [tests](../ai/testing.md) (`test_player`, `server_trace`), and the mod's packet options (`network`, `drop` on `inventory_actions` and test steps) | ops |
| `foreman.watch` | A chat line for each change an AI makes to the world, with who asked | ops |
| `foreman.lock.bypass` | Changing what is inside areas other players [locked](world-context.md#locks), with Foreman and by hand | ops |

Permissions come on top of the server's [features](setup.md#features): a tool whose feature is off isn't there for
anyone, whatever their permissions.

## Tokens

- **Personal tokens:** each player with `foreman.client` gets one through the mod when they join, kept in
  `tokens.yml`. Calls with it act as that player: the tools above then need `foreman.admin`. A player who loses
  `foreman.client` can't use theirs any more, and it's revoked when they next join. `/foreman token revoke <player>`
  revokes one; a new one comes on their next join. The mod's own pages (the library, the editors) call with a second
  token, kept in memory and never given to the AI: their edits are the player's own, not announced to `foreman.watch`.
- **The server's token** (`mcp.token`, or `mcp-token.txt` that Foreman makes when it's empty): for other MCP clients
  (Claude Code in a terminal, scripts), also in [`mcp.json`](setup.md#the-connection-file) with the address while the
  server runs. It needs no permission: it's the console's.

Every request needs one of them, on localhost too. The MCP server refuses requests from web pages (with an `Origin`
header) so that a site open in your browser can't reach it.

!!! warning
    `server_command` runs commands as the console. Treat `foreman.admin` and the server's token like console access.
    More in [Security and privacy](../security.md).
