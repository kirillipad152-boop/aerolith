# Flight instruments API

Add-ons such as Juno can read one authoritative frame for a HUD, instruments,
or a flight recorder. Read from the server thread (for example, in
`AerolithEvents.StepListener` or during a block entity tick). No chunk load or
additional native simulation is triggered.

```java
var sample = craft.flightTelemetry();
long now = serverLevel.getGameTime();
if (sample == null || sample.ageTicks(now) > 3) {
    // No accepted pose for this body, or its last pose is old.
    // Mark the instruments stale instead of displaying invented motion.
} else {
    double speed = sample.speedMetersPerSecond();
    var attitude = sample.orientation(); // local -> world, this quaternion is a copy
    var angularVelocity = sample.angularVelocityRadiansPerSecond(); // world axes
    var ambient = sample.ambientWind(); // wind vector and air density for that physics step
    double g = sample.estimatedLoadFactorG(); // NaN if not yet available
    // Update the add-on's instruments or black box.
}
```

- `ageTicks` counts from submission to the worker, so a recently applied
  pose can already be old. `acceptanceAgeTicks` counts from application. Both
  use game ticks, not wall time. Multiple reads of the same accepted frame
  return the same immutable object; use `step()` to avoid duplicate logs.
- Sleeping craft may go many ticks without a new pose. `asleep()` describes
  the last accepted pose, not a prediction about whether the body will wake.
  Anchored, removed, client-side, and not-yet-sampled bodies return null.
- The estimated g-load is a one-step average at the center of mass, based on
  velocity change after subtracting world gravity. Collisions, impulses,
  drag, and simulation limits can affect the value, but substep peaks and
  loads elsewhere on the craft are not measured.
  It is unavailable on the first watched sample without history, after
  setting velocity or moving the center of mass, after missing pose records
  while asleep, or if the body is rebuilt. Read about once per second or
  more often to keep optional velocity history warm. A flight recorder can
  keep the timestamp and retain any unavailable acceleration as unknown.
- This is not a launch safety check. Use `AerolithApi.sampleWind` for current
  ambient conditions at a specific position, not a historical flight frame.
