# Gas performance validation (Minecraft 26.3)

Scope: the local gas simulation and the server-thread grouping that precedes it.
These numbers do not estimate Minecraft MSPT or TPS, and they do not mean 2,048
independent full-resolution gas grids can step at once.

## What changed

- Outlet clustering caches per-group extents and looks only in neighboring
  spatial buckets for large batches. The oldest eligible group still wins,
  regardless of bucket traversal order. The inclusive distance, extent, and
  member ordering rules are unchanged.
- The gas grid compares unchanged wall mask bytes in groups; changed or
  non-binary input still follows the original zero/nonzero rule.
- The six-direction wall stencil reuses each cell's fluid flag. The open-air
  boundary and outer relaxation layer are marked together. For a full region
  with at most one continuous solid run per x row, every fluid cell can reach
  an x boundary, so the open-air flood queue is unnecessary. Other shapes
  still use the full connectivity search; sealed cavities remain sealed.
- Grid size, time step, solver iteration limits, pressure tolerance, and gas
  worker budget were not reduced.

## Reproduce

Run the candidate version of these benchmark main classes against both the
baseline (branch head `321e05d`) and candidate JARs. This requires Java 25 but
doesn't boot Minecraft.

```sh
jar=build/libs/aerolith-0.4.27.jar
javac -proc:none -cp "$jar" -d build/gas-bench tools/GasLayoutBench.java tools/GasStepBench.java
java -Xms384m -Xmx384m -cp "build/gas-bench:$jar" GasLayoutBench
AEROLITH_THREADS=1 java --enable-native-access=ALL-UNNAMED -cp "build/gas-bench:$jar" GasStepBench
# Optional: select individual scenes for repeated runs.
AEROLITH_THREADS=1 java --enable-native-access=ALL-UNNAMED -cp "build/gas-bench:$jar" GasStepBench idle-walls moving-walls
```

Local baseline/candidate measurements used Java 25.0.2, Rust 1.100.1, Linux
x86-64 on a cloud AMD EPYC 9V74, single-thread CPU time, and separate JVM runs
alternating releases on the same core. The binaries were loaded into the
standalone benchmark, not distributed as release JARs. Clustering timings are
medians of three JVM runs per build (eight warm-up and 13 measured calls per
scene); gas step timings are medians of five JVM runs per build (32 warm-up,
64 measured steps per scene). Compare values on your own hardware when sizing
a real server.

| Outlet clustering, 2,048 outlets | Baseline CPU ms | Candidate CPU ms |
| --- | ---: | ---: |
| Dispersed, 2,048 groups | 57.215 | 2.950 |
| Clusters of 32, 64 groups | 18.009 | 6.947 |
| Dense, one group | 16.305 | 2.712 |

| Gas step scene | Baseline work CPU ms | Candidate work CPU ms |
| --- | ---: | ---: |
| Free | 3.196 | 3.201 |
| Pad | 3.393 | 3.881 |
| Wet pad | 4.865 | 5.668 |
| Mouth | 3.312 | 3.392 |
| Moving window | 2.012 | 1.949 |
| Large wet pad (up to 90,112 cells) | 26.252 | 24.800 |
| Firing, walls move on every step | 25.190 | 25.466 |
| Idle, walls move on every step | 3.373 | 1.341 |

The robust gains here are in regrouping and rebuilding moving wall geometry
without a plume. Active gas results were mixed (the pressure solve accounts
for most CPU time), not evidence of a universal speedup. Work includes mask
commit, injecting gas or water, stepping the grid, and collecting wall
loads, but not world queries or Minecraft network/plot time.

Clustering hashes and all eight gas SHA-256 fingerprints were unchanged.
Gas fingerprints cover pressure solver statistics, ordered wall loads,
evaporation, and four snapshots of every cell's density, pressure, heat,
smoke, and three velocity components. The Rust test checks open-air and
relaxation masks against a direct graph search across simple, sealed and
cut-out geometry; Java tests compare group order to the original search
and check walls and gas behavior.
