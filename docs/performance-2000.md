# Performance validation: 2,048 interacting crafts

This documents the first (gas) pass. For the later proven collision change, see
[dense contact test on a dedicated server](dense-contact-server.md).

A craft is one native rigid body and one Minecraft entity. A craft may own thousands
of compound shape boxes, aerodynamic surfaces, or its own ticking plot.
"2,048 bodies" is therefore not a collision or CPU budget. Measure separately:
the number of awake bodies, the number of active contact pairs, the largest connected
group, hull complexity, loaded plot chunks, and active gas grid cells.

## Reproduce

1. **Native contacts.** Build a release test executable and keep CPU affinity and
   the number of workers fixed across revisions. Run three or more independent
   samples, alternating baseline and candidate. For example, from `native/`:
   ```sh
   AEROLITH_THREADS=4 PILE_ROUNDS=3 PILE_TICKS=128 PILE_SPACING=1.34 \
     cargo test --release --locked bench_interacting_crafts -- --ignored --nocapture
   AEROLITH_THREADS=4 PILE_ROUNDS=3 PILE_TICKS=128 PILE_SPACING=1.00 PILE_BUDGET_MS=35 \
     cargo test --release --locked bench_interacting_crafts -- --ignored --nocapture
   ```
   The first scene is staggered stacks with periodic nudges. The second brings
   columns together to exercise large connected contact groups. The benchmark checks
   body retention and finite poses, and reports awake records, active contacts,
   connected group sizes and wall-time percentiles. Gathering contact statistics is
   outside the timed interval. The default `PILE_BUDGET_MS=0` removes the wall-clock
   deadline for comparison; 35 ms matches the default server deadline. Run
   `AEROLITH_PROFILE=1` separately, not when collecting comparable timings.
2. **Dedicated server.** Run `tools/bench_contact_server.py --help` for the
   setup. Use the same Java 25, Minecraft 26.3 and NeoForge 26.3.0.118 install
   in two disposable, empty worlds. Test one JAR at a time. The fixture assembles
   2,048 one-block crafts in 256 columns of eight, checks the count, then measures
   falling, impacts and settling for 200 natural server ticks. Creation and
   world/chunk warmup are excluded. This does not measure observer-client rendering,
   network throughput, loaded player traffic or simultaneous gas simulation.
3. **Gas.** Use `tools/GasStepBench.java` against each build and compare wall-clock,
   native pressure/advection timings, and output. Include stationary dry and wet
   domains, moving terrain/craft masks, and widely distributed sources. Mask
   churn and source-layout scaling are different workloads from solving pressure.
4. **Regression checks.** Run the Rust tests, Gradle tests and Minecraft GameTests.
   Do not compare tests that use different collision tolerances or skip simulated
   steps. Never include a Linux-only local build in a release.

## Read the numbers correctly

- 20 TPS means under 50 ms of main-thread work per tick. The entire server, its
  other mods, world generation and players share that budget.
- Aerolith may let the Minecraft tick continue while a long native step is still
  in flight. Compare `server.tick` (whole measured window), `server.native-step`,
  `server.grace`, `server.late` and `server.apply`. A successful TPS result alone
  does not prove that the simulator completed a step on each tick.
- `/tick query` reports a rolling window (100 samples in the test setup).
  It is useful for tail behavior but not a replacement for the full-window
  `server.tick` count. Check saves, world reloads, sustained flight, and several
  watching players separately before committing to a capacity for a live server.
- Rapier's dense constraint solving is the main native cost in the contact
  fixture. Separate contact groups can go to separate workers. One dense group
  has shared bodies and synchronization costs; the total count alone does
  not predict its tail latency. Try several values of `AEROLITH_THREADS` on
  the target host; leave cores for Minecraft, and don't generalize from one run.

## Observations on the test host

The baseline was commit `321e05d87eb111ef482bb1f5740d68d136689f83`.
Native comparisons used Rust 1.100.1, Linux x86-64 on an AMD EPYC 9V74 cloud
host. Game runs used Java 25.0.2. These are development tests, not capacity
figures for other hosts.

- With the deadline disabled and four workers, the staggered-stack fixture
  reported 2,048 awake bodies, a median of 1,792 active craft contact pairs,
  and groups of eight. Medians of four runs gave a p95 of **18.4 ms baseline
  versus 18.3 ms experimental candidate**. This does not establish a general body solver
  speedup. Worker count and wall-clock variance matter.
- At spacing 1.00, a single connected group contained all 2,048 bodies. With
  six workers and the normal 35 ms deadline the two candidate runs each had a
  median of over 12,000 contact pairs. The experimental candidate's median per-tick time
  was **57–60 ms** and p95 was **82–112 ms** (reference: median **58–62 ms**,
  p95 **81–83 ms**). The deadline bounds refinement, not the whole operation;
  mandatory collision detection, integration and constraint work can exceed
  it. This case **does not meet** the 50 ms physics budget.
- With stage profiling enabled for the staggered stack, about **3.7–4.5 ms**
  per tick was in constraint work, compared with about **0.8–1.3 ms** in broad
  phase and **0.4–0.7 ms** in narrow phase. Optimizing just broad or narrow
  phase cannot deliver a 100x improvement. Experimental body changes, including
  a dense-pair CCD cache and early neighboring-envelope checks, were not kept:
  they did not show a reliable gain on the dedicated server or in dense contacts.
- The retained patch accelerates gas setup and expands the measurements. The
  rigid-body solver path, substep frequency, convergence budget, collision
  tolerance, CCD, gravity, friction and drag are unchanged.

### Behavior parity

The change passed 89 Rust tests (seven opt-in benchmarks excluded), 52 Gradle
tests, and the 94 required Minecraft GameTests on Linux. An additional
single-worker, deadline-disabled JNI check compared the complete stepped pose
records of 64 and 256 interacting crafts over 96 driven ticks. The SHA-256
fingerprints matched bit-for-bit against the published baseline in both cases.
Eight gas scenario fingerprints also match; see [gas validation](gas-performance-validation.md).
These are controlled parity checks, not a proof of bitwise identity in all
worlds or under time-dependent solver deadlines.

```sh
# Compile once; substitute each test JAR in the Java classpath and diff TRACE lines.
javac -proc:none -cp "$jar" -d build/contact-trace tools/CubeRaftsBench.java
AEROLITH_THREADS=1 AEROLITH_TICK_BUDGET_MS=0 \
  java --enable-native-access=ALL-UNNAMED -Daerolith.verifyTrace=true \
  -cp "build/contact-trace:$jar" dev.aerolith.CubeRaftsBench 96 64 256
```

The next bottlenecks to measure independently are constraint setup/solution for
the largest connected island, plot block-entity and chunk ticking with complex
crafts, save/load stalls, packet traffic for watching players, and concurrent
active gas grids. There is deliberately no promise that an arbitrary scene of
2,048 large, spinning, powered or mutually constrained builds will match this
one-block result.

## Dedicated-server result for the retained patch

Same fresh Minecraft 26.3 / NeoForge 26.3.0.118 settings, four physics workers,
and CPU affinity. These runs waited two seconds while frozen after assembly
before resetting timers. The test excluded clients and concurrent gas loads.

| Whole benchmark window | Published baseline | Retained patch |
| --- | ---: | ---: |
| Craft count after window | 2,048 | 2,048 |
| Craft entities in the floor region after window | 512 | 512 |
| Whole server tick, mean | 4.783 ms | 5.273 ms |
| Whole server tick, max | 91.731 ms | 60.389 ms |
| Native step, mean | 5.080 ms | 5.631 ms |
| Completed native steps counted | 200 | 199 |
| Late physics ticks | 0/200 | 1/200 |

A light one-block craft scene can fit the average tick budget on this host,
but a single paired native/server run in a virtualized environment is not
evidence of a whole-server speedup. It does not change the large connected
group result above.
