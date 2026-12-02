use std::collections::BTreeMap;
use std::sync::{Arc, LazyLock, Mutex, MutexGuard};

use jni::objects::{JByteArray, JClass, JDoubleArray, JFloatArray, JIntArray, JLongArray};
use jni::sys::{jboolean, jdouble, jfloat, jint, jlong};
use jni::{Env, EnvUnowned};

use crate::bridge::{JavaException, read_array};
use crate::gas::{GasGrid, PHASES_COUNT};
use crate::{Fault, Result};

const MAX_GAS_GRIDS: usize = 4096;
const MAX_CELLS: usize = 4_000_000;

struct GasHolder {
    grid: GasGrid,
    i8_a: Vec<i8>,
    i8_b: Vec<i8>,
    spray_cells: Vec<i32>,
}

impl GasHolder {
    fn new(grid: GasGrid) -> Self {
        let len = grid.nx * grid.ny * grid.nz;
        Self {
            grid,
            i8_a: vec![0; len],
            i8_b: vec![0; len],
            spray_cells: Vec::new(),
        }
    }
}

#[derive(Default)]
struct GasRegistry {
    next: i64,
    grids: BTreeMap<i64, Arc<Mutex<GasHolder>>>,
}

impl GasRegistry {
    fn allocate(&mut self) -> Result<i64> {
        self.next = self
            .next
            .checked_add(1)
            .ok_or(Fault::State("native gas handles exhausted"))?;
        Ok(self.next)
    }
}

static GAS_REGISTRY: LazyLock<Mutex<GasRegistry>> = LazyLock::new(Mutex::default);

fn gas_registry() -> Result<MutexGuard<'static, GasRegistry>> {
    GAS_REGISTRY
        .lock()
        .map_err(|_| Fault::State("native gas registry is poisoned"))
}

fn in_gas<T>(id: i64, f: impl FnOnce(&mut GasHolder) -> Result<T>) -> Result<T> {
    let holder = gas_registry()?
        .grids
        .get(&id)
        .cloned()
        .ok_or(Fault::Argument("unknown gas grid handle"))?;
    let mut guard = holder
        .lock()
        .map_err(|_| Fault::State("native gas grid is poisoned"))?;
    f(&mut guard)
}

fn read_bytes_into<'a>(env: &Env, array: &JByteArray<'a>, dst: &mut Vec<i8>, expected: usize) -> Result<()> {
    if array.as_raw().is_null() {
        return Err(Fault::Argument("gas mask array must not be null"));
    }
    let len = array.len(env)?;
    if len != expected {
        return Err(Fault::Argument("mask has the wrong size"));
    }
    dst.resize(len, 0);
    if len > 0 {
        array.get_region(env, 0, dst)?;
    }
    Ok(())
}

fn check_cell(grid: &GasGrid, x: jint, y: jint, z: jint) -> Result<(usize, usize, usize)> {
    if x < 0
        || y < 0
        || z < 0
        || (x as usize) >= grid.nx
        || (y as usize) >= grid.ny
        || (z as usize) >= grid.nz
    {
        return Err(Fault::Argument("cell coordinate out of bounds"));
    }
    Ok((x as usize, y as usize, z as usize))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_create<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    nx: jint,
    ny: jint,
    nz: jint,
    h: jfloat,
) -> jlong {
    env.with_env(|_| {
        if nx < 2 || ny < 2 || nz < 2 {
            return Err(Fault::Argument(
                "A gas grid needs at least 2 cells each way",
            ));
        }
        let grid = GasGrid::new(nx as usize, ny as usize, nz as usize, h)?;
        let mut reg = gas_registry()?;
        if reg.grids.len() >= MAX_GAS_GRIDS {
            return Err(Fault::State("native gas grid limit reached"));
        }
        let id = reg.allocate()?;
        reg.grids.insert(id, Arc::new(Mutex::new(GasHolder::new(grid))));
        Ok(id)
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_destroy<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
) {
    env.with_env(|_| {
        if let Ok(mut reg) = gas_registry() {
            reg.grids.remove(&handle);
        }
        Ok(())
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_setAmbient<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    density: jfloat,
) {
    env.with_env(|_| in_gas(handle, |h| { h.grid.set_ambient(density); Ok(()) }))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_setAmbientDensity<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    density: jfloat,
) {
    env.with_env(|_| in_gas(handle, |h| { h.grid.set_ambient_density(density); Ok(()) }))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_setSoundSpeed<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    c: jfloat,
) {
    env.with_env(|_| in_gas(handle, |h| { h.grid.set_sound_speed(c); Ok(()) }))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_setMaxSpeed<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    max_speed: jfloat,
) {
    env.with_env(|_| in_gas(handle, |h| { h.grid.set_max_speed(max_speed); Ok(()) }))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_setVorticity<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    vorticity: jfloat,
) {
    env.with_env(|_| in_gas(handle, |h| { h.grid.set_vorticity(vorticity); Ok(()) }))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_setBuoyancy<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    buoyancy: jfloat,
) {
    env.with_env(|_| in_gas(handle, |h| { h.grid.set_buoyancy(buoyancy); Ok(()) }))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_setHeatDecaySeconds<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    seconds: jfloat,
) {
    env.with_env(|_| in_gas(handle, |h| { h.grid.set_heat_decay_seconds(seconds); Ok(()) }))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_setPressureIterations<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    iterations: jint,
) {
    env.with_env(|_| {
        in_gas(handle, |h| {
            h.grid.set_pressure_iterations(iterations.max(0) as usize);
            Ok(())
        })
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_setPressureTolerance<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    tolerance: jfloat,
) {
    env.with_env(|_| in_gas(handle, |h| { h.grid.set_pressure_tolerance(tolerance); Ok(()) }))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_setFarFieldSeconds<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    seconds: jfloat,
) {
    env.with_env(|_| in_gas(handle, |h| { h.grid.set_far_field_seconds(seconds); Ok(()) }))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_setSolids<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    mask: JByteArray<'a>,
) -> jboolean {
    env.with_env(|env| {
        in_gas(handle, |h| {
            let cells = h.grid.nx * h.grid.ny * h.grid.nz;
            read_bytes_into(env, &mask, &mut h.i8_a, cells)?;
            let changed = h.grid.set_solids(&h.i8_a)?;
            Ok(changed)
        })
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_setSolidsMerged<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    terrain: JByteArray<'a>,
    craft: JByteArray<'a>,
    open_cells: JIntArray<'a>,
) -> jboolean {
    env.with_env(|env| {
        let open = if open_cells.as_raw().is_null() {
            Vec::new()
        } else {
            read_array(env, &open_cells, 4096)?
        };
        in_gas(handle, |h| {
            let cells = h.grid.nx * h.grid.ny * h.grid.nz;
            read_bytes_into(env, &terrain, &mut h.i8_a, cells)?;
            read_bytes_into(env, &craft, &mut h.i8_b, cells)?;
            h.grid.set_solids_merged(&mut h.i8_a, &h.i8_b, &open)
        })
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_setSolid<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    x: jint,
    y: jint,
    z: jint,
    value: jboolean,
) {
    env.with_env(|_| {
        in_gas(handle, |h| {
            let (ux, uy, uz) = check_cell(&h.grid, x, y, z)?;
            h.grid.set_solid(ux, uy, uz, value);
            Ok(())
        })
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_isSolid<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    x: jint,
    y: jint,
    z: jint,
) -> jboolean {
    env.with_env(|_| {
        in_gas(handle, |h| {
            let (ux, uy, uz) = check_cell(&h.grid, x, y, z)?;
            Ok(h.grid.is_solid(ux, uy, uz))
        })
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_clearSolids<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
) {
    env.with_env(|_| in_gas(handle, |h| { h.grid.clear_solids(); Ok(()) }))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_setRegion<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    mask: JByteArray<'a>,
) -> jboolean {
    env.with_env(|env| {
        in_gas(handle, |h| {
            let cells = h.grid.nx * h.grid.ny * h.grid.nz;
            read_bytes_into(env, &mask, &mut h.i8_a, cells)?;
            h.grid.set_region(&h.i8_a)
        })
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_shift<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    dx: jint,
    dy: jint,
    dz: jint,
) {
    env.with_env(|_| in_gas(handle, |h| { h.grid.shift(dx, dy, dz); Ok(()) }))
        .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_inject<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    x: jint,
    y: jint,
    z: jint,
    mass_flow: jdouble,
    vx: jdouble,
    vy: jdouble,
    vz: jdouble,
    temp_excess: jdouble,
    fume: jdouble,
    seconds: jdouble,
) {
    env.with_env(|_| {
        in_gas(handle, |h| {
            let (ux, uy, uz) = check_cell(&h.grid, x, y, z)?;
            h.grid.inject(ux, uy, uz, mass_flow, vx, vy, vz, temp_excess, fume, seconds);
            Ok(())
        })
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_injectBatch<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    xyz: JIntArray<'a>,
    count: jint,
    mass_each: jdouble,
    vx: jdouble,
    vy: jdouble,
    vz: jdouble,
    temp_excess: jdouble,
    fume: jdouble,
    seconds: jdouble,
) {
    env.with_env(|env| {
        if count <= 0 {
            return Ok(());
        }
        let coords = read_array(env, &xyz, 3 * 4096)?;
        let n = (count as usize).min(coords.len() / 3);
        in_gas(handle, |h| {
            for i in 0..n {
                let (ux, uy, uz) = check_cell(&h.grid, coords[i * 3], coords[i * 3 + 1], coords[i * 3 + 2])?;
                h.grid.inject(ux, uy, uz, mass_each, vx, vy, vz, temp_excess, fume, seconds);
            }
            Ok(())
        })
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_setVelocity<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    x: jint,
    y: jint,
    z: jint,
    vx: jfloat,
    vy: jfloat,
    vz: jfloat,
) {
    env.with_env(|_| {
        in_gas(handle, |h| {
            let (ux, uy, uz) = check_cell(&h.grid, x, y, z)?;
            h.grid.set_velocity(ux, uy, uz, vx, vy, vz);
            Ok(())
        })
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_step<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    dt: jfloat,
    out_meta: JDoubleArray<'a>,
) {
    env.with_env(|env| {
        let meta = in_gas(handle, |h| {
            h.grid.step(dt);
            let ab = h.grid.active_box();
            Ok([
                h.grid.cells_last_step() as f64,
                h.grid.iterations_last_step() as f64,
                h.grid.residual_last_step() as f64,
                ab[0] as f64,
                ab[1] as f64,
                ab[2] as f64,
                ab[3] as f64,
                ab[4] as f64,
                ab[5] as f64,
                h.grid.peak_gauge_pressure() as f64,
                h.grid.mass_injected(),
            ])
        })?;
        if !out_meta.as_raw().is_null() && out_meta.len(env)? >= meta.len() {
            out_meta.set_region(env, 0, &meta)?;
        }
        Ok(())
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_density<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    x: jint,
    y: jint,
    z: jint,
) -> jfloat {
    env.with_env(|_| {
        in_gas(handle, |h| {
            let (ux, uy, uz) = check_cell(&h.grid, x, y, z)?;
            Ok(h.grid.density(ux, uy, uz))
        })
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_heat<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    x: jint,
    y: jint,
    z: jint,
) -> jfloat {
    env.with_env(|_| {
        in_gas(handle, |h| {
            let (ux, uy, uz) = check_cell(&h.grid, x, y, z)?;
            Ok(h.grid.heat(ux, uy, uz))
        })
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_fume<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    x: jint,
    y: jint,
    z: jint,
) -> jfloat {
    env.with_env(|_| {
        in_gas(handle, |h| {
            let (ux, uy, uz) = check_cell(&h.grid, x, y, z)?;
            Ok(h.grid.fume(ux, uy, uz))
        })
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_velocity<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    x: jint,
    y: jint,
    z: jint,
    out: JFloatArray<'a>,
) {
    env.with_env(|env| {
        if out.as_raw().is_null() || out.len(env)? < 3 {
            return Err(Fault::Argument("velocity output needs 3 floats"));
        }
        let v = in_gas(handle, |h| {
            let (ux, uy, uz) = check_cell(&h.grid, x, y, z)?;
            Ok(h.grid.velocity(ux, uy, uz))
        })?;
        out.set_region(env, 0, &v)?;
        Ok(())
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_excessMass<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
) -> jdouble {
    env.with_env(|_| in_gas(handle, |h| Ok(h.grid.excess_mass())))
        .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_totalMass<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
) -> jdouble {
    env.with_env(|_| in_gas(handle, |h| Ok(h.grid.total_mass())))
        .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_peakGaugePressure<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
) -> jfloat {
    env.with_env(|_| in_gas(handle, |h| Ok(h.grid.peak_gauge_pressure())))
        .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_kineticEnergy<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
) -> jdouble {
    env.with_env(|_| in_gas(handle, |h| Ok(h.grid.kinetic_energy())))
        .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_phaseNanos<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
) -> JLongArray<'a> {
    env.with_env(|env| {
        let nanos = in_gas(handle, |h| {
            let p = h.grid.phase_nanos();
            let mut out = [0i64; PHASES_COUNT];
            for i in 0..PHASES_COUNT {
                out[i] = p[i] as i64;
            }
            Ok(out)
        })?;
        let arr = env.new_long_array(PHASES_COUNT)?;
        arr.set_region(env, 0, &nanos)?;
        Ok(arr)
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_collectWallFaces<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    min_gauge: jfloat,
    min_watts: jfloat,
) -> JDoubleArray<'a> {
    env.with_env(|env| {
        let flat = in_gas(handle, |h| {
            let mut flat = Vec::new();
            h.grid.for_each_wall_face(min_gauge, min_watts, |f| flat.extend_from_slice(&[
                f.cell as f64, f.nx as f64, f.ny as f64, f.nz as f64, f.gauge as f64, f.watts as f64, f.shear as f64,
            ]));
            Ok(flat)
        })?;
        let arr = env.new_double_array(flat.len())?;
        if !flat.is_empty() {
            arr.set_region(env, 0, &flat)?;
        }
        Ok(arr)
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_collectTelemetry<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    max_cells: jint,
    min_gauge: jfloat,
    min_heat: jfloat,
    out_cells: JIntArray<'a>,
    out_gauge: JFloatArray<'a>,
    out_heat: JFloatArray<'a>,
) -> jint {
    env.with_env(|env| {
        if max_cells <= 0 {
            return Ok(0);
        }
        let cap = (max_cells as usize).min(MAX_CELLS);
        let items = in_gas(handle, |h| Ok(h.grid.collect_telemetry(cap, min_gauge, min_heat)))?;
        let n = items.len();
        if n > 0 {
            let mut cells = Vec::with_capacity(n);
            let mut gauge = Vec::with_capacity(n);
            let mut heat = Vec::with_capacity(n);
            for (c, g, ht) in items {
                cells.push(c);
                gauge.push(g);
                heat.push(ht);
            }
            out_cells.set_region(env, 0, &cells)?;
            out_gauge.set_region(env, 0, &gauge)?;
            out_heat.set_region(env, 0, &heat)?;
        }
        Ok(n as jint)
    })
    .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_addWaterBatch<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    xyz: JIntArray<'a>,
    kg_per_s: JDoubleArray<'a>,
    count: jint,
) {
    env.with_env(|env| {
        if count <= 0 {
            return Ok(());
        }
        let coords = read_array(env, &xyz, 3 * 8192)?;
        let rates: Vec<f64> = read_array(env, &kg_per_s, 8192)?;
        let n = (count as usize).min(coords.len() / 3).min(rates.len());
        in_gas(handle, |h| {
            for i in 0..n {
                let (ux, uy, uz) = check_cell(&h.grid, coords[i * 3], coords[i * 3 + 1], coords[i * 3 + 2])?;
                h.grid.add_water(ux, uy, uz, rates[i]);
            }
            Ok(())
        })
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_addUniformWater<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
    cells: JIntArray<'a>,
    count: jint,
    kg_per_cell: jdouble,
) {
    env.with_env(|env| {
        if !(0..=8192).contains(&count) || cells.as_raw().is_null() || cells.len(env)? < count as usize {
            return Err(Fault::Argument("invalid gas spray cell count"));
        }
        in_gas(handle, |h| {
            h.spray_cells.resize(count as usize, 0);
            cells.get_region(env, 0, &mut h.spray_cells)?;
            let len = h.grid.nx * h.grid.ny * h.grid.nz;
            if h.spray_cells.iter().any(|&c| c < 0 || c as usize >= len) {
                return Err(Fault::Argument("gas spray cell out of bounds"));
            }
            for &c in &h.spray_cells {
                h.grid.add_water_cell(c as usize, kg_per_cell);
            }
            Ok(())
        })
    })
    .resolve::<JavaException>();
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_steamRate<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
) -> jdouble {
    env.with_env(|_| in_gas(handle, |h| Ok(h.grid.water_stats().0)))
        .resolve::<JavaException>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_aerolith_gas_NativeGas_latentWatts<'a>(
    mut env: EnvUnowned<'a>,
    _: JClass<'a>,
    handle: jlong,
) -> jdouble {
    env.with_env(|_| in_gas(handle, |h| Ok(h.grid.water_stats().1)))
        .resolve::<JavaException>()
}
