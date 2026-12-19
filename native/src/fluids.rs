use std::collections::HashSet;

use rustc_hash::FxHashMap as HashMap;
use std::f64::consts::{FRAC_PI_2, PI};

use rapier3d_f64::parry::bounding_volume::Aabb;
use rapier3d_f64::prelude::RigidBody;

use super::*;
use crate::environment::AIR_DENSITY;
use submerged::{BoxFrame, OrientedBox, Polygons};

mod submerged;
mod shadow;
pub(super) use shadow::Shadow;

/// Low-speed viscous and wave-radiation water damping (equivalent velocity floor m/s) so floating rafts settle smoothly.
const WATER_LINEAR_DRAG: f64 = 0.25;

type Block = [i32; 3];

struct WaterCell {
    height: f64,
    flow: Vec3,
}

#[derive(Default)]
pub(super) struct WaterGrid {
    tiles: HashMap<i64, Vec<Block>>,
    cells: HashMap<Block, Vec<(i64, WaterCell)>>,
    count: usize,
    area_index: Option<WaterAreaIndex>,
    /// The boxes in which water appeared, went or changed since the last tick; a body asleep there is woken.
    changed: Vec<Area>,
    /// The box around the water of each tile.
    areas: HashMap<i64, Area>,
    /// Always contains every filled tile. Tightened once after a batch of tile removals.
    bounds: Option<Area>,
    bounds_may_shrink: bool,
}

#[derive(Clone, Copy)]
struct Area {
    low: Vec3,
    high: Vec3,
}

impl Area {
    fn around<'a>(blocks: impl Iterator<Item = &'a Block>) -> Option<Self> {
        blocks
            .map(|b| {
                let low = Vec3::new(b[0].into(), b[1].into(), b[2].into());
                let high = low + Vec3::repeat(1.0);
                Self { low, high }
            })
            .reduce(Self::union)
    }

    fn union(self, other: Self) -> Self {
        Self {
            low: self.low.inf(&other.low),
            high: self.high.sup(&other.high),
        }
    }

    fn shares_boundary(&self, other: &Self) -> bool {
        (0..3).any(|axis| self.low[axis] == other.low[axis] || self.high[axis] == other.high[axis])
    }

    fn reaches(&self, center: Vec3, reach: f64) -> bool {
        (0..3).all(|i| self.high[i] >= center[i] - reach && self.low[i] <= center[i] + reach)
    }
}

/// Exact broad phase for dry gaps inside the union of many water tile AABBs.
/// The keys are JNI owners, not spatial coordinates. Oversized owner AABBs stay in
/// a short fallback list, and unusually wide queries fall back to the original scan.
#[derive(Default)]
struct WaterAreaIndex {
    bins: HashMap<[i32; 3], Vec<i64>>,
    wide: Vec<i64>,
}

impl WaterAreaIndex {
    const BUILD_AT: usize = 64;
    const RETIRE_BELOW: usize = 32;
    const BIN: f64 = 16.0;

    // Both faces are inclusive: Area::reaches considers a boundary touch a hit.
    fn range(low: Vec3, high: Vec3, limit: usize) -> Option<([i32; 3], [i32; 3])> {
        let lo = std::array::from_fn(|i| (low[i] / Self::BIN).floor() as i32);
        let hi = std::array::from_fn(|i| (high[i] / Self::BIN).floor() as i32);
        let mut count = 1_usize;
        for i in 0..3 {
            let n = i64::from(hi[i]) - i64::from(lo[i]) + 1;
            if n <= 0 || n > limit as i64 { return None; }
            count = count.checked_mul(n as usize)?;
            if count > limit { return None; }
        }
        Some((lo, hi))
    }

    fn update(&mut self, key: i64, area: Area, insert: bool) {
        if let Some((lo, hi)) = Self::range(area.low, area.high, 8) {
            for x in lo[0]..=hi[0] {
                for y in lo[1]..=hi[1] {
                    for z in lo[2]..=hi[2] {
                        let bin = [x, y, z];
                        if insert {
                            self.bins.entry(bin).or_default().push(key);
                        } else if let std::collections::hash_map::Entry::Occupied(mut e) = self.bins.entry(bin) {
                            let keys = e.get_mut();
                            if let Some(i) = keys.iter().position(|&k| k == key) { keys.swap_remove(i); }
                            if keys.is_empty() { e.remove(); }
                        }
                    }
                }
            }
        } else if insert {
            self.wide.push(key);
        } else if let Some(i) = self.wide.iter().position(|&k| k == key) {
            self.wide.swap_remove(i);
        }
    }

    fn near(&self, areas: &HashMap<i64, Area>, center: Vec3, reach: f64) -> bool {
        let hit = |key: &i64| areas[key].reaches(center, reach);
        let delta = Vec3::repeat(reach);
        let Some((lo, hi)) = Self::range(center - delta, center + delta, (areas.len() / 8).clamp(4, 64)) else {
            return areas.values().any(|area| area.reaches(center, reach));
        };
        if self.wide.iter().any(hit) { return true; }
        for x in lo[0]..=hi[0] {
            for y in lo[1]..=hi[1] {
                for z in lo[2]..=hi[2] {
                    if self.bins.get(&[x, y, z]).is_some_and(|keys| keys.iter().any(hit)) { return true; }
                }
            }
        }
        false
    }
}

impl WaterGrid {
    pub(super) fn replace(&mut self, key: i64, values: &[f64]) -> Result<()> {
        let cells = records::<7>(values, MAX_WATER_TILE)?;
        let total = self.count - self.tiles.get(&key).map_or(0, Vec::len) + cells.len();
        if total > MAX_WATER {
            return Err(Fault::State("world water cell limit reached"));
        }
        let mut seen = HashSet::with_capacity(cells.len());
        let mut replacement = Vec::with_capacity(cells.len());
        for &[x, y, z, h, fx, fy, fz] in cells {
            bound(
                [x, y, z],
                -MAX_WORLD_COORD,
                MAX_WORLD_COORD,
                "water cell position out of range",
            )?;
            if [x, y, z].iter().any(|v| v.fract() != 0.0) || h <= 0.0 || h > 1.0 {
                return Err(Fault::Argument(
                    "water needs integer coordinates and height in (0, 1]",
                ));
            }
            bound(
                [fx, fy, fz],
                -MAX_MEDIUM_SPEED,
                MAX_MEDIUM_SPEED,
                "water flow out of range",
            )?;
            let block = [x as i32, y as i32, z as i32];
            if !seen.insert(block) {
                return Err(Fault::Argument("duplicate block in water tile"));
            }
            replacement.push((
                block,
                WaterCell {
                    height: h,
                    flow: Vec3::new(fx, fy, fz),
                },
            ));
        }
        let previous_area = self.areas.remove(&key);
        let replacement_area = Area::around(replacement.iter().map(|(block, _)| block));
        self.changed.extend(previous_area);
        if let Some(area) = replacement_area {
            self.changed.push(area);
            self.areas.insert(key, area);
            self.bounds = Some(self.bounds.map_or(area, |bounds| bounds.union(area)));
        }
        // Shrinking a bound is not necessary to answer queries correctly. Batch recomputation
        // after the tick, and skip it entirely for an unchanged tile outline.
        if let (Some(old), Some(bounds)) = (previous_area, self.bounds) {
            let replaced_in_place = replacement_area
                .is_some_and(|new| new.low == old.low && new.high == old.high);
            self.bounds_may_shrink |= !replaced_in_place && bounds.shares_boundary(&old);
        }
        if let Some(old) = self.tiles.remove(&key) {
            for block in old {
                let contributions = self.cells.get_mut(&block).unwrap();
                contributions.retain(|(owner, _)| *owner != key);
                if contributions.is_empty() {
                    self.cells.remove(&block);
                }
            }
        }
        if !replacement.is_empty() {
            let blocks = replacement
                .into_iter()
                .map(|(block, cell)| {
                    self.cells.entry(block).or_default().push((key, cell));
                    block
                })
                .collect();
            self.tiles.insert(key, blocks);
        }
        if let Some(index) = &mut self.area_index {
            if self.areas.len() < WaterAreaIndex::RETIRE_BELOW {
                self.area_index = None;
            } else if !matches!((previous_area, replacement_area), (Some(a), Some(b)) if a.low == b.low && a.high == b.high) {
                if let Some(area) = previous_area { index.update(key, area, false); }
                if let Some(area) = replacement_area { index.update(key, area, true); }
            }
        } else if self.areas.len() >= WaterAreaIndex::BUILD_AT {
            let mut index = WaterAreaIndex::default();
            for (&owner, &area) in &self.areas { index.update(owner, area, true); }
            self.area_index = Some(index);
        }
        self.count = total;
        Ok(())
    }

    /// Whether water changed within `reach` of `center` since the last tick.
    pub(super) fn changed_near(&self, center: Vec3, reach: f64) -> bool {
        self.changed.iter().any(|area| area.reaches(center, reach))
    }

    /// Whether there may be water within `reach` of `center`.
    pub(super) fn near(&self, center: Vec3, reach: f64) -> bool {
        self.bounds.is_some_and(|bounds| bounds.reaches(center, reach))
            && match &self.area_index {
                Some(index) => index.near(&self.areas, center, reach),
                None => self.areas.values().any(|area| area.reaches(center, reach)),
            }
    }

    pub(super) fn forget_changes(&mut self) {
        self.changed.clear();
        if std::mem::take(&mut self.bounds_may_shrink) {
            self.bounds = self.areas.values().copied().reduce(Area::union);
        }
    }

    fn cell(&self, block: Block) -> Option<&WaterCell> {
        // Neighboring tiles can overlap during replacement; use their union, not double displacement.
        self.cells
            .get(&block)?
            .iter()
            .max_by(|(ka, a), (kb, b)| a.height.total_cmp(&b.height).then_with(|| kb.cmp(ka)))
            .map(|(_, cell)| cell)
    }

    fn contains(&self, point: Pos) -> bool {
        let block = std::array::from_fn(|i| point[i].floor() as i32);
        self.cell(block)
            .is_some_and(|cell| point.y < f64::from(block[1]) + cell.height)
    }

    fn sample_cavity(&self, pose: &Pose, shape: BoxShape, frame: &BoxFrame, out: &mut Scratch) {
        out.cavity_wet
            .extend(self.displace(pose * shape.center, shape.half, frame, &mut out.polygons));
    }

    /// A spinning hull has different velocities across its wetted volume, even when its center is stationary.
    fn sample_box(
        &self,
        pose: &Pose,
        shape: BoxShape,
        frame: &BoxFrame,
        spinning: bool,
        out: &mut Scratch,
    ) {
        let center = pose * shape.center;
        if !spinning {
            out.wet
                .extend(self.displace(center, shape.half, frame, &mut out.polygons));
            return;
        }
        let half = shape.half;
        let full_volume = 8.0 * half.product();
        let extent = frame.world_half(half);
        let start = (center.coords - extent).map(|v| v.floor() as i32);
        let end = (center.coords + extent).map(|v| v.ceil() as i32);
        let prism = self
            .uniform_slab(center.y, extent.y, start, end)
            .and_then(|(lo, hi, flow)| {
                if lo == -extent.y && hi == extent.y {
                    return Some((center, half, flow));
                }
                // Clipping flat water against a level box still leaves an exact rectangular prism.
                let up = pose.rotation.inverse_transform_vector(&Vec3::y());
                let axis = (0..3)
                    .find(|&a| (0..3).all(|b| a == b || up[b].abs() <= 16.0 * f64::EPSILON))?;
                let mut wet_half = half;
                wet_half[axis] = (hi - lo) * 0.5;
                Some((center + Vec3::y() * ((hi + lo) * 0.5), wet_half, flow))
            });
        for octant in 0..8 {
            let sign = Vec3::from_fn(|axis, _| if octant & (1 << axis) == 0 { -1.0 } else { 1.0 });
            if let Some((at, wet_half, flow)) = prism {
                // Two Gauss points per axis, equal weights; no further water-cell lookups.
                let point = at + pose.rotation * wet_half.component_mul(&sign) / 3.0_f64.sqrt();
                out.wet.extend(WetBox::new(
                    point,
                    flow,
                    wet_half.product(),
                    half,
                    full_volume,
                ));
            } else {
                let h = half * 0.5;
                if let Some(mut wet) = self.displace(
                    center + pose.rotation * h.component_mul(&sign),
                    h,
                    frame,
                    &mut out.polygons,
                ) {
                    // Partition the parent's drag area by wet volume, not the areas of the artificial cuts.
                    wet.half = half;
                    wet.fraction = wet.volume / full_volume;
                    out.wet.push(wet);
                }
            }
        }
    }

    fn displace(
        &self,
        center: Pos,
        half: Vec3,
        frame: &BoxFrame,
        polygons: &mut Polygons,
    ) -> Option<WetBox> {
        let world_half = frame.world_half(half);
        let start = (center.coords - world_half).map(|v| v.floor() as i32);
        let end = (center.coords + world_half).map(|v| v.ceil() as i32);
        let full_volume = 8.0 * half.product();
        if !frame.aligned
            && let Some((low, high, flow)) = self.uniform_slab(center.y, world_half.y, start, end)
        {
            let (volume, offset) = if low == -world_half.y && high == world_half.y {
                (full_volume, Vec3::zeros())
            } else {
                let slab = Aabb::new(
                    Pos::new(-world_half.x, low, -world_half.z),
                    Pos::new(world_half.x, high, world_half.z),
                );
                OrientedBox::new(frame, half, world_half).intersection(&slab, polygons)
            };
            return WetBox::new(center + offset, flow, volume, half, full_volume);
        }
        let mut oriented = None;
        let mut volume = 0.0;
        let mut centroid = Vec3::zeros();
        let mut flow = Vec3::zeros();
        let mut integrate = |lo: Vec3, hi: Vec3, current: Vec3| {
            let span = hi - lo;
            if span.min() <= 0.0 {
                return;
            }
            let (overlap, offset) = if frame.aligned {
                (span.product(), (lo + hi) * 0.5)
            } else {
                let region = Aabb::new(Pos::from(lo), Pos::from(hi));
                oriented
                    .get_or_insert_with(|| OrientedBox::new(frame, half, world_half))
                    .intersection(&region, polygons)
            };
            volume += overlap;
            centroid += offset * overlap;
            flow += current * overlap;
        };
        for x in start.x..end.x {
            // Merge a strip when adjacent strips differ in level or flow but this one is uniform.
            if !frame.aligned
                && end.x.saturating_sub(start.x) > 1
                && (end.y.saturating_sub(start.y) > 1 || end.z.saturating_sub(start.z) > 1)
                && let Some((low, high, current)) = self.uniform_slab(
                    center.y,
                    world_half.y,
                    Vector::new(x, start.y, start.z),
                    Vector::new(x + 1, end.y, end.z),
                )
            {
                let local_x = f64::from(x) - center.x;
                integrate(
                    Vec3::new(local_x.max(-world_half.x), low, -world_half.z),
                    Vec3::new((local_x + 1.0).min(world_half.x), high, world_half.z),
                    current,
                );
                continue;
            }
            for y in start.y..end.y {
                for z in start.z..end.z {
                    let Some(cell) = self.cell([x, y, z]) else {
                        continue;
                    };
                    let low = Pos::new(x.into(), y.into(), z.into()) - center;
                    let high = low + Vec3::new(1.0, cell.height, 1.0);
                    integrate(low.sup(&-world_half), high.inf(&world_half), cell.flow);
                }
            }
        }
        if volume > 0.0 {
            WetBox::new(
                center + centroid / volume,
                flow / volume,
                volume,
                half,
                full_volume,
            )
        } else {
            None
        }
    }

    // Identical contiguous columns are one slab. Don't merge gaps or distinct currents.
    fn uniform_slab(
        &self,
        center_y: f64,
        half_y: f64,
        start: Vector<i32>,
        end: Vector<i32>,
    ) -> Option<(f64, f64, Vec3)> {
        let mut slab = None;
        for x in start.x..end.x {
            for z in start.z..end.z {
                let mut column = None;
                for y in start.y..end.y {
                    let Some(cell) = self.cell([x, y, z]) else {
                        continue;
                    };
                    let floor = f64::from(y) - center_y;
                    let low = floor.max(-half_y);
                    let high = (floor + cell.height).min(half_y);
                    if high <= low {
                        continue;
                    }
                    if let Some((_, end, flow)) = &mut column {
                        if *end != low || *flow != cell.flow {
                            return None;
                        }
                        *end = high;
                    } else {
                        column = Some((low, high, cell.flow));
                    }
                }
                let column = column?;
                if slab.is_some_and(|previous| previous != column) {
                    return None;
                }
                slab = Some(column);
            }
        }
        slab
    }
}

struct WetBox {
    point: Pos,
    flow: Vec3,
    fraction: f64,
    volume: f64,
    half: Vec3,
}

impl WetBox {
    fn new(point: Pos, flow: Vec3, volume: f64, half: Vec3, full_volume: f64) -> Option<Self> {
        let volume = volume.min(full_volume);
        (volume > 0.0).then_some(Self {
            point,
            flow,
            fraction: volume / full_volume,
            volume,
            half,
        })
    }
}

#[derive(Default)]
pub(super) struct Scratch {
    wet: Vec<WetBox>,
    cavity_wet: Vec<WetBox>,
    polygons: Polygons,
    shadow_stack: Vec<u32>,
}

/// In uniform air, equal normals on a translating body see the same pressure. Their force
/// and moment are therefore exactly those of one face at the area-weighted centroid.
pub(super) fn translation_surfaces(surfaces: &[Surface], weights: &[f64]) -> Vec<Surface> {
    let mut groups = BTreeMap::new();
    // A control surface leans by an amount that depends on where it is, so it cannot be merged with another.
    let mut controls = Vec::new();
    for (i, s) in surfaces.iter().enumerate() {
        if matches!(s.kind, SurfaceKind::Thrust) || s.magnitude == 0.0 {
            continue;
        }
        let magnitude = s.magnitude * weights.get(i).copied().unwrap_or(1.);
        if s.kind.is_control() {
            controls.push(Surface { magnitude, ..*s });
            continue;
        }
        let normal: [u64; 3] = std::array::from_fn(|i| {
            if s.direction[i] == 0.0 {
                0
            } else {
                s.direction[i].to_bits()
            }
        });
        let group = groups.entry((s.kind, normal)).or_insert(Surface {
            point: Pos::origin(),
            magnitude: 0.0,
            ..*s
        });
        group.point.coords += s.point.coords * magnitude;
        group.magnitude += magnitude;
    }
    groups
        .into_values()
        .map(|mut s| {
            s.point.coords /= s.magnitude;
            s
        })
        .chain(controls)
        .collect()
}

fn accumulate_buoyancy(samples: &[WetBox], com: Pos, buoyancy_per_volume: Vec3, force: &mut Vec3, torque: &mut Vec3) {
    for wet in samples {
        let buoyancy = buoyancy_per_volume * wet.volume;
        *force += buoyancy;
        *torque += (wet.point - com).cross(&buoyancy);
    }
}

pub(super) fn apply_forces(
    body: &mut RigidBody,
    craft: &mut Craft,
    water: &WaterGrid,
    environment: Environment,
    wind: Vec3,
    dt: f64,
    scratch: &mut Scratch,
    sample_loads: bool,
) -> Result<()> {
    if sample_loads {
        craft.air_loads.clear();
    }
    let pose = *body.position();
    let com = *body.center_of_mass();
    let gravity = environment.gravity_at(com.coords);
    let water_density = environment.water_density;
    let air_density = environment.air_density_at(com.coords);
    let mut force = gravity * body.mass();
    let mut torque = Vec3::zeros();
    scratch.wet.clear();
    scratch.cavity_wet.clear();
    let near_water = water_density > 0. && water.near(com.coords, craft.radius);
    if near_water {
        let frame = BoxFrame::new(&pose.rotation);
        let spinning = *body.angvel() != Vec3::zeros();
        for &shape in &craft.boxes {
            water.sample_box(&pose, shape, &frame, spinning, scratch);
        }
        let buoyancy = -gravity * water_density;
        accumulate_buoyancy(&scratch.wet, com, buoyancy, &mut force, &mut torque);
        if !craft.cavity_boxes.is_empty() {
            // Sealed interior cavities displace exterior water for Archimedes buoyancy without adding interior drag.
            for &cavity in &craft.cavity_boxes {
                water.sample_cavity(&pose, cavity, &frame, scratch);
            }
            accumulate_buoyancy(&scratch.cavity_wet, com, buoyancy, &mut force, &mut torque);
        }
        for &(shape, fraction) in &craft.flood_corrections {
            scratch.cavity_wet.clear();
            water.sample_cavity(&pose, shape, &frame, scratch);
            accumulate_buoyancy(&scratch.cavity_wet, com, buoyancy * fraction, &mut force, &mut torque);
        }
    }
    if craft.throttle > 0.0 {
        for &i in &craft.thrusters {
            let surface = &craft.surfaces[i];
            let thrust = (pose.rotation * surface.direction) * (craft.throttle * surface.magnitude);
            force += thrust;
            torque += (pose * surface.point - com).cross(&thrust);
        }
        let authority = craft.throttle * craft.thrust_leverage;
        if authority > 0.0 {
            // Neutral stick requests zero rate, not zero torque.
            let rate_error =
                craft.angular_target - pose.rotation.inverse_transform_vector(body.angvel());
            let inertia = body
                .mass_properties()
                .local_mprops
                .reconstruct_inertia_matrix();
            // Powered attitude actuators have an aggregate torque budget of thrust times lever arm.
            torque += pose.rotation * limit(inertia * (4.0 * rate_error), authority);
        }
    }
    for &(load, point) in &craft.loads {
        force += load;
        if let Some(point) = point {
            torque += (point - com).cross(&load);
        }
    }
    body.reset_forces(false);
    body.reset_torques(false);
    body.add_force(force, false);
    body.add_torque(torque, false);
    // All faces see one velocity field, not the result of the previous face's impulse.
    let (linear, angular) = (*body.linvel(), *body.angvel());
    let velocity_at = |point: &Pos| linear + angular.cross(&(point - com));
    let mut drag = FluidImpulse::default();
    for wet_box in &scratch.wet {
        let relative = velocity_at(&wet_box.point) - wet_box.flow;
        let speed = relative.norm();
        if speed > 0.0 {
            let direction = pose
                .rotation
                .inverse_transform_vector(&(relative / speed))
                .abs();
            let h = &wet_box.half;
            // shortcut: submerged box contributions omit shielding by its neighboring boxes;
            // use wetted exterior faces if large hulls need more accurate hydrodynamic drag.
            let area =
                4.0 * direction.dot(&Vec3::new(h.y * h.z, h.z * h.x, h.x * h.y)) * wet_box.fraction;
            let impulse =
                -relative * (0.5 * water_density * area * (speed + WATER_LINEAR_DRAG) * dt);
            drag.add(wet_box.point - com, relative, impulse);
        }
    }
    if air_density == 0. || (linear == wind && angular == Vec3::zeros()) {
        drag.apply(body);
        return Ok(());
    }
    // One change of frame for the whole body: normals, lever arms and the foil chord are already local.
    let air_velocity = pose.rotation.inverse_transform_vector(&(linear - wind));
    let local_spin = pose.rotation.inverse_transform_vector(&angular);
    let local_com = *body.local_center_of_mass();
    let uniform = !near_water && angular == Vec3::zeros();
    if let Some(shadow) = &mut craft.shadow {
        shadow.update(&craft.surfaces, air_velocity, local_spin, local_com, craft.radius, &mut scratch.shadow_stack);
        if uniform && std::mem::take(&mut shadow.regroup) {
            craft.translation_surfaces = translation_surfaces(&craft.surfaces, &shadow.weights);
        }
    }
    // The chosen force path must not depend on whether somebody has opened the overlay.
    let surfaces = if uniform { &craft.translation_surfaces } else { &craft.surfaces };
    let mut air = FluidImpulse::default();
    for (i, surface) in surfaces.iter().enumerate() {
        let exposure = if uniform { 1. } else { cached_exposure(craft, i) };
        if let Some((arm, relative, impulse)) = air_impulse(
            craft, surface, local_com, air_velocity, local_spin, air_density, dt,
            near_water.then_some((water, &pose)), exposure,
        ) {
            air.add(arm, relative, impulse);
            if sample_loads && !uniform {
                record_load(&mut craft.air_loads, surface.point, impulse);
            }
        }
    }
    drag.work += air.work;
    drag.total += pose.rotation * air.total;
    drag.moment += pose.rotation * air.moment;
    let scale = drag.apply(body);
    if sample_loads {
        if scale == 0. {
            craft.air_loads.clear();
        } else {
            if uniform {
                // Expand grouped forces using exactly the cached weights used for the physics step.
                for (i, surface) in craft.surfaces.iter().enumerate() {
                    if let Some((_, _, impulse)) = air_impulse(
                        craft, surface, local_com, air_velocity, local_spin, air_density, dt, None, cached_exposure(craft, i),
                    ) {
                        record_load(&mut craft.air_loads, surface.point, impulse);
                    }
                }
            }
            for load in &mut craft.air_loads {
                load.force *= scale / dt;
            }
        }
    }
    Ok(())
}

pub(super) const MAX_AIR_LOADS: usize = 24;

pub(super) struct AirLoad {
    pub point: Pos,
    pub force: Vec3,
    strength: f64,
}

fn record_load(samples: &mut Vec<AirLoad>, point: Pos, impulse: Vec3) {
    let strength = impulse.norm_squared();
    if strength < 1.0e-18 {
        return;
    }
    let load = AirLoad { point, force: impulse, strength };
    if samples.len() < MAX_AIR_LOADS {
        samples.push(load);
    } else if let Some(weakest) = samples.iter_mut().min_by(|a, b| a.strength.total_cmp(&b.strength))
        && strength > weakest.strength {
        *weakest = load;
    }
}

fn cached_exposure(craft: &Craft, surface: usize) -> f64 {
    craft.shadow.as_ref().and_then(|shadow| shadow.weights.get(surface)).copied().unwrap_or(1.)
}

/// Uncapped static aerodynamic wrench in world axes, evaluated by the ordinary dry, uniform panel law.
/// Caller excludes shadow regrouping and moving, wet or powered bodies.
pub(super) fn rest_wind_wrench(craft: &Craft, body: &RigidBody, wind: Vec3, density: f64) -> (Vec3, Vec3) {
    let rotation = body.rotation();
    let relative = rotation.inverse_transform_vector(&-wind);
    let mut f = Vec3::zeros();
    let mut t = Vec3::zeros();
    for s in &craft.translation_surfaces {
        if let Some((r,_,force)) = air_impulse(craft,s,*body.local_center_of_mass(),relative,Vec3::zeros(),density,1.,None,1.) {
            f += force; t += r.cross(&force);
        }
    }
    (rotation*f,rotation*t)
}

// Keep the three returned vectors in the panel loop instead of copying them through the stack.
#[inline(always)]
fn air_impulse(
    craft: &Craft, surface: &Surface, com: Pos, velocity: Vec3, spin: Vec3,
    density: f64, dt: f64, water: Option<(&WaterGrid, &Pose)>, exposure: f64,
) -> Option<(Vec3, Vec3, Vec3)> {
    if matches!(surface.kind, SurfaceKind::Thrust)
        || water.is_some_and(|(grid, pose)| grid.contains(pose * surface.point)) {
        return None;
    }
    let arm = surface.point - com;
    let relative = velocity + spin.cross(&arm);
    let speed = relative.norm();
    if speed < 1.0e-9 {
        return None;
    }
    let normal = surface.direction;
    let force = match surface.kind {
            SurfaceKind::Face => {
                let vn = relative.dot(&normal);
                let tangential = relative - normal * vn;
                // Attached viscous skin friction acts on windward/grazing faces and decays in separated wake flow.
                let attached = ((vn / speed + 0.35) / 0.5).clamp(0.0, 1.0);
                let shear = -tangential * (0.5 * AIR_DENSITY * FACE_SKIN_FRICTION * attached * speed);
                let pressure = if vn > 0.0 {
                    -normal * (0.5 * AIR_DENSITY * 1.1 * vn * vn)
                } else {
                    Vec3::zeros()
                };
                pressure + shear
            }
            SurfaceKind::Foil => foil_force(relative, normal, Vec3::z()),
            SurfaceKind::Thrust => unreachable!(),
            _ => foil_force_flapped(
                relative,
                normal,
                Vec3::z(),
                deflection(craft, surface, &arm),
            ),
    };
    if force == Vec3::zeros() || surface.magnitude == 0. {
        return None;
    }
    Some((arm, relative, force * (surface.magnitude * dt * (density / AIR_DENSITY) * exposure)))
}

/// Skin-friction shear coefficient along exposed exterior hull surfaces.
const FACE_SKIN_FRICTION: f64 = 0.015;
/// Most a pilot's stick lowers a control surface's trailing edge.
const MAX_DEFLECTION: f64 = 25.0 * PI / 180.0;
/// Most the flaps are lowered.
const MAX_FLAP_DEFLECTION: f64 = 30.0 * PI / 180.0;
/// How much of a flap's angle becomes angle of attack: the share of the chord that moves.
const FLAP_EFFECTIVENESS: f64 = 0.5;
/// A surface this close to the axis it should turn the craft about cannot do so.
const MIN_LEVER: f64 = 0.05;
const FOIL_SLOPE: f64 = 4.8;
const STALL: f64 = 15.0 * PI / 180.0;
const STALL_TRANSITION: f64 = 10.0 * PI / 180.0;

/// How far a control surface's trailing edge is lowered now, in radians; positive means more lift along its normal. The stick
/// asks for a torque about an axis of the craft, and the surface is moved whichever way its lift, at its distance from the
/// centre of mass, makes that torque: so a tail, a canard, and ailerons on both wings all answer the same stick correctly.
fn deflection(craft: &Craft, surface: &Surface, arm: &Vec3) -> f64 {
    let (axis, wanted) = match surface.kind {
        SurfaceKind::Flap => return craft.flaps * MAX_FLAP_DEFLECTION,
        SurfaceKind::Elevator => (0, craft.angular_target.x),
        SurfaceKind::Rudder => (1, craft.angular_target.y),
        SurfaceKind::Aileron => (2, craft.angular_target.z),
        _ => return 0.0,
    };
    let lever = arm.cross(&surface.direction)[axis];
    if lever.abs() < MIN_LEVER {
        return 0.0;
    }
    lever.signum() * wanted * MAX_DEFLECTION
}

pub(super) fn foil_force(relative: Vec3, normal: Vec3, chord: Vec3) -> Vec3 {
    foil_force_flapped(relative, normal, chord, 0.0)
}

/// The force of a foil whose trailing edge is lowered by `flap` radians (negative: raised). That bends the camber, which moves
/// the lift curve up by the effective angle and costs drag; post-stall blends smoothly into flat-plate separated flow.
pub(super) fn foil_force_flapped(relative: Vec3, normal: Vec3, chord: Vec3, flap: f64) -> Vec3 {
    let speed = relative.norm();
    if speed < 1.0e-9 {
        return Vec3::zeros();
    }
    let direction = relative / speed;
    let vn = relative.dot(&normal);
    let vc = relative.dot(&chord);
    let v_planar_sq = vn * vn + vc * vc;
    let alpha = (-vn).atan2(vc.abs());
    let abs_alpha = alpha.abs();
    let shift = FOIL_SLOPE * FLAP_EFFECTIVENESS * flap;
    let cl_attached = FOIL_SLOPE * abs_alpha.min(STALL) * alpha.signum() + shift;
    let cl = if abs_alpha <= STALL {
        cl_attached
    } else {
        let post_fade = ((FRAC_PI_2 - abs_alpha) / (FRAC_PI_2 - STALL)).clamp(0.0, 1.0);
        let peak = cl_attached * post_fade.powi(3);
        let deep = (0.95 * alpha.sin() * alpha.cos() + shift * post_fade.powi(2)) * post_fade.powi(2);
        let t = ((abs_alpha - STALL) / STALL_TRANSITION).clamp(0.0, 1.0);
        let blend = t * t * (3.0 - 2.0 * t);
        peak * (1.0 - blend) + deep * blend
    };
    let parasite_drag = 0.020 * speed * speed;
    let pressure_drag =
        (0.065 * cl * cl + 1.15 * alpha.sin().powi(2) + 0.45 * flap * flap) * v_planar_sq;
    let lift_direction = (normal - direction * normal.dot(&direction))
        .try_normalize(1.0e-9)
        .unwrap_or_else(Vec3::zeros);
    0.5 * AIR_DENSITY
        * (lift_direction * (cl * v_planar_sq) - direction * (parasite_drag + pressure_drag))
}

/// Sum while visiting faces; no per-face impulses need to be stored or replayed.
#[derive(Default)]
struct FluidImpulse {
    work: f64,
    total: Vec3,
    moment: Vec3,
}

impl FluidImpulse {
    fn add(&mut self, arm: Vec3, relative: Vec3, impulse: Vec3) {
        self.work -= relative.dot(&impulse);
        self.total += impulse;
        self.moment += arm.cross(&impulse);
    }

    fn apply(self, body: &mut RigidBody) -> f64 {
        let Self {
            work,
            total,
            moment,
        } = self;
        if work <= 0.0 {
            return 0.;
        }
        let mass = body.mass_properties();
        let response = total.dot(&mass.effective_inv_mass.component_mul(&total))
            + (mass.effective_world_inv_inertia_sqrt * moment).norm_squared();
        // The effective-mass bound includes rotation, so the discrete impulse cannot add energy in the fluid frame.
        let scale = work / (work + response);
        body.apply_impulse(total * scale, false);
        body.apply_torque_impulse(moment * scale, false);
        scale
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn foil_sign_reversal_stall_and_perpendicular_lift() {
        let velocity =
            |angle: f64, sign: f64| Vec3::new(0.0, -angle.sin(), sign * angle.cos()) * 40.0;
        let lift = |v: Vec3| {
            let force = foil_force(v, Vec3::y(), Vec3::z());
            force - v * (v.dot(&force) / v.norm_squared())
        };
        let easy = lift(velocity(10_f64.to_radians(), 1.0));
        let reverse = lift(velocity(10_f64.to_radians(), -1.0));
        assert!(easy.y > 0.0 && reverse.y > 0.0 && easy.z > 0.0 && reverse.z < 0.0);
        assert!(lift(velocity(-10_f64.to_radians(), 1.0)).y < 0.0);
        let at_stall = lift(velocity(15_f64.to_radians(), 1.0));
        let after_stall = lift(velocity(45_f64.to_radians(), 1.0));
        assert!(after_stall.norm() < 0.5 * at_stall.norm());
        let vertical = Vec3::new(0.0, -40.0, 0.0);
        assert!(lift(vertical).norm() < 1.0e-10);
        assert!(foil_force(vertical, Vec3::y(), Vec3::z()).y > 0.0);
        assert_eq!(
            foil_force(Vec3::zeros(), Vec3::y(), Vec3::z()),
            Vec3::zeros()
        );
    }

    #[test]
    fn strong_off_center_drag_dissipates_total_kinetic_energy() {
        let mut w = World::default();
        let state = [0., 0., 0., 0., 0., 0., 1., 80., 0., 0., 0., 0., 10.];
        let cube = [0., 0., 0., 0.5, 0.5, 0.5, 100., 0., 0.];
        w.add_uniform(1, &state, &cube, &[]).unwrap();
        let body = &mut w.bodies[w.crafts[&1].handle];
        let point = Pos::new(0., 0.5, 0.);
        let before = body.kinetic_energy();
        let relative = body.velocity_at_point(&point);
        let mut drag = FluidImpulse::default();
        drag.add(point - body.center_of_mass(), relative, -1.0e6 * relative);
        drag.apply(body);
        assert!(body.kinetic_energy() < before);
        assert!(body.velocity_at_point(&point).x > 0.0);
        assert!(body.angvel().z > 10.0); // The positive torque still extracts total energy.
    }

    #[test]
    fn displacement_integrates_height_center_and_flow_across_cells_and_keys() {
        let mut water = WaterGrid::default();
        water.replace(0, &[0., 0., 0., 0.5, 3., 0., 0.]).unwrap();
        water.replace(1, &[1., 0., 0., 0.25, -1., 0., 0.]).unwrap();
        water.replace(2, &[0., 0., 0., 0.10, 100., 0., 0.]).unwrap();
        let displaced = water
            .displace(
                Pos::new(1.0, 0.5, 0.5),
                Vec3::new(1.0, 0.5, 0.5),
                &BoxFrame::new(&UnitQuaternion::identity()),
                &mut Polygons::default(),
            )
            .unwrap();
        assert!((displaced.volume - 0.75).abs() < 1.0e-12);
        assert!((displaced.point.x - 5.0 / 6.0).abs() < 1.0e-12);
        assert!((displaced.point.y - 5.0 / 24.0).abs() < 1.0e-12);
        assert!((displaced.flow.x - 5.0 / 3.0).abs() < 1.0e-12);
        water.replace(0, &[]).unwrap();
        assert_eq!(water.cell([0, 0, 0]).unwrap().height, 0.10);
        assert_eq!(water.cell([1, 0, 0]).unwrap().height, 0.25);
    }

    #[test]
    fn rotating_drag_samples_preserve_displacement_and_its_first_moment() {
        let mut water = WaterGrid::default();
        let shape = BoxShape {
            center: Pos::origin(),
            half: Vec3::new(0.8, 0.6, 0.7),
        };
        for irregular in [false, true] {
            let mut cells = Vec::new();
            for x in -2..2 {
                for z in -2..2 {
                    if irregular && x < 0 && z >= 0 {
                        continue;
                    }
                    cells.extend([
                        x as f64,
                        0.,
                        z as f64,
                        if irregular && x > 0 { 0.4 } else { 1. },
                        if irregular { x as f64 } else { 0. },
                        0.,
                        0.,
                    ]);
                }
            }
            water.replace(1, &cells).unwrap();
            for roll in [0., 0.36] {
                let pose = Pose::from_parts(
                    Translation3::new(0.1, 0.75, -0.25),
                    UnitQuaternion::from_euler_angles(roll, 0.47, roll),
                );
                let frame = BoxFrame::new(&pose.rotation);
                let mut scratch = Scratch::default();
                water.sample_box(&pose, shape, &frame, false, &mut scratch);
                let whole = scratch.wet.pop().unwrap();
                water.sample_box(&pose, shape, &frame, true, &mut scratch);
                let mut volume = 0.;
                let (mut moment, mut flow) = (Vec3::zeros(), Vec3::zeros());
                for sample in &scratch.wet {
                    volume += sample.volume;
                    moment += sample.point.coords * sample.volume;
                    flow += sample.flow * sample.volume;
                }
                assert!((volume - whole.volume).abs() < 1e-10);
                assert!((moment / volume - whole.point.coords).norm() < 1e-10);
                assert!((flow / volume - whole.flow).norm() < 1e-10);
            }
        }
    }

    #[test]
    fn tilted_box_in_flat_water_has_the_analytical_centroid() {
        let mut water = WaterGrid::default();
        let mut cells = Vec::new();
        for x in [-1., 0.] {
            cells.extend_from_slice(&[x, -1., 0., 1., 0.75, 0., 0.]);
            cells.extend_from_slice(&[x, 0., 0., 0.5, 0.75, 0., 0.]);
        }
        water.replace(0, &cells).unwrap();
        let k = 0.75_f64;
        let rotation = UnitQuaternion::from_axis_angle(&Vec3::z_axis(), k.atan());
        let center = Pos::new(0., 0.5, 0.5);
        let half = Vec3::new(0.25, 0.5, 0.5);
        let box_frame = BoxFrame::new(&rotation);
        let displaced = water
            .displace(center, half, &box_frame, &mut Polygons::default())
            .unwrap();
        assert!(
            water
                .uniform_slab(
                    center.y,
                    box_frame.world_half(half).y,
                    Vector::new(-1, -1, 0),
                    Vector::new(1, 2, 1),
                )
                .is_some()
        );
        // In hull coordinates, the wet interval is [-hy, -k*x] for every x.
        let expected_local = Vec3::new(
            -k * half.x.powi(2) / (3.0 * half.y),
            (k.powi(2) * half.x.powi(2) / 3.0 - half.y.powi(2)) / (2.0 * half.y),
            0.0,
        );
        assert!((displaced.volume - 0.25).abs() < 1.0e-12);
        assert!((displaced.point - (center + rotation * expected_local)).norm() < 1.0e-12);
        assert_eq!(displaced.flow, Vec3::new(0.75, 0., 0.));
    }

    #[test]
    fn rotated_shoreline_displaces_only_the_triangle_inside_water() {
        let mut water = WaterGrid::default();
        let shore = 29_000_000.0;
        let north = [shore - 1., 0., -1., 1., -2., 0., 0.];
        let south = [shore - 1., 0., 0., 1., 4., 0., 0.];
        water.replace(0, &[north, south].concat()).unwrap();
        let frame = BoxFrame::new(&UnitQuaternion::from_axis_angle(
            &Vec3::y_axis(),
            45_f64.to_radians(),
        ));
        let half = Vec3::repeat(0.5);
        let radius = 0.5_f64.sqrt();
        let center = Pos::new(shore + radius / 2., 0.5, 0.);
        let mut polygons = Polygons::default();
        let displaced = water.displace(center, half, &frame, &mut polygons).unwrap();
        // In plan view the shoreline cuts a triangle whose base is twice its width.
        let width = radius - (center.x - shore);
        assert!((displaced.volume - width.powi(2)).abs() < 1.0e-12);
        assert!((displaced.point.x - (shore - width / 3.)).abs() < 1.0e-8);
        assert!((displaced.point.y - center.y).abs() < 1.0e-12);
        assert!(displaced.point.z.abs() < 1.0e-12);
        assert!((displaced.flow.x - 1.0).abs() < 1.0e-12);

        water.replace(0, &north).unwrap();
        // The corner of the enclosing AABB is wet, but the actual diamond misses that cell.
        assert!(
            water
                .displace(Pos::new(shore + 0.4, 0.5, 0.4), half, &frame, &mut polygons)
                .is_none()
        );
    }

    #[test]
    fn water_bounds_keep_exact_queries_across_tile_changes() {
        let mut water = WaterGrid::default();
        let verify = |water: &WaterGrid| {
            for x in [-40., -31.5, 0., 0.5, 1., 6., 16., 45.] {
                for y in [-12., -3.5, 0., 1., 8., 41.] {
                    for z in [-10., 0., 4.5, 9.] {
                        for reach in [0., 0.125, 1., 8., 64.] {
                            let center = Vec3::new(x, y, z);
                            assert_eq!(
                                water.near(center, reach),
                                water.areas.values().any(|area| area.reaches(center, reach)),
                            );
                        }
                    }
                }
            }
        };
        let row = |x, y, z| [x, y, z, 1., 0., 0., 0.];
        verify(&water);
        water.replace(0, &row(-32., -4., 0.)).unwrap();
        water.replace(1, &row(0., 0., 0.)).unwrap();
        water.replace(2, &row(16., 40., 4.)).unwrap();
        verify(&water);
        water.replace(2, &row(16., 7., 4.)).unwrap(); // Replace an extreme without expanding the union.
        water.replace(0, &[]).unwrap(); // Remove a different extreme in the same batch.
        verify(&water);
        water.forget_changes();
        assert_eq!(water.bounds.unwrap().low, Vec3::zeros());
        assert_eq!(water.bounds.unwrap().high, Vec3::new(17., 8., 5.));
        verify(&water);
        water.replace(1, &[]).unwrap();
        water.replace(2, &[]).unwrap();
        verify(&water); // A stale enclosure must not report non-existent water.
        water.forget_changes();
        assert!(water.bounds.is_none());
        verify(&water);
    }

    #[test]
    #[ignore = "query microbenchmark; not a server speed claim"]
    fn bench_dry_water_queries() {
        use std::{hint::black_box, time::Instant};

        let mut water = WaterGrid::default();
        for x in 0..16 {
            for z in 0..16 {
                water.replace(x * 16 + z, &[x as f64 * 16., -60., z as f64 * 16., 1., 0., 0., 0.]).unwrap();
            }
        }
        let queries: Vec<_> = (0..2048)
            .map(|n| Vec3::new((n % 128) as f64, -54. + (n % 4) as f64, (n / 16) as f64))
            .collect();
        let original = |center, reach| water.areas.values().any(|area| area.reaches(center, reach));
        let optimized = |center, reach| water.near(center, reach);
        for query in &queries {
            assert_eq!(original(*query, 1.), optimized(*query, 1.));
        }
        let measure = |query: &dyn Fn(Vec3, f64) -> bool| {
            let from = Instant::now();
            let count = (0..300)
                .map(|_| queries.iter().filter(|&&center| query(black_box(center), black_box(1.))).count())
                .sum::<usize>();
            assert_eq!(black_box(count), 0);
            from.elapsed().as_secs_f64() * 1000.
        };
        for _ in 0..3 {
            eprintln!("WATER_DRY original_ms={:.3} optimized_ms={:.3}", measure(&original), measure(&optimized));
        }
    }

    #[test]
    fn spatial_water_bounds_match_scan_through_rebuild_move_and_overlap() {
        let mut grid = WaterGrid::default();
        let cell = |x, y, z| [x, y, z, 1., 0., 0., 0.];
        let check = |g: &WaterGrid| {
            let raw = |p, r| g.areas.values().any(|a| a.reaches(p, r));
            let mut seed = 109_u64;
            let mut next = || {
                seed = seed.wrapping_mul(6364136223846793005).wrapping_add(1);
                (seed >> 32) as i64
            };
            for _ in 0..4096 {
                let p = Vec3::new(
                    (next() % 580 - 290) as f64,
                    (next() % 20 - 10) as f64,
                    (next() % 580 - 290) as f64,
                );
                let r = [0., 0.125, 1., 15.5, 31., 128., 3000.][next() as usize % 7];
                assert_eq!(g.near(p, r), raw(p, r), "point={p:?}, reach={r}");
            }
            // The broad phase must not drop contacts exactly at bin or AABB boundaries.
            let edge = Vec3::repeat(0.25);
            for a in g.areas.values() {
                for p in [a.low, a.high, a.high + edge, a.low - edge] {
                    for r in [0., 0.25] {
                        assert_eq!(g.near(p, r), raw(p, r));
                    }
                }
            }
        };
        for i in 0..100_i64 {
            let (x, z) = (((i % 10) - 5) as f64 * 32., ((i / 10) - 5) as f64 * 32.);
            grid.replace(i, &cell(x, 0., z)).unwrap();
        }
        assert!(grid.area_index.is_some());
        grid.replace(200, &[cell(-960., -27., 0.), cell(950., 31., 0.)].concat()).unwrap();
        grid.replace(201, &cell(-160., 0., -160.)).unwrap(); // Two owners overlap.
        check(&grid);
        grid.replace(200, &cell(-193., 2., -209.)).unwrap(); // Wide owner becomes local again.
        grid.replace(201, &[]).unwrap();
        grid.replace(0, &cell(16., -1., 16.)).unwrap();
        check(&grid);
        for i in 0..80 {
            grid.replace(i, &[]).unwrap();
        }
        assert!(grid.area_index.is_none());
        grid.forget_changes();
        check(&grid);
    }

    #[test]
    #[ignore = "inner-water-bounds query microbenchmark; not server MSPT"]
    fn bench_water_queries_inside_bounds() {
        use std::{hint::black_box, time::Instant};
        let mut water = WaterGrid::default();
        for x in 0..32_i64 {
            for z in 0..32_i64 {
                let cell = [x as f64 * 16., 0., z as f64 * 16., 1., 0., 0., 0.];
                water.replace(x * 32 + z, &cell).unwrap();
            }
        }
        let pts: Vec<_> = (0..2048).map(|n| {
            let offset = if n % 4 == 0 { 0.25 } else { 8. };
            Vec3::new(((n * 17 % 32) * 16) as f64 + offset, 0.5,
                      ((n * 19 / 32 % 32) * 16) as f64 + offset)
        }).collect();
        let baseline = |c: Vec3, r| {
            water.bounds.is_some_and(|b| b.reaches(c, r))
                && water.areas.values().any(|a| a.reaches(c, r))
        };
        let candidate = |c: Vec3, r| water.near(c, r);
        for &p in &pts {
            assert_eq!(baseline(p, 0.75), candidate(p, 0.75));
        }
        let measure = |query: &dyn Fn(Vec3, f64) -> bool| {
            let start = Instant::now();
            let hits = (0..70).map(|_| {
                pts.iter().filter(|&&p| query(black_box(p), black_box(0.75))).count()
            }).sum::<usize>();
            assert_eq!(hits, 70 * 512);
            start.elapsed().as_secs_f64() * 1000.
        };
        for i in 0..4 {
            let (old, new) = if i % 2 == 0 {
                (measure(&baseline), measure(&candidate))
            } else {
                let new = measure(&candidate);
                (measure(&baseline), new)
            };
            eprintln!("WATER_INNER areas=1024 queries=143360 hits=35840 original_ms={old:.3} indexed_ms={new:.3}");
        }
    }

    #[test]
    fn slabs_and_cells_agree_for_a_multiaxis_tilt() {
        let mut water = WaterGrid::default();
        let mut cells = Vec::new();
        for x in [-1., 0.] {
            for z in [-1., 0.] {
                cells.extend_from_slice(&[x, -1., z, 1., 0., 0., 0.]);
            }
        }
        let center = Pos::origin();
        let half = Vec3::new(0.5, 0.35, 0.25);
        let frame = BoxFrame::new(&UnitQuaternion::from_euler_angles(0.43, -0.55, 1.0));
        let mut polygons = Polygons::default();
        water.replace(0, &cells).unwrap();
        let slab = water.displace(center, half, &frame, &mut polygons).unwrap();
        cells[4] = 1.0;
        water.replace(0, &cells).unwrap();
        let mixed_flow = water.displace(center, half, &frame, &mut polygons).unwrap();
        assert!(mixed_flow.flow.x > 0.0);
        assert!((mixed_flow.volume - slab.volume).abs() < 1.0e-12);
        assert!((mixed_flow.point - slab.point).norm() < 1.0e-12);

        for cell in cells.chunks_exact_mut(7) {
            cell[1] = 0.;
            cell[4] = 0.;
        }
        water.replace(0, &cells).unwrap();
        let top = water.displace(center, half, &frame, &mut polygons).unwrap();
        let half_volume = 4.0 * half.product();
        assert!((top.volume - half_volume).abs() < 1.0e-12);
        assert!((slab.volume - half_volume).abs() < 1.0e-12);
        assert!((top.point.coords + slab.point.coords).norm() < 1.0e-12);
    }
}
