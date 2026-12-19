# Local Minecraft wind and supported sleep (experimental)

Independent per-dimension switches; both are **off by default**, server-thread only, and not saved.

| Operator command | Add-on API |
| --- | --- |
| `/aerolith wind local on\|off` | `AerolithApi.setLocalWindEnabled(level, enabled)`, `isLocalWindEnabled(level)` |
| `/aerolith wind support on\|off` | `AerolithApi.setSupportedWindSleep(level, enabled)`, `isSupportedWindSleep(level)` |

**Local wind.** `getWind(level)` stays the undisturbed, dimension-wide vector. `sampleWind(level, position)` returns local exposure and density. For a given submitted physics step a craft receives one local vector sampled at its last accepted center of mass, used by both the free-flight and the contact paths. Telemetry retains the vector belonging to its accepted pose; do not use a stale pose as a new weather reading. In vacuum the sample is still zero. Disabling the switch restores the dimension-wide behavior.

Three collision-shape probes look twelve blocks upwind from the sample and two points 0.6 blocks to either side. A nearby loaded obstruction reduces that ray's contribution toward 15%; it fades to fully exposed at twelve blocks. Weights are 1/2, 1/4, 1/4. A missing chunk is not loaded and supplies no shelter. Changes to walls are visible on the next sample. In this mode **weather** is projected onto the plane perpendicular to the local gravity, without inventing a direction where the projection vanishes. The direction of operator-specified fixed wind is not projected.

This is an explicit gameplay approximation: no turbulence solve, wake from moving craft, spatially varying wind across a single large hull, biome simulation or long-distance obstacle mesh. Each active craft costs up to three short rays per submitted step; benchmark dense outdoor scenes before turning it on permanently.

**Supported sleep.** Changing wind normally wakes a sleeping craft. In supported mode the engine first tries to prove the new wind can be held statically, including its torque. It requires an already sleeping, enabled, dry body with one collider, four static near-horizontal solver contacts (maximum normal tilt 0.0058°, solved in the measured contact plane rather than treating it as flat), no other active contact, live joint, throttle, queued load or uncertain shadow geometry. The effective friction at every actual contact is respected. The engine constructs reactions balancing all three force and moment components and rejects results near the slip or tip boundary. It checks gravity alone and with uncapped panel loads; any scaled drag between these loads is also supported. A failed check uses normal wake behavior. This is not an anchor, a velocity cutoff or a reduction of integration accuracy. Water arrival, dynamic impact, impulses and removal of support retain their usual wake paths. Ships in a stack or on a slope do **not** qualify. This models static rest; do not expect bit-identical microscopic settled coordinates to a continuously reawakened numerical solver when this option is on.
