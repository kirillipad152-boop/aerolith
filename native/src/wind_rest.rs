//! Sufficient (not necessary) static-equilibrium check for an already sleeping, isolated hull.
//! No contacts are synthesized: use the four retained world-space solver points from Rapier.
use super::*;

pub(super) fn balanced(
    craft: &Craft,
    body: &RigidBody,
    narrow: &NarrowPhase,
    colliders: &ColliderSet,
    water: &fluids::WaterGrid,
    env: Environment,
    wind: Vec3,
) -> bool {
    if craft.dock_count != 0
        || !craft.loads.is_empty()
        || craft.throttle != 0.
        || craft.shadow.is_some()
        || body.colliders().len() != 1
        || !body.is_enabled()
        || !body.is_sleeping()
        || !env.has_vertical_gravity()
        || *body.linvel() != Vec3::zeros()
        || *body.angvel() != Vec3::zeros()
        || (env.water_density > 0. && water.near(body.center_of_mass().coords, craft.radius))
    {
        return false;
    }
    let col = body.colliders()[0];
    let mut support = None;
    for p in narrow
        .contact_pairs_with(col)
        .filter(|p| p.has_any_active_contact)
    {
        let is_second = col == p.collider2;
        let other = if is_second { p.collider1 } else { p.collider2 };
        if colliders[other].parent().is_some() {
            return false;
        } // stacked or coupled through other bodies
        for m in &p.manifolds {
            let cs = &m.data.solver_contacts;
            if cs.is_empty() {
                continue;
            }
            let up = if is_second {
                m.data.normal
            } else {
                -m.data.normal
            };
            if support.is_some()
                || cs.len() != 4
                || !(up.y > 0. && up.x.hypot(up.z) <= 1e-4)
                || cs.iter().any(|c| {
                    c.dist > TOUCHING || c.friction <= 0. || c.tangent_velocity != Vec3::zeros()
                })
                || !m.points.iter().any(|pt| pt.data.impulse > 0.)
            {
                return false;
            }
            support = Some((cs, up));
        }
    }
    let Some((cs, up)) = support else {
        return false;
    };
    let com = body.center_of_mass();
    let project = support_frame(up);
    let arms = std::array::from_fn(|i| project(cs[i].point - com));
    let friction = std::array::from_fn(|i| cs[i].friction);
    let weight = env.gravity_at(com.coords) * body.mass();
    let (force, moment) =
        fluids::rest_wind_wrench(craft, body, wind, env.air_density_at(com.coords));
    // The integrator's drag-work cap scales both components by one factor in [0,1].
    // Contact cones are convex: certificates at both ends cover every intermediate scale.
    can_support(&arms, &friction, project(-weight), Vec3::zeros())
        && can_support(
            &arms,
            &friction,
            project(-(weight + force)),
            project(-moment),
        )
}

/// Actual contacts on nominally flat Minecraft stone can have ~1e-6 horizontal normal
/// components. Never flatten the contact cone: resolve even these minute inclinations in
/// its own orthonormal, right-handed basis. The caller still excludes slopes >0.0058 degrees.
fn support_frame(up: Vec3) -> impl Fn(Vec3) -> Vec3 {
    let ny = up.normalize();
    let nx = ny.cross(&Vec3::z()).normalize();
    let nz = nx.cross(&ny);
    move |v| Vec3::new(v.dot(&nx), v.dot(&ny), v.dot(&nz))
}

fn can_support(r: &[Vec3; 4], mu: &[f64; 4], f: Vec3, t: Vec3) -> bool {
    if !(f.y > 0.) {
        return false;
    }
    let avg = (r[0] + r[1] + r[2] + r[3]) * 0.25;
    let mut tangents = [Vec3::new(f.x, 0., f.z) * 0.25; 4];
    let yaw = t.y - avg.z * f.x + avg.x * f.z;
    let mut pair = (0, 1);
    let mut max_len2 = 0.;
    for i in 0..4 {
        for j in i + 1..4 {
            let arm = r[i] - r[j];
            let d = arm.x * arm.x + arm.z * arm.z;
            if d > max_len2 {
                max_len2 = d;
                pair = (i, j);
            }
        }
    }
    if max_len2 < 1e-8 {
        return false;
    }
    let a = r[pair.0] - r[pair.1];
    let couple = Vec3::new(a.z, 0., -a.x) * (yaw / max_len2);
    tangents[pair.0] += couple;
    tangents[pair.1] -= couple;
    // All horizontal forces are now fixed, including their exact lever arms about COM.
    let t_normal = r
        .iter()
        .zip(tangents.iter())
        .fold(t, |res, (arm, ft)| res - arm.cross(ft));
    // n_i = mean + ax*(x_i-mean_x) + az*(z_i-mean_z). Match roll, pitch and weight.
    let (mut xx, mut xz, mut zz) = (0., 0., 0.);
    for p in r {
        let d = p - avg;
        xx += d.x * d.x;
        xz += d.x * d.z;
        zz += d.z * d.z;
    }
    let det = xx * zz - xz * xz;
    if !(det > (xx + zz) * (xx + zz) * 1e-8) {
        return false;
    }
    let bx = t_normal.z - avg.x * f.y;
    let bz = -t_normal.x - avg.z * f.y;
    let (ax, az) = ((zz * bx - xz * bz) / det, (xx * bz - xz * bx) / det);
    (0..4).all(|i| {
        let n = f.y * 0.25 + ax * (r[i].x - avg.x) + az * (r[i].z - avg.z);
        // Deliberately stay well inside both the support and friction cones.
        n > f.y / 16. && tangents[i].norm() < 0.5 * mu[i] * n
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn contact_basis_preserves_small_slope_friction_and_moments() {
        let resolve = support_frame(Vec3::new(-1e-5, 1., -5e-6));
        let patch = [
            Vec3::new(-0.5, -0.5, -0.5),
            Vec3::new(-0.5, -0.5, 0.5),
            Vec3::new(0.5, -0.5, -0.5),
            Vec3::new(0.5, -0.5, 0.5),
        ]
        .map(|v| resolve(v));
        let weight = resolve(Vec3::new(0., 100., 0.));
        assert!(can_support(&patch, &[0.55; 4], weight, Vec3::zeros()));
        // Blindly rounding the normal to world Y would incorrectly accept this icy case.
        assert!(!can_support(&patch, &[1e-7; 4], weight, Vec3::zeros()));
        assert!(!can_support(
            &patch,
            &[0.55; 4],
            weight,
            resolve(Vec3::new(0., 0., 80.))
        ));
    }

    #[test]
    fn supports_both_force_and_moment_or_declines() {
        let r = [
            Vec3::new(-1., -0.5, -1.),
            Vec3::new(1., -0.5, -1.),
            Vec3::new(1., -0.5, 1.),
            Vec3::new(-1., -0.5, 1.),
        ];
        let mu = [0.6; 4];
        let up = Vec3::new(0., 100., 0.);
        assert!(can_support(
            &r,
            &mu,
            up + Vec3::x() * 2.,
            Vec3::new(1., 1., 1.)
        ));
        assert!(!can_support(&r, &mu, -up, Vec3::zeros()));
        assert!(!can_support(&r, &mu, up + Vec3::x() * 90., Vec3::zeros()));
        assert!(!can_support(&r, &mu, up, Vec3::x() * 150.));
        assert!(!can_support(&r, &mu, up, Vec3::y() * 180.));
        assert!(!can_support(&r, &mu, up, Vec3::z() * 150.));
        assert!(!can_support(&[Vec3::zeros(); 4], &mu, up, Vec3::zeros()));
    }
}
