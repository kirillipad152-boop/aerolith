# Client mesh extraction benchmark (no display required)

From the repository root with Java 25 and the normal development dependencies:
```sh
./gradlew -I tools/client-mesh/bench.gradle clientMeshRegression clientMeshBench
```

The benchmark seeds 1, 16 and 256 clean sections with synthetic prebuilt layer entries, then calls the actual production `CraftMesh.extract`. It checks the original layer counts and order fingerprints and reports median thread CPU time and itemized Java thread allocation across seven warmed measurement windows. It does not measure FPS, GPU upload/draw, geometry tessellation, Minecraft server time or all-client allocations. For an A/B use an identical JDK, machine, CPU affinity and heap; copy the tool into both worktrees and run the benchmark alone on the unmodified baseline.

The separate candidate regression supplies a test-only empty shadow plot. It checks edit and relight deferral, rebuilding after budgets reset, stable old snapshots, and section-boundary invalidation of the light probe list. It does not boot a graphical client or test rendered pixel output.
