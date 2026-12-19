use super::*;
use crate::docking::Constraint;

fn pair() -> World {
    let mut w = World::default();
    w.set_environment(Environment::parse(&[0.; 10]).unwrap());
    for (id, x) in [(1, -0.875), (2, 0.875)] {
        w.add_uniform(id, &state(x, 100., 0.), &CUBE, &[]).unwrap();
    }
    w
}
fn xangle(w: &World) -> f64 {
    let a = &w.bodies[w.crafts[&1].handle]; let b = &w.bodies[w.crafts[&2].handle];
    (a.rotation().inverse() * b.rotation()).scaled_axis().x
}

#[test]
fn hinge_transmits_translation_permits_spin_and_enforces_asymmetric_stops() {
    for limited in [true, false] {
        let mut w = pair();
        let before = w.docking_state(1, 2).unwrap();
        let h = Constraint::Hinge { axis: Vec3::x(), limits: limited.then_some([-0.10, 0.30]) };
        w.add_constraint(42, 1, 2, Vec3::new(0., 100., 0.), h).unwrap();
        assert_eq!(before, w.docking_state(1, 2).unwrap());
        let b = w.crafts[&2].handle;
        w.bodies[b].set_angvel(Vec3::new(2., 0., 0.), true);
        let mut peak: f64 = 0.;
        for _ in 0..30 { w.advance(ZERO).unwrap(); peak = peak.max(xangle(&w)); }
        if limited {
            assert!((0.27..0.34).contains(&peak), "wrong stop: {peak}");
            assert!((-0.12..0.33).contains(&xangle(&w)));
        } else { assert!(peak > 2.0, "welded or limited: {peak}"); }
        let s = w.docking_state(1, 2).unwrap();
        near(s[16] - s[0], 1.75, 0.003);
        w.remove_body(1).unwrap();
        assert!(w.impulse_joints.is_empty() && w.docks.is_empty());
        assert_eq!(w.crafts[&2].dock_count, 0);
    }
}

#[test]
fn suspension_moves_then_damps_back_blocks_lateral_drift_and_detaches() {
    let mut w = pair(); let pivot = Vec3::new(0., 100., 0.);
    w.add_constraint(42, 1, 2, pivot, Constraint::Suspension { axis: Vec3::x(), travel: [-0.2,0.3],
        stiffness: 5000., damping: 700. }).unwrap();
    w.set_linear_velocity(1, Vec3::new(-2., 0., 0.)).unwrap();
    w.set_linear_velocity(2, Vec3::new(2., 0., 0.)).unwrap();
    let mut peak: f64 = 0.;
    for _ in 0..60 {
        w.advance(ZERO).unwrap();
        let s = w.docking_state(1, 2).unwrap(); let d = s[16] - s[0] - 1.75;
        peak = peak.max(d);
        assert!((-0.21..0.32).contains(&d), "hard stops exceeded: {d}");
        near(s[17] - s[1], 0., 1e-6); near(s[18] - s[2], 0., 1e-6);
    }
    assert!(peak > 0.08, "welded spring: {peak}");
    let s = w.docking_state(1, 2).unwrap();
    near(s[16]-s[0], 1.75, 0.003); near(s[23]-s[7], 0., 0.01);
    w.remove_dock(42); w.remove_dock(42);
    assert_eq!(w.crafts[&1].dock_count, 0);
    w.set_linear_velocity(2, Vec3::new(2.,0.,0.)).unwrap();
    for _ in 0..10 { w.advance(ZERO).unwrap(); }
    assert!(w.docking_state(1, 2).unwrap()[16] > 1.7);
}

#[test]
fn invalid_articulations_are_atomic() {
    let mut w = pair();
    for c in [
        Constraint::Hinge { axis: Vec3::zeros(), limits: None },
        Constraint::Hinge { axis: Vec3::x(), limits: Some([0.5, 0.1]) },
        Constraint::Suspension { axis: Vec3::z(), travel: [-0.1, 0.1], stiffness: f64::NAN, damping: 1. }
    ] {
        assert!(w.add_constraint(42, 1, 2, Vec3::new(0.,100.,0.), c).is_err());
        assert_eq!(w.crafts[&1].dock_count, 0); assert!(w.impulse_joints.is_empty());
    }
}

#[test]
#[ignore = "isolated cost sample: cargo test --release --locked articulation_pairs -- --ignored --nocapture"]
fn articulation_pairs() {
    let mut w = World::default();
    w.set_environment(Environment::parse(&[0.; 10]).unwrap());
    for i in 0..128 {
        let x = i as f64 * 6.; let a = 2*i+1; let b = a+1;
        w.add_uniform(a, &state(x-0.875,100.,0.), &CUBE, &[]).unwrap();
        w.add_uniform(b, &state(x+0.875,100.,0.), &CUBE, &[]).unwrap();
        let c = if i%2==0 { Constraint::Hinge { axis: Vec3::x(), limits: Some([-0.5,0.7]) } }
            else { Constraint::Suspension { axis: Vec3::x(), travel: [-0.2,0.3], stiffness: 5000., damping: 700. } };
        w.add_constraint(1000+i, a, b, Vec3::new(x,100.,0.), c).unwrap();
    }
    let mut samples = Vec::new();
    for tick in 0..120 {
        for i in 0..128 {
            if tick%8==0 {
                let b = 2*i+2;
                let sign = if tick%16==0 { 1. } else { -1. };
                if i%2==0 { w.bodies[w.crafts[&b].handle].set_angvel(Vec3::x()*sign, true); }
                else { w.set_linear_velocity(b, Vec3::x()*sign).unwrap(); }
            }
        }
        let t = std::time::Instant::now(); w.advance(ZERO).unwrap();
        if tick >= 20 { samples.push(t.elapsed().as_secs_f64()*1000.); }
    }
    samples.sort_by(f64::total_cmp);
    println!("ARTICULATION_BENCH 256 Minecraft-scale bodies, 64 limited hinges + 64 suspensions; 100 warm native steps median {:.3} ms, p95 {:.3} ms, contacts on", samples[50],samples[94]);
    assert_eq!(w.impulse_joints.len(), 128);
}
