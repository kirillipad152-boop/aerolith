//! One block is one meter. The pose is the craft reference origin; linear velocity is at its COM.
//! Each 50 ms tick has four steps of motion, or one for slow supported bodies or isolated vacuum coasts.
//! COM motion defaults to 80 m/s; rotation is bounded by 30 rad/s and by the spin at which the farthest
//! corner would turn at 80 m/s.

use std::collections::BTreeMap;
#[cfg(test)]
use std::collections::HashMap;
use std::num::NonZeroUsize;
use std::sync::LazyLock;

use rapier3d_f64::na::{Quaternion, Translation3, UnitQuaternion};
use rapier3d_f64::prelude::*;
use rapier3d_f64::rayon::{ThreadPool, ThreadPoolBuilder};

use contacts::{Contacts, FrictionGrid, Solids};
use crafts::Crafts;
use environment::Environment;

mod bridge;
mod contacts;
mod crafts;
mod docking;
mod environment;
mod fluids;
mod free_flight;
mod wind_rest;
mod gas;
mod gas_bridge;
#[cfg(test)]
mod tests;

type Vec3 = Vector<f64>;
type Pos = Point<f64>;
type Pose = Isometry<f64>;
type Result<T> = std::result::Result<T, Fault>;

#[derive(Debug)]
enum Fault {
    Argument(&'static str),
    State(&'static str),
    Jni(jni::errors::Error),
}

const MAX_BODIES: usize = 16_384;
// Up to four boxes and six exterior faces per box, plus one thrust point, per hull block.
const MAX_BOXES: usize = 1_048_576;
const MAX_SURFACES: usize = 2_097_152;
// One mass record for every shape of every block: up to four of a million blocks.
const MAX_PARTS: usize = 4_194_304;
// Eight boxes for every block of a chunk section.
const MAX_TERRAIN_TILE: usize = 32_768;
const MAX_WATER_TILE: usize = 4096;
const MAX_TERRAIN: usize = 262_144;
const MAX_WATER: usize = 262_144;
const MAX_WORLD_COORD: f64 = 32_000_000.0;
const MAX_LOCAL_COORD: f64 = 1024.0;
const MAX_MEDIUM_SPEED: f64 = 1000.0;
const SUBSTEPS: usize = 4;
const TICK: f64 = 0.05;
/// Bodies move in steps of this length whether the engine looks for contacts once a tick or every time.
#[cfg(test)]
const DT: f64 = TICK / SUBSTEPS as f64;
/// Slower than this (m/s, any point), bodies in contact are simulated in whole ticks. Coming down on something at this
/// speed means less than 5 cm of overlap before the solver sees it.
const CALM_SPEED: f64 = 1.0;
/// Contacts are solved until an iteration changes the relative velocity at none of them by more than this (m/s), or so
/// many times. A light body under a thousand times its weight takes a few dozen, most take one.
const CONTACT_TOLERANCE: f64 = 0.003;
const MAX_ITERATIONS: usize = 200;
/// Keep enough sweeps for a decent contact solve even when the engine is overloaded.
const MIN_ITERATIONS: usize = 16;
static TICK_BUDGET: LazyLock<f64> = LazyLock::new(|| {
    std::env::var("AEROLITH_TICK_BUDGET_MS")
        .ok()
        .and_then(|v| v.parse::<f64>().ok())
        .filter(|ms| ms.is_finite())
        .map_or(0.035, |ms| (ms / 1000.0).clamp(0.0, 10.0))
});

fn next_sweeps(sweeps: usize, spent: f64, budget: f64) -> usize {
    if budget == 0.0 {
        MAX_ITERATIONS
    } else if spent > budget {
        (sweeps - sweeps / 4).max(MIN_ITERATIONS)
    } else if spent < budget * 0.7 {
        (sweeps + sweeps / 8 + 1).min(MAX_ITERATIONS)
    } else {
        sweeps
    }
}

struct Sweeps(usize);

impl Default for Sweeps {
    fn default() -> Self {
        Self(MAX_ITERATIONS)
    }
}

/// The deepest a resting contact is pressed in by what it carries, in metres.
const CONTACT_SAG: f64 = 0.002;
/// Fewer awake bodies than this are faster done by one thread than handed around.
const MANY: usize = 48;
const GRAVITY: f64 = 9.81;
const DEFAULT_SPEED: f64 = 80.0;
// The diagonal of the entire representable flight space per tick. Faster requests cannot traverse any farther.
const WORLD_TRAVEL_SPEED: f64 = 2.0e9;
const MAX_SPIN: f64 = 30.0;
/// Predict ordinary contacts locally; fast linear motion also uses a continuous sweep.
const SOFT_CCD: f64 = DEFAULT_SPEED * TICK / SUBSTEPS as f64;
/// A contact nearer than this has been made; Rapier's own prediction distance.
const TOUCHING: f64 = 0.002;
const STATE_LEN: usize = 13;
/// A body handle, its state, and whether it is asleep.
#[cfg(test)]
const RECORD_LEN: usize = STATE_LEN + 2;

#[derive(Clone, Copy)]
struct BoxShape {
    center: Pos,
    half: Vec3,
}

impl BoxShape {
    fn parse(values: &[f64], max_coord: f64, max_half: f64) -> Result<Self> {
        bound(
            values[..3].iter().copied(),
            -max_coord,
            max_coord,
            "box center out of range",
        )?;
        bound(
            values[3..6].iter().copied(),
            0.001,
            max_half,
            "box half extent out of range",
        )?;
        Ok(Self {
            center: Pos::from(vec3(values)),
            half: vec3(&values[3..]),
        })
    }

    fn collider(self, friction: f64, restitution: f64) -> Result<ColliderBuilder> {
        bound([friction], 0.0, 10.0, "friction out of range")?;
        bound([restitution], 0.0, 1.0, "restitution out of range")?;
        Ok(
            ColliderBuilder::cuboid(self.half.x, self.half.y, self.half.z)
                .translation(self.center.coords)
                .friction(friction)
                .friction_combine_rule(CoefficientCombineRule::Min)
                .restitution(restitution)
                .active_hooks(ActiveHooks::MODIFY_SOLVER_CONTACTS),
        )
    }
}

#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
enum SurfaceKind {
    Face,
    Foil,
    Thrust,
    /// A foil whose angle of attack the pilot's pitch stick changes.
    Elevator,
    /// A foil that turns the craft about its vertical axis.
    Rudder,
    /// A foil that rolls the craft: those on opposite sides of the centre of mass move opposite ways.
    Aileron,
    /// A foil that every craft has set by one lever, for more lift and more drag.
    Flap,
}

impl SurfaceKind {
    fn is_foil(self) -> bool {
        !matches!(self, Self::Face | Self::Thrust)
    }

    fn is_control(self) -> bool {
        matches!(
            self,
            Self::Elevator | Self::Rudder | Self::Aileron | Self::Flap
        )
    }
}

#[derive(Clone, Copy)]
struct Surface {
    kind: SurfaceKind,
    point: Pos,
    direction: Vec3,
    magnitude: f64,
}

impl Surface {
    fn parse(s: &[f64; 8]) -> Result<Self> {
        let kind = match s[0] {
            0.0 => SurfaceKind::Face,
            1.0 => SurfaceKind::Foil,
            2.0 => SurfaceKind::Thrust,
            3.0 => SurfaceKind::Elevator,
            4.0 => SurfaceKind::Rudder,
            5.0 => SurfaceKind::Aileron,
            6.0 => SurfaceKind::Flap,
            _ => return Err(Fault::Argument("unknown surface kind")),
        };
        bound(
            s[1..4].iter().copied(),
            -MAX_LOCAL_COORD,
            MAX_LOCAL_COORD,
            "surface point out of range",
        )?;
        let max = if matches!(kind, SurfaceKind::Thrust) {
            1.0e9
        } else {
            4096.0
        };
        bound([s[7]], 0.0, max, "surface magnitude out of range")?;
        let mut direction = vec3(&s[4..]);
        let scale = direction.amax();
        if scale == 0.0 {
            return Err(Fault::Argument("surface direction must be nonzero"));
        }
        direction = (direction / scale).normalize();
        if kind.is_foil() {
            if direction.z.abs() > 1.0e-6 {
                return Err(Fault::Argument(
                    "foil normal must be perpendicular to the local +Z chord",
                ));
            }
            direction.z = 0.0;
            direction.normalize_mut();
        }
        Ok(Self {
            kind,
            point: Pos::from(vec3(&s[1..])),
            direction,
            magnitude: s[7],
        })
    }
}

struct Craft {
    id: i64,
    handle: RigidBodyHandle,
    boxes: Vec<BoxShape>,
    /// Sealed interior cavity boxes that displace water for buoyancy without colliding or adding interior drag.
    cavity_boxes: Vec<BoxShape>,
    /// Opt-in displacement correction only (empty for all ordinary bodies).
    flood_corrections: Vec<(BoxShape, f64)>,
    surfaces: Vec<Surface>,
    /// Indices in surface order, so powered substeps visit only the engines.
    thrusters: Box<[usize]>,
    /// Equivalent forces at the area centroids in uniform air, for pure translation only.
    translation_surfaces: Vec<Surface>,
    shadow: Option<fluids::Shadow>,
    air_loads: Vec<fluids::AirLoad>,
    frozen: Option<RigidBodyVelocity>,
    dock_count: usize,
    local_wind: Option<Vec3>,
    last_sampled_wind: Vec3,
    throttle: f64,
    /// How far the flaps are down, from 0 to 1.
    flaps: f64,
    angular_target: Vec3,
    thrust_leverage: f64,
    /// The farthest any point of the hull is from its center of mass.
    radius: f64,
    /// Half the thickness of its thinnest box. Moving less than this between steps it cannot pass through anything.
    thin: f64,
    max_speed: f64,
    /// The safety limit of its spin: no corner faster than `DEFAULT_SPEED` from rotation alone.
    max_spin: f64,
    /// The mass of the hull's own parts, as it was built; mass added later is combined with it.
    dry_mass: MassProperties,
    /// Forces during the coming tick and where they act: what stands on the craft.
    loads: Vec<(Vec3, Option<Pos>)>,
    /// Whether it was awake at any point of the tick being simulated.
    moved: bool,
}

// More expensive topology sampling is opt-in and separate from comparisons of tick cost.
static PROFILE_CONTACT_GRAPH: LazyLock<bool> =
    LazyLock::new(|| std::env::var_os("AEROLITH_CONTACT_PROFILE").is_some());

/// Where a tick goes, printed to stderr every 100 ticks when AEROLITH_PROFILE is set. Off by default.
#[derive(Default)]
struct Profile {
    enabled: Option<bool>,
    ticks: u32,
    forces: std::time::Duration,
    pipeline: std::time::Duration,
    broad: std::time::Duration,
    narrow: std::time::Duration,
    solve: std::time::Duration,
    islands: std::time::Duration,
    rest: std::time::Duration,
    flight: std::time::Duration,
    wakes: u32,
    free_one: usize,
    free_four: usize,
    solver_steps: usize,
}

/// Shared by all worlds; leave cores for both the server tick and the client render thread.
pub(crate) static WORKERS: LazyLock<Option<ThreadPool>> = LazyLock::new(|| {
    let threads = std::env::var("AEROLITH_THREADS")
        .ok()
        .and_then(|v| v.parse::<usize>().ok())
        .map_or_else(
            || std::thread::available_parallelism().map_or(1, |n| n.get().saturating_sub(2).clamp(1, 8)),
            |n| n.clamp(1, 8),
        );
    if threads == 1 {
        return None;
    }
    ThreadPoolBuilder::new()
        .num_threads(threads)
        .thread_name(|i| format!("aerolith-physics-{i}"))
        .build()
        .ok()
        .filter(|pool| pool.current_num_threads() > 1)
});

thread_local! {
    /// Only the calling thread, for work that is not worth waking others for.
    static ALONE: Option<ThreadPool> =
        ThreadPoolBuilder::new().num_threads(1).use_current_thread().build().ok();
}

fn with_workers(bodies: usize, work: impl FnOnce() + Send) {
    match &*WORKERS {
        Some(pool) if bodies >= MANY => pool.install(work),
        _ => ALONE.with(|pool| match pool {
            Some(pool) => pool.install(work),
            None => work(),
        }),
    }
}

#[derive(Default)]
struct World {
    profile: Profile,
    sweeps: Sweeps,
    /// Bodies or colliders were added, removed or replaced since the last tick, so the engine has to look at them once.
    dirty: bool,
    crafts: Crafts,
    terrain: BTreeMap<i64, Vec<(BoxShape, ColliderHandle)>>,
    terrain_count: usize,
    water: fluids::WaterGrid,
    starts: Vec<(RigidBodyHandle, Pos, UnitQuaternion<f64>, f64, f64)>,
    flight_bounds: Option<(Vec3, Vec3)>,
    flight: free_flight::Flight,
    last_wind: Vec3,
    support_wind_sleep: bool,
    environment: Environment,
    fluid_scratch: fluids::Scratch,
    pipeline: PhysicsPipeline,
    bodies: RigidBodySet,
    colliders: ColliderSet,
    contacts: Contacts,
    islands: IslandManager,
    broad_phase: BroadPhaseMultiSap,
    narrow_phase: NarrowPhase,
    impulse_joints: ImpulseJointSet,
    docks: BTreeMap<i64, docking::Dock>,
    multibody_joints: MultibodyJointSet,
    ccd: CCDSolver,
}

impl World {
    /// A box is its center, half extents, friction (-1 for a grid) and restitution.
    /// Mass boxes supply center, half extents and density independently of contact geometry.
    fn add_body(
        &mut self,
        id: i64,
        state: &[f64],
        boxes: &[f64],
        friction_cells: &[f64],
        masses: &[f64],
        surfaces: &[f64],
    ) -> Result<()> {
        self.add_body_with_cavities(id, state, boxes, friction_cells, masses, &[], surfaces, &[])
    }

    /// Like [`Self::add_body`], plus mass added to the hull's own (`extra`, see [`Self::set_extra_mass`]) and sealed
    /// interior air cavity prisms (`cx, cy, cz, hx, hy, hz`).
    fn add_body_with_cavities(
        &mut self,
        id: i64,
        state: &[f64],
        boxes: &[f64],
        mut friction_cells: &[f64],
        masses: &[f64],
        extra: &[f64],
        surfaces: &[f64],
        cavities: &[f64],
    ) -> Result<()> {
        if self.crafts.len() >= MAX_BODIES {
            return Err(Fault::State("world body limit reached"));
        }
        if state.len() != STATE_LEN || !state.iter().all(|x| x.is_finite()) {
            return Err(Fault::Argument(
                "state must contain exactly 13 finite doubles",
            ));
        }
        bound(
            state[..3].iter().copied(),
            -MAX_WORLD_COORD,
            MAX_WORLD_COORD,
            "body origin out of range",
        )?;
        let q = Quaternion::new(state[6], state[3], state[4], state[5]);
        let scale = q.coords.amax();
        if scale == 0.0 {
            return Err(Fault::Argument("state quaternion must be nonzero"));
        }
        let pose = Pose::from_parts(
            Translation3::from(vec3(state)),
            UnitQuaternion::new_normalize(q / scale),
        );
        let boxes = records::<8>(boxes, MAX_BOXES)?;
        if boxes.is_empty() {
            return Err(Fault::Argument("a body needs at least one collider"));
        }
        if friction_cells.len() > MAX_BOXES {
            return Err(Fault::Argument("too many friction cells"));
        }
        // No seams, per-cell friction or bounce to fix. Rapier still runs the hook if the other collider requests it.
        let plain = boxes.len() == 1 && friction_cells.is_empty() && boxes[0][7] == 0.0;
        let boxes: Vec<_> = boxes
            .iter()
            .map(|b| {
                let shape = BoxShape::parse(b, MAX_LOCAL_COORD, MAX_LOCAL_COORD)?;
                let grid = if b[6] == -1.0 {
                    Some(FrictionGrid::read(shape, &mut friction_cells)?)
                } else {
                    None
                };
                let mu = grid.as_ref().map_or(b[6], |g| g.cells[0]);
                let mut collider = shape.collider(mu, b[7])?.density(0.0);
                if plain {
                    collider = collider.active_hooks(ActiveHooks::empty());
                }
                Ok((shape, collider.build(), grid))
            })
            .collect::<Result<_>>()?;
        if !friction_cells.is_empty() {
            return Err(Fault::Argument("unused friction cells"));
        }
        let cavity_boxes: Vec<BoxShape> = records::<6>(cavities, MAX_BOXES)?
            .iter()
            .map(|c| BoxShape::parse(c, MAX_LOCAL_COORD, MAX_LOCAL_COORD))
            .collect::<Result<_>>()?;
        let dry_mass = mass_properties(records::<7>(masses, MAX_PARTS)?)?;
        let extra = records::<7>(extra, MAX_PARTS)?;
        let mass = if extra.is_empty() {
            dry_mass
        } else {
            dry_mass + mass_properties(extra)?
        };
        let surfaces: Vec<_> = records::<8>(surfaces, MAX_SURFACES)?
            .iter()
            .map(Surface::parse)
            .collect::<Result<_>>()?;

        let handle = self.bodies.insert(
            RigidBodyBuilder::dynamic()
                .position(pose)
                .linvel(limit(vec3(&state[7..]), DEFAULT_SPEED))
                .soft_ccd_prediction(SOFT_CCD)
                .additional_mass_properties(mass)
                .build(),
        );
        let boxes: Vec<BoxShape> = boxes
            .into_iter()
            .map(|(shape, collider, grid)| {
                let collider =
                    self.colliders
                        .insert_with_parent(collider, handle, &mut self.bodies);
                if let Some(grid) = grid {
                    self.contacts.friction.insert(collider, grid);
                }
                shape
            })
            .collect();
        if boxes.len() > 1 {
            self.contacts.hulls.insert(handle, Solids::for_hull(&boxes));
        }
        let body = &mut self.bodies[handle];
        body.recompute_mass_properties_from_colliders(&self.colliders);
        let com = *body.local_center_of_mass();
        let thrusters: Vec<usize> = surfaces
            .iter()
            .enumerate()
            .filter(|(_, s)| matches!(s.kind, SurfaceKind::Thrust))
            .map(|(i, _)| i)
            .collect();
        let (thrust_leverage, radius, max_spin) =
            com_geometry(&boxes, &cavity_boxes, &surfaces, &com);
        body.set_angvel(limit(vec3(&state[10..]), max_spin), true);
        let thin = boxes.iter().map(|b| b.half.min()).fold(f64::MAX, f64::min);
        self.dirty = true;
        self.crafts.insert(Craft {
            id,
            radius,
            thin,
            max_speed: DEFAULT_SPEED,
            max_spin,
            moved: false,
            loads: Vec::new(),
            handle,
            shadow: fluids::Shadow::new(&boxes, &surfaces),
            boxes,
            cavity_boxes,
            flood_corrections: Vec::new(),
            translation_surfaces: fluids::translation_surfaces(&surfaces, &[]),
            surfaces,
            thrusters: thrusters.into_boxed_slice(),
            air_loads: Vec::new(),
            frozen: None,
            dock_count: 0,
            local_wind: None,
            last_sampled_wind: self.last_wind,
            throttle: 0.0,
            flaps: 0.0,
            angular_target: Vec3::zeros(),
            thrust_leverage,
            dry_mass,
        });
        Ok(())
    }

    /// Sets the mass added to a body on top of its own: records of center, half extents and density, as for the parts of
    /// `add_body`, none to remove it all. The body keeps its pose and the velocity of every point of it, as when blocks are
    /// added to a moving craft; only the center of mass, the mass and the inertia change. The colliders are untouched, and the
    /// hull's own mass is not added up again: only its colliders and surfaces are walked, to refresh the reach and the
    /// engines' lever (tens of microseconds for a hull of thousands of blocks).
    fn set_extra_mass(&mut self, id: i64, extra: &[f64]) -> Result<()> {
        let extra = records::<7>(extra, MAX_PARTS)?;
        let extra = if extra.is_empty() {
            None
        } else {
            Some(mass_properties(extra)?)
        };
        let craft = self
            .crafts
            .get_mut(&id)
            .ok_or(Fault::Argument("unknown body handle"))?;
        let total = extra.map_or(craft.dry_mass, |extra| craft.dry_mass + extra);
        let body = &mut self.bodies[craft.handle];
        let before = *body.local_center_of_mass();
        body.set_additional_mass_properties(total, false);
        body.recompute_mass_properties_from_colliders(&self.colliders);
        let after = *body.local_center_of_mass();
        let shift = body.rotation() * (after.coords - before.coords);
        match &mut craft.frozen {
            Some(vels) => vels.linvel += vels.angvel.cross(&shift),
            None => {
                let velocity = *body.linvel() + body.angvel().cross(&shift);
                body.set_linvel(limit(velocity, craft.max_speed), false);
            }
        }
        (craft.thrust_leverage, craft.radius, craft.max_spin) =
            com_geometry(&craft.boxes, &craft.cavity_boxes, &craft.surfaces, &after);
        self.dirty = true;
        Ok(())
    }

    fn set_flood_displacement(&mut self, id: i64, values: &[f64]) -> Result<()> {
        let mut next = Vec::new();
        for r in records::<7>(values, 4)? {
            bound([r[6]], -1., 1., "invalid flooded displacement fraction")?;
            next.push((BoxShape::parse(r, MAX_LOCAL_COORD, 4.)?, r[6]));
        }
        let craft = self.crafts.get_mut(&id).ok_or(Fault::Argument("unknown body handle"))?;
        craft.flood_corrections = next;
        // No collider/transform changed. Wake this body, not the global contact-query pipeline.
        self.wake(id)
    }

    fn remove_body(&mut self, id: i64) -> Result<()> {
        self.remove_docks_for(id);
        let craft = self
            .crafts
            .remove(id)
            .ok_or(Fault::Argument("unknown body handle"))?;
        self.dirty = true;
        for collider in self.bodies[craft.handle].colliders() {
            self.contacts.friction.remove(collider);
        }
        self.contacts.hulls.remove(&craft.handle);
        self.bodies.remove(
            craft.handle,
            &mut self.islands,
            &mut self.colliders,
            &mut self.impulse_joints,
            &mut self.multibody_joints,
            true,
        );
        Ok(())
    }

    fn craft_mut(&mut self, id: i64) -> Result<&mut Craft> {
        self.crafts
            .get_mut(&id)
            .ok_or(Fault::Argument("unknown body handle"))
    }

    fn set_active(&mut self, id: i64, active: bool) -> Result<()> {
        let craft = self
            .crafts
            .get_mut(&id)
            .ok_or(Fault::Argument("unknown body handle"))?;
        let body = &mut self.bodies[craft.handle];
        self.dirty = true;
        if active {
            if let Some(vels) = craft.frozen.take() {
                body.set_body_type(RigidBodyType::Dynamic, true);
                body.set_vels(vels, true);
            }
        } else if craft.frozen.is_none() {
            craft.frozen = Some(*body.vels());
            body.set_body_type(RigidBodyType::Fixed, false);
        }
        Ok(())
    }

    fn set_throttle(&mut self, id: i64, throttle: f64) -> Result<()> {
        bound([throttle], 0.0, 1.0, "throttle must be in [0, 1]")?;
        self.craft_mut(id)?.throttle = throttle;
        Ok(())
    }

    fn set_speed_limit(&mut self, id: i64, speed: f64) -> Result<()> {
        bound([speed], 0.0, f64::MAX, "flight speed limit out of range")?;
        let speed = speed.min(WORLD_TRAVEL_SPEED);
        let craft = self.crafts.get_mut(&id).ok_or(Fault::Argument("unknown body handle"))?;
        craft.max_speed = speed;
        if let Some(vels) = &mut craft.frozen {
            vels.linvel = limit(vels.linvel, speed);
        } else {
            let body = &mut self.bodies[craft.handle];
            body.set_linvel(limit(*body.linvel(), speed), false);
        }
        Ok(())
    }

    fn set_linear_velocity(&mut self, id: i64, velocity: Vec3) -> Result<()> {
        bound(velocity.iter().copied(), -f64::MAX, f64::MAX, "flight velocity out of range")?;
        let craft = self.crafts.get_mut(&id).ok_or(Fault::Argument("unknown body handle"))?;
        let velocity = limit(velocity, craft.max_speed);
        if let Some(vels) = &mut craft.frozen {
            vels.linvel = velocity;
        } else {
            self.bodies[craft.handle].set_linvel(velocity, true);
        }
        Ok(())
    }

    fn set_flight_bounds(&mut self, min: Vec3, max: Vec3) -> Result<()> {
        bound(min.iter().chain(max.iter()).copied(), -MAX_WORLD_COORD, MAX_WORLD_COORD, "flight bounds out of range")?;
        if (0..3).any(|axis| min[axis] > max[axis]) {
            return Err(Fault::Argument("invalid flight bounds"));
        }
        self.flight_bounds = Some((min, max));
        Ok(())
    }

    fn set_environment(&mut self, environment: Environment) {
        if self.environment != environment {
            self.environment = environment;
            for craft in self.crafts.values() {
                if craft.frozen.is_none() {
                    self.bodies[craft.handle].wake_up(true);
                }
            }
        }
    }

    fn set_flaps(&mut self, id: i64, flaps: f64) -> Result<()> {
        bound([flaps], 0.0, 1.0, "flaps must be in [0, 1]")?;
        let craft = self.craft_mut(id)?;
        let changed = craft.flaps != flaps;
        craft.flaps = flaps;
        if changed && self.last_wind != Vec3::zeros() {
            self.wake(id)?;
        }
        Ok(())
    }

    fn set_controls(&mut self, id: i64, pitch: f64, yaw: f64, roll: f64) -> Result<()> {
        bound([pitch, yaw, roll], -1.0, 1.0, "controls must be in [-1, 1]")?;
        let craft = self.craft_mut(id)?;
        let target = Vec3::new(-pitch, yaw, roll);
        let changed = target != craft.angular_target;
        craft.angular_target = target;
        if changed && self.last_wind != Vec3::zeros() {
            self.wake(id)?;
        }
        Ok(())
    }

    fn impulse(&mut self, id: i64, impulse: Vec3) -> Result<()> {
        bound(
            impulse.iter().copied(),
            -1.0e15,
            1.0e15,
            "impulse out of range",
        )?;
        let craft = self
            .crafts
            .get_mut(&id)
            .ok_or(Fault::Argument("unknown body handle"))?;
        let body = &mut self.bodies[craft.handle];
        if let Some(vels) = &mut craft.frozen {
            vels.linvel = limit(vels.linvel + impulse / body.mass(), craft.max_speed);
        } else {
            body.apply_impulse(impulse, true);
            cap_velocities(body, craft.max_speed, craft.max_spin)?;
        }
        Ok(())
    }

    fn staff_pull(&mut self, id: i64, impulse: Vec3, orientation: Quaternion<f64>) -> Result<()> {
        bound(
            impulse.iter().copied(),
            -1.0e15,
            1.0e15,
            "impulse out of range",
        )?;
        if !(0.5..=2.0).contains(&orientation.norm_squared()) {
            return Err(Fault::Argument("invalid staff orientation"));
        }
        let craft = self
            .crafts
            .get(&id)
            .ok_or(Fault::Argument("unknown body handle"))?;
        if craft.frozen.is_some() {
            return Ok(());
        }
        let body = &mut self.bodies[craft.handle];
        let error = UnitQuaternion::new_normalize(orientation) * body.rotation().inverse();
        let desired = limit(error.scaled_axis() * 8.0, craft.max_spin.min(3.0));
        // Use world-space inertia so the motor turns different hulls at the same rate without setting their pose.
        let torque =
            body.mass_properties().effective_angular_inertia() * ((desired - body.angvel()) * 0.8);
        body.apply_impulse(impulse, true);
        body.apply_torque_impulse(torque, true);
        cap_velocities(body, craft.max_speed, craft.max_spin)
    }

    fn wake(&mut self, id: i64) -> Result<()> {
        let craft = self
            .crafts
            .get(&id)
            .ok_or(Fault::Argument("unknown body handle"))?;
        if craft.frozen.is_none() {
            self.bodies[craft.handle].wake_up(true);
        }
        Ok(())
    }

    /// Applies a world-space impulse at a world-space point, so an off-center load also torques the craft.
    fn impulse_at(&mut self, id: i64, impulse: Vec3, point: Pos) -> Result<()> {
        bound_impulse(impulse, point)?;
        let craft = self
            .crafts
            .get_mut(&id)
            .ok_or(Fault::Argument("unknown body handle"))?;
        let body = &mut self.bodies[craft.handle];
        if let Some(vels) = &mut craft.frozen {
            // A frozen craft keeps its saved momentum; only the linear part is meaningful there.
            vels.linvel = limit(vels.linvel + impulse / body.mass(), craft.max_speed);
        } else {
            body.apply_impulse_at_point(impulse, point, true);
            cap_velocities(body, craft.max_speed, craft.max_spin)?;
        }
        Ok(())
    }

    /// Something stands on the craft during the next tick, and passes this impulse on over the whole of it. A still load
    /// does not disturb a body at rest, which settled under its weight already.
    fn load_at(&mut self, id: i64, impulse: Vec3, point: Option<Pos>, still: bool) -> Result<()> {
        bound_impulse(impulse, point.unwrap_or_else(Pos::origin))?;
        let craft = self
            .crafts
            .get_mut(&id)
            .ok_or(Fault::Argument("unknown body handle"))?;
        if craft.frozen.is_some() {
            return Ok(());
        }
        let body = &mut self.bodies[craft.handle];
        if !still {
            body.wake_up(true);
        }
        if !body.is_sleeping() {
            craft.loads.push((impulse / TICK, point));
        }
        Ok(())
    }

    fn set_terrain(&mut self, key: i64, values: &[f64]) -> Result<()> {
        let records = records::<8>(values, MAX_TERRAIN_TILE)?;
        let total = self.terrain_count - self.terrain.get(&key).map_or(0, Vec::len) + records.len();
        if total > MAX_TERRAIN {
            return Err(Fault::State("world terrain collider limit reached"));
        }
        let replacement = records
            .iter()
            .map(|r| {
                let shape = BoxShape::parse(r, MAX_WORLD_COORD, 1024.0)?;
                Ok((shape, shape.collider(r[6], r[7])?))
            })
            .collect::<Result<Vec<_>>>()?;
        self.dirty = true;
        for (shape, handle) in self.terrain.remove(&key).unwrap_or_default() {
            self.contacts.ground.remove(key, shape);
            self.colliders
                .remove(handle, &mut self.islands, &mut self.bodies, true);
        }
        if !replacement.is_empty() {
            let placed = replacement.into_iter().map(|(shape, collider)| {
                self.contacts.ground.add(key, shape);
                (shape, self.colliders.insert(collider.build()))
            });
            let placed = placed.collect();
            self.terrain.insert(key, placed);
        }
        self.terrain_count = total;
        Ok(())
    }

    /// Simulates one tick. A record holds the body handle, its state and whether it is now asleep; bodies that slept
    /// through the whole tick, and inactive ones, have not moved and are left out.
    fn step(&mut self, wind: Vec3) -> Result<Vec<f64>> {
        self.advance(wind)?;
        let mut output = Vec::new();
        self.write_poses(&mut output);
        Ok(output)
    }

    fn step_with_air_loads(&mut self, wind: Vec3, watch: &[i64]) -> Result<Vec<f64>> {
        for &id in watch {
            if let Some(craft) = self.crafts.get_mut(&id) {
                craft.air_loads.clear();
            }
        }
        self.advance_sampled(wind, watch, *TICK_BUDGET)?;
        let mut output = vec![0.];
        self.write_poses(&mut output);
        output[0] = (output.len() - 1) as f64;
        for &id in watch {
            let Some(craft) = self.crafts.get(&id) else { continue };
            output.push(id as f64);
            output.push(craft.air_loads.len() as f64);
            for load in &craft.air_loads {
                output.extend_from_slice(load.point.coords.as_slice());
                output.extend_from_slice(load.force.as_slice());
            }
        }
        Ok(output)
    }

    fn write_poses(&self, output: &mut Vec<f64>) {
        for (id, craft) in &self.crafts {
            let body = &self.bodies[craft.handle];
            let asleep = body.is_sleeping();
            if craft.frozen.is_none() && (craft.moved || !asleep) {
                output.push(*id as f64);
                output.extend_from_slice(&state_of(body, body.vels()));
                output.push(f64::from(u8::from(asleep)));
            }
        }
    }

    /// Whether everything awake lies on something, slowly, with nothing but weight acting on it.
    fn calm(&self, wind: Vec3) -> bool {
        !self.dirty
            && wind == Vec3::zeros()
            && self.environment.has_vertical_gravity()
            && self.crafts.values().all(|craft| {
                let body = &self.bodies[craft.handle];
                craft.frozen.is_some()
                    || !body.is_enabled()
                    || body.is_sleeping()
                    || (craft.throttle == 0.0
                        && craft.loads.is_empty()
                        && body.linvel().norm() + body.angvel().norm() * craft.radius < CALM_SPEED
                        && Self::supported(&self.narrow_phase, body)
                        && (self.environment.water_density == 0.
                            || !self.water.near(body.center_of_mass().coords, craft.radius)))
            })
    }

    fn supported(narrow_phase: &NarrowPhase, body: &RigidBody) -> bool {
        body.colliders().iter().any(|&col| {
            narrow_phase.contact_pairs_with(col).any(|pair| {
                pair.has_any_active_contact
                    && pair.manifolds.iter().any(|m| {
                        let up = if pair.collider2 == col {
                            m.data.normal.y
                        } else {
                            -m.data.normal.y
                        };
                        up > 0.0 && m.points.iter().any(|p| p.data.impulse > 0.0)
                    })
            })
        })
    }

    fn can_share_contact_queries(&self, wind: Vec3) -> bool {
        !self.dirty
            && wind == Vec3::zeros()
            && self.environment == Environment::default()
            && self.crafts.values().all(|craft| {
                let body = &self.bodies[craft.handle];
                if craft.frozen.is_some() || !body.is_enabled() || body.is_sleeping() {
                    return true;
                }
                let half_tick = TICK / 2.;
                let speed = body.linvel().norm() + body.angvel().norm() * craft.radius;
                // Each contact query covers two integrations only for slow, dry hulls already on support.
                (speed + GRAVITY * half_tick) * half_tick <= (craft.thin * 0.25).min(0.125)
                    && craft.throttle == 0.
                    && craft.loads.is_empty()
                    && Self::supported(&self.narrow_phase, body)
                    && !self.water.near(body.center_of_mass().coords, craft.radius + 0.125)
            })
    }

    /// Counts active craft-to-craft contact pairs and the largest connected component.
    /// The report does not count common contact with terrain as a connection.
    fn contact_graph_summary(&self) -> (usize, usize) {
        let indices: rustc_hash::FxHashMap<_, _> = self.crafts.values().enumerate()
            .map(|(i, craft)| (craft.handle, i)).collect();
        let mut parent: Vec<_> = (0..indices.len()).collect();
        let mut sizes = vec![1; parent.len()];
        fn root(parent: &mut [usize], mut at: usize) -> usize {
            while parent[at] != at {
                parent[at] = parent[parent[at]];
                at = parent[at];
            }
            at
        }
        let (mut pairs, mut largest) = (0, 0);
        for pair in self.narrow_phase.contact_pairs().filter(|p| p.has_any_active_contact) {
            let Some(a) = self.colliders[pair.collider1].parent().and_then(|h| indices.get(&h)) else { continue };
            let Some(b) = self.colliders[pair.collider2].parent().and_then(|h| indices.get(&h)) else { continue };
            pairs += 1;
            let (mut a, mut b) = (root(&mut parent, *a), root(&mut parent, *b));
            if a != b {
                if sizes[a] < sizes[b] {
                    std::mem::swap(&mut a, &mut b);
                }
                parent[b] = a;
                sizes[a] += sizes[b];
                largest = largest.max(sizes[a]);
            }
        }
        (pairs, largest)
    }

    fn advance(&mut self, wind: Vec3) -> Result<()> {
        self.advance_sampled(wind, &[], *TICK_BUDGET)
    }

    fn advance_sampled(&mut self, wind: Vec3, watch: &[i64], budget: f64) -> Result<()> {
        bound(
            wind.iter().copied(),
            -MAX_MEDIUM_SPEED,
            MAX_MEDIUM_SPEED,
            "wind out of range",
        )?;
        self.last_wind = wind;
        for craft in self.crafts.as_mut_slice() {
            let wind = craft.local_wind.unwrap_or(wind);
            let wind_changed = wind != craft.last_sampled_wind;
            craft.last_sampled_wind = wind;
            craft.moved = false;
            let body = &self.bodies[craft.handle];
            if craft.frozen.is_none()
                && body.is_sleeping()
                && (craft.throttle != 0.0
                    || (self.environment.water_density > 0. && self
                        .water
                        .changed_near(body.center_of_mass().coords, craft.radius))
                    || ((wind_changed || wind != Vec3::zeros())
                        && self.environment.air_density_at(body.center_of_mass().coords) > 0.
                        && (wind_changed || !Self::supported(&self.narrow_phase, body))
                        && !(self.support_wind_sleep && !self.dirty && wind_rest::balanced(
                            craft, body, &self.narrow_phase, &self.colliders, &self.water, self.environment, wind))))
            {
                self.bodies[craft.handle].wake_up(true);
                self.profile.wakes += 1;
            }
        }
        let tick_start = std::time::Instant::now();
        let profiling = *self
            .profile
            .enabled
            .get_or_insert_with(|| std::env::var_os("AEROLITH_PROFILE").is_some());
        let mut membership_changed = false;
        let mut has_free = false;
        if self.crafts.values().any(|craft| {
            let body = &self.bodies[craft.handle];
            !body.is_enabled() || craft.frozen.is_none() && !body.is_sleeping()
        }) {
            let crafts = self.crafts.as_mut_slice();
            self.flight.prepare(
                crafts,
                &self.bodies,
                &self.contacts.ground,
                &self.water,
                self.environment,
                self.flight_bounds,
            );
            for (index, craft) in crafts.iter_mut().enumerate() {
                let free = self.flight.is_free(index);
                if self.bodies[craft.handle].is_enabled() == free {
                    self.bodies[craft.handle].set_enabled(!free);
                    membership_changed = true;
                }
                if free {
                    has_free = true;
                    let wind = craft.local_wind.unwrap_or(wind);
                    let steps = free_flight::advance(
                        self.bodies.disabled_motion_mut(craft.handle).unwrap(),
                        craft,
                        &self.water,
                        self.environment,
                        wind,
                        self.flight_bounds,
                        &mut self.fluid_scratch,
                        watch.binary_search(&craft.id).is_ok(),
                    )?;
                    if steps == 1 {
                        self.profile.free_one += 1;
                    } else {
                        self.profile.free_four += 1;
                    }
                }
            }
        }
        if profiling {
            self.profile.flight += tick_start.elapsed();
        }
        let substeps = if self.calm(wind) {
            1
        } else if budget > 0. && self.crafts.len() >= 384 && self.can_share_contact_queries(wind) {
            2
        } else {
            SUBSTEPS
        };
        let dt = TICK / substeps as f64;
        let mut params = IntegrationParameters {
            dt,
            num_solver_iterations: NonZeroUsize::new(SUBSTEPS / substeps)
                .unwrap_or(NonZeroUsize::MIN),
            num_internal_pgs_iterations: 1,
            num_internal_stabilization_iterations: 1,
            max_internal_iterations: self.sweeps.0,
            internal_velocity_tolerance: CONTACT_TOLERANCE,
            normalized_contact_sag: CONTACT_SAG,
            max_ccd_substeps: 1,
            // Bodies that end up overlapping are pushed apart at this speed. Rapier's default of 10 m/s launches them.
            normalized_max_corrective_velocity: 1.0,
            ..Default::default()
        };
        let start = &mut self.starts;
        let mut asleep = Vec::new();
        let mut mark = std::time::Instant::now();
        let dirty = std::mem::take(&mut self.dirty) || membership_changed;
        for sub in 0..substeps {
            start.clear();
            for craft in self.crafts.as_mut_slice() {
                let body = &self.bodies[craft.handle];
                if craft.frozen.is_some() || !body.is_enabled() || body.is_sleeping() {
                    continue;
                }
                let body = &mut self.bodies[craft.handle];
                craft.moved = true;
                start.push((
                    craft.handle,
                    *body.center_of_mass(),
                    *body.rotation(),
                    craft.max_speed,
                    craft.max_spin,
                ));
                let sample = sub + 1 == substeps && watch.binary_search(&craft.id).is_ok();
                let wind = craft.local_wind.unwrap_or(wind);
                fluids::apply_forces(body, craft, &self.water, self.environment, wind, dt, &mut self.fluid_scratch, sample)?;
                cap_velocities(body, craft.max_speed, craft.max_spin)?;
                // Foreseen contacts stop a body at the surface, but only along its linear path. The exact sweep rebuilds a
                // tree of every collider in the world and ignores shorter moves than this anyway.
                let sweep = body.linvel().norm() + body.angvel().norm() * craft.radius;
                // With shared queries Rapier also considers accelerations from the contact solve itself.
                body.enable_ccd(substeps == 2 || sweep * dt >= craft.thin);
            }
            if profiling {
                self.profile.forces += mark.elapsed();
                mark = std::time::Instant::now();
            }
            // Nothing is awake and nothing was touched: a step would find every contact as it left it.
            if start.is_empty() && !(dirty && sub == 0) {
                break;
            }
            // A body woken by an impact must respect the same travel bound used to keep
            // the remote craft out of this solve, even on the substep that wakes it.
            if has_free {
                asleep.clear();
                for craft in self.crafts.values().filter(|c| c.frozen.is_none()) {
                    let body = &self.bodies[craft.handle];
                    if body.is_enabled() && body.is_sleeping() {
                        asleep.push((
                            craft.handle,
                            *body.center_of_mass(),
                            *body.rotation(),
                            craft.max_speed,
                            craft.max_spin,
                        ));
                    }
                }
            }
            if budget > 0. {
                params.contact_deadline = Some(
                    tick_start + std::time::Duration::from_secs_f64(
                        budget * (sub + 1) as f64 / substeps as f64,
                    ),
                );
            }
            // Gravity is among the forces of each body, which are weighed against what carries it.
            self.profile.solver_steps += 1;
            with_workers(start.len(), || {
                self.pipeline.step(
                    &Vec3::zeros(),
                    &params,
                    &mut self.islands,
                    &mut self.broad_phase,
                    &mut self.narrow_phase,
                    &mut self.bodies,
                    &mut self.colliders,
                    &mut self.impulse_joints,
                    &mut self.multibody_joints,
                    &mut self.ccd,
                    None,
                    &self.contacts,
                    &(),
                );
            });
            if profiling {
                self.profile.pipeline += mark.elapsed();
                let counters = &self.pipeline.counters;
                self.profile.broad += counters.cd.broad_phase_time.time();
                self.profile.narrow += counters.cd.narrow_phase_time.time();
                self.profile.solve += counters.stages.solver_time.time();
                self.profile.islands += counters.stages.island_construction_time.time();
                mark = std::time::Instant::now();
            }
            for &(handle, com, rotation, max_speed, max_spin) in start.iter() {
                let body = &mut self.bodies[handle];
                finish_motion(body, com, rotation, dt, max_speed, max_spin, self.flight_bounds)?;
            }
            for &(handle, com, rotation, max_speed, max_spin) in &asleep {
                if !self.bodies[handle].is_sleeping() {
                    let body = &mut self.bodies[handle];
                    finish_motion(body, com, rotation, dt, max_speed, max_spin, self.flight_bounds)?;
                }
            }
            if profiling {
                self.profile.rest += mark.elapsed();
                mark = std::time::Instant::now();
            }
        }
        self.sweeps.0 = next_sweeps(self.sweeps.0, tick_start.elapsed().as_secs_f64(), budget);
        self.water.forget_changes();
        self.crafts
            .as_mut_slice()
            .iter_mut()
            .for_each(|c| c.loads.clear());
        if profiling {
            self.profile.ticks += 1;
            if *PROFILE_CONTACT_GRAPH && self.profile.ticks.is_multiple_of(5) {
                let (pairs, largest) = self.contact_graph_summary();
                eprintln!("CONTACT crafts={} pairs={pairs} largest_group={largest}", self.crafts.len());
            }
            if self.profile.ticks.is_multiple_of(100) {
                let p = &self.profile;
                let per = |d: std::time::Duration| d.as_secs_f64() * 1000.0 / p.ticks as f64;
                let (mut fastest, mut calm) = (0.0_f64, f64::MAX);
                for craft in self.crafts.values() {
                    let body = &self.bodies[craft.handle];
                    fastest =
                        fastest.max(body.linvel().norm() + body.angvel().norm() * craft.radius);
                    calm = calm.min(body.activation().time_since_can_sleep);
                }
                eprintln!(
                    "NATIVE wakes={} bodies={} colliders={} contact_awake={} free_one={} free_four={} contact_steps={} fastest={:.4} m/s least_calm_s={:.2} flight={:.3} ms forces={:.3} ms pipeline={:.3} ms (broad={:.3}, narrow={:.3}, solve={:.3}, islands={:.3}) caps={:.3} ms per tick",
                    self.profile.wakes,
                    self.crafts.len(),
                    self.colliders.len(),
                    self.islands.active_dynamic_bodies().len(),
                    p.free_one,
                    p.free_four,
                    p.solver_steps,
                    fastest,
                    calm,
                    per(p.flight),
                    per(p.forces),
                    per(p.pipeline),
                    per(p.broad),
                    per(p.narrow),
                    per(p.solve),
                    per(p.islands),
                    per(p.rest)
                );
                self.profile = Profile {
                    enabled: Some(true),
                    ..Profile::default()
                };
            }
        }
        Ok(())
    }
}

fn finish_motion(
    body: &mut RigidBody,
    com: Pos,
    rotation: UnitQuaternion<f64>,
    dt: f64,
    max_speed: f64,
    max_spin: f64,
    bounds: Option<(Vec3, Vec3)>,
) -> Result<()> {
    cap_velocities(body, max_speed, max_spin)?;
    cap_motion(body, com, rotation, dt, max_speed, max_spin)?;
    if let Some((min, max)) = bounds {
        constrain_to_world(body, com, rotation, min, max);
    }
    Ok(())
}

/// What depends on where the center of mass is: the engines' lever, how far the hull reaches, and the spin at which no
/// corner moves faster than the speed limit.
fn com_geometry(
    boxes: &[BoxShape],
    cavity_boxes: &[BoxShape],
    surfaces: &[Surface],
    com: &Pos,
) -> (f64, f64, f64) {
    let thrust_leverage = surfaces
        .iter()
        .filter(|s| matches!(s.kind, SurfaceKind::Thrust))
        .map(|s| (s.point - com).norm() * s.magnitude)
        .sum();
    let radius = boxes
        .iter()
        .chain(cavity_boxes.iter())
        .map(|b| (b.center - com).norm() + b.half.norm())
        .chain(surfaces.iter().map(|s| (s.point - com).norm()))
        .fold(0.0, f64::max);
    (thrust_leverage, radius, MAX_SPIN.min(DEFAULT_SPEED / radius))
}

fn mass_properties(boxes: &[[f64; 7]]) -> Result<MassProperties> {
    let mut mass = 0.0;
    let mut first = Vec3::zeros();
    let mut parsed = Vec::with_capacity(boxes.len());
    for b in boxes {
        let shape = BoxShape::parse(b, MAX_LOCAL_COORD, MAX_LOCAL_COORD)?;
        bound([b[6]], 0.001, 100_000.0, "density out of range")?;
        let own = 8.0 * shape.half.product() * b[6];
        mass += own;
        first += shape.center.coords * own;
        parsed.push((shape, own));
    }
    if mass <= 0.0 {
        return Err(Fault::Argument("a body needs mass"));
    }
    let com = first / mass;
    let mut inertia = Matrix::<f64>::zeros();
    for (shape, own) in parsed {
        let arm = shape.center.coords - com;
        let squares = shape.half.component_mul(&shape.half) / 3.0 + arm.component_mul(&arm);
        inertia += Matrix::from_diagonal(&Vec3::repeat(own * squares.sum()))
            - Matrix::from_diagonal(&(squares * own));
        for i in 0..3 {
            for j in 0..3 {
                if i != j {
                    inertia[(i, j)] -= own * arm[i] * arm[j];
                }
            }
        }
    }
    Ok(MassProperties::with_inertia_matrix(
        Pos::from(com),
        mass,
        inertia,
    ))
}

fn state_of(body: &RigidBody, vels: &RigidBodyVelocity) -> [f64; STATE_LEN] {
    let (p, q) = (body.translation(), body.rotation().coords);
    let (v, w) = (vels.linvel, vels.angvel);
    [
        p.x, p.y, p.z, q.x, q.y, q.z, q.w, v.x, v.y, v.z, w.x, w.y, w.z,
    ]
}

fn cap_velocities(body: &mut RigidBody, max_speed: f64, max_spin: f64) -> Result<()> {
    let (v, w) = (*body.linvel(), *body.angvel());
    if !v.iter().chain(w.iter()).all(|x| x.is_finite()) {
        return Err(Fault::State("physics produced a non-finite velocity"));
    }
    body.set_linvel(limit(v, max_speed), false);
    body.set_angvel(limit(w, max_spin), false);
    Ok(())
}

// Contact position corrections can overshoot even with limited velocities.
fn cap_motion(
    body: &mut RigidBody,
    start: Pos,
    rotation: UnitQuaternion<f64>,
    dt: f64,
    max_speed: f64,
    max_spin: f64,
) -> Result<()> {
    let travel = body.center_of_mass() - start;
    let current = body.rotation();
    if !travel
        .iter()
        .chain(current.coords.iter())
        .all(|x| x.is_finite())
    {
        return Err(Fault::State("physics produced a non-finite pose"));
    }
    let distance = max_speed * dt;
    if let Some(angle) = motion_cap_angle(
        &rotation,
        current,
        max_spin * dt,
        travel.norm_squared() > distance * distance,
    ) {
        let com = start + limit(travel, distance);
        let rot = rotation.slerp(current, (max_spin * dt / angle).min(1.0));
        body.set_position(
            Pose::from_parts(
                Translation3::from(com.coords - rot * body.local_center_of_mass().coords),
                rot,
            ),
            false,
        );
    }
    Ok(())
}

// A position clamp needs the actual angle for slerp. Otherwise a cheap upper
// bound often proves the original angular check false. For the same relative
// quaternion nalgebra uses, angle = 2 atan2(|v|, |w|), so for |w| > 0:
// angle <= 2 |v| / |w| <= 2 (|x| + |y| + |z|) / |w|. The 1% margin
// leaves the entire numerical boundary on the original exact path.
#[inline]
fn motion_cap_angle(
    from: &UnitQuaternion<f64>,
    to: &UnitQuaternion<f64>,
    max_angle: f64,
    over_distance: bool,
) -> Option<f64> {
    let delta = from.rotation_to(to);
    let q = delta.quaternion();
    if !over_distance
        && 2.0 * (q.i.abs() + q.j.abs() + q.k.abs()) < (0.99 * max_angle) * q.w.abs()
    {
        return None;
    }
    let angle = delta.angle();
    (over_distance || angle > max_angle).then_some(angle)
}

fn bound_impulse(impulse: Vec3, point: Pos) -> Result<()> {
    bound(
        impulse.iter().copied(),
        -1.0e15,
        1.0e15,
        "impulse out of range",
    )?;
    bound(
        point.coords.iter().copied(),
        -MAX_WORLD_COORD,
        MAX_WORLD_COORD,
        "impulse point out of range",
    )
}

fn constrain_to_world(body: &mut RigidBody, com: Pos, rotation: UnitQuaternion<f64>, min: Vec3, max: Vec3) {
    let position = *body.translation();
    // The prior origin only widens the allowed interval. Any origin already
    // inside the current bounds remains unchanged, even after a border shrink.
    if (0..3).all(|i| min[i] <= position[i] && position[i] <= max[i]) {
        return;
    }
    let prior = com.coords - rotation * body.local_center_of_mass().coords;
    let mut constrained = position;
    let mut velocity = *body.linvel();
    for axis in 0..3 {
        // When a border shrinks onto an existing craft, allow it to fly back in instead of teleporting it.
        constrained[axis] = position[axis].clamp(min[axis].min(prior[axis]), max[axis].max(prior[axis]));
        if (position[axis] - constrained[axis]) * velocity[axis] > 0.0 {
            velocity[axis] = 0.0;
        }
    }
    if constrained != position {
        body.set_translation(constrained, false);
        body.set_linvel(velocity, false);
    }
}

fn vec3(values: &[f64]) -> Vec3 {
    Vec3::new(values[0], values[1], values[2])
}

fn limit(vector: Vec3, max: f64) -> Vec3 {
    if vector.norm_squared() > max * max {
        let direction = vector / vector.amax();
        direction * (max / direction.norm())
    } else {
        vector
    }
}

fn bound(
    values: impl IntoIterator<Item = f64>,
    min: f64,
    max: f64,
    error: &'static str,
) -> Result<()> {
    if values.into_iter().all(|value| (min..=max).contains(&value)) {
        Ok(())
    } else {
        Err(Fault::Argument(error))
    }
}

fn records<const N: usize>(values: &[f64], max: usize) -> Result<&[[f64; N]]> {
    let (records, remainder) = values.as_chunks::<N>();
    if records.len() > max || !remainder.is_empty() || !values.iter().all(|x| x.is_finite()) {
        return Err(Fault::Argument(
            "invalid record count, length, or non-finite value",
        ));
    }
    Ok(records)
}
