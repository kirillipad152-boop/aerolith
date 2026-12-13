# Experimental pad gas behavior (Minecraft 26.3)

This is the bounded one-block voxel model for Minecraft gameplay, not a CFD model.
It resolves bulk gas spreading, surface loads, and cooldown, not the fast plume core,
combustion chemistry or the temperature of the blocks themselves.

- A flat pad still uses a wide shallow volume. A shaft is traced down to its actual
  impact level before choosing the lateral arms. Each arm requires face-connected
  openings from the impact point, so a shaft rim or nearby disconnected pocket
  does not stand in for the channel. The existing side and total cell limits stay in
  place. Arms are straight voxel probes, not a general tunnel pathfinder.
- The gas grid treats surrounding terrain and nearby craft as obstacles. Terrain
  occupying the nozzle mouth is not cleared from the collision mask; overlapping
  craft sockets are checked with their hull boxes. Wall loads are read-only.
- Players are pushed in the direction of local **relative gas motion**, not away
  from the center of the box. Two body samples capture flow low over the ground
  or inside a channel; no samples come from solid or out-of-region cells. Only
  fresh, complete steps can push. The grid push does not deal fire damage.
  If the legacy ray API recently pushed the player, the grid does not add another
  kick during that sample interval. The legacy direct ray and optional damage
  APIs are otherwise unchanged. The grid coupling is one-way and only applies
  to players.
- Call `AerolithApi.forgetGas(level, key)` or submit a zero-flow jet to stop
  feeding a source immediately. Short gaps still use the previous firing grace
  period for callers that stagger their updates. No new wall loads are reported
  after an explicit stop. Hot gas already in the world can leave or cool; the
  passive tail shares the existing worker budget behind live sources and is
  bounded to 60 game ticks. Open exits dissipate smoke and excess heat as well
  as pressure. A sealed cavity is not connected to that exterior sink.
- The grid does not automatically destroy blocks. An add-on that opts into
  destruction still owns its material limits and permissions. Do not treat
  nearby cells, a gas temperature measurement, or an old load as a fresh impact.

## Shared gas for large engine arrays

Ordinary free-air grouping is unchanged. On a pad, nearby downward nozzles that
have loaded terrain ahead can also connect their groups at up to 16 Minecraft
blocks apart. Connections can link a row or grid into one simulation, including
through a source that starts between two separate groups. The combined outlets
must fit within a 48×8×48 block span and the existing grid size and CPU budgets;
this does not turn the entire surrounding platform into simulated gas. Inside
one field all sources feed the same gas solver and wall forces are counted once.

Dedicated Regression GameTests:

- `aerolith:gasresolvedtrenchpushesshelteredcontrolunaffected`: mock ServerPlayers
  inside the outgoing flow and behind a wall, local terrain heat, intact pad and
  chest, no player fire damage.
- `aerolith:gasoutletinsideblockstayssealed`: outlet and first probe inside one
  full block; blocked pressure without injecting into the grid.
- `aerolith:gasventsaftershutdownwithoutstaleheat`: explicit zero-flow stop, live
  residual snapshot without nozzle markers, falling tracer heat and expiry.

Run from the checkout with `./gradlew test runGameTestServer` and
`cargo test --manifest-path native/Cargo.toml --release --locked`.
