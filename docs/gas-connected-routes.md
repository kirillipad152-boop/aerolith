# Connected gas passages (experimental)

On a wide open pad the planner still uses the original geometric fast path. For an
asymmetric impact region, it can now extend the grid around a corner or into a
branch. The extension follows face-connected empty voxels, not a diagonal or an
imaginary path between endpoints. An included box is only part of the grid: the
actual terrain mask and solver still determine whether gas can get through it.

The extra search starts on the fluid side of impact, within a three-cell-deep
band. Its maximum length is 28 face steps; there are at most 768 queued air
cells and 2,048 terrain reads (including bank checks) in the additional search.
Past the straight-arm region it follows passages with nearby banks, rather than
growing into an open field. Adjacent 4×4 footprint tiles are coalesced and
padded by one voxel to keep walls in the solver. On a work or subvolume limit,
the planner falls back to the original shaft/arms, without a partially
searched, direction-biased extra branch. The unchanged limits are 16
subvolumes in the overlay, 64 cells per axis and 96,000 cells in the bounding
grid. There is no promise to resolve a long labyrinth, a broad room, or a
descending staircase that leaves the search band.

A closed Minecraft door or trapdoor now seals its grid cell; an open one no
longer seals it. This is intentionally a voxel approximation: an open panel
does not baffle flow sideways at sub-block scale. A door update is picked up at
ordinary terrain refresh and geometry replan intervals, not synchronously with
redstone. Gas that already passed a door can persist after it closes.

Regression cases: straight channel, 12+12-block elbow, open/sealed gate,
branch and disconnected pocket, coordinate translation/reflection, work
limits, and unchanged ten-source flat-pad planning. One native comparison
holds the exact open grid in place on both runs and changes only two wall
voxels. The dedicated-server test `aerolith:gasroutedcorneropenswithdoor`
creates the blocks and changes an iron door while the source is active, then
checks a server player's motion ten blocks down the second leg.
