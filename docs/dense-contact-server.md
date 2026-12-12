# Dense contact test on a dedicated Minecraft server

The isolated Rust benchmark does not include Minecraft's entity ticking, pose
application, plots, chunk management, native handoff, or missed physics ticks.
The primary comparison here ran on a standalone **Minecraft 26.3 / NeoForge
26.3.0.118** dedicated server, with Java 25.0.2 and four Aerolith physics
workers. This is a follow-up to the gas and body benchmarks in
[performance-2000.md](performance-2000.md), on the same base commit `321e05d`
plus the previously delivered gas changes.

## What changed

The colored solver now prepares sufficiently large batches of two-body SIMD
constraints in parallel. Tasks read the same bodies and contact manifolds and
fill disjoint, preassigned output rows. Their output order, contact coloring,
constraint iteration order, per-body solver math and reduction order do not
change. The code only uses this path where there are at least 512 SIMD batches
and more than one worker. Smaller cases and the ordinary non-colored path use
sequential assembly.

The patch does not change substeps, tolerances, solver budgets, contact
prediction or CCD, or the material parameters. Experimental fixed-team
synchronization and velocity-reduction changes were not retained: they did not
produce a reliable server improvement. An AVX2-only build did not show a clear
additional win on this server and is not required or distributed.

## Workload and readings

The scene assembles 2,048 one-block crafts into eight layers across 16 by 16
adjacent columns. The benchmark fixes chunks, warms the world with the scene
frozen, then runs 200 ordinary server ticks with falling, impacts and settling.
It separately snapshots counters in the first 60 ticks, when impact dominates.
Setup is excluded. No players or concurrent gas simulation are present.

A separate instrumented dedicated-server run verified that this layout creates
**one connected contact component containing all 2,048 crafts**. One sampled
step in that component had **6,799 active craft-to-craft pairs**; shared contact
with the floor does not count towards connectedness.

| Dedicated 26.3 results | Reference 1 | Reference 2 | Parallel assembly 1 | Parallel assembly 2 |
| --- | ---: | ---: | ---: | ---: |
| Mean native step, first 60 server ticks | 82.904 ms | 87.440 ms | 69.324 ms | 66.158 ms |
| Recorded native steps, first 60 server ticks | 29 | 28 | 33 | 35 |
| Late physics ticks, first 60 server ticks | 30 | 31 | 26 | 24 |
| Mean native step, whole window | 28.294 ms | 32.281 ms | 22.781 ms | 23.318 ms |
| Late physics ticks, whole window | 37/200 | 45/201 | 30/201 | 27/201 |

One case can include the next server tick between the scheduled marker and the
console query. All four runs retained all 2,048 craft entities. The native
step averaged about **20% less time in the first 60 server ticks** across the
two comparisons, not 20% higher Minecraft TPS. The dense scene still misses
physics steps. Moving the solver to a worker can keep server MSPT low even
while physics is behind; do not infer physics throughput from server TPS alone.

## Reproduce

Use the launcher in [performance-2000.md](performance-2000.md). Start each
invocation in a fresh disposable server directory, set
`AEROLITH_BENCH_SCENE=dense AEROLITH_THREADS=4`, and alternate reference and
candidate JARs on the same machine. The JSON result has overall and impact
counters, final body count and floor reach. Run topology verification separately
with `AEROLITH_PROFILE=1 AEROLITH_CONTACT_PROFILE=1`; it checks that the full
component really formed and is not part of the timing comparison.

For a **behavior check**, launch the same scene with
`AEROLITH_BENCH_VERIFY=1 AEROLITH_TICK_BUDGET_MS=0` and add
`-Daerolith.syncPhysics=true` to Java before its launcher argument file.
The script freezes the server at a deterministic checkpoint and hashes every
craft's position, quaternion and SI velocities from Minecraft entity data.
Match step count before comparing hashes. This mode is for correctness,
not speed: it deliberately waits for full physics work and removes the
wall-clock refinement deadline.

## Exact state and regression results

A dedicated server advanced the 2,048-craft scene by exactly 32 synchronous
physics steps per build with refinement deadlines disabled. The sorted
Minecraft position, quaternion and velocity records of all 2,048 crafts had
the **same SHA-256**, `43cfe51449d55322a7579d42732ef1d3c5da368f64bfd313d139795a8587f865`.
The separate 640-body driven native trace also matched for all sampled steps.
The final build passed 89 Rust tests, 52 Gradle tests and 94 required Minecraft
GameTests. These are checks on the tested scenes, not a proof of universal
determinism under wall-clock-driven budgets.

The final Gradle-built portable JAR was also loaded and verified in a
separate instrumented dedicated-server run. Its largest group included all
2,048 crafts, with 6,614 active
craft contact pairs in the peak snapshot.

## Six-worker check

On eight allowed logical CPUs, six physics workers were also tested:
the reference versus candidate averaged 69.5 versus 60.4 ms per
native step during impacts, with 34 versus 25 late ticks over the whole
window. This is one pair on this host; the default worker policy is unchanged.

A separate candidate run with eight physics workers on nine allowed logical
CPUs averaged 75.0 ms per native step during impacts and had 31
late ticks over the whole window. This is a hardware-specific capacity
check, not a paired comparison or a new default.
