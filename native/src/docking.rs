use super::*;

pub(super) struct Dock {
    first: i64,
    second: i64,
    joint: ImpulseJointHandle,
}

const DOCK_STATE: usize = STATE_LEN + 3;

impl World {
    /// Origin, orientation, linear/angular velocity, then world center of mass for each body.
    /// This also picks up impulses issued since the last published pose.
    pub(super) fn docking_state(&self, first: i64, second: i64) -> Result<[f64; 2 * DOCK_STATE]> {
        let mut output = [0.; 2 * DOCK_STATE];
        for (i, id) in [first, second].into_iter().enumerate() {
            let craft = self.crafts.get(&id).ok_or(Fault::Argument("unknown docking body handle"))?;
            let body = &self.bodies[craft.handle];
            let base = i * DOCK_STATE;
            output[base..base + STATE_LEN].copy_from_slice(&state_of(body, body.vels()));
            output[base + STATE_LEN..base + DOCK_STATE].copy_from_slice(body.center_of_mass().coords.as_slice());
        }
        Ok(output)
    }

    pub(super) fn add_dock(&mut self, id: i64, first: i64, second: i64, point: Vec3) -> Result<()> {
        if first == second || self.docks.contains_key(&id) || self.docks.len() >= MAX_BODIES {
            return Err(Fault::Argument("invalid docking pair or constraint handle"));
        }
        bound(point.iter().copied(), -MAX_WORLD_COORD, MAX_WORLD_COORD, "dock point out of range")?;
        let active = |id| {
            let craft = self.crafts.get(&id).ok_or(Fault::Argument("unknown docking body handle"))?;
            if craft.frozen.is_some() {
                return Err(Fault::Argument("docking needs active bodies"));
            }
            Ok(craft.handle)
        };
        let (a, b) = (active(first)?, active(second)?);
        // Freeze their current relative transform. Both frames start as the same world pose,
        // so the solver sees no artificial separation/orientation error at capture.
        let frame = Pose::from_parts(Translation3::from(point), *self.bodies[a].rotation());
        let local_a = self.bodies[a].position().inverse() * frame;
        let local_b = self.bodies[b].position().inverse() * frame;
        let joint = self.impulse_joints.insert(
            a, b,
            FixedJointBuilder::new()
                .local_frame1(local_a)
                .local_frame2(local_b)
                // Keep normal collision handling, including between these two hulls.
                .contacts_enabled(true),
            true,
        );
        self.docks.insert(id, Dock { first, second, joint });
        for (id, handle) in [(first, a), (second, b)] {
            self.crafts.get_mut(&id).unwrap().dock_count += 1;
            // Undo independent free flight immediately. The linked pair must be solved as one island.
            self.bodies[handle].set_enabled(true);
            self.bodies[handle].wake_up(true);
        }
        self.dirty = true;
        Ok(())
    }

    pub(super) fn remove_dock(&mut self, id: i64) {
        let Some(dock) = self.docks.remove(&id) else { return };
        self.impulse_joints.remove(dock.joint, true);
        for id in [dock.first, dock.second] {
            if let Some(craft) = self.crafts.get_mut(&id) {
                craft.dock_count -= 1;
                self.bodies[craft.handle].wake_up(true);
            }
        }
        self.dirty = true;
    }

    pub(super) fn remove_docks_for(&mut self, id: i64) {
        if !self.crafts.get(&id).is_some_and(|craft| craft.dock_count != 0) {
            return;
        }
        let links: Vec<_> = self.docks.iter()
            .filter_map(|(&link, dock)| (dock.first == id || dock.second == id).then_some(link))
            .collect();
        for link in links {
            self.remove_dock(link);
        }
    }
}
