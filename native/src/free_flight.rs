use super::*;
use rapier3d_f64::parry::{
    bounding_volume::Aabb, partitioning::Qbvh, query::visitors::BoundingVolumeIntersectionsVisitor,
};

#[derive(Default)]
pub(super) struct Flight {
    bounds: Vec<Aabb>,
    candidates: Vec<bool>,
    tree: Qbvh<usize>,
    stack: Vec<u32>,
}

impl Flight {
    /// Every hull, including sleepers and anchored obstacles, contributes a conservative swept envelope.
    pub(super) fn prepare(
        &mut self,
        crafts: &[Craft],
        bodies: &RigidBodySet,
        ground: &Solids,
        water: &fluids::WaterGrid,
        environment: Environment,
        border: Option<(Vec3, Vec3)>,
    ) {
        self.bounds.clear();
        self.candidates.clear();
        let vacuum = environment.is_force_free();
        for craft in crafts {
            let body = &bodies[craft.handle];
            let center = *body.center_of_mass();
            // A sleeping dynamic body can be woken and thrown by an impact during the tick.
            let travel = if craft.frozen.is_none() {
                craft.max_speed * TICK
            } else {
                0.
            };
            let mut reach = craft.radius + travel + SOFT_CCD + TOUCHING;
            if let Some((min, max)) = border.filter(|_| craft.frozen.is_none()) {
                // The border clamps the origin rather than the COM. Rotation around an
                // off-center mass can thus translate the whole hull near the border.
                let origin = body.translation();
                let origin_sweep =
                    travel + body.local_center_of_mass().coords.norm() * craft.max_spin * TICK;
                if (0..3)
                    .any(|a| origin[a] - origin_sweep < min[a] || origin[a] + origin_sweep > max[a])
                {
                    reach += origin_sweep;
                }
            }
            let bounds = Aabb::from_half_extents(center, Vec3::repeat(reach));
            let stationary_vacuum =
                vacuum && body.vels().is_zero() && craft.throttle == 0. && craft.loads.is_empty();
            let free = craft.dock_count == 0 && craft.frozen.is_none() && !body.is_sleeping() && !stationary_vacuum
                && !ground.may_overlap(bounds.mins.coords, bounds.maxs.coords)
                // Wet hulls retain the original integration and sleep behavior.
                && !(environment.water_density > 0. && water.near(center.coords, reach));
            self.candidates.push(free);
            self.bounds.push(bounds);
        }
        if !self.candidates.iter().any(|&candidate| candidate) || self.bounds.len() <= 1 {
            return;
        }
        self.tree
            .clear_and_rebuild(self.bounds.iter().copied().enumerate(), 0.);
        for (i, free) in self.candidates.iter_mut().enumerate() {
            if *free {
                let mut visit =
                    BoundingVolumeIntersectionsVisitor::new(&self.bounds[i], |other: &usize| {
                        *other == i
                    });
                *free = self
                    .tree
                    .traverse_depth_first_with_stack(&mut visit, &mut self.stack);
            }
        }
    }

    pub(super) fn is_free(&self, index: usize) -> bool {
        self.candidates[index]
    }
}

pub(super) fn advance(
    body: &mut RigidBody,
    craft: &mut Craft,
    water: &fluids::WaterGrid,
    environment: Environment,
    wind: Vec3,
    border: Option<(Vec3, Vec3)>,
    scratch: &mut fluids::Scratch,
    sample: bool,
) -> Result<usize> {
    // Coast in one step only when the four integrations would all be pure translation anyway.
    let steps = if environment.is_force_free()
        && craft.throttle == 0.
        && craft.loads.is_empty()
        && *body.angvel() == Vec3::zeros()
    {
        1
    } else {
        SUBSTEPS
    };
    let dt = TICK / steps as f64;
    for sub in 0..steps {
        let com = *body.center_of_mass();
        let rotation = *body.rotation();
        fluids::apply_forces(
            body,
            craft,
            water,
            environment,
            wind,
            dt,
            scratch,
            sample && sub + 1 == steps,
        )?;
        cap_velocities(body, craft.max_speed, craft.max_spin)?;
        let mut forces = RigidBodyForces::default();
        forces.force = body.user_force();
        forces.torque = body.user_torque();
        let velocities = forces.integrate(dt, body.vels(), body.mass_properties());
        body.set_position(
            velocities.integrate(dt, body.position(), body.local_center_of_mass()),
            false,
        );
        body.set_vels(velocities, false);
        finish_motion(
            body,
            com,
            rotation,
            dt,
            craft.max_speed,
            craft.max_spin,
            border,
        )?;
    }
    craft.moved = true;
    Ok(steps)
}
