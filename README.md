# Aerolith 0.4

A mod for **Minecraft Java 26.3**, **NeoForge 26.3.0.118** and **Java 25**. Java handles the world and the players, and the dynamics are computed by Rapier 3D in Rust, in double precision. Neither Sable nor Create is required. This is the port to the newest Minecraft and has no Create support; the Minecraft 1.21.1 version with Create is on the `main` branch.

Download the `-mc26.3.jar` asset from [Releases](https://github.com/kirillipad152-boop/aerolith/releases), not the source archive. Put it in the `mods` folder of a NeoForge profile and remove any older Aerolith jar. The release includes **Linux x86-64**, **Windows x86-64**, **Mac Apple Silicon**, and **Mac Intel** natives. Use Java 25 with the architecture of your platform; no Rust, compiler, or separate native library is needed to play. On a dedicated server both the server and the clients need the jar. Other CPU/OS combinations need a separate source build.

For integrations, see [staging and craft operations](docs/juno-craft-integration.md), [flight instruments](docs/flight-telemetry.md), and [dense contact benchmark results](docs/dense-contact-server.md).

Aerolith turns any structure you build into a **physics craft**: a rigid body with a mass, a centre of mass and an inertia tensor derived from its blocks. It collides with the world and with other crafts, floats on water, carries players and mobs, and is edited in place like ordinary blocks.

## Getting started

1. Make a **Craft Assembler**: put an amethyst shard, a copper ingot and a stick in a vertical column of the crafting grid (shard on top). In creative mode it is in the *Tools & Utilities* tab.
2. Build something on open ground.
3. With the assembler in hand, **use** it on one corner of the structure, then **sneak-use** it on the opposite corner. Every block in the box becomes one physics craft. Open water in the box stays in the world, and so does the ground the structure stands on if you leave it out of the box.
4. When it has come to rest, **sneak-use** the assembler on the craft to turn it back into ordinary blocks. The craft is aligned to the nearest straight direction first, and the action refuses to overwrite anything in the way.

### The Physics Assembler (survival)

The **Physics Assembler** block (crafted from iron ingots, an amethyst block, copper ingots and a piston) is the survival way to make a craft. Use it to turn the structure it is part of into a craft: every block that touches it, and the blocks touching those, within its range. Sneak-use it with an empty hand to cycle the range (1, 2, 4, 8, 16, 32 or 50 blocks on each axis from itself; 50 is a cube of just over a million blocks). Used again once it is part of a craft, it turns the craft back into blocks.

A craft holds up to **1,000,000 blocks** and spans up to 255 blocks on each axis. At most 16,384 crafts are simulated per dimension. These are limits on size and count, not a promise of 20 TPS at full load. A craft can move above or below build height and through unloaded world chunks. Its plot keeps running and it still collides with other crafts; terrain and water only participate where their chunks are loaded. Aerolith does not request world chunks for flight by default, and normal player chunk loading still applies. Set `pause-when-empty-seconds=0` on a dedicated server if flights should continue with nobody connected. Docking requires loaded terrain and valid block positions.

### What to build from

Any block with a collision shape can be part of a craft. Density comes from the material, so a craft's mass is the sum of its blocks' volumes times their densities, not the item weight from the game:

| Material | Density (kg/m³) |
|---|---|
| Wool | 55 |
| Planks and bamboo mosaic | 380–840 (oak: 480) |
| Logs and stems | 420–910 (oak: 650) |
| Dirt, clay, bricks | 1,350 to 1,950 |
| Stone, concrete, terracotta, glass | 1,900 to 2,750 |
| Copper | 8,960 |
| Iron / gold | 7,870 / 19,300 |
| Unknown solid material | 800 |

Vanilla blocks without a more precise entry use a material estimate based on their registered sound. Slabs, stairs and other partial blocks are not treated as full cubes. Fences, walls and closed gates keep the vanilla movement barrier for players and mobs, but rigid crafts touch their visible geometry. An open gate keeps its mass. Fences reconnect to their new neighbours during assembly and docking. Uniform blocks merge into larger colliders without changing the hull's mass.

### Editing an assembled craft in motion

A craft does not have to be turned back into blocks to change it. The block under the crosshair is outlined in the craft's own frame, even when the craft is rotated.

- **Aiming** works on the real shapes of the craft's blocks, not on its bounding box. You can break blocks of a craft inside another craft's ring, and the world stays reachable through the holes of a tilted hull.
- **Middle click** on a craft block picks that block like in vanilla: it gives you the block in creative mode and takes it from your inventory in survival.
- **Debug view** (F3+B): white shows the exact block shapes, light blue the colliders the physics receives, and a yellow cube with three axes the centre of mass. The axes extend past the hull so they are visible through blocks.
- The client tells the server which block and face it saw, and the server accepts that if the block exists and is within reach. Clicks therefore are not lost while the craft moves and the client draws it a few ticks late.
- **Left click** breaks a block. In **creative** mode it breaks at once (every 5 ticks while held), with no drop. In **survival** hold the button: cracks follow the block, and particles fly when it is hit and when it breaks. The time depends on the block's hardness and your tool, the tool wears, and the drop follows normal harvest rules. **A hit pushes the craft** along your view direction at the point of impact.
- **Right click with a block in hand** places it in the neighbouring cell on the face you aim at. Slabs and stairs take the top or bottom half from the aim point. The first time a block goes into a new chunk of a craft, the client creates that chunk immediately, so you need not rejoin to see it.
- A craft stays in one piece as long as its occupied cells touch by a face, edge or corner, even if the block shapes do not touch. If breaking a block disconnects part of a craft, that part becomes a **craft of its own** with the same velocity and spin. The largest piece stays the main craft. When the dimension has no free cells left, the extra pieces fall apart into item drops.
- The owner or an operator can break, place and use blocks. Any block the game allows can be placed, but not into terrain, a living entity or another craft, and an ordinary world block cannot be placed inside a craft.

### Players and mobs on board

Passengers are carried by the deck, but standing, walking or running into a craft does not load or push it. Deliberate hits and the Tow Staff still move it. Mobs can load and push the hull based on their size. Assembling or placing a block refuses to overlap another craft.

On slanted decks you walk along the surface without losing speed (up to about 60°), step up low ledges (up to 0.6 m), and do not slide down a slope while standing. Going down you stay attached to the surface. Blocks do not bounce when they fall (only slime is elastic); the solver is tuned so that after a 70 m/s impact the residual bounce is under 0.5 m/s. If the physics stops because of an error it restarts up to five times (operators get a message) without losing crafts or their blocks.

Walking on a deck is computed by the client. The server rejects a step only if it ends deeply (more than 0.2 m) inside the hull, so standing on a deck causes no rollbacks.

### Tow Staff (creative)

Take the **Tow Staff** from *Tools & Utilities* or with `/give @s aerolith:tow_staff`. Hold it in either hand and aim at one of your crafts from outside, up to **128 blocks** away.

| Default input | Action |
|---|---|
| Right click | Grab the craft, then move it with your gaze. Click again to release. Grabbing a pinned craft also unpins it. |
| Left click | Pin the held or aimed-at craft, or unpin it. Pins survive world restarts. |
| Mouse wheel | Change the distance to the held craft; hold Sprint for larger steps. |
| Hold Tab and move the mouse | Rotate the held craft instead of turning the camera. Rebind in Controls. |

Putting the staff away releases the craft. The staff uses Rapier forces instead of teleporting, so obstacles stay solid and a released craft keeps its momentum. The controls and item texture are based on [Physics Staff for 26.3](https://github.com/kirillipad152-boop/physics-staff-26.3); the texture is MIT-licensed (see `META-INF/AEROLITH-PHYSICS-STAFF-LICENSE.txt`). This does not require Sable.

Other commands (operator): `/aerolith wind <x> <y> <z>` sets the wind speed in m/s in the current dimension until you leave the world or restart the server; `/aerolith inspect <selector>` shows mass, linear and angular velocity; `/aerolith spawn`, `/aerolith perf` and `/aerolith bench` are described under *Performance*.

### Friction

The coefficient `mu` is dimensionless. For a contact between two physical surfaces Rapier takes the **smaller** of their coefficients, so smooth ice stays slippery even under a wool hull; `0.0` turns off contact friction (air and water drag remain). Settings affect contacts of bodies with the world and with each other, not vanilla player acceleration.

Edit `config/aerolith-server.toml`, or create a file of the same name in the world's `serverconfig`, and reopen the world. The range is `0.0` to `3.0`. `overrides` take priority over material groups and apply to every state of the named block:

```toml
[friction]
ice = 0.035
wood = 0.55
stone = 0.70
overrides = ["minecraft:packed_ice=0.015", "minecraft:oak_planks=0.82"]
```

## What the engine computes

- **Units:** a block is a metre, time is in seconds, mass in kg, gravity 9.81 m/s². Mass and the inertia tensor come from the volumes and densities of the parts, and the centre of mass need not coincide with the visual centre. Densities are estimates of the materials.
- **Contacts:** the world and crafts use the blocks' `VoxelShape`s, including slabs and stairs. Voids are not filled by a common shell. In a merged hull collider the friction is taken from the block under each contact point and not averaged over the deck; different restitution stays with separate colliders. A contact is predicted over the path of one substep, so a body stops at a surface: a cube at 80 m/s enters a wall by 3 cm. Exact motion checking (CCD) turns on when a body travels more than its half-thickness in a substep. A face covered by a neighbouring box gives no contact, so a hull does not catch on the seams of terrain and decks.
- **People, mobs and drops:** obstacles are tested against the rotated hull. Only mobs, not players or drops, apply their weight and footsteps at the support point. At sharp turns the carrying between ticks is approximate.
- **Air:** pressure grows with the square of the relative speed, and tangential flow adds surface drag. Faces covered by neighbouring blocks are excluded. Add-ons can define wings and control surfaces with lift, drag and a smooth post-stall curve. This is not a flow simulation.
- **Water:** the submerged volume and its centre give the buoyancy force `rho*g*V` and its moment. Sealed interior air adds displacement without adding collision shapes or drag on the air itself. Breaching a sealed hull removes that extra displacement. Sealing is tested on block cells, not every crack in a partial shape. Ordinary hulls do not flood progressively. Add-ons can opt rectangular compartments into [progressive flooding](docs/compartments-and-mass.md), which removes buoyancy without simulating ballast motion, waves or water blocks.
- **Integration:** a game tick is `0.05 s`. For fast collisions, loads and water the engine uses four substeps of `0.0125 s`. If all active bodies move slowly on dry support with no extra load, the solver may take a single contact step. Sleeping bodies wake from a push, wind, or a change of support or water. `/tick freeze` pauses simulation. The default linear limit is `80 m/s`; add-ons can raise it. Spin remains limited to `30 rad/s` and `80 m/s` at the edge from rotation alone. Movement respects the world border and Minecraft's entity coordinate range. With 48 or more active bodies, work can be split across up to eight workers, leaving two cores for the game by default.
- **Off the server tick:** physics computes on a worker; the server applies completed poses. If a step is late, the tick waits at most 15 ms at that point, then keeps the last pose until the step is ready. Immediate edits or API impulses can still wait for the in-flight step. Use `-Daerolith.syncPhysics=true` to wait for every step before the server tick continues.
- **Solver budget:** the 35 ms target is divided among the physics substeps. Once a substep uses its share, the solver stops refining after at least four contact sweeps per pass (or earlier if converged). Contact detection, integration and CCD still run. If the full step exceeds the target, the next one starts with a lower sweep cap. This is a quality/work trade-off, not a hard limit on tick time. Set `AEROLITH_TICK_BUDGET_MS=0` to disable it or `AEROLITH_THREADS=1` to run the solver without a worker pool.
- **Busy ground scenes:** slow dry hulls already on a support can reuse each contact query for two integrations in large,
  time-budgeted scenes. Motion still has four integrations per tick; fast or thin hulls, changed terrain, loads, thrust,
  water, and nonstandard flight environments fall back to the finer queries when this shortcut would not be safe.

### Add-on API

`dev.aerolith.api` exposes craft assembly, queries, editing, impulses and flight controls via `AerolithApi` and `CraftHandle`. Use them on the thread that owns the level. Use `AerolithMaterials` during common setup to define density, friction, sealing or aerodynamic behavior. Thrusters and flight surfaces are available to add-ons; they do not add vanilla items or controls. Post-step listeners run on the server thread after a completed step is applied, not on every server tick when physics is late.

**Mass that comes and goes.** `CraftHandle.setAdditionalMass(localOffset, kilograms)` (or `setAdditionalMasses(map)` for many blocks at once) puts extra mass into a solid block of a flying craft, spread over its cell: fuel, cargo or ballast. The mass, center of mass and inertia follow at once without rebuilding the hull; the craft does not jump, and every point of it keeps its velocity (the spin is kept as it was, not the angular momentum). `mass()` is then the blocks' mass plus the added mass, `blockMass()` the blocks' alone. A block takes what it holds with it when it is removed, a piece that breaks off keeps what its own blocks hold, and the added mass is saved with the craft. At most 100,000 kg per block; a block that is not a solid block of the craft, or a bad amount, is refused and nothing changes. One call takes tens of microseconds (22 us on a 216-block craft, 37 us on a 13,824-block one), so change it a few times a second, not per block per tick. The client does not know the added mass: the center-of-mass marker of F3+B shows the blocks' own.

```java
craft.setLoadsChunks(false); // Default: fly and run the plot without requesting world chunks.
craft.setLinearVelocity(new Vec3(24_000, 0, 0)); // World-space m/s; raises the craft's speed limit if needed.
```

`setLoadsChunks(true)` requests the chunk under an unanchored craft and nearby chunks asynchronously. It does not preload the whole route. `setFlightSpeedLimit(double)` sets the per-craft limit for impulses and other forces; `setLinearVelocity(Vec3)` accepts finite components and requires an unanchored craft. The limit and loading setting are saved. Actual flight still has drag and collisions.

### Space and atmosphere

`AerolithApi.setFlightEnvironment(level, FlightEnvironment.VACUUM)` removes gravity, air and water forces for crafts in that dimension. Engines registered as `SurfaceBehavior.THRUST` still work. To model a planet with an atmosphere:

```java
AerolithApi.setFlightEnvironment(level, new FlightEnvironment(
    new FlightEnvironment.PlanetGravity(new Vec3(0, -6_371_000, 0), 6_371_000, 9.81),
    new FlightEnvironment.Atmosphere(1.225, 64, 8_500),
    1_000
));
```

Planet gravity points toward the centre and falls off with distance squared above the surface. Air density falls exponentially above the reference altitude; above a planet, altitude means distance from its surface. `UniformGravity` sets any constant acceleration vector and `Atmosphere.uniform(...)` sets constant air density. `setWind(...)` controls ambient wind independently. In orbit use a higher craft speed limit as needed (circular speed is `sqrt(local gravity × distance from centre)`). Set the environment again when the level loads. These settings affect Aerolith crafts; vanilla players and mobs keep their own gravity.

An optional fourth `Atmosphere` argument sets the altitude where density reaches zero. The exponential tapers smoothly over the last scale height. Without that argument the exponential never cuts off.
For a force on the craft's centre of mass that should act throughout the next physics step, use `CraftHandle.applyCenterLoad` with force multiplied by the step duration (N·s). Unlike `applyImpulse`, it spreads the momentum change across the native substeps without generating torque.

To change the air without touching gravity, water or wind, use `AerolithApi.setAtmosphere(level, profile)` for a
new profile, or `AerolithApi.setAirDensity(level, kgPerCubicMeter)` to change only its reference density. For example,
`setAirDensity(level, 0)` removes ambient air but does not turn off gravity. Read local density using
`AerolithApi.getFlightEnvironment(level).airDensityAt(worldPosition)`. The new value is visible to exhaust samples
immediately and is used for craft aerodynamics on the next physics step.

### Wind and in-game launch checks

The default remains still air. Operators can use `/aerolith wind weather on` to enable weather wind in their
dimension, `/aerolith wind` to see the current dimension-wide vector, and `/aerolith wind weather off` to
restore the last fixed wind. `/aerolith wind <x> <y> <z>` sets a fixed vector and exits weather mode.
Settings are in memory; add-ons can reapply them after a level loads with `AerolithApi.setWeatherWindEnabled(level, true)`.
Wind has smooth gusts and direction changes and gets stronger with rain and thunder. By default it is shared by all
crafts in the dimension; no local terrain shelter is evaluated. The same vector feeds craft
aerodynamics; local air density still follows the atmosphere profile and wind is zero when sampled in vacuum.
Changing wind can keep parked, unanchored craft awake in the existing physics engine. On busy servers,
anchor parked craft and check server tick times before enabling weather wind permanently.

Two independent experimental switches are off by default. `/aerolith wind local on` enables loaded-block shelter
for craft and local API queries. `/aerolith wind support on` tests whether the actual floor contacts can balance
wind force **and** torque before waking an already parked hull. Stacks, marginal and unproven supports still wake.
See [local wind: commands, API, limits and cost](docs/local-wind.md).

On the server thread, sample at the pad immediately before the in-game ignition request commits:

```java
WindSample wind = AerolithApi.sampleWind(level, padWorldPosition);
double crosswind = wind.crosswindMetersPerSecond(new Vec3(0, 1, 0));
boolean hold = crosswind > configuredCrosswindLimit;
// If hold is true, reject the request before igniting or consuming resources.
```

The example uses a vertical world-space axis. An add-on can pass its craft's actual world-space launch axis
and use `speedMetersPerSecond()` or `airDensityKgPerCubicMeter()` for additional game rules.
The add-on owns the limit, the player-facing status and the ignition decision; Aerolith does not cancel
launches by itself or change other mods without integration. Sampling never loads chunks.

### Experimental exhaust API

On the server thread, describe a nozzle and sample it once per tick while it fires. A craft-mounted nozzle uses the
craft's local coordinates and axis; a fixed nozzle uses `sampleWorldExhaust(level, jet)` with world coordinates.

```java
var jet = new ExhaustJet(outlet, axis, 0.12, Math.toRadians(10), 24,
    20, 500, 1_000, 1_005); // radius, half-angle, range, kg/s, m/s, K, J/(kg·K)
var sample = AerolithApi.sampleExhaust(level, craft, jet);
```

`ExhaustJet.merlinVacuum(outlet, axis)` is a preset based on the [published Merlin 1D Vacuum figures](https://en.wikipedia.org/wiki/SpaceX_Merlin#Merlin_1D_Vacuum):
981 kN and 348 s. It uses 3,412.7 m/s of **effective** exhaust velocity (`Isp × g₀`) and about 287.5 kg/s of mass flow
(`thrust / effective velocity`). The real local gas velocity is not the same thing: the effective value includes pressure
thrust. The outlet shape and thermal inputs are game estimates, not measured Merlin data.

The sample contains world-space segments. `Ray.deflections()` distinguishes the direct plume from the surface jets that
can reach further blocks. At a solid hit the gas loses speed and deposits part of its sensible heat; the outgoing flow
continues along the surface and carries the remaining thermal energy. Opposite branches of a head-on centre ray split
the mass flow instead of doubling it. The plume is sampled across its widening cross-section with a Gaussian-weighted
core. An individual block intercepts only its projected share of a wide stream tube. The gas is supplied by the nozzle,
not the atmosphere, so it still pushes and heats in vacuum. The density at the nozzle is used as a proxy for how much
ambient air confines the plume and mixes with it: in vacuum the spreading slope is up to 1.5× the 1.225 kg/m³ reference,
and heat fades over a longer but still finite path (about 20.5 blocks vs. 15.2 for Merlin). Pointwise heating can be
lower when the same flow covers more area. This is not a pressure or variable-density flow solver.
Impacts expose the target, surface normal, momentum-change force in newtons,
`availableHeatingWatts(surfaceKelvin)` (an upper bound for that hit), and `depositedHeatingWatts()` (the amount this model
subtracts using a 20 °C reference surface). Sum deposited power, not available power, over multiple impacts. For a moving
target, apply `forceNewtons().scale(0.05)` as an
impulse at the ray endpoint via `queueLoad` if your add-on wants that effect. Sampling does not apply loads, create
particles, consume fuel, change temperature, or apply the reaction force to the nozzle's own craft. `showExhaustOverlay`
publishes a fresh frame to one nearby player. On the client thread, visual add-ons can call
`AerolithClientApi.latestExhaustVisual()` for immutable world-space lines (including end radius and temperature) and
per-block hotspots in watts. This works even if the built-in overlay is hidden; expired frames return an empty optional.

`sample.players()` gives per-player force and heat from the direct and deflected flow. The drawn lines are axes of
overlapping stream tubes, so players between the lines are still affected. An off-axis contact also checks for solid
terrain or a hull shielding the player. `affectPlayersWithExhaust(level, sample, heatDamage)` optionally applies capped knockback and vanilla fire damage
to exposed players. Only complete current samples are applied. Call once per nozzle per tick and pass `false` if the
effect should not hurt players. Spectators are ignored, and the helper does not eject mounted players.

For block destruction, choose how much heat the material absorbs and how much energy it takes to ablate it. Once that
threshold is reached, `breakExhaustBlock(level, sample, ray)` removes a still-matching hit without dropping the target
block. It rejects stale or incomplete samples, unbreakable blocks, block entities, and unloaded terrain. It is an
environmental edit, not player mining; add-ons must check their own permissions before calling it. Terrain edits suppress
neighbour updates to avoid requesting chunks, so do not rely on them to update neighbouring redstone or attachments.

Nozzle sampling never requests terrain chunks. `TERRAIN_INCOMPLETE` means that it checked known surfaces, including
craft there, but cannot guarantee what came first; do not treat this as a confirmed clear path. The per-level limit
is 16 nonzero-flow queries and 600 reserved trace segments per tick. Each query uses at most 81 direct samples, two
deflections, and a 64-block total path per branch (each deflected segment is at most 12 blocks). Excess work returns
`BUDGET_EXHAUSTED`. The gas model also works in vacuum; it does not track persistent parcels, resolve shocks or conduct
heat between blocks.

Operators can aim at a wall or craft and run `/aerolith testexhaust`, then step sideways to view the fixed nozzle.
Blue/orange shows the direct plume without/with hits, and purple shows deflected flow. On impacted blocks, brighter
markers mean more deposited heat per second on a logarithmic scale; they are not a reading of the block's temperature.
The HUD shows force, total deposited heat per second, and the count of further hits. The updated overlay needs the
matching mod on the client and server.
This mode pushes players and unanchored craft but does not break blocks or damage players. `/aerolith testexhaust break`
enables destructive testing (including heat damage). The test keeps a bounded heat dose per exposed block, which cools
instead of accumulating indefinitely. Use a test world. Both forms accept optional arguments in the order
`<kg/s> <m/s> <kelvin>`.
`/aerolith testexhaust merlin` uses the preset; `/aerolith testexhaust merlin break` also enables block destruction.
`/aerolith testexhaust stop` stops the nozzle early; otherwise it stops after 1,200 ticks. The client can hide or show the
debug view with `/aerolith exhaust off` or `/aerolith exhaust on`.

## Craft blocks are real blocks

Each craft keeps its blocks as ordinary blocks in a separate dimension, `aerolith:plot`: a craft has a cell of its own, and the world inside it follows vanilla rules. So what works in the world works on a raft:

- **Chests, barrels, hoppers, furnaces, crafting tables, anvils and other menus** open with right click, and items are saved in the craft together with the block. If a chest is broken, its contents spill next to the craft.
- **Redstone:** levers, buttons, lamps, repeaters, pistons, doors and trapdoors work inside the craft, and their sounds are heard on it. There is no redstone connection between a craft and the world.
- **Fluids** flow by vanilla rules **within the bounds of the craft's blocks**. Even through a hole in the side the flow does not leave the outermost cell. A bucket can pour and scoop water or lava. You can swim in water on board, currents push entities, and air is used under water. Water adds no mass to the craft; underwater camera fog is not supported yet.
- Blocks with a special shape (torches, levers, signs, carpets, fences, glass) are aimed at and broken as in the world. The facing of placed blocks (furnace, stairs, door) is computed in the craft's frame, so on a rotated craft they face correctly.
- **TNT** appears after ignition as an ordinary flashing entity with smoke in the world next to the craft and inherits its velocity. It collides with the deck, explodes in the world, and can damage the blocks of the craft it was lit on if it explodes nearby. Explosion resistance in the world and on board is computed separately; ordinary TNT lit in the world does not destroy a craft's hull.

What does not work or is not saved:

- Entities: item frames, armour stands, minecarts, boats and spawn eggs cannot be placed on a craft (the item is not spent). Moving entities out of blocks into the world is implemented for primed TNT and drops, but not for every block that creates entities.
- Editing sign text: the editing window does not open, because the block entity exists only in the craft's dimension.
- **Assembling** takes all blocks of the chosen area with the data of chests, furnaces and so on, but **open water** in the area stays in the world, so the sea does not travel with a raft. **Disassembling** returns the blocks with their data; water poured into a craft is not returned to the world.
- If part of a craft breaks off, it becomes a separate craft with its own blocks. Water left with pieces that have no blocks disappears.
- Crafts saved by older versions are moved into cells automatically when first loaded. Each dimension's `data/aerolith/crafts.dat` stores its active crafts independently of chunk files, including when they save in unloaded terrain.
- A new dimension counts as "experimental" for a world: when you first load an existing world, the vanilla screen asks you to confirm once. The storage is in `dimensions/aerolith/plot` in the world folder and must not be deleted: all craft blocks go with it.

This is not an implementation of interactive sub-levels. Thrown items collide with a hull but are not Rapier bodies of their own, and there is no separate projectile collision. Test in a new world: ordinary assembly and placement failures are rolled back, but the writing of world regions and Minecraft entities is not atomic if the process is killed.

## Performance

For powered flight the solver indexes thruster surfaces once on hull construction, rather than filtering
all panels in every substep. In a Linux native benchmark on one pinned core, a 32×1×32 craft with 2,176
exposed panels and two powered thrusters took **385.30 → 194.37 µs of CPU per tick** in a sustained
atmospheric turn. Straight flight took **8.32 → 1.85 µs** in air and **7.16 → 0.98 µs** in vacuum.
The atmospheric panel calculation was also inlined; its equations, panel count and physics substeps did
not change. All 13 final pose and velocity components matched bit-for-bit in these runs. Medians of ten
alternating before/after runs, excluding hull construction and warm-up. These are native solver timings,
not Minecraft FPS or server MSPT. To repeat the scenarios from `native/`:

```
AEROLITH_TICK_BUDGET_MS=0 AEROLITH_THREADS=1 cargo test --locked --release bench_powered_flight -- --ignored --nocapture --test-threads=1
```

For the **local gas simulation** (not the exhaust ray sampler), `tools/GasStepBench.java` runs the
same inputs against a packaged JAR without Minecraft. `work` includes committing the terrain and
craft masks, injecting gas and water, stepping the grid and returning wall loads through JNI. The
checksums cover the per-step solver statistics, ordered wall loads and evaporation, plus four
whole-grid snapshots of density, pressure, heat, smoke and all three velocity components. Window
relocation, editing the masks, hashing the results and Minecraft's world access are not timed. Use the
same JDK and worker count for both JARs:

```sh
jar=build/libs/aerolith-0.4.26.jar
javac -proc:none -cp "$jar" -d build/gas-bench tools/GasStepBench.java
AEROLITH_THREADS=1 java --enable-native-access=ALL-UNNAMED -cp "build/gas-bench:$jar" GasStepBench
```

Run `/aerolith airflow` on the client to toggle animated streamlines around the craft you are riding, looking at, or nearest to
within 64 blocks. `/aerolith airflow on` and `/aerolith airflow off` also work without operator permissions. The HUD shows
airspeed relative to the craft and local air density from the server. The lines show the direction and speed of the flow
around an approximation of the hull; there are no lines in vacuum or still air. Multiplayer servers need to support airflow
telemetry; the rest of the network protocol is unchanged.

`/aerolith airflow loads` instead draws arrows for the strongest 24 measured surface loads of the selected craft. Arrow
direction shows the applied force; length and a blue-to-orange scale compare magnitudes on that craft. The HUD reports the
largest sampled force in newtons. This is the last physics substep sampled by the server, not a calculation on the client.
The new telemetry requires matching versions on the server and client; normal flight does not require the overlay.

The solver casts upstream rays against the craft's own solid geometry so a panel or wing behind a wall sees reduced load.
The geometric shadow fades out over 16 blocks; this is not a wake or turbulence simulation. On hulls with more than 16,384
aerodynamic panels, it keeps the uniform-flow approximation to bound CPU work.

Operators can run `/aerolith testflight` to check live flight through unloaded chunks. The command finds an unloaded route,
launches a one-block craft, checks its movement and a scheduled redstone lamp tick, then removes the test craft.
Fast authoritative craft steps up to 512 blocks per tick are interpolated by updated clients while the craft is tracked
and ticking there, rather than snapping at vanilla's 64-block threshold. This does not extend entity tracking range,
stream terrain ahead, or make an unloaded route visible to a stationary player.
Mounted players load terrain normally by default. An add-on can temporarily opt out with
`CraftHandle.setPassengerChunkLoading(false)` while using `setLoadsChunks(false)` for the craft itself.
The client keeps tracking the craft. Call `setPassengerChunkLoading(true)` before landing to resume terrain streaming.
Leaving the craft restores the player's normal loading, and the setting is not saved. Terrain already loaded by someone
else still exists and collides.

In vacuum, players can step off a seat onto the deck while the craft is moving faster than 64 blocks per tick. Walking
and jumping are relative to the deck, and the passenger terrain setting continues to apply until the player leaves the
craft. Logging out while riding or on the fast deck keeps the craft in the world; reconnecting restores the mount at its
current position if the craft still exists.
In zero player gravity, moving off the deck on a fast vacuum flight inherits the velocity at the point of departure
(including rotation). The player coasts independently when the craft changes course and can still use nearby craft
blocks within ordinary reach. This does not set player gravity or provide thrusters.

On a loaded area an operator can create rafts with `/aerolith spawn <count> <x> <y> <z> [block]`. For example `/aerolith spawn 10000 1 1 1` creates separate one-block wooden bodies, and `/aerolith spawn 1 32 32 32 minecraft:stone` one raft of 32,768 blocks. The command works in batches and skips occupied and unloaded places. In a test world remove the result with `/kill @e[tag=aerolith_spawned]`.

On an empty flat area **in a test world** take a baseline: run `/aerolith perf reset`, wait 15 seconds, then run `/aerolith perf`. Without changing the simulation distance or position, run `/aerolith bench 16 16 300`: 16 temporary rafts of 16×16 over 300 measured ticks. Add `water` at the end to pour water **inside** the rafts. Do not leave the area during the run. The commands need operator rights; the test rafts are removed afterwards.

- In the report `server.tick` measures the server tick (budget: **50 ms** at 20 TPS); `server.native-step` measures the physics worker, not additional time on the server tick. `server.late` counts the ticks that continued without a new pose, and `server.terrain` measures collider and water updates. Look at `n`, `avg` and `worst` separately for the fall and at rest. Synchronous creation is shown as `Spawn`.
- `/aerolithperf` measures the CPU time of preparing the crafts for drawing, not FPS and not GPU time. It prints and resets only client-side measurements.
- `AEROLITH_BENCH=1 ./gradlew runGameTestServer` runs four scenarios without a client, including one 60×60 raft. The results are in the server log. `AEROLITH_PROFILE=1` at server start enables detailed Rust engine timings on stderr; leave it off when comparing ordinary performance.
- A craft out of reach of loaded terrain, water and every other hull advances without the contact solver. Flight still
  uses four substeps for forces and rotation; unpowered, non-spinning coasts in zero gravity and vacuum use one. Any
  potential contact returns the hull to Rapier before the tick runs. A parked hull supported by contacts can sleep in
  steady wind and wakes when the wind, support or load changes. This does not load any world chunks.
- To measure the Rust side alone: `cargo test --release --locked --manifest-path native/Cargo.toml bench_rafts -- --ignored --nocapture`.
- For dense active contacts between one-block rafts, compile `tools/CubeRaftsBench.java` against the mod JAR and run it with JDK 25:
  ```sh
  jar=build/libs/aerolith-0.4.9.jar
  javac -proc:none -cp "$jar" -d build/cube-bench tools/CubeRaftsBench.java
  java --enable-native-access=ALL-UNNAMED -cp "build/cube-bench:$jar" dev.aerolith.CubeRaftsBench 80 128 256 512
  ```
  This measures the native step, not the whole Minecraft tick. On Windows, use `;` instead of `:` in the classpath.

### Comparison with Sable

`tools/bench_server.py` runs the same scenes on a dedicated server with one of the mods and records the time with vanilla `/tick sprint` and `/tick query`. Every row checks that all bodies landed and shows the load from other processes. It needs `JAVA_HOME` of a JDK and `./gradlew prepareServerRun`.

```bash
python3 tools/bench_server.py sable SABLE.jar NEW_DIR_1 3
python3 tools/bench_server.py aerolith build/libs/aerolith-0.4.0.jar NEW_DIR_2 3
python3 tools/bench_server.py compare NEW_DIR_1/result.json NEW_DIR_2/result.json
```

Ten thousand bodies at identical coordinates, Aerolith against Sable 2.0.6, two runs each on an i5-3570K, Java 21, 2 GB heap, no players, `randomTickSpeed=0`, default physics settings. Both mods got separate oak blocks 2 blocks apart: four full 48×48 layers and 784 blocks in the fifth. For Sable the blocks were placed at Aerolith's spawn coordinates and `/sable assemble shatter area` was applied. The start coordinates matched, and after every run all 10,000 bodies were still in the scene and had landed.

| Phase | Aerolith | Sable |
|---|---:|---:|
| Creation with frozen physics, s | 10.00 | 12.05, of which 0.50 placing blocks |
| First 80 ticks of falling, ms/tick | 86.96 | 190.60 |
| Next 200 ticks, ms/tick | 10.24 | 82.16 |
| 180 ticks at rest, ms/tick | 9.02 | 60.54 |

On this scene Aerolith needs 2.2 times less time per tick while falling and 6.7 times less at rest. While falling neither mod fits the 50 ms/tick budget. Outside load was about 1 to 1.4 of 4 cores, so this is not a measurement on a fully idle machine. The figures apply to these scenes and this machine.

## Building and tests

You need JDK 25 (`JAVA_HOME` must point to it) and Rust with `cargo` (the build is checked on Rust 1.95). The first build downloads Gradle, NeoForge and the Rust dependencies.

```bash
./gradlew build
./gradlew runClient
./gradlew runGameTestServer
cargo test --locked --manifest-path native/Cargo.toml
```

To build a release jar with both Linux and Windows natives, run `pip install ziglang==0.17.1` and `./gradlew build -PwindowsNatives` on x86-64 Linux. Set `AEROLITH_ZIG_PYTHON` to the Python executable that has Zig if it is not `python3`. On Windows, run `dev.aerolith.NativeSmoke` with `build/classes/java/test` and the built jar on the classpath to check that the packaged DLL loads and runs the physics.

`build` compiles and packs the native library and checks JNI from the final jar. `runGameTestServer` creates a separate test world and does not touch your normal saves. To build from source on Windows x86-64, use `.\gradlew.bat build` with the Rust MSVC toolchain and the Visual Studio C++ Build Tools (including the Windows SDK). A Windows source build ships the Windows library; use the release asset if you need the portable jar.

### If the client crashes at startup with `There is no OpenGL context current`

This is a failure of the NeoForge loader and the graphics stack, not of Aerolith. To check: remove **all** jars from `mods` and start the client; the crash remains, because it happens in `fml_earlydisplay` before the world loads and before any mod code runs. No Aerolith classes appear in the stack.

On Wayland with some NVIDIA drivers GLFW cannot create a context through Wayland/EGL. A working path is X11: run a separate Xwayland and start the game through it (`Xwayland :1 -geometry 1920x1080 -nolisten tcp &`, then launch with `env -u WAYLAND_DISPLAY DISPLAY=:1`; in Prism set this as *Settings → Custom commands → Wrapper command*). Turning off `earlyWindowControl` alone is not enough without a working X11, because then the ordinary window fails.
