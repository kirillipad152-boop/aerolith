# Mass readout and optional flooded compartments (MC 26.3)

`/aerolith mass <entity>` reports the mass used by the server and the center of mass in both local and world coordinates. Local coordinates use the centers of blocks, just like `CraftHandle.setAdditionalMass`. A player nearby can append `mark` to show a brief private particle marker at the current world center. An opaque wall may hide it. The add-on equivalent is `CraftMass.read(handle)`. It never forces a physics step. It distinguishes the time of the read from the most recently published native pose (which can be old or unavailable). A pose clock is not a timestamp for loading or inventory changes. Registered additional mass can represent fuel, cargo or ballast; the engine cannot identify those categories from kilograms. Riders and ordinary unregistered inventory contents are not counted in the readout. Loose plot fluids are not automatically turned into a load.

## Flooding

Ordinary Minecraft hulls retain existing buoyancy. An add-on may register an intact rectangular air room that has one designated hatch or other breachable wall block:

```java
var min = new BlockPos(-1, 0, -1);
var max = new BlockPos(1, 1, 1);       // 3 × 2 × 3 interior, 18 m³
var inlet = new BlockPos(-2, 0, 0);   // one adjacent wall block
boolean installed = CraftFlooding.track(craft, min, max, inlet, 0.5);
var state = CraftFlooding.sample(craft, min); // null if not registered
double drained = CraftFlooding.pump(craft, min, 1.0); // returns m³, never below zero
```

Operators can use this without an add-on. Pass plain signed **local** integer coordinates:
```text
/aerolith flood track <craft> -1 0 -1 1 1 1 -2 0 0 0.5
/aerolith flood status <craft> -1 0 -1
/aerolith flood pump <craft> -1 0 -1 1.0
/aerolith flood untrack <craft> -1 0 -1
```
* Supply inclusive local coordinates; the interior must be empty and each face must be watertight according to Aerolith. Register on the server thread after assembly settles. Rooms must not overlap; at most 4 per craft, at most 8 blocks per side and 256 m³ per room. A validated fill rate is in (0, 100] m³/s.
* Breaking/opening the inlet exposes the room **only if it now communicates with the exterior**. Filling begins when the inlet center is actually under Minecraft water in an already-loaded chunk, in a dimension with water density > 0. A completely dry or unloaded inlet adds no water. Volume increments on submitted 0.05-s physics steps, not on every wall-clock or game tick. Large backlogs don't generate a sudden flood.
* The same submerged-volume and center-of-buoyancy integration as ordinary hulls applies the remaining air fraction. A repair stops ingress but preserves water already admitted; a pump can restore displacement. A disabled/repaired room does not double-count the native sealed-cavity force. This is a **lost-buoyancy** model: no extra ballast mass, sloshing, trapped-air compression, variable head, or visible fluid blocks are simulated. The declared rate is a gameplay calibration, not a hydraulic calculation.
* Config and filling persist in craft NBT and a complete room can follow a split. Inserting a block/liquid into the interior, or losing a second non-designated wall, drops that room's model and immediately returns it to the normal hull rules. Others continue independently. When explicitly untracking a room, its stored flood state is discarded. Pump before strict dephysicalization; a craft holding virtual floodwater cannot be converted to ordinary blocks while retaining that state.
* Helpers do not load water chunks, scan inventories, or alter ordinary collision/drag/CCD. A sealed registered room does no world water lookup. Only hull edits rescan its small shell. Flooding is not an add-on authorization check; enforce permissions in your add-on before allowing a player to pump or change registration.
