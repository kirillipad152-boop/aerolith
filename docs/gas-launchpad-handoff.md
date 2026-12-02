# Gas simulation for launch pads: handoff

Written for the next agent. Read this first, then `AGENTS.md`. The owner talks Russian; answer in Russian, with numbers,
and say plainly what was checked in a live game and what only in unit tests. Do not push, tag or publish a release unless
the owner says so ("залей"); that permission does not carry over to the next change. Do not overwrite the owner's
config or worlds.

For the newer 0.4.24 gas optimization pass, see [Performance in the README](../README.md#performance)
and `tools/GasStepBench.java`. The port notes and platform caveats below describe earlier builds.

## STATE OF THE RUST PORT (read this before the sections below, which describe the Java solver of 0.4.20)

The solver now lives in Rust (`native/src/gas.rs`, `gas_bridge.rs`; Java `GasGrid` is a thin JNI wrapper over `gas/NativeGas`,
there is **no Java fallback any more**). `GasLayout` plans the volume as several boxes (a shaft under the nozzle plus arm
boxes for a trench, or one wide slab for a flat pad; `probeArm` steps along each channel and stops at the first solid wall)
and the native side steps only the active region. Uncommitted work, last checked 2 Dec 2026:

* Builds and runs. **The system `rustc` is broken** (`rustc -vV` fails). A working 1.95.0 toolchain is in
  `~/.cache/aerolith-rustup`; use `export PATH=$HOME/.cache/aerolith-rustup/toolchains/1.95.0-x86_64-unknown-linux-gnu/bin:$PATH RUSTUP_HOME=$HOME/.cache/aerolith-rustup`
  and then Gradle's `cargoBuild` works (no `-x cargoBuild` needed).
* Passing: `GasDomainTest` 11, `GasGridTest` 12, `GasGroupingTest` 7, `nativeSmoke` (Linux). There are no Rust unit tests for the gas;
  its coverage is the Java tests through JNI.
* Speed (same machine, same session, `GasBenchmark`, ms per step; Java 9f1f827 -> Rust): 24^3 7.3 -> 7.8 (none), 32^3 19.8 -> 18.7,
  48^3 87 -> 55, 64^3 267 -> 107 (2.5x), pad 40x16x40 12.8 -> 8.6, vacuum 32^3 26.6 -> 12.9. The pressure solve takes 5 to 7 iterations
  instead of 26 to 39, yet small boxes are no faster: the time is in the other phases. Live (harness, nine engines over a pad): step 1.7 to
  7 ms, against 14 to 30 ms with the Java solver.
* Live checks done with the Rust build: nine engines over a pad (one group, no failures); a nozzle against terrain bursts in about 2 s.
  **Still not recognised: a nozzle covered by a block of its own craft (`JUNO_PLUG=1`) builds no pressure and does not burst.**
* **Release blocker: the Windows DLL is stale.** `build/cargo/x86_64-pc-windows-gnu/release/aerolith_physics.dll` is from before the gas
  code (and zig is not installed), so a jar built with `-PwindowsNatives` would ship a DLL without the gas entry points and fail on Windows
  at the first gas call. Rebuild it with `tools/build_windows_native.sh` (needs `pip install ziglang==0.17.1`) and run `NativeSmoke` under a
  Windows JVM before publishing. Published 0.4.20 is the Java version and is fine.
* Rust `cargo test --release`: two physics tests (`many_stacks_carry_their_load_and_settle_reproducibly`,
  `layers_of_heavy_crafts_dropped_on_a_light_one_settle`) fail intermittently on this machine **also on the clean commit 9f1f827** (1 clean
  run in 6 there, 1 in 6 with the port). Not caused by the gas; they seem load-dependent.
* Not run: Minecraft GameTests, a trench scenario in the harness (the harness has no trench), the overlay for multi-box plans.

## What exists (Aerolith 0.4.20, Juno 0.1.9-dev.13)

Package `dev.aerolith.gas` (no Minecraft imports) and the glue in `dev.aerolith`:

| File | Job |
|---|---|
| `gas/GasGrid.java` | The gas model. Staggered grid, semi-Lagrangian advection, **implicit pressure** (Helmholtz equation for the excess pressure `q = p - p_atm`, PCG, warm-started), vorticity confinement, buoyancy, heat and smoke tracers. Only the cells that differ from still air (+ margin 3) are stepped. Closed cavities keep mass exactly; gas that leaves the active box into open air is carried off by `relaxFarField`. |
| `gas/GasDomain.java` | A window of whole-metre cells around one nozzle: terrain and craft solid masks, `inject` along the jet path, `trap`/`releaseTrapped` for a covered mouth, `follow`/`shift` to move with a craft. Currently a **cube**, `DEFAULT_SIZE = 24`. |
| `GasWorld.java` | Per level: one `Entry` (domain) per nozzle key. Server thread samples terrain and craft blocks and decides "mouth covered"; the step itself runs on 1–3 background threads (`POOL`) and is read back a call later. Budget `budgetMillis` (summed expected cost per tick). Step every `TICKS_PER_STEP = 2` ticks. |
| `GasWorld.snapshot`, `GasTelemetry.java`, `GasOverlay.java` | The in-game overlay (`/aerolith gas on|off`): crosses for cells with pressure/vacuum/heat, the domain box, a green/red cross at the outlet, a panel with numbers. Costs nothing when nobody has it on. |
| `api/AerolithApi.simulateGas / forgetGas / setGasBudgetMillis / gasStats` | The public API. Juno calls it from `dev/juno/engine/EngineGas.java` (blockage, wear, burst, back-heating, hull load). |

Juno side (separate repo, working clone `~/.cache/juno-work/juno-github`, owner's copy `~/Projects/Juno-main`):
`EngineGas` (wear above `RATED_PASCALS = 400 000` Pa, burst at wear >= 1, `level.explode(.., NONE)`), `EngineThermal`
(heat, glow, cut-off; fully reversible), config `gasSimulation`, `gasBudgetMillis`, `blockedNozzleExplosion`,
`engineThrustMultiplier`.

## Measured, and how much to trust it

Unit tests: `GasGridTest` 11/11 and `GasDomainTest` 7/7 (mass conservation, pressure rise in a closed cavity, symmetry,
window shift, vacuum), Juno `EngineGasTest` 3/3. Live on the harness (anchored craft, nozzle pointing down over a
pad): open nozzle, no pressure and no wear; nozzle against terrain, pressure 2.3 then `Engine burst … (nozzle walled
in)` within about a second; nine nozzles in a cluster, no budget refusals. Cost of one nozzle over a pad: about 7–9 ms
of CPU per step on a worker, 13 824 active cells, 0.0–0.2 ms on the server thread. Benchmarks (`GasBenchmark`, single
thread, ms per 50 ms tick, jet against a wall): 24³ about 3–6, 32³ 13–15, 48³ 40–60, 64³ 150–210.

**Known gaps, none hidden:**
1. A nozzle covered by a block **of the craft itself** (e.g. an iron block under the nozzle, harness `JUNO_PLUG=1`)
   does not burst: pressure stays 0.00. Terrain at the mouth works. `GasWorld.simulate` decides `covered` from
   `domain.terrain | domain.craft` in the cell 0.6 m beyond the outlet; the craft mask apparently does not hold that
   block (suspect `sampleCrafts` skipping it, or the outlet cell being the plug's cell). Not found yet.
2. Wear is only from overpressure and lives in memory (lost on reload). No wear from run time, no burn-through.
3. Not looked at in a live game: hull push from gas, back-heating, a long flight, many ships.
4. `GasWorld` has no tests of its own (needs a level); the glue is only exercised by the harness.

## The task: launch pads

The owner looked at the overlay (`/aerolith gas on`) and noted that **the simulated territory is small for a launch pad**. It is: 24×24×24
blocks, outlet a quarter of the way in along the jet. Outside the box nothing is computed, and gas that reaches the
edge is carried off by the atmosphere, so a flame trench or a wide pad spills out of it. Raising the cube is not the
answer: cost grows with the number of active cells (24³ about 8 ms, 48³ about 50 ms).

The owner's design wishes for pads (from earlier in the conversation, not yet built): materials with heat resistance
(a bad pad is physically destroyed, via config), a gas vent (flame trench) and a water deluge system (abstract tank
versus real water in the world is still undecided: ask). The gas model must stay **realistic**; do not tune physics to
look smooth. Engines are started by the red button / remote channel, never by a redstone block.

### Plan, in order (each step ends with numbers and, where it can, a live check)

1. **Rectangular, per-nozzle sized domain.** DONE and checked live. `GasDomain` has `nx, ny, nz` (cube
   constructor kept). `GasWorld.simulate` probes every 20 ticks (`solidAhead`: the axis plus a ring of eight rays 55
   degrees off it, so a trench or a burnt-through crater under the nozzle does not hide the pad) and switches between
   the open-air cube 24³ and the pad box 40×16×40 (short along the jet; outlet 4 cells from the back edge, 12 to the
   floor). Switch on within 12 m ahead, off beyond 18 m; a change drops the gas and starts from still air; it logs
   `Gas domain is now …`. The overlay panel shows the box. Tests: two new ones in `GasDomainTest` (indexing/placement;
   a jet on a pad reaches 11 cells out symmetrically). Cost, `GasBenchmark.priceOfAPad` (single thread, one 0.1 s step =
   two ticks): 24³ 3.6–4.2 ms, 40×16×40 8.0–8.2 ms, 48×16×48 11.5 ms, 64×16×64 21–22 ms, the same for 1 or 9
   injectors. In the live harness the pad box took 7–15 ms of worker CPU per step with 12 000–16 000 active cells.
2. **One shared domain per cluster.** DONE and checked live (nine engines, 3x3 at 2 m, over a pad: "9 nozzles in 1
   boxes", the box 40x16x40 stable for 320 ticks, no refusals). `GasWorld` now has `Member` (one per nozzle key) and
   `Group` (one `GasDomain`, many members). `simulate()` only notes the jet and returns the member's last result;
   `GasTicker` (a `ServerTickEvent.Post` listener) calls `GasWorld.flush()`, which groups, samples terrain and crafts,
   decides which mouths are covered and submits one worker step per group. The pure parts live in
   `gas/GasLayout` (`cluster`, `dimensions`; tested in `GasGroupingTest`): outlets within 10 m share a box, a box never
   spans more than 30 m between outlets, never more than 72 cells a side or 70 000 cells. A group keeps its domain and its
   gas while most of its nozzles stay together, so engines that start one by one or one that bursts do not wipe the plume.
   **The walls of a box are shared out among its nozzles by distance** (each wall goes to the nearest outlet), because
   Juno applies the walls of every nozzle it asks about; giving all of them the same list would push the hull N times.
   Trapped (covered-mouth) gas is per nozzle, kept in `Member.trapped`. `GasStats` gained `groups`.
3. **Cost guard for the larger domain.** (Not done.) If the shared domain does not fit the budget, coarsen (2 m cells; `GasGrid`
   already takes the cell size `h`) rather than refuse. Measure with `GasBenchmark` for the shapes above first.
4. **The pad itself** (materials, vent, deluge) only after 1–3 and after asking the owner the open question above.
5. **Smarter volume** (the owner's idea: do not compute what is behind a wall). What is already true: the solver
   steps only the active cells, so calm air behind a wall costs nothing as long as no gas gets there. What is not: the
   active region is one **bounding box** (`GasGrid.activeBox()`), so a thin wall-jet disc or an L-shaped plume pays
   for the whole box around it (measured 12 096 to 16 000 cells stepped on a pad where far fewer differ from calm
   air). Two ways to improve, in this order of payoff: (a) block-sparse activity (e.g. 4³ blocks with an active flag,
   iterate only those, in advection, tracers and the PCG matvec); (b) size the box from the open space that is
   reachable from the outlet (flood fill over non-solid cells, capped), so a trench gets a long thin box and a room
   exactly the room. Do not mark cells that are merely far away as solid: that would turn the open boundary into a
   wall and build false pressure. Measure first how many cells really differ from calm air.
6. Fix known gap 1 whenever convenient; it matters for ships, less for pads built from world blocks.

Acceptance for 1–3: unit tests for the new shapes (mass conservation, window shift, symmetry still hold), the
benchmark table updated, and a live harness run with the overlay showing the box over a pad (screenshot).

## How to build and run (the traps)

* JDK 25: `export JAVA_HOME=$HOME/.cache/aerolith-port-env/jdk25`. Offline Gradle: `./gradlew … --offline --max-workers=2`.
* `cargoBuild` is broken here (`rustc -vV` fails). Always pass `-x cargoBuild`. The natives are already built under
  `build/cargo/{x86_64-unknown-linux-gnu,x86_64-pc-windows-gnu}/release/`.
* **A jar for players needs the Windows library**: `./gradlew jar -PwindowsNatives -x cargoBuild -x cargoBuildWindows`.
  Without `-PwindowsNatives` the jar has only the Linux `.so` (this happened once; check with
  `unzip -l build/libs/aerolith-*.jar | grep natives`). The Rust code has not changed since 0.4.19.
* `--tests` goes with the `test` task: `./gradlew test -x cargoBuild --tests 'dev.aerolith.gas.*'` (not with `jar`).
* After building Aerolith, copy it to `~/.cache/juno-work/juno-github/libs/aerolith-0.4.20-mc26.3.jar` before
  building Juno (`./gradlew build --offline`).
* Harness: `~/.cache/juno-work/harness`, `./run.sh <name>` starts a server and a Vulkan client (3–5 minutes). Its
  `server|client/mods/{juno,aerolith,leafrender}.jar` are symlinks to the build outputs; never rebuild a jar during a
  run. Useful env: `JUNO_ENGINE=15 JUNO_DOWN=1 JUNO_ANCHOR=1 JUNO_PAD_GAP=2 JUNO_ENGINES=9 JUNO_PLUG=1 JUNO_GASOVL=1
  JUNO_SHOTAT=80,140 JUNO_LIMIT=260 JUNO_H=40 JUNO_VX=0 JUNO_VY=0 JUNO_EDGE=1 JUNO_WARM=100 JUNO_CREW=0`. Screenshots land in
  `client/screenshots`; convert to JPEG before reading them (the PNG may not decode). The engine is switched on through
  `RemoteRedstoneSystem.setChannelPower(...)`, the same call the red button makes.
* `gasruns.sh` / `gasruns2.sh` there run the four standard scenarios (open, terrain-blocked, plugged, nine nozzles).

## Findings worth keeping

* **Juno does not ask about every nozzle every tick.** `EngineExhaust.beforePhysics` rotates through the engines under
  Aerolith's per-level ray budget and only calls `EngineGas.step` for those that got rays: with nine engines, four are
  asked about per tick. A first version that counted a nozzle as firing for 2 ticks saw a group of 4, injected only
  those, and reshaped the box (losing the gas). Now `FIRING_TICKS = 8`, and `refresh()` recomputes a nozzle's outlet and
  axis from its craft's current pose at flush time (a craft that moved since the nozzle was last asked about would
  otherwise be placed where it was). Consequence: a nozzle that stops stays in the gas for up to 8 ticks (0.4 s).
* Live cost on this shared dev machine is about 2 to 3.5 times the isolated benchmark: one nozzle on a pad 7 to 15 ms
  per step (bench 8), nine nozzles in one 40x16x40 box 14 to 30 ms per step with 25 000 cells active (bench 8). Over the
  16 ms the budget allows per step, the group is skipped for a step now and then (`skipped=1`), by design.

* Under the default Juno config the jet **burns through** a 3-block stone pad in about two seconds (the harness
  config used earlier had `exhaustBreaksBlocks=false`; the file is deleted between runs, so the default applies).
  Any logic that looks straight down the axis therefore breaks on a real pad within seconds. The first version of the
  pad probe did exactly that.
* Environment variables do not survive between shell calls; export them in the same command as `./run.sh`.
* Nine engines now share one box, but that box is fully active (25 000 cells) and costs 14 to 30 ms a step live; the
  budget (16 ms a step) is hit now and then. Block-sparse activity (step 5) and coarse cells (step 3) are the next limits.

## Rules that bite

* All world access on the server thread only; the worker may touch a domain only while its `Future` is running.
* Thrust and positions in `double`, the shader in `float`. Do not "fix" physics to smooth a symptom.
* The atmosphere: height grows as width^1.5; the planet is 400 384 blocks; the config migrates itself
  (`configVersion`). Do not change it as a side effect.
* Report outcomes faithfully: failing tests with output, skipped steps said as skipped.
