# Experimental craft operations for Minecraft 26.3 add-ons

These are server-thread Aerolith APIs. Juno (or another add-on) chooses when
to authorize staging or docking, which blocks and ports participate, and
how to present feedback to the player. No add-on is changed by this branch.

## Staging: separate a set of craft cells

```java
var detached = AerolithApi.stage(craft, localCellsInStage, actor);
if (detached.isEmpty()) {
    // Refused. Do not spend a decoupler charge or discard the old stage.
    return;
}
var stage = detached.get();
// The two crafts start on the same local grid, without an artificial kick.
```

- Select offsets in the original craft's coordinates; neither shape is
  re-centered or teleported. Original UUID and offset mapping stay valid.
  The new craft receives its own UUID and plot. All instantaneous rigid-body
  point velocities continue from the original translation and rotation
  (`v + ω × r`), including linear velocity or impulses applied before a new
  pose was published. Mass and inertia are rebuilt from both actual shapes.
- Both pieces must have a connected solid hull. Block states, block entity
  data and per-block extra mass follow the blocks. Allocate loose fluid
  cells explicitly; any fluid stranded outside its piece's bounds refuses
  the split. Keep both halves of a door, bed, or double chest on one piece.
  A moving piston cannot be moved. Add-ons must keep their own multiblock
  invariants and handle persistent state stored outside moved block entities.
  Ordinary scheduled block ticks, external entities and gas domains are not
  transplanted.
- The craft must already be simulated, unanchored, and not held by a tow
  staff, directly ridden, being rebuilt, or linked to another craft. Undo
  an active dock first. An add-on may use `CraftStageEvent` to veto a
  partition and `CraftSplitEvent` to rebind its engines or controllers.
  Pass the initiating player for player actions; `null` is reserved for
  trusted server-side automation. A spawn veto leaves the original intact.
- This call may wait for an in-flight physics step and allocates new plot
  storage. Call on an actual staging request, never each tick. An add-on
  that wants a kick can apply equal and opposite impulses at one common
  world point after a successful split. This feature does not move riders
  to a new craft or automate any ignition.

## Other operations

- [Craft-to-craft docking](craft-docking-api.md) reports alignment and
  relative speed at ports, then creates a live constraint if accepted.
  Docking joins the physics, not the two plot inventories or block payloads.
- [Flight instruments](flight-telemetry.md) are cached accepted observations,
  not a second simulation. Display stale values as stale.
- [Dephysicalization](dephysicalize.md) restores a parked, aligned craft
  into ordinary Minecraft blocks using an obstruction/protection check.
  This is different from craft-to-craft docking.
