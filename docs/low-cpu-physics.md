# Low-CPU experiment: preserve the physical model

The 2,048-craft dense impact scene is deliberately harsher than a single
typical add-on craft. On the experimental baseline with two pinned logical
CPUs and one physics worker, two dedicated Minecraft 26.3 / NeoForge .118
runs averaged 97.9–106.9 ms per completed native step during the first
60 server ticks; 95–102 of 200 ticks finished without accepting a physics
step. All 2,048 crafts remained. These are native-step measurements, not
Minecraft MSPT or a promised minimum hardware configuration.

The included water-grid optimization first checks the aggregate bounds of
occupied water tiles. If that box cannot intersect the craft's sweep,
individual tile checks are unnecessary. If it might, the old per-tile
predicate runs unchanged. A temporarily oversized aggregate can only cause
extra work; it cannot affect buoyancy, drag, collision shapes or the
integration step. Rust regression tests check equality across tile
replacements/removals. The ignored microbenchmark can be run with
`cargo test --manifest-path native/Cargo.toml --release --locked bench_dry_water_queries -- --ignored --nocapture`.
It isolates one query and does not measure overall server performance.

Experiments that replayed narrow-phase inputs from a per-collider cache or
cached contact sort keys did not produce a dependable improvement on the
restricted dedicated-server runs and were not kept. Collision precision,
time step, and solver settings are unchanged. More work is required before
promising stable 20 physics steps per second for one dense group on low-end
hardware.
