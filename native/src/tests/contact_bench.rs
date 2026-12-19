use super::*;
use std::time::Instant;

fn build_pile(width: usize, layers: usize, spacing: f64) -> World {
    let mut world = World::default();
    for x in -2..=(width as i64 / 8 + 2) {
        for z in -2..=(width as i64 / 8 + 2) {
            world.set_terrain(x * 100 + z, &[x as f64 * 16. + 8., -8., z as f64 * 16. + 8.,
                8., 8., 8., 0.6, 0.]).unwrap();
        }
    }
    let block = [0., 0., 0., 0.5, 0.5, 0.5, OAK, 0.55, 0.];
    for y in 0..layers {
        for z in 0..width {
            for x in 0..width {
                let id = (y * width * width + z * width + x + 1) as i64;
                let shift = if y % 2 == 0 { 0. } else { 0.30 };
                let gap = if y == 0 { 0.05 } else { 0.11 };
                let at = state(spacing * x as f64 + shift, 0.5 + gap + 1.10 * y as f64, spacing * z as f64 + shift);
                world.add_uniform(id, &at, &block, &[]).unwrap();
            }
        }
    }
    world
}

fn group_root(groups: &mut [usize], mut at: usize) -> usize {
    while groups[at] != at {
        groups[at] = groups[groups[at]];
        at = groups[at];
    }
    at
}

#[test]
#[ignore = "release-mode benchmark, not a timing assertion"]
fn bench_interacting_crafts() {
    let width: usize = std::env::var("PILE_WIDTH").map_or(Ok(16), |v| v.parse()).unwrap();
    let layers: usize = std::env::var("PILE_LAYERS").map_or(Ok(8), |v| v.parse()).unwrap();
    let rounds: usize = std::env::var("PILE_ROUNDS").map_or(Ok(3), |v| v.parse()).unwrap();
    let ticks: usize = std::env::var("PILE_TICKS").map_or(Ok(100), |v| v.parse()).unwrap();
    let spacing: f64 = std::env::var("PILE_SPACING").map_or(Ok(1.34), |v| v.parse()).unwrap();
    assert!(width > 0 && layers > 1 && rounds > 0 && ticks >= 20 && (0.95..=2.).contains(&spacing));
    let count = width * width * layers;
    let budget = std::env::var("PILE_BUDGET_MS").ok().map_or(0., |s| s.parse::<f64>().unwrap() / 1000.);
    for round in 0..rounds {
        let mut world = build_pile(width, layers, spacing);
        let indices: rustc_hash::FxHashMap<_, _> = world.crafts.values().enumerate()
            .map(|(i, craft)| (craft.handle, i)).collect();
        let mut groups = vec![0; count];
        let mut sizes = vec![0; count];
        let mut biggest = Vec::new();
        let mut samples = Vec::with_capacity(ticks);
        let mut contacts = Vec::new();
        let mut active = Vec::new();
        let mut output = Vec::new();
        let mut contact_ticks = 0;
        for tick in 0..ticks {
            // Periodic equal and opposite nudges keep neighboring columns interacting instead of timing a sleeping pile.
            if tick % 16 == 4 {
                for i in 0..width * width {
                    let sign = if (i % width + i / width + tick / 16) % 2 == 0 { -1. } else { 1. };
                    world.impulse((i + 1) as i64, Vec3::new(sign * 350., 100., sign * 200.)).unwrap();
                }
            }
            let start = Instant::now();
            world.advance_sampled(ZERO, &[], budget).unwrap();
            output.clear();
            world.write_poses(&mut output);
            let elapsed = start.elapsed().as_secs_f64() * 1000.;
            if tick >= 8 {
                samples.push(elapsed);
                active.push(output.len() / RECORD_LEN);
                let (mut pairs, mut largest) = (0, 0);
                for (id, group) in groups.iter_mut().enumerate() { *group = id; }
                sizes.fill(1);
                for pair in world.narrow_phase.contact_pairs().filter(|pair| pair.has_any_active_contact) {
                    let Some(a) = world.colliders[pair.collider1].parent() else { continue };
                    let Some(b) = world.colliders[pair.collider2].parent() else { continue };
                    pairs += 1;
                    let ra = group_root(&mut groups, indices[&a]);
                    let rb = group_root(&mut groups, indices[&b]);
                    if ra != rb {
                        groups[rb] = ra;
                        sizes[ra] += sizes[rb];
                        largest = largest.max(sizes[ra]);
                    }
                }
                biggest.push(largest);
                contacts.push(pairs);
                contact_ticks += usize::from(pairs != 0);
            }
        }
        // Verify the run measured actual craft-to-craft contact and every craft stayed in the world.
        assert_eq!(world.crafts.len(), count);
        assert!(contact_ticks + 2 >= samples.len(), "too few ticks with craft-to-craft contact");
        assert!(world.crafts.values().all(|c| {
            let at = world.bodies[c.handle].translation();
            at.iter().all(|v| v.is_finite()) && at.y > -1.
        }));
        samples.sort_by(f64::total_cmp);
        active.sort_unstable();
        contacts.sort_unstable();
        biggest.sort_unstable();
        let pct = |p: usize| samples[(samples.len() * p).div_ceil(100) - 1];
        eprintln!("PILE round={} bodies={count} spacing={spacing} samples={} budget_ms={} active_p50={} contact_pairs_p50={} largest_group_p50={} largest_group_max={} mean={:.3} p50={:.3} p95={:.3} p99={:.3} max={:.3}",
            round + 1, samples.len(), budget * 1000., active[active.len()/2], contacts[contacts.len()/2], biggest[biggest.len()/2], biggest.last().unwrap(),
            samples.iter().sum::<f64>() / samples.len() as f64, pct(50), pct(95), pct(99), pct(100));
    }
}

#[test]
fn flight_retains_potential_obstacles_and_allows_isolated_motion() {
    let mut world = World::default();
    let block = [0., 0., 0., 0.5, 0.5, 0.5, OAK, 0.55, 0.];
    for i in 0..128 {
        world.add_uniform(i + 1, &state(128. * (i / 2) as f64 + (i % 2) as f64, 50., 0.),
                          &block, &[]).unwrap();
    }
    // These neighbors are deliberately non-consecutive in creation order.
    world.add_uniform(129, &state(0., 50., 10_000.), &block, &[]).unwrap();
    world.add_uniform(130, &state(0., 50., 20_000.), &block, &[]).unwrap();
    world.add_uniform(131, &state(1., 50., 10_000.), &block, &[]).unwrap();
    let crafts = world.crafts.as_mut_slice();
    world.flight.prepare(crafts, &world.bodies, &world.contacts.ground, &world.water, world.environment, None);
    assert_eq!(crafts.iter().enumerate().filter(|(index, _)| world.flight.is_free(*index))
                   .map(|(_, craft)| craft.id).collect::<Vec<_>>(), vec![130]);
}

fn cap_cases() -> Vec<(UnitQuaternion<f64>, UnitQuaternion<f64>, f64, bool)> {
    let mut cases = Vec::new();
    for i in 0..257 {
        let a = i as f64 * 0.117;
        let from = UnitQuaternion::from_euler_angles(a.cos(), a.sin(), 0.7 * a);
        let axis = rapier3d_f64::na::Unit::new_normalize(Vec3::new(a.cos(), a.sin(), 0.3));
        for cap in [0.0_f64, 0.000_156_25, 0.0125, 0.375, 1.5, std::f64::consts::PI] {
            for ratio in [0.0, 0.001, 0.1, 0.5, 0.98, 1.0-f64::EPSILON, 1.0, 1.0+f64::EPSILON, 1.01, 2.0] {
                let to = UnitQuaternion::from_axis_angle(&axis, ratio * cap) * from;
                for to in [to, UnitQuaternion::new_unchecked(-to.into_inner())] {
                    for over in [false, true] { cases.push((from, to, cap, over)); }
                }
            }
        }
    }
    cases
}

#[test]
fn border_fast_path_and_shrinking_border_preserve_tangential_motion() {
    for (x, prior, vx, allowed_x, allowed_vx) in [
        (8., 8., 2., 8., 2.),        // Inside the current border.
        (10., 12., 2., 10., 2.),     // Exactly on it: touching is not crossing.
        (11., 12., -2., 11., -2.),   // Shrunk onto the craft: moving back in.
        (13., 12., 2., 12., 0.),     // Outside and trying to move farther out.
        (-15., -12., 2., -12., 2.),  // Clamp a pose correction, keep inward velocity.
        (-14., -8., -2., -10., 0.),  // Ordinary outward crossing.
    ] {
        let mut body = RigidBodyBuilder::dynamic()
            .translation(Vec3::new(x, 1., 2.))
            .linvel(Vec3::new(vx, -3., 4.))
            .build();
        constrain_to_world(&mut body, Pos::new(prior, 1., 2.), UnitQuaternion::identity(),
                           Vec3::repeat(-10.), Vec3::repeat(10.));
        assert_eq!(*body.translation(), Vec3::new(allowed_x, 1., 2.));
        assert_eq!(*body.linvel(), Vec3::new(allowed_vx, -3., 4.));
    }
}

#[test]
fn motion_caps_match_exact_nalgebra_angle_including_the_boundary() {
    for (from, to, cap, over) in cap_cases() {
        let angle = from.angle_to(&to);
        assert_eq!(motion_cap_angle(&from, &to, cap, over).map(f64::to_bits),
                   (over || angle > cap).then_some(angle.to_bits()));
    }
}

#[test]
#[ignore = "release-mode microbenchmark for the post-solve angular guard only"]
fn bench_motion_cap_guard() {
    use std::hint::black_box;
    let cases: Vec<_> = (0..4096).map(|i| {
        let a = i as f64 * 0.021;
        let from = UnitQuaternion::from_euler_angles(0.3 * a, a.cos(), 0.7 * a);
        let cap = 0.375;
        let ratio = if i % 20 == 0 { 1.0 + 0.2*a.cos() } else { 0.04*a.sin() };
        let to = from * UnitQuaternion::from_euler_angles(0.25 * cap * ratio, cap * ratio, 0.0);
        (from, to, cap, i % 37 == 0)
    }).collect();
    let mut old = Vec::new();
    let mut new = Vec::new();
    for i in 0..14 {
        let mut sample = |fast: bool| {
            let start = Instant::now();
            let mut checksum = 0.;
            for _ in 0..180 {
                for (from, to, cap, over) in black_box(&cases) {
                    let result = if fast { motion_cap_angle(from, to, *cap, *over) } else {
                        let angle = from.angle_to(to);
                        (*over || angle > *cap).then_some(angle)
                    };
                    checksum += result.unwrap_or(0.);
                }
            }
            let t = start.elapsed().as_nanos() as f64 / (180 * cases.len()) as f64;
            if i >= 2 { if fast { new.push(t) } else { old.push(t) }; }
            black_box(checksum).to_bits()
        };
        assert_eq!(sample(i % 2 == 0), sample(i % 2 != 0));
    }
    old.sort_by(f64::total_cmp);
    new.sort_by(f64::total_cmp);
    eprintln!("ANGULAR_GUARD ns/test legacy={:.3} guarded={:.3}", old[old.len()/2], new[new.len()/2]);
}
