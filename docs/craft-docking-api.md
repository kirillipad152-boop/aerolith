# Experimental craft-to-craft docking

This is a fixed physical joint between two live craft, not the existing
operation that puts a craft's blocks back in the world. The plots, blocks,
owners, passengers, and entity identities stay separate. The add-on chooses
which ports exist, verifies that its player or automation may operate both, and
chooses limits for any actual capture. No permissions are inferred by the math.

```java
var portA = new Docking.Port(localPointA, outwardA, upA);
var portB = new Docking.Port(localPointB, outwardB, upB);
var preview = AerolithApi.sampleDocking(level, craftA, portA, craftB, portB);
// Drive your in-game indicators from the preview; do not make a capture decision from it.
var outcome = AerolithApi.tryDockCrafts(level, craftA, portA, craftB, portB, Docking.Limits.DEFAULT);
outcome.link().ifPresent(link -> rememberForLaterUndock(link));
```

All calls and link access are on the server thread. Preview never waits for a
physics step; use it for indicators, not authorization. Capture waits for an
outstanding step and remeasures both ports from current native poses and
velocities, including an impulse issued since publication. The two outward
normals must face each other, and the two up axes must match. The full frame
angle includes roll about the docking axis. Relative speed is the length of
the **point** velocity difference (includes angular motion). Positive closing
speed means moving toward the other port; moving away can still pass a low
speed limit if the add-on intentionally requests capture.

Capture does not pull the craft together or snap their orientation. Inside
the capture window, the joint locks the current relative pose and shares
subsequent forces and momentum through the normal solver; any small residual
gap stays. Both hulls retain their normal contacts, including with each other.
A connected group can have more than two craft but cannot have a redundant
cycle of rigid joints. Release leaves both craft with their current motion and
does not apply a separation impulse; an add-on can choose to apply one.

Links are live-only, not a save format. A native-body rebuild, craft removal,
level unload or engine reset releases affected links. This includes anchoring
a live craft and world changes that re-create its rigid body. Use the link's
`isEngaged()` or `AerolithApi.isDocked(craft)` to update add-on state. An add-on
that wants automatic re-capture after a reload should persist its own port
metadata and request a new capture after both craft are live and aligned.
