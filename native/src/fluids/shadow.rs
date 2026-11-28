use super::*;
use rapier3d_f64::parry::partitioning::Qbvh;
use rapier3d_f64::parry::query::{Ray, RayCast, visitors::RayIntersectionsVisitor};

const REACH: f64 = 16.;
const CLEARANCE: f64 = 1.0e-5;
const MIN_EXPOSURE: f64 = 0.16;

pub(in crate) struct Shadow {
    boxes: Vec<Aabb>,
    tree: Qbvh<usize>,
    flow: Vec3,
    spin: Vec3,
    pub weights: Vec<f64>,
    pub regroup: bool,
}

impl Shadow {
    pub fn new(boxes: &[BoxShape], surfaces: &[Surface]) -> Option<Self> {
        let face_only = !surfaces.iter().any(|surface| surface.kind.is_foil());
        // shortcut: very large hulls keep the uniform-flow fast path, upgrade with a spatially coarsened surface mesh.
        if surfaces.len() > 16_384 || surfaces.is_empty() || boxes.is_empty() || (boxes.len() == 1 && face_only) {
            return None;
        }
        let boxes: Vec<_> = boxes
            .iter()
            .map(|b| Aabb::from_half_extents(b.center, b.half.add_scalar(-CLEARANCE)))
            .collect();
        let mut tree = Qbvh::new();
        tree.clear_and_rebuild(boxes.iter().copied().enumerate(), 0.0);
        Some(Self {
            boxes,
            tree,
            flow: Vec3::zeros(),
            spin: Vec3::zeros(),
            weights: Vec::new(),
            regroup: false,
        })
    }

    pub fn update(&mut self, surfaces: &[Surface], velocity: Vec3, spin: Vec3, com: Pos, radius: f64, stack: &mut Vec<u32>) {
        let speed = (velocity.norm() + spin.norm() * radius).max(1.0e-9);
        let flow = velocity / speed;
        let scaled_spin = spin * (radius / speed);
        // shortcut: cache a similar velocity field, upgrade with per-panel interpolation if edge loads flicker.
        if !self.weights.is_empty()
            && (self.flow - flow).norm_squared() + (self.spin - scaled_spin).norm_squared() < 0.12 * 0.12 {
            return;
        }
        self.weights.clear();
        self.weights.reserve(surfaces.len());
        for surface in surfaces {
            let relative = velocity + spin.cross(&(surface.point - com));
            let weight = relative.try_normalize(1.0e-9).map_or(1., |upwind| self.exposure(surface, upwind, stack));
            self.weights.push(weight);
        }
        self.flow = flow;
        self.spin = scaled_spin;
        self.regroup = true;
    }

    fn exposure(&self, surface: &Surface, upwind: Vec3, stack: &mut Vec<u32>) -> f64 {
        let origin = match surface.kind {
            SurfaceKind::Thrust => return 1.,
            SurfaceKind::Face if surface.direction.dot(&upwind) < -0.5 => return 1.,
            SurfaceKind::Face => surface.point + surface.direction * CLEARANCE,
            // A foil is sampled at the centre of its own block, which must not occlude it.
            _ => surface.point + upwind * (0.5 / upwind.amax() + 2. * CLEARANCE),
        };
        let ray = Ray::new(origin, upwind);
        let mut nearest = REACH;
        let mut intersect = |index: &usize| {
            if let Some(hit) = self.boxes[*index].cast_local_ray(&ray, nearest, true) {
                nearest = hit;
            }
            nearest > 0.
        };
        self.tree.traverse_depth_first_with_stack(
            &mut RayIntersectionsVisitor::new(&ray, REACH, &mut intersect),
            stack,
        );
        // Leave residual force in the wake, fading to free stream with distance.
        MIN_EXPOSURE + (1. - MIN_EXPOSURE) * (nearest / REACH).powi(2)
    }
}
