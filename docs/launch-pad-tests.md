# Launch pad: what was measured

Measured in a live game (a Linux client and server of the development harness, four cores shared between them, so frame
times are pessimistic). One firing engine is 120 kg/s at about 3000 m/s unless said otherwise; a pad is a slab of
17 x 17 x 3 blocks under the nozzle, 2 blocks below it; each run is 15 seconds of firing; about a dozen blocks of every pad
are removed at ignition by the ignition shock, which is not heat. Nothing here was run on Windows.

## Pad materials: blocks left of 867, 15 s of firing

| Pad | Engines | Water | Blocks left | Note |
|---|---|---|---|---|
| stone | 1 | none | 822 | the centre block under the nozzle sees tens of MW/m2 |
| dirt | 1 | none | 815 | the soil that comes away flies as debris |
| refractory concrete | 1 | none | 854 | one block under the nozzle begins to ablate at the end |
| stone | 1 | 4 nozzles, 480 kg/s | 824 | failures 146 against 269 without |
| stone | 9 | none | 655 to 666 | three runs |
| stone | 9 | 4 nozzles, 480 kg/s | 680 to 700 | a few percent better |
| stone, with the block budget (40 a second) and the wall jet | 9 | none | 647 | failures 471 against 1200 to 2000 before the budget |
| stone, same | 9 | 4 nozzles, 480 kg/s, film on the craft too | 691 | 12 blocks of the craft are wetted |
| dirt, same | 1 | none | 766 | 70 blocks torn up by the flow, 10 flown as debris |
| refractory concrete | 9 | none | 855 | |
| refractory concrete | 9 | 4 nozzles, 480 kg/s | 855 | same: the pad does not burn either way |

The ignition shock no longer takes blocks out of a pad made of refractory concrete or steel: all 867 blocks stood
after ignition in every refractory run (855 before the pad materials had a pressure rating of their own).

Water cannot save a stone pad from the direct hit of the plume (tens of MW/m2 at the centre against 2 to 6 MW/m2 that a
water film carries); the material does.

## Water in the gas

| Case | Water sprayed | Steam made | Heat taken from the gas |
|---|---|---|---|
| stone pad, 9 engines, 4 nozzles | 480 kg/s | 140 to 210 kg/s | 370 to 540 MW |
| refractory pad, 9 engines, 4 nozzles | 480 kg/s | 210 to 340 kg/s | 540 to 890 MW |
| 2 nozzles built into the craft, 1 engine | 240 kg/s | 75 to 120 kg/s | 190 to 320 MW |

On a pad that does not burn away, 50 to 70% of the water evaporates; on a stone pad, which burns, about 10%.

## Noise

Level at the craft, 2 m from the nozzles, rms, dB re 20 micropascal (source taken at 5 m at the nearest):

| Case | Level |
|---|---|
| 1 engine | 167 |
| 9 engines | 176 |
| 9 engines, water 0.44 of the exhaust mass flow | 174 |
| 1 engine, 2 nozzles on the craft (water twice the exhaust) | 161 (6 dB off, the most water can take) |

Nine engines add 9 dB to one (9.5 expected), water takes off up to 6 dB (2.6 expected at 0.44, 6 at 2). Glass breaks at
peaks of 2 kPa; at 40 m nine engines reach 3 kPa.

## Flame deflector in the gas simulation (stairs of cubes, 45 degrees)

| Case | Pressure at the nozzle | Peak pressure on a wall | Flow away |
|---|---|---|---|
| open pad, flat | 105 Pa | 546 Pa | 242 kg/s |
| open pad, ramp | 107 Pa | 436 Pa | 157 kg/s |
| trench 3 wide, flat bottom | 112 Pa | 999 Pa | 134 kg/s |
| trench 3 wide, deflector | 111 Pa | 548 Pa | 137 kg/s |
| trench 7 wide, flat bottom | 108 Pa | 943 Pa | 175 kg/s |
| trench 7 wide, deflector | 102 Pa | 524 Pa | 207 kg/s |

A staircase turns the jet with no special rule; in a trench it takes about 45% off the pressure on the walls.

## Shear of the gas along the ground

The gas simulation caps the speed of the gas and does not carry the momentum of the fast core of a plume, so the shear it
reports on a wall is small (0.47 Pa mean and 0.74 Pa at the peak within 2 to 6 blocks of the plume, 0.001 Pa at 14 to 18).
What tears loose soil and sand is taken from the momentum of the jet instead: a jet that meets the ground gives its thrust
to a wall jet that spreads out along it, thickens in proportion to the distance, and so falls in speed as 1/r:

    u = sqrt(F / (2 pi 0.1 rho)) / r        shear = 0.5 rho Cf u^2        Cf = 0.004

| Distance from where the jet meets the ground (one 360 kN engine) | Shear |
|---|---|
| 5 m | about 46 Pa |
| 10 m | about 11 Pa |
| 20 m | about 2.9 Pa |
| 60 m | about 0.3 Pa |

Thresholds at which the ground lets go: sand 0.15 Pa, gravel 2, soil 4, snow 1; stone and the rest are not moved by the
flow. One engine thus takes soil out to about 17 m and sand to about 50 m. A dirt pad under one engine lost 70 blocks to the
flow in 15 s (in addition to those that failed from heat).

## Cost of the gas (Aerolith 0.4.22, Rust solver, one thread)

| Box | Java 0.4.20 | Rust |
|---|---|---|
| 24 cubed, free jet | 7.3 ms | 7.8 ms |
| 48 cubed, jet on a plate | 87 ms | 55 ms |
| 64 cubed, free jet | 267 ms | 107 ms |
| pad 40 x 16 x 40 | 12.8 ms | 8.6 ms |

Nine engines over a pad, live: 1.7 to 7 ms a step with the Rust solver, 14 to 30 ms with the Java one.

## Frames in the test client, 95th percentile of the frame time

| Case | Before the block budget | With it (40 blocks a second, batches four times a second) |
|---|---|---|
| refractory pad, 9 engines | 73 ms | 73 ms |
| stone pad, 9 engines | 240 to 320 ms | 67 to 69 ms |
| stone pad, 9 engines, water | 270 to 550 ms | 89 ms |
| dirt pad, 1 engine | 64 ms | 60 ms |

Before, a stone pad lost 1000 to 2000 blocks in 15 s, 8 a tick, and the client rebuilt the chunks of the pad on every
frame. Now failed blocks wait in a queue and go in batches four times a second, at most `padMaxBlocksPerSecond` (40)
of them; flying blocks are limited to 10 a second and 32 alive; the break particles are on one block in eight.

## Flying debris hitting a craft

Debris used to be thrown away from the nozzle, which for the block right under a vertical jet is straight up into the
nozzle: it burst an engine on one hit, and the energy of that hit was worked out from steps that jump when the hull pushes a
block aside. Now a torn-out block goes along the ground, away from where the jet meets it (a block right under it picks a
side), and the speed of an impact is never taken above 40 m/s: no engine burst from debris in the last runs.

Natural debris of a dirt pad hit the craft 6 times in one run. A controlled throw (a block of dirt at 25 m/s at the nozzle
of a craft, two throws): 2 impacts, permanent damage to the engine 0.43 (about 0.21 an impact; 1.0 bursts it), no burst.
An impact hands over the block's momentum as a push on the craft, breaks a block that is too weak for the energy
(glass at 12 kJ, an iron block at 200 kJ), and damages a nozzle or chamber at 1 per 2 MJ.

## Noise, shaking and the view

A craft that is free to move is pushed at random by the noise (a share of its weight at most); a craft that is anchored to
the ground is held and does not move. Every player gets a shake of the view from the noise at their head: nothing below
110 dB, all of it at 160 (the server sent 1.00 in every run with nine engines or one engine on a craft near the player; the
shake is drawn by the client with a small tremor of pitch, yaw and roll and was not seen in a screenshot). It is switched
off with `acousticCameraShake`.

## Water film on the blocks of crafts

Nozzles built into a craft wet the blocks of that craft that their cone reaches; nozzles of the world wet crafts that are in
their cone, on the blocks that can be seen from the nozzle. In a run with two nozzles on a craft beside the engine's
nozzle, 2 blocks of the craft had a film; with four nozzles of the world 12. The film takes heat from the plume's hit
as it takes it on a pad: 2.6 MJ for each kilogram that evaporates.

## Not measured or not done

- Water is free: it comes from nowhere; tanks and the cost are for someone else.
- The wall jet formula is for a jet that meets a flat surface head on; in a trench or at a slant it overstates the shear.
- The new blocks (refractory concrete, steel plate, flame deflector stairs, deluge nozzle) were looked at in a client in one
  screenshot of a showcase platform: textures, the stair shapes and the nozzle model draw correctly.
- Frame times are from a client and a server on the same four cores, with builds running beside them: absolute numbers are
  pessimistic, the ratios are what counts.
- Nothing was run on Windows; the Minecraft GameTests were not run.
