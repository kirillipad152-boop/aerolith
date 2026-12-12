# Park and restore a physical craft

This is stricter than the legacy Craft Assembler recovery. Pin the craft and
release the Tow Staff (or set `CraftHandle.setAnchored(true)` through a
server-side addon once the craft is parked). Aim for upright and aligned to the
Minecraft grid, including a 0°, 90°, 180°, or 270° heading. An operator can then
use `/aerolith dephysicalize <craft>`.

An addon should invoke `AerolithApi.tryDephysicalize(level, craft, actor)` on the
server thread in response to an explicit parking/restore action, rather than
calling it every tick. Read `result.status()` for the reason if it fails.
`result.position()` identifies the destination cell when applicable. It keeps
the existing craft ownership, interaction permissions, and NeoForge block
placement vetoes. A null actor uses NeoForge's Minecraft fake player; integrations
acting for a player should pass that player so their permissions are enforced.

- The attitude may be at most 2° from upright + a Y quarter-turn, and no block
  center may move more than 0.125 blocks to land exactly on the grid.
- Occupied or unloaded destinations are refused. Blocks only replace air.
- Block states are rotated using the block's vanilla or mod-provided rotation;
  block entities keep their saved data and inventory. Fields that encode an
  *absolute world position* in custom addon data are not interpreted or rewritten.
- Additional mass stored only in Aerolith and loose water/lava in the plot
  prevent conversion rather than being silently lost. Waterlogged block states
  transfer as blocks. Vanilla rules and ticks resume after a successful conversion.
