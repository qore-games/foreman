# Server list

A program on your computer that runs servers (a launcher's dev servers, a script starting a local test network) can
list them for you to join from the game, start them when they're stopped, and restart, stop or rebuild them. It keeps the list
in a JSON file; the game reads it while you look at it.

## In game

The hub's **Servers** page lists them by state, running ones first (then starting, stopping, crashed and stopped), or
**By group** under their groups (the switch at the top right, shown when the list has groups; the page keeps your
choice). Each shows its state (a dot), its group, its players, what it is, and the server you're on is outlined
(**you're here**). The search at the top keeps the servers whose id, name, group, state or description holds every
word you type.

- **Join** joins it. From a server reached at the same address or through the same proxy, it only runs the server's
  `then` command (a proxy's command that moves you, like `server lobby`): no reconnect. From anywhere else the client
  leaves, connects to its address and, once in game, runs `then` unless the server's Foreman plugin says you landed on
  it already. A server reached through another (its `via`, a proxy) that is stopped is started first, then joined.
- **Start & join**, on a stopped server, asks the list's program to start it and joins it once it runs (the row says it
  waits; **Cancel** stops waiting, the start goes on). Starting it can take a while: the page and the rail's **…** say
  where it is, and you can keep playing meanwhile (you're moved once it's ready). A server that was just started may
  not take players yet (a proxy still learning its servers): the connection is tried again, 2 s apart, up to 5 times.
- **•••** opens what the list takes for it now: **Start** (without joining), **Restart**, **Stop**, and **Rebuild and
  restart** or **Rebuild and start**, which asks first: the program builds it again, which may lose what it saved.

The title screen has a **⇄** button beside Multiplayer, and the Multiplayer screen one at the top right, that open the
page while there is a list to show. A list whose program isn't running any more (its `pid` is gone) is shown as old: its states
may be wrong and it takes no actions.

## Which file

The page's **List file** setting, else the game's `-Dforeman.servers=<file>` system property (a launcher adds it to the
games it starts). The file is read again whenever it changes, and only while the page or a button needs it.

## The file

```json
{
  "version": 1,
  "source": "My launcher",
  "pid": 41237,
  "control": { "url": "http://127.0.0.1:47110/servers/action", "token": "8c1f…" },
  "servers": [
    { "id": "proxy", "group": "network", "state": "running", "players": 2, "port": 25565, "description": "Velocity 3.4",
      "join": { "address": "127.0.0.1:25565" }, "actions": ["restart", "stop"] },
    { "id": "lobby", "group": "network", "state": "running", "players": 2, "max_players": 100, "port": 25701,
      "description": "Paper 26.3", "join": { "address": "127.0.0.1:25565", "then": "server lobby", "via": "proxy" },
      "actions": ["restart", "stop"] },
    { "id": "creative", "state": "stopped", "port": 25702, "description": "Paper 26.3",
      "join": { "address": "127.0.0.1:25702" }, "actions": ["start"] }
  ]
}
```

| Key | |
|---|---|
| `version` | `1` |
| `source` | Who keeps the list, shown on the page |
| `pid` | The process that keeps the file up to date: when it's gone, the list is shown as old and takes no actions |
| `control` | Where actions go (optional): `url` (http) and `token` |
| `servers[].id` | Unique in the list |
| `name` | Shown instead of the id |
| `group` | Servers of a group are listed under its name in the By group view, groups in the file's order |
| `description` | One short line (its kind and version) |
| `state` | `running`, `starting`, `stopping`, `stopped` or `crashed`; none: unknown, joined as if running |
| `players`, `max_players` | Shown when given |
| `port` | The server's own game port: with the Foreman plugin on it, the one it reports, which tells the page you're on it |
| `join.address` | Where the client connects (`host:port`, the host name a proxy routes by) |
| `join.then` | A command (no slash) run once in game when the client landed on another server: a proxy's move |
| `join.via` | The id of the server `address` reaches (a proxy): servers with the same `via` are moved between with `then` alone |
| `actions` | What `control` accepts for it now: `start`, `stop`, `restart`, `rebuild` (build it again, then restart it when it runs or start it when it's stopped) |

An action is `POST <control.url>` with `Authorization: Bearer <token>` and `{"server": "<id>", "action": "start"}`. A
2xx answer means it was accepted (the state follows in the file); any other carries `{"error": "<a sentence>"}`, shown
on the page. Write the file whole (a temporary file renamed over it) and only when it changes.
