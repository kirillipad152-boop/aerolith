# Mechanical joints for Minecraft craft (experimental)
Use `dev.aerolith.api.MechanicalJoints` on the owning level's **server thread** to articulate two independently simulated bodies. No new block is registered. An add-on provides the in-game hinge/slider block, interaction, ownership checks, and any saved assembly recipe. Like docking, links are temporary; add-ons should retain a link for the installation rather than retrying every tick.

```java
// a and b are active CraftHandles, 1.75 blocks apart on X in this example.
// Positions are local to THESE craft, not world positions or plot BlockPos.
Vec3 aMount = new Vec3(0.875, 0, 0), bMount = new Vec3(-0.875, 0, 0);
Vec3 axle = new Vec3(1, 0, 0);  // unit direction in craft a; orientation follows it
var result = MechanicalJoints.tryAttach(level, a, aMount, b, bMount, axle,
        MechanicalJoints.Hinge.limited(Math.toRadians(-25), Math.toRadians(65)));
if (result.status() == MechanicalJoints.Status.ATTACHED) {
    MechanicalJoints.Link link = result.link().orElseThrow();
    // Keep the token. link.release() later detaches without applying an impulse.
}
```

- **Unrestricted hinge**: `Hinge.free()`. **Limited hinge**: signed stops in radians, each between -π and π; interval must include zero and allow nonzero travel. All three relative translations and both sideways rotations remain constrained. The initial angle is zero even if the craft have different orientations.
- **Suspension**: `new Suspension(-0.25, 0.45, 20_000, 2_000)`. Relative translation of body B along A's axis is the one free degree of freedom; its orientation relative to A stays fixed. Signed travel stops are metres from the capture pose, in [-8, 8] and must include zero. The restoring spring uses a force-based Rapier motor in N/m (0 < k ≤ 1e9) and the damper N·s/m (0 ≤ c ≤ 1e8). `Suspension.DEFAULT` means ±0.5 m, 20,000 N/m, 2,000 N·s/m. Tune these to the in-game mass. A freely spinning wheel needs a separate hub craft and a hinge, not a second constraint between the same pair.
- **Installation**: each local mount must fall in its own hull bounding box expanded by 0.75 blocks. Their fresh world positions must be at most 0.25 m apart. The midpoint becomes the common pivot with zero installation error (no teleport); place anchors coincident for a precise pivot. Max relative anchor speed 1.5 m/s, max relative spin 0.5 rad/s. Place colliders without interpenetration: craft-to-craft and terrain collisions remain enabled.
- **Lifecycle**: `MechanicalJoints.isLinked(craft)` includes fixed docking links. `AerolithApi.isDocked(craft)` only counts actual docks. Linking is refused for anchored craft, self-links, mixed levels, and cycles (including paths through fixed docks); trees with several attachments are allowed. Release, body rebuild, anchoring, removal or unloading invalidates the affected tokens. A linked assembly cannot be staged or relocated as if its members were independent. No automatic reattachment or joint persistence.
- **Solver scope**: stops are numerical constraints, not mathematical zero-error clamps at every instant. There are no break thresholds, axle friction, powered rotation or permanently terrain-mounted joints in this API. New joints keep both bodies in the regular solver island, never the independent free-flight shortcut; they add real constraint work. There is no promised joint count or tick rate on a given CPU.
- **Tests**: dedicated Minecraft GameTests `mechanicalhingepivotsandstops` and `mechanicalsuspensiondeflectsandreturns`; native `cargo test --locked articulation`; opt-in release microbenchmark `cargo test --release --locked articulation_pairs -- --ignored --nocapture` (128 disjoint driven pairs, not whole-server MSPT).

For an ordinary **paced**, installed NeoForge dedicated server (separate from GameTestServer), run
`tools/joint-server/run.sh CANDIDATE.jar INSTALLED_SERVER NEW_TEST_DIRECTORY` with JDK 25.
It drives 32 pairs via a tiny external add-on, checks all 16 hinges and 16 springs, then removes
links by explicit detach, anchoring and entity removal. It writes per-tick angles/travel in
`joint-trajectory.csv` with a result in `joint-harness.txt`; it does not modify an existing world.
