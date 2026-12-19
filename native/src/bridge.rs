use std::any::Any;
use std::sync::{Arc, LazyLock, Mutex, MutexGuard};

use jni::errors::{Error as JniError, ErrorPolicy, Result as JniResult};
use jni::objects::{JClass, JDoubleArray, JPrimitiveArray, TypeArray};
use jni::strings::JNIString;
use jni::sys::{jboolean, jdouble, jlong};
use jni::{Env, EnvUnowned, jni_str};

use super::*;

const MAX_WORLDS: usize = 64;

#[derive(Default)]
struct Registry {
    next: i64,
    worlds: BTreeMap<i64, Arc<Mutex<World>>>,
}

impl Registry {
    fn allocate(&mut self) -> Result<i64> {
        self.next = self
            .next
            .checked_add(1)
            .ok_or(Fault::State("native handles exhausted"))?;
        Ok(self.next)
    }
}

static REGISTRY: LazyLock<Mutex<Registry>> = LazyLock::new(Mutex::default);

fn registry() -> Result<MutexGuard<'static, Registry>> {
    REGISTRY
        .lock()
        .map_err(|_| Fault::State("native physics registry is poisoned"))
}

fn in_world<T>(id: i64, f: impl FnOnce(&mut World) -> Result<T>) -> Result<T> {
    // The registry must not be locked for a whole step: one slow dimension would stall all others.
    let world = registry()?
        .worlds
        .get(&id)
        .cloned()
        .ok_or(Fault::Argument("unknown world handle"))?;
    let mut world = world
        .lock()
        .map_err(|_| Fault::State("native physics world is poisoned"))?;
    f(&mut world)
}

impl From<JniError> for Fault {
    fn from(error: JniError) -> Self {
        Self::Jni(error)
    }
}

pub(super) struct JavaException;

impl<T: Default> ErrorPolicy<T, Fault> for JavaException {
    type Captures<'local: 'native, 'native> = ();

    fn on_error<'local: 'native, 'native>(
        env: &mut Env<'local>,
        _: &mut (),
        fault: Fault,
    ) -> JniResult<T> {
        if !env.exception_check() {
            let state = jni_str!("java/lang/IllegalStateException");
            let (class, msg) = match fault {
                Fault::Argument(message) => (
                    jni_str!("java/lang/IllegalArgumentException"),
                    JNIString::new(message),
                ),
                Fault::State(message) => (state, JNIString::new(message)),
                Fault::Jni(error) => (state, JNIString::new(error.to_string())),
            };
            match env.throw_new(class, msg) {
                Err(JniError::JavaException) | Ok(()) => (),
                Err(other) => return Err(other),
            }
        }
        Ok(T::default())
    }

    fn on_panic<'local: 'native, 'native>(
        env: &mut Env<'local>,
        _: &mut (),
        _: Box<dyn Any + Send>,
    ) -> JniResult<T> {
        Self::on_error(env, &mut (), Fault::State("native physics panicked"))
    }
}

pub(super) fn read_array<T: TypeArray + Default>(
    env: &Env,
    array: &JPrimitiveArray<T>,
    max: usize,
) -> Result<Vec<T>> {
    if array.as_raw().is_null() {
        return Err(Fault::Argument("native physics arrays must not be null"));
    }
    let len = array.len(env)?;
    if len > max {
        return Err(Fault::Argument(
            "native physics array exceeds its maximum length",
        ));
    }
    let mut data = vec![T::default(); len];
    if len > 0 {
        array.get_region(env, 0, &mut data)?;
    }
    Ok(data)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_createWorld<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
) -> jlong {
    env.with_env(|_| {
        let mut registry = registry()?;
        if registry.worlds.len() >= MAX_WORLDS {
            return Err(Fault::State("native world limit reached"));
        }
        let id = registry.allocate()?;
        registry.worlds.insert(id, Arc::default());
        Ok(id)
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_destroyWorld<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
) {
    env.with_env(|_| {
        registry()?
            .worlds
            .remove(&world)
            .ok_or(Fault::Argument("unknown world handle"))?;
        Ok(())
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_addBody<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    state: JDoubleArray<'a>,
    boxes: JDoubleArray<'a>,
    friction_cells: JDoubleArray<'a>,
    masses: JDoubleArray<'a>,
    surfaces: JDoubleArray<'a>,
) -> jlong {
    env.with_env(|env| {
        let state = read_array(env, &state, STATE_LEN)?;
        let boxes = read_array(env, &boxes, 8 * MAX_BOXES)?;
        let cells = read_array(env, &friction_cells, MAX_BOXES)?;
        let masses = read_array(env, &masses, 7 * MAX_PARTS)?;
        let surfaces = read_array(env, &surfaces, 8 * MAX_SURFACES)?;
        let id = registry()?.allocate()?;
        in_world(world, |w| w.add_body(id, &state, &boxes, &cells, &masses, &surfaces))?;
        Ok(id)
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_addBodyWithCavities<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    state: JDoubleArray<'a>,
    boxes: JDoubleArray<'a>,
    friction_cells: JDoubleArray<'a>,
    masses: JDoubleArray<'a>,
    extra: JDoubleArray<'a>,
    surfaces: JDoubleArray<'a>,
    cavities: JDoubleArray<'a>,
) -> jlong {
    env.with_env(|env| {
        let state = read_array(env, &state, STATE_LEN)?;
        let boxes = read_array(env, &boxes, 8 * MAX_BOXES)?;
        let cells = read_array(env, &friction_cells, MAX_BOXES)?;
        let masses = read_array(env, &masses, 7 * MAX_PARTS)?;
        let extra = read_array(env, &extra, 7 * MAX_PARTS)?;
        let surfaces = read_array(env, &surfaces, 8 * MAX_SURFACES)?;
        let cavities = read_array(env, &cavities, 6 * MAX_BOXES)?;
        let id = registry()?.allocate()?;
        in_world(world, |w| {
            w.add_body_with_cavities(id, &state, &boxes, &cells, &masses, &extra, &surfaces, &cavities)
        })?;
        Ok(id)
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_removeBody<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    body: jlong,
) {
    env.with_env(|_| in_world(world, |w| w.remove_body(body)))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_dockingState<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    first: jlong,
    second: jlong,
) -> JDoubleArray<'a> {
    env.with_env(|env| {
        let data = in_world(world, |w| w.docking_state(first, second))?;
        let result = env.new_double_array(data.len())?;
        result.set_region(env, 0, &data)?;
        Ok(result)
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_addDock<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    first: jlong,
    second: jlong,
    x: jdouble,
    y: jdouble,
    z: jdouble,
) -> jlong {
    env.with_env(|_| {
        let id = registry()?.allocate()?;
        in_world(world, |w| w.add_dock(id, first, second, Vec3::new(x, y, z)))?;
        Ok(id)
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_addMechanicalJoint<'a>(
    mut env: EnvUnowned<'a>, _: JClass<'a>, world: jlong, first: jlong, second: jlong,
    kind: jni::sys::jint, x: jdouble, y: jdouble, z: jdouble,
    ax: jdouble, ay: jdouble, az: jdouble,
    min: jdouble, max: jdouble, stiffness: jdouble, damping: jdouble,
) -> jlong {
    env.with_env(|_| {
        let id = registry()?.allocate()?;
        let axis = Vec3::new(ax, ay, az);
        let constraint = match kind {
            0 => docking::Constraint::Hinge { axis, limits: None },
            1 => docking::Constraint::Hinge { axis, limits: Some([min, max]) },
            2 => docking::Constraint::Suspension { axis, travel: [min, max], stiffness, damping },
            _ => return Err(Fault::Argument("unknown joint kind")),
        };
        in_world(world, |w| w.add_constraint(id, first, second, Vec3::new(x, y, z), constraint))?;
        Ok(id)
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_removeDock<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    dock: jlong,
) {
    env.with_env(|_| in_world(world, |w| {
        w.remove_dock(dock);
        Ok(())
    }))
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_setActive<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    body: jlong,
    active: jboolean,
) {
    env.with_env(|_| in_world(world, |w| w.set_active(body, active)))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_setThrottle<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    body: jlong,
    throttle: jdouble,
) {
    env.with_env(|_| in_world(world, |w| w.set_throttle(body, throttle)))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_setFlaps<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    body: jlong,
    flaps: jdouble,
) {
    env.with_env(|_| in_world(world, |w| w.set_flaps(body, flaps)))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_setControls<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    body: jlong,
    pitch: jdouble,
    yaw: jdouble,
    roll: jdouble,
) {
    env.with_env(|_| in_world(world, |w| w.set_controls(body, pitch, yaw, roll)))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_impulse<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    body: jlong,
    ix: jdouble,
    iy: jdouble,
    iz: jdouble,
) {
    env.with_env(|_| in_world(world, |w| w.impulse(body, Vec3::new(ix, iy, iz))))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_setLocalWinds<'a>(
    mut env: EnvUnowned<'a>, _: JClass<'a>, world: jlong, balanced: jboolean, overrides: JDoubleArray<'a>,
) {
    env.with_env(|env| {
        let values = read_array(env, &overrides, MAX_BODIES * 4)?;
        let rows = records::<4>(&values, MAX_BODIES)?;
        in_world(world, |w| {
            for &[id,x,y,z] in rows {
                if !id.is_finite() || id.fract() != 0. || w.crafts.get(&(id as i64)).is_none() {
                    return Err(Fault::Argument("invalid local wind body"));
                }
                bound([x,y,z], -MAX_MEDIUM_SPEED, MAX_MEDIUM_SPEED, "local wind out of range")?;
            }
            for c in w.crafts.as_mut_slice() { c.local_wind = None; }
            for &[id,x,y,z] in rows { w.craft_mut(id as i64)?.local_wind = Some(Vec3::new(x,y,z)); }
            w.support_wind_sleep = balanced;
            Ok(())
        })
    }).resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_setEnvironment<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    configuration: JDoubleArray<'a>,
) {
    env.with_env(|env| {
        let values = read_array(env, &configuration, 11)?;
        let environment = Environment::parse(&values)?;
        in_world(world, |w| {
            w.set_environment(environment);
            Ok(())
        })
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_setFlightBounds<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    min_x: jdouble,
    min_y: jdouble,
    min_z: jdouble,
    max_x: jdouble,
    max_y: jdouble,
    max_z: jdouble,
) {
    env.with_env(|_| {
        in_world(world, |w| {
            w.set_flight_bounds(Vec3::new(min_x, min_y, min_z), Vec3::new(max_x, max_y, max_z))
        })
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_setFloodDisplacement<'a>(
    mut env: EnvUnowned<'a>, _: JClass<'a>, world: jlong, body: jlong, correction: JDoubleArray<'a>,
) {
    env.with_env(|env| {
        let data = read_array(env, &correction, 7 * 4)?;
        in_world(world, |w| w.set_flood_displacement(body, &data))
    }).resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_setExtraMass<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    body: jlong,
    masses: JDoubleArray<'a>,
) {
    env.with_env(|env| {
        let masses = read_array(env, &masses, 7 * MAX_PARTS)?;
        in_world(world, |w| w.set_extra_mass(body, &masses))
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_setSpeedLimit<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    body: jlong,
    speed: jdouble,
) {
    env.with_env(|_| in_world(world, |w| w.set_speed_limit(body, speed)))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_setLinearVelocity<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    body: jlong,
    vx: jdouble,
    vy: jdouble,
    vz: jdouble,
) {
    env.with_env(|_| in_world(world, |w| w.set_linear_velocity(body, Vec3::new(vx, vy, vz))))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_staffPull<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    body: jlong,
    ix: jdouble,
    iy: jdouble,
    iz: jdouble,
    qx: jdouble,
    qy: jdouble,
    qz: jdouble,
    qw: jdouble,
) {
    env.with_env(|_| {
        in_world(world, |w| {
            w.staff_pull(body, Vec3::new(ix, iy, iz), Quaternion::new(qw, qx, qy, qz))
        })
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_impulseAt<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    body: jlong,
    ix: jdouble,
    iy: jdouble,
    iz: jdouble,
    px: jdouble,
    py: jdouble,
    pz: jdouble,
) {
    env.with_env(|_| {
        in_world(world, |w| {
            w.impulse_at(body, Vec3::new(ix, iy, iz), Pos::new(px, py, pz))
        })
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_loadAt<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    body: jlong,
    ix: jdouble,
    iy: jdouble,
    iz: jdouble,
    px: jdouble,
    py: jdouble,
    pz: jdouble,
    still: jboolean,
) {
    env.with_env(|_| {
        in_world(world, |w| {
            w.load_at(body, Vec3::new(ix, iy, iz), Some(Pos::new(px, py, pz)), still)
        })
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_loadAtCenter<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    body: jlong,
    ix: jdouble,
    iy: jdouble,
    iz: jdouble,
) {
    env.with_env(|_| in_world(world, |w| w.load_at(body, Vec3::new(ix, iy, iz), None, false)))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_wake<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    body: jlong,
) {
    env.with_env(|_| in_world(world, |w| w.wake(body)))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_setTerrain<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    key: jlong,
    boxes: JDoubleArray<'a>,
) {
    env.with_env(|env| {
        let data = read_array(env, &boxes, 8 * MAX_TERRAIN_TILE)?;
        in_world(world, |w| w.set_terrain(key, &data))
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_setWater<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    key: jlong,
    cells: JDoubleArray<'a>,
) {
    env.with_env(|env| {
        let data = read_array(env, &cells, 7 * MAX_WATER_TILE)?;
        in_world(world, |w| w.water.replace(key, &data))
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_step<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    wind_x: jdouble,
    wind_y: jdouble,
    wind_z: jdouble,
) -> JDoubleArray<'a> {
    env.with_env(|env| {
        let data = in_world(world, |w| w.step(Vec3::new(wind_x, wind_y, wind_z)))?;
        let array = env.new_double_array(data.len())?;
        if !data.is_empty() {
            array.set_region(env, 0, &data)?;
        }
        Ok(array)
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_NativePhysics_stepWithAirLoads<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    world: jlong,
    wind_x: jdouble,
    wind_y: jdouble,
    wind_z: jdouble,
    watched: jni::objects::JLongArray<'a>,
) -> JDoubleArray<'a> {
    env.with_env(|env| {
        let mut ids = read_array(env, &watched, 32)?;
        ids.sort_unstable();
        ids.dedup();
        let data = in_world(world, |w| w.step_with_air_loads(Vec3::new(wind_x, wind_y, wind_z), &ids))?;
        let array = env.new_double_array(data.len())?;
        array.set_region(env, 0, &data)?;
        Ok(array)
    })
    .resolve::<JavaException>()
}

#[test]
fn one_busy_world_does_not_lock_the_rest() {
    use std::{sync::mpsc, thread, time::Duration};

    let (a, b) = {
        let mut registry = registry().unwrap();
        let a = registry.allocate().unwrap();
        let b = registry.allocate().unwrap();
        registry.worlds.insert(a, Arc::default());
        registry.worlds.insert(b, Arc::default());
        (a, b)
    };
    let (entered, start) = mpsc::channel();
    let (release, wait) = mpsc::channel();
    let slow = thread::spawn(move || {
        in_world(a, |_| {
            entered.send(()).unwrap();
            wait.recv().unwrap();
            Ok(())
        })
        .unwrap();
    });
    start.recv().unwrap();
    let (finished, done) = mpsc::channel();
    let fast = thread::spawn(move || {
        in_world(b, |_| Ok(())).unwrap();
        finished.send(()).unwrap();
    });
    let independent = done.recv_timeout(Duration::from_secs(2)).is_ok();
    release.send(()).unwrap();
    slow.join().unwrap();
    fast.join().unwrap();
    let mut registry = registry().unwrap();
    registry.worlds.remove(&a);
    registry.worlds.remove(&b);
    assert!(independent, "a busy native world blocked a different dimension");
}
