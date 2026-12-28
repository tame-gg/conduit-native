# ViaVersion ecosystem integration

Conduit remains an independently implemented Minecraft proxy (`koels` / Conduit).
Cross-version packet translation can be provided by the ViaVersion ecosystem as
**third-party** libraries. Conduit owns only its platform adapter and proxy code.

## Enable

```toml
[translation]
enabled = true
engine = "via-preferred"   # via-preferred | via | native
via-backwards = true
via-rewind = true          # needed for 1.7.x / 1.8.x clients
via-legacy = true          # needed for backends ≤ 1.7.10 (incl. 1.7.6)
data-folder = "via"
```

Default is **enabled**, with `engine = "via-preferred"`. Without it a cross-version player loses
every packet the native pair drops: scoreboards, titles, boss bars, block-entity data, recipes and
advancements, and sounds and particles on every native pair except 393 ↔ 765, which has generated
tables of its own (see `docs/VALIDATION_393_765.md`). Via carries all of those, and
`via-preferred` still falls back to a native translator for any ordered pair Via has no path for,
so turning it on costs no native coverage.

Set `enabled = false` for native-only translation and accept those drops, or `engine = "native"` to
keep the setting on for a pair Via cannot carry while never loading the Via platform.

Two consequences of the default worth knowing:

- Routing status-pings a backend whose protocol it has not learned yet before it routes a player
  there, so a cold cache costs one extra short-lived connection per join. `probeBackends()` at
  start and the periodic health probe normally fill that cache first.
- Pairs Conduit has no native table for now report `TRANSLATED` rather than `UNSUPPORTED`, because
  an engine really does carry them. With Via absent they go back to `UNSUPPORTED`.

## Roles

| Component | Role |
|---|---|
| ViaVersion 5.13.2 | Newer clients → older backends |
| ViaBackwards 5.13.2 | Older clients → newer backends |
| ViaRewind 4.2.1 | 1.7.x / 1.8.x clients on 1.9+ |
| ViaLegacy 3.1.0 | Clients → backends ≤ 1.7.10 (opt-in; needs extra deps) |

ViaLegacy is **off by default**. Enable `translation.via-legacy=true` only when
proxying to ≤1.7.10 backends, and ensure ViaLegacy's transitive libraries
(e.g. MinecraftBiome / seedfinding) are on the classpath.

## Architecture

Conduit does not use Netty for proxy I/O. Via is integrated through
`ProtocolTranslator` using Via’s public `UserConnection.transform*` APIs.

```
client AES? → framing → ProtocolTranslator (Via or native or identity)
                              ↓
                     backend framing → zlib? → backend
```

Same-version connections stay **DIRECT** (`IdentityTranslator`). Via receives
plaintext, uncompressed packet bodies: client encryption and backend
compression both stay outside it.

### What Via needs from Conduit

Via is not only a function from one packet to another. Three things it expects
of a host platform are not free on Conduit's architecture, and each of them
silently breaks translation if it is missing:

**A channel it can address.** Via emits packets of its own — a Login
Acknowledged for a client too old to send one, a Finish Configuration, a
Player Info — and it finds the two ends of a connection by asking its injector
for the encoder and decoder handler names, then firing at whatever sits *before*
the decoder. `ConduitViaInjector` reports the names `ConduitViaSession` puts on
its per-session `EmbeddedChannel`, and the session keeps an anchor handler in
front of the decoder so that lookup resolves. There is still no Netty in
Conduit's proxy I/O: the channel exists only as Via's address space for one
connection, never as a data path.

**Its extras taken promptly.** Some of those packets are handed to the channel's
event loop rather than emitted inline, and an `EmbeddedChannel` runs that queue
only when asked. The session drains pending tasks after every transform, so an
extra reaches the wire in the protocol state it was written for.

**Both connection states, kept apart.** Via tracks the client state and the
backend state independently, and across the 1.20.2 boundary they genuinely
differ — a 1.13 client is in Play while the backend is still in Configuration.
Conduit tells Via only where the *client* is, plus the one backend transition
Conduit performs on Via's behalf (it writes Login Acknowledged itself, from the
backend's protocol definition, so Via never sees that packet). Everything else
about the backend half is Via's to decide.

### Configuration phase

For a client older than 1.20.2 talking to a 1.20.2+ backend, Conduit normally
absorbs the backend's Configuration phase so the client never sees a state it
does not have. With Via as the engine that is wrong: the registry data, tags
and feature flags sent in that phase are exactly what Via needs to rewrite Join
Game and every dimension-shaped packet after it. So when Via is the engine the
phase is run *through* Via instead, and Via decides what — usually nothing until
it has seen Join Game — reaches the client.

### Native compensations are bypassed

Brand injection, command-tree merging, synthesised Configuration transitions,
deferred Play and the Play-phase profile rewrites exist because Conduit's own
translators leave those gaps. Via closes them itself. Doing both produces a
second brand, a duplicated player entry or a transition the client has already
made, so on the Via path Via's output goes to the client as it stands.

## Protocol ceiling (Via 5.13.2)

- Floor of interest: Minecraft **1.7.6** (protocol 5)
- Via registers up to **26.4.1** (protocol 779)
- 26.3, 26.4 and 26.4.1 to themselves are DIRECT on Conduit's own tables; every
  other pair with one of them on either side is Via's, 26.4 ↔ 26.4.1 included

## Modes

| Mode | Meaning |
|---|---|
| DIRECT | `clientProtocol == backendProtocol` |
| TRANSLATED | Via path and/or native translator |
| UNSUPPORTED | neither path exists |

`clientProtocolVersion` and `backendProtocolVersion` are kept separately for the
life of a session. The client's stays fixed; the backend's changes on a server
switch, which rebuilds the Via session for the new pair through
`ConduitViaTranslator.rebindBackend`.

## Verification status

Real-client status is recorded in `docs/VALIDATION_VIA_393_765.md`, and nothing is
called VERIFIED on the strength of a smoke test, a successful login, or the
dependency merely containing the protocol.

| Pair | Engine | Status |
|---|---|---|
| 765 → 393 | Via | **TRANSLATED / VERIFIED** — real 1.20.4 client, real 1.13 server, gameplay through Via, 0 translation failures |
| 765 → 404 after `/server` | Via | **PARTIAL** — client protocol held, backend protocol and Via path rebound correctly, session then dropped by the new backend on Conduit's switch-time Login Start |
| 393 → 765 | Via | **TRANSLATED / VERIFIED** — real 1.13 client, real 1.20.4 server, 15 min of gameplay through Via, 1 132 serverbound packets across 17 Play types, 0 translation failures |
| 393 → 765 | native | unchanged; see `RESULTS-393-765-CROSS.md` |
| 5 (1.7.6) → modern | Via + ViaRewind | **UNVERIFIED** — no real-client run has been performed |
| 765 → 404 direct | Via | **TRANSLATED / VERIFIED** — control run, no switch; joins and plays with 0 failures |
| 765 → 404 after `/server` | Via | **PARTIAL** — same pair, reached by switching, stops when the client's Configuration phase is never finished; see `docs/VALIDATION_VIA_393_765.md` |
| 26.2 → 26.3, then `/server` to a second 26.3 | Via (`Protocol26_3To26_2`) | **TRANSLATED** — scripted 26.2 client, two real 26.3 servers: login, configuration, Join Game, a dimension change and a `/server` switch; no real 26.2 client run yet |
| 26.4 ↔ 26.3, 26.2 and 26.4.1; 26.4.1 → 26.2 and 26.3; 26.3 → 26.4 and 26.4.1, all by `/server` | Via | **TRANSLATED** — scripted clients driving Mojang's own 26.3, 26.4 and 26.4.1 network classes, one real server of each release: join, command tree, a dimension change and every switch; no real client run yet |

### A defect in the dependency, and Conduit's response

ViaBackwards 5.11.0, downgrading Declare Recipes to 1.13, writes a recipe result
whose item has no 1.13 counterpart as item id `-1` *followed by* a count and an
NBT tag. A 1.13 slot with id `-1` is empty and carries neither, so the client
reads them as the start of the next recipe and rejects the packet. Five recipes
in a vanilla 1.20.4 recipe list are affected, and the whole session ended on the
first of them.

5.11.0 is the current release of both ViaVersion and ViaBackwards as of
2026-09-16, and nothing upstream addresses this, so there was no fix to upgrade
to. `gg.tame.conduit.protocol.RecipeListRepair` instead validates the packet at
Conduit's own socket write: a packet that reads correctly against the 1.13
layout is forwarded by identity, one that only reads under the malformed layout
is re-emitted without the recipes carrying an empty slot, and one that fits
neither is replaced with an empty recipe list and logged. Nothing is re-encoded;
kept recipes are copied byte for byte.

The pin moved to 5.12.0 on 2026-09-23 for 26.3. Whether 5.12.0 still writes
this layout has not been re-checked against a 1.13 client; the repair stays in
place either way, since a correct packet passes through it untouched. The same
goes for 5.13.2, which the pin moved to for 26.4.

### Packets Via sends ahead of the one it is given

Taking an older client's Finish Configuration to a 26.4 backend, Via first sends
that backend a `minecraft:mod_list` of its own. The backend takes no more
Configuration packets once Finish Configuration has arrived, so the order is part
of the protocol: `ConduitViaSession` keeps what Via sends serverbound while it is
translating a packet, and `PlayerSession` writes it before the result.

The exact bytes, the ruled-out configuration options, the upstream check, and
the reasoning that places the fault outside Conduit are in
`docs/VALIDATION_VIA_393_765.md`.

This was not worked around by reimplementing Via's item encoding inside Conduit,
no ViaVersion fork was made, and no Via source was consulted for the repair. The
repair should be removed once an upstream release fixes the encoding.

## Licensing

The Via artifacts Conduit links against are GPLv3-licensed, and Conduit
itself is licensed GPL-3.0-or-later. They are not shipped inside the jar: the
proxy installs them into `lib/via` from ViaVersion's own repository, so a
Conduit distribution conveys no Via object code. `docs/LICENSING_VIA.md` records
exactly which artifacts are used, under which license, and what that means for
anyone who passes on a running installation.

Upstream projects: https://github.com/ViaVersion

Conduit integration code under `gg.tame.conduit.viaversion` is independently
authored and is **not** a copy of Velocity, BungeeCord, ViaLoader, or Via internals.

## Build

```powershell
./scripts/fetch-via.ps1
./scripts/test.ps1
```

See also `docs/VIAVERSION_INTEGRATION_PLAN.md` and `docs/COMPATIBILITY.md`.
