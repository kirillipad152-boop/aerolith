//! Semi-implicit, mass-conserving 3D gas grid solver on a staggered MAC grid.
//!
//! Uses a 4x4x4 sparse brick layout (`active_bricks` + `brick_warm` + `brick_has_fluid`) so solid terrain
//! bricks and quiet outer air are skipped completely, paired with a Galerkin Multigrid-preconditioned
//! Conjugate Gradient (MGCG) pressure solver.

use std::time::Instant;

use rapier3d_f64::rayon::prelude::*;

use crate::{Fault, Result};

const MAX_CELLS: usize = 4_000_000;
const BRICK: usize = 4;
const PARALLEL_CELLS: usize = 16_000;
const MAX_TRACE: f32 = 6.0;
const STANTON: f32 = 0.004;
/// Skin-friction coefficient of the gas running along a wall (of the order of a turbulent boundary layer).
const SKIN_FRICTION: f32 = 0.004;
/// A wall face is reported for its shear alone only above this, Pa (the weakest soil to be torn loose needs about 0.1).
const MIN_SHEAR: f32 = 0.05;
const SPECIFIC_HEAT: f32 = 1400.0;
const NATURAL_CONVECTION: f32 = 8.0;
const JACOBI_OMEGA: f32 = 0.8;
const OPEN_BOUNDARY_K: f32 = 1.0;
const SPONGE_TAU: f32 = 0.12;
/// Water sprayed into hot gas: latent heat of vaporisation, J/kg, and the heat that takes 20 C water to 100 C, J/kg.
const WATER_LATENT: f32 = 2.26e6;
const WATER_WARMING: f32 = 4186.0 * 80.0;
/// Steam leaves at 100 C: its temperature above the 20 C ambient the heat tracer is measured from.
const STEAM_EXCESS: f32 = 80.0;

pub(crate) const PHASES_COUNT: usize = 7;

#[derive(Clone, Copy)]
struct RowSpan {
    z: usize,
    y: usize,
    x0: usize,
    x1: usize,
}

#[derive(Clone, Copy, Default)]
pub(crate) struct WallFace {
    pub cell: i32,
    pub nx: i8,
    pub ny: i8,
    pub nz: i8,
    pub gauge: f32,
    pub watts: f32,
    /// Shear stress of the gas running along the wall, Pa: half rho Cf u_t squared.
    pub shear: f32,
}

/// One coarse level of the Galerkin Multigrid hierarchy.
/// Stored with a 1-cell zero-padded border on all 6 sides so inner loops have no boundary branches.
struct MgLevel {
    lx: usize,
    ly: usize,
    lz: usize,
    px: usize, // lx + 2
    py: usize, // ly + 2
    diag: Vec<f32>,
    inv_diag: Vec<f32>,
    w0: Vec<f32>,
    w1: Vec<f32>,
    w2: Vec<f32>,
    w3: Vec<f32>,
    w4: Vec<f32>,
    w5: Vec<f32>,
    u: Vec<f32>,
    rhs: Vec<f32>,
    res: Vec<f32>,
}

impl MgLevel {
    fn new(lx: usize, ly: usize, lz: usize) -> Self {
        let px = lx + 2;
        let py = ly + 2;
        let pz = lz + 2;
        let len = px * py * pz;
        Self {
            lx,
            ly,
            lz,
            px,
            py,
            diag: vec![0.0; len],
            inv_diag: vec![0.0; len],
            w0: vec![0.0; len],
            w1: vec![0.0; len],
            w2: vec![0.0; len],
            w3: vec![0.0; len],
            w4: vec![0.0; len],
            w5: vec![0.0; len],
            u: vec![0.0; len],
            rhs: vec![0.0; len],
            res: vec![0.0; len],
        }
    }

    #[inline(always)]
    fn idx(&self, x: usize, y: usize, z: usize) -> usize {
        ((z + 1) * self.py + (y + 1)) * self.px + (x + 1)
    }

    fn zero_all(&mut self) {
        self.diag.fill(0.0);
        self.inv_diag.fill(0.0);
        self.w0.fill(0.0);
        self.w1.fill(0.0);
        self.w2.fill(0.0);
        self.w3.fill(0.0);
        self.w4.fill(0.0);
        self.w5.fill(0.0);
    }
}

pub(crate) struct GasGrid {
    pub nx: usize,
    pub ny: usize,
    pub nz: usize,
    pub h: f32,

    // Brick grid dimensions (4x4x4 cells per brick).
    bnx: usize,
    bny: usize,
    bnz: usize,
    brick_has_fluid: Vec<u8>,
    brick_in_region: Vec<u8>,
    brick_full_region: Vec<u8>,
    brick_active: Vec<u8>,
    prev_brick_active: Vec<u8>,
    brick_warm: Vec<u8>,
    active_bricks: Vec<usize>,
    active_spans: Vec<RowSpan>,
    z_span_range: Vec<(usize, usize)>,
    lvl0_spans: Vec<RowSpan>,
    scan_all_bricks: bool,

    // Cell fields.
    rho: Vec<f32>,
    p: Vec<f32>,
    heat: Vec<f32>,
    fume: Vec<f32>,
    solid: Vec<u8>,

    // Face fields: mass flux density rho*u normal to each face, kg/(m^2 s).
    fx: Vec<f32>,
    fy: Vec<f32>,
    fz: Vec<f32>,
    gx: Vec<f32>,
    gy: Vec<f32>,
    gz: Vec<f32>,

    // Scratch.
    ux: Vec<f32>,
    uy: Vec<f32>,
    uz: Vec<f32>,
    cu: Vec<f32>,
    cv: Vec<f32>,
    cw: Vec<f32>,
    rhs: Vec<f32>,
    wx: Vec<f32>,
    wy: Vec<f32>,
    wz: Vec<f32>,
    wmag: Vec<f32>,

    source: Vec<f32>,
    source_heat: Vec<f32>,
    source_fume: Vec<f32>,
    source_cells: Vec<usize>,
    /// Water sprayed into each cell this step, kg/s, and the cells that have some.
    water: Vec<f32>,
    water_cells: Vec<usize>,
    steam_rate: f64,
    latent_watts: f64,
    heat_next: Vec<f32>,
    fume_next: Vec<f32>,
    shift_tmp: Vec<f32>,

    // Properties.
    sound_speed: f32,
    ambient_density: f32,
    density_floor: f32,
    max_speed: f32,
    vorticity: f32,
    buoyancy: f32,
    heat_decay_seconds: f32,
    gravity: f32,
    pressure_iterations: usize,
    pressure_tolerance: f32,
    far_field_seconds: f32,

    // Active bounding box [x0..x1, y0..y1, z0..z1] (computed from active_bricks).
    x0: usize,
    x1: usize,
    y0: usize,
    y1: usize,
    z0: usize,
    z1: usize,

    // Tight bounding box of non-zero tracers (heat > 0 or fume > 0).
    tracer_x0: usize,
    tracer_x1: usize,
    tracer_y0: usize,
    tracer_y1: usize,
    tracer_z0: usize,
    tracer_z1: usize,

    // Walls & atmosphere.
    solid_version: u64,
    built_version: u64,
    fluid_mask: Vec<u8>,
    region: Vec<u8>,
    open_air: Vec<u8>,
    open_sponge: Vec<u8>,
    open_sponge_cells: Vec<usize>,
    flood_queue: Vec<usize>,

    // PCG + Multigrid buffers.
    cg_q: Vec<f32>,
    cg_r: Vec<f32>,
    cg_d: Vec<f32>,
    cg_a: Vec<f32>,
    cg_z: Vec<f32>,
    cg_inv: Vec<f32>,
    cg_diag: Vec<f32>,
    cg_gas: Vec<u8>,
    mg_levels: Vec<MgLevel>,
    mg_dirty: bool,
    mg_solid_version: u64,
    mg_k_bits: u32,

    // Stats.
    step_counter: u64,
    phase_nanos: [u64; PHASES_COUNT],
    mass_injected: f64,
    cells_last_step: usize,
    iterations_last_step: usize,
    residual_last_step: f32,
}

impl GasGrid {
    pub fn new(nx: usize, ny: usize, nz: usize, h: f32) -> Result<Self> {
        if nx < 2 || ny < 2 || nz < 2 {
            return Err(Fault::Argument(
                "A gas grid needs at least 2 cells each way",
            ));
        }
        if nx.saturating_mul(ny).saturating_mul(nz) > MAX_CELLS {
            return Err(Fault::Argument("Gas grid too large"));
        }
        if !h.is_finite() || h <= 0.0 {
            return Err(Fault::Argument("Cell size must be positive and finite"));
        }
        let cells = nx * ny * nz;
        let fx_len = (nx + 1) * ny * nz;
        let fy_len = nx * (ny + 1) * nz;
        let fz_len = nx * ny * (nz + 1);
        let bnx = nx.div_ceil(BRICK);
        let bny = ny.div_ceil(BRICK);
        let bnz = nz.div_ceil(BRICK);
        let bcells = bnx * bny * bnz;

        // Build full-domain Multigrid hierarchy levels once (for level 0 = nx/2, level 1 = nx/4 = bnx, ...).
        let mut mg_levels = Vec::new();
        let mut lx = nx.div_ceil(2);
        let mut ly = ny.div_ceil(2);
        let mut lz = nz.div_ceil(2);
        mg_levels.push(MgLevel::new(lx, ly, lz));
        while lx.max(ly).max(lz) > 4 && mg_levels.len() < 6 {
            lx = lx.div_ceil(2);
            ly = ly.div_ceil(2);
            lz = lz.div_ceil(2);
            mg_levels.push(MgLevel::new(lx, ly, lz));
        }

        let mut grid = Self {
            nx,
            ny,
            nz,
            h,
            bnx,
            bny,
            bnz,
            brick_has_fluid: vec![1; bcells],
            brick_in_region: vec![1; bcells],
            brick_full_region: vec![1; bcells],
            brick_active: vec![0; bcells],
            prev_brick_active: vec![0; bcells],
            brick_warm: vec![0; bcells],
            active_bricks: Vec::with_capacity(bcells.min(512)),
            active_spans: Vec::with_capacity(bcells.min(2048)),
            z_span_range: vec![(0, 0); nz],
            lvl0_spans: Vec::with_capacity(bcells.min(512)),
            scan_all_bricks: true,
            rho: vec![0.0; cells],
            p: vec![0.0; cells],
            heat: vec![0.0; cells],
            fume: vec![0.0; cells],
            solid: vec![0; cells],
            fx: vec![0.0; fx_len],
            fy: vec![0.0; fy_len],
            fz: vec![0.0; fz_len],
            gx: vec![0.0; fx_len],
            gy: vec![0.0; fy_len],
            gz: vec![0.0; fz_len],
            ux: vec![0.0; fx_len],
            uy: vec![0.0; fy_len],
            uz: vec![0.0; fz_len],
            cu: vec![0.0; cells],
            cv: vec![0.0; cells],
            cw: vec![0.0; cells],
            rhs: vec![0.0; cells],
            wx: vec![0.0; cells],
            wy: vec![0.0; cells],
            wz: vec![0.0; cells],
            wmag: vec![0.0; cells],
            source: vec![0.0; cells],
            source_heat: vec![0.0; cells],
            source_fume: vec![0.0; cells],
            water: vec![0.0; cells],
            water_cells: Vec::new(),
            steam_rate: 0.0,
            latent_watts: 0.0,
            source_cells: Vec::with_capacity(64),
            heat_next: vec![0.0; cells],
            fume_next: vec![0.0; cells],
            shift_tmp: vec![0.0; cells.max(fx_len).max(fy_len).max(fz_len)],
            sound_speed: 293.0,
            ambient_density: 1.225,
            density_floor: 1e-4,
            max_speed: 60.0,
            vorticity: 0.25,
            buoyancy: 0.0,
            heat_decay_seconds: 6.0,
            gravity: 9.80665,
            pressure_iterations: 80,
            pressure_tolerance: 2e-4,
            far_field_seconds: 0.15,
            x0: 0,
            x1: nx,
            y0: 0,
            y1: ny,
            z0: 0,
            z1: nz,
            tracer_x0: nx,
            tracer_x1: 0,
            tracer_y0: ny,
            tracer_y1: 0,
            tracer_z0: nz,
            tracer_z1: 0,
            solid_version: 1,
            built_version: 0,
            fluid_mask: vec![0; cells],
            region: vec![1; cells],
            open_air: vec![0; cells],
            open_sponge: vec![0; cells],
            open_sponge_cells: Vec::new(),
            flood_queue: vec![0; cells],
            cg_q: vec![0.0; cells],
            cg_r: vec![0.0; cells],
            cg_d: vec![0.0; cells],
            cg_a: vec![0.0; cells],
            cg_z: vec![0.0; cells],
            cg_inv: vec![0.0; cells],
            cg_diag: vec![0.0; cells],
            cg_gas: vec![0; cells],
            mg_levels,
            mg_dirty: true,
            mg_solid_version: 0,
            mg_k_bits: 0,
            step_counter: 0,
            phase_nanos: [0; PHASES_COUNT],
            mass_injected: 0.0,
            cells_last_step: 0,
            iterations_last_step: 0,
            residual_last_step: 0.0,
        };
        grid.set_ambient(1.225);
        Ok(grid)
    }

    #[inline(always)]
    pub fn index(&self, x: usize, y: usize, z: usize) -> usize {
        (z * self.ny + y) * self.nx + x
    }

    #[inline(always)]
    fn brick_idx(&self, bx: usize, by: usize, bz: usize) -> usize {
        (bz * self.bny + by) * self.bnx + bx
    }

    #[inline(always)]
    fn brick_of(&self, x: usize, y: usize, z: usize) -> usize {
        ((z >> 2) * self.bny + (y >> 2)) * self.bnx + (x >> 2)
    }

    #[inline(always)]
    pub fn inside(&self, x: isize, y: isize, z: isize) -> bool {
        x >= 0
            && y >= 0
            && z >= 0
            && (x as usize) < self.nx
            && (y as usize) < self.ny
            && (z as usize) < self.nz
    }

    #[inline(always)]
    pub fn ambient_pressure(&self) -> f32 {
        self.sound_speed * self.sound_speed * self.density_floor.max(self.ambient_density)
    }

    pub fn set_ambient(&mut self, density: f32) {
        self.ambient_density = density.max(0.0);
        let start = self.density_floor.max(self.ambient_density);
        let p_amb = self.sound_speed * self.sound_speed * start;
        self.rho.fill(start);
        self.p.fill(p_amb);
        self.brick_warm.fill(0);
        self.scan_all_bricks = true;
    }

    pub fn set_ambient_density(&mut self, density: f32) {
        self.ambient_density = density.max(0.0);
        self.scan_all_bricks = true;
    }

    #[allow(dead_code)]
    pub fn ambient_density(&self) -> f32 {
        self.ambient_density
    }

    pub fn set_sound_speed(&mut self, c: f32) {
        self.sound_speed = c;
        self.mg_dirty = true;
    }

    #[allow(dead_code)]
    pub fn sound_speed(&self) -> f32 {
        self.sound_speed
    }

    pub fn set_max_speed(&mut self, max_speed: f32) {
        self.max_speed = max_speed;
    }

    #[allow(dead_code)]
    pub fn max_speed(&self) -> f32 {
        self.max_speed
    }

    pub fn set_vorticity(&mut self, v: f32) {
        self.vorticity = v;
    }

    pub fn set_buoyancy(&mut self, b: f32) {
        self.buoyancy = b;
    }

    pub fn set_heat_decay_seconds(&mut self, s: f32) {
        self.heat_decay_seconds = s;
    }

    pub fn set_pressure_iterations(&mut self, iters: usize) {
        self.pressure_iterations = iters;
    }

    pub fn set_pressure_tolerance(&mut self, tol: f32) {
        self.pressure_tolerance = tol;
    }

    pub fn set_far_field_seconds(&mut self, s: f32) {
        self.far_field_seconds = s;
    }

    pub fn set_solids(&mut self, mask: &[u8]) -> Result<bool> {
        if mask.len() != self.solid.len() {
            return Err(Fault::Argument("mask has the wrong size"));
        }
        let base = self.density_floor.max(self.ambient_density);
        let p_amb = self.ambient_pressure();
        let mut changed = false;
        for (i, &m) in mask.iter().enumerate() {
            let v = u8::from(m != 0);
            if self.solid[i] == v {
                continue;
            }
            changed = true;
            self.solid[i] = v;
            if v != 0 {
                self.rho[i] = base;
                self.p[i] = p_amb;
                self.heat[i] = 0.0;
                self.fume[i] = 0.0;
            }
        }
        if changed {
            self.solid_version += 1;
            self.scan_all_bricks = true;
        }
        Ok(changed)
    }

    pub fn set_solids_merged(
        &mut self,
        terrain: &[u8],
        craft: &[u8],
        open_cells: &[i32],
    ) -> Result<bool> {
        if terrain.len() != self.solid.len() || craft.len() != self.solid.len() {
            return Err(Fault::Argument("mask has the wrong size"));
        }
        let base = self.density_floor.max(self.ambient_density);
        let p_amb = self.ambient_pressure();
        let mut changed = false;
        for i in 0..self.solid.len() {
            let v = u8::from((terrain[i] | craft[i]) != 0);
            if self.solid[i] == v {
                continue;
            }
            changed = true;
            self.solid[i] = v;
            if v != 0 {
                self.rho[i] = base;
                self.p[i] = p_amb;
                self.heat[i] = 0.0;
                self.fume[i] = 0.0;
            }
        }
        for &cell in open_cells {
            if cell >= 0 && (cell as usize) < self.solid.len() {
                let idx = cell as usize;
                if self.solid[idx] != 0 {
                    changed = true;
                    self.solid[idx] = 0;
                }
            }
        }
        if changed {
            self.solid_version += 1;
            self.scan_all_bricks = true;
        }
        Ok(changed)
    }

    pub fn set_solid(&mut self, x: usize, y: usize, z: usize, value: bool) {
        let c = self.index(x, y, z);
        let next = u8::from(value);
        if self.solid[c] == next {
            return;
        }
        self.solid[c] = next;
        self.solid_version += 1;
        self.scan_all_bricks = true;
        if value {
            self.rho[c] = self.density_floor.max(self.ambient_density);
            self.p[c] = self.ambient_pressure();
            self.heat[c] = 0.0;
            self.fume[c] = 0.0;
        }
    }

    pub fn is_solid(&self, x: usize, y: usize, z: usize) -> bool {
        self.solid[self.index(x, y, z)] != 0
    }

    pub fn clear_solids(&mut self) {
        self.solid.fill(0);
        self.solid_version += 1;
        self.scan_all_bricks = true;
    }

    pub fn set_region(&mut self, mask: &[u8]) -> Result<bool> {
        if mask.len() != self.region.len() {
            return Err(Fault::Argument("region mask has the wrong size"));
        }
        let base = self.density_floor.max(self.ambient_density);
        let p_amb = self.ambient_pressure();
        let mut changed = false;
        for (i, &m) in mask.iter().enumerate() {
            let v = u8::from(m != 0);
            if self.region[i] == v {
                continue;
            }
            changed = true;
            self.region[i] = v;
            if v == 0 {
                self.rho[i] = base;
                self.p[i] = p_amb;
                self.heat[i] = 0.0;
                self.fume[i] = 0.0;
            }
        }
        if changed {
            self.solid_version += 1;
            self.scan_all_bricks = true;
            self.mg_dirty = true;
        }
        Ok(changed)
    }

    pub fn shift(&mut self, dx: i32, dy: i32, dz: i32) {
        if dx == 0 && dy == 0 && dz == 0 {
            return;
        }
        let base = self.density_floor.max(self.ambient_density);
        let c2 = self.sound_speed * self.sound_speed;
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let cells = self.rho.len();

        Self::shift_cells(&mut self.rho, &mut self.shift_tmp[..cells], nx, ny, nz, dx, dy, dz, base);
        Self::shift_cells(&mut self.heat, &mut self.shift_tmp[..cells], nx, ny, nz, dx, dy, dz, 0.0);
        Self::shift_cells(&mut self.fume, &mut self.shift_tmp[..cells], nx, ny, nz, dx, dy, dz, 0.0);
        for (p, &r) in self.p.iter_mut().zip(&self.rho) {
            *p = c2 * r;
        }
        let fx_len = self.fx.len();
        Self::shift_faces(&mut self.fx, &mut self.shift_tmp[..fx_len], nx + 1, ny, nz, dx, dy, dz);
        let fy_len = self.fy.len();
        Self::shift_faces(&mut self.fy, &mut self.shift_tmp[..fy_len], nx, ny + 1, nz, dx, dy, dz);
        let fz_len = self.fz.len();
        Self::shift_faces(&mut self.fz, &mut self.shift_tmp[..fz_len], nx, ny, nz + 1, dx, dy, dz);

        self.solid.fill(0);
        self.region.fill(1);
        self.open_sponge.fill(0);
        self.open_sponge_cells.clear();
        self.solid_version += 1;
        self.mg_dirty = true;
        self.cu.fill(0.0);
        self.cv.fill(0.0);
        self.cw.fill(0.0);
        self.cg_q.fill(0.0);
        self.cg_d.fill(0.0);
        self.cg_z.fill(0.0);
        self.wmag.fill(0.0);
        self.prev_brick_active.fill(0);
        self.brick_warm.fill(1);
        self.scan_all_bricks = true;
        self.x0 = 0;
        self.x1 = nx;
        self.y0 = 0;
        self.y1 = ny;
        self.z0 = 0;
        self.z1 = nz;
        if self.tracer_x0 < self.tracer_x1 {
            let sx0 = (self.tracer_x0 as i32 - dx).clamp(0, nx as i32) as usize;
            let sx1 = (self.tracer_x1 as i32 - dx).clamp(0, nx as i32) as usize;
            let sy0 = (self.tracer_y0 as i32 - dy).clamp(0, ny as i32) as usize;
            let sy1 = (self.tracer_y1 as i32 - dy).clamp(0, ny as i32) as usize;
            let sz0 = (self.tracer_z0 as i32 - dz).clamp(0, nz as i32) as usize;
            let sz1 = (self.tracer_z1 as i32 - dz).clamp(0, nz as i32) as usize;
            if sx0 < sx1 && sy0 < sy1 && sz0 < sz1 {
                self.tracer_x0 = sx0;
                self.tracer_x1 = sx1;
                self.tracer_y0 = sy0;
                self.tracer_y1 = sy1;
                self.tracer_z0 = sz0;
                self.tracer_z1 = sz1;
            } else {
                self.tracer_x0 = nx;
                self.tracer_x1 = 0;
                self.tracer_y0 = ny;
                self.tracer_y1 = 0;
                self.tracer_z0 = nz;
                self.tracer_z1 = 0;
            }
        }
    }

    fn shift_cells(
        a: &mut [f32],
        tmp: &mut [f32],
        nx: usize,
        ny: usize,
        nz: usize,
        dx: i32,
        dy: i32,
        dz: i32,
        fill: f32,
    ) {
        for z in 0..nz {
            let sz = z as i32 + dz;
            for y in 0..ny {
                let sy = y as i32 + dy;
                let dst_row = (z * ny + y) * nx;
                if sz < 0 || sy < 0 || sz >= nz as i32 || sy >= ny as i32 {
                    tmp[dst_row..dst_row + nx].fill(fill);
                    continue;
                }
                let src_row = (sz as usize * ny + sy as usize) * nx;
                for x in 0..nx {
                    let sx = x as i32 + dx;
                    tmp[dst_row + x] = if sx < 0 || sx >= nx as i32 {
                        fill
                    } else {
                        a[src_row + sx as usize]
                    };
                }
            }
        }
        a.copy_from_slice(tmp);
    }

    fn shift_faces(
        a: &mut [f32],
        tmp: &mut [f32],
        ex: usize,
        ey: usize,
        ez: usize,
        dx: i32,
        dy: i32,
        dz: i32,
    ) {
        tmp.fill(0.0);
        for z in 0..ez {
            let sz = z as i32 + dz;
            if sz < 0 || sz >= ez as i32 {
                continue;
            }
            for y in 0..ey {
                let sy = y as i32 + dy;
                if sy < 0 || sy >= ey as i32 {
                    continue;
                }
                let dst_row = (z * ey + y) * ex;
                let src_row = (sz as usize * ey + sy as usize) * ex;
                for x in 0..ex {
                    let sx = x as i32 + dx;
                    if sx >= 0 && sx < ex as i32 {
                        tmp[dst_row + x] = a[src_row + sx as usize];
                    }
                }
            }
        }
        a.copy_from_slice(tmp);
    }

    #[allow(clippy::too_many_arguments)]
    pub fn inject(
        &mut self,
        x: usize,
        y: usize,
        z: usize,
        mass_flow: f64,
        mut vx: f64,
        mut vy: f64,
        mut vz: f64,
        temperature_excess: f64,
        fume_fraction: f64,
        seconds: f64,
    ) {
        let c = self.index(x, y, z);
        if self.solid[c] != 0 || !(mass_flow > 0.0) {
            return;
        }
        let h = self.h as f64;
        let volume = h * h * h;
        let dm = mass_flow * seconds;
        let added = dm / volume;
        if self.source[c] == 0.0 {
            self.source_cells.push(c);
        }
        let b = self.brick_of(x, y, z);
        self.brick_warm[b] = 1;
        if temperature_excess > 0.0 || fume_fraction > 0.0 {
            self.tracer_x0 = self.tracer_x0.min(x);
            self.tracer_x1 = self.tracer_x1.max(x + 1);
            self.tracer_y0 = self.tracer_y0.min(y);
            self.tracer_y1 = self.tracer_y1.max(y + 1);
            self.tracer_z0 = self.tracer_z0.min(z);
            self.tracer_z1 = self.tracer_z1.max(z + 1);
        }
        self.source[c] += (added / seconds) as f32;
        self.source_heat[c] += (temperature_excess * added / seconds) as f32;
        self.source_fume[c] += (fume_fraction * added / seconds) as f32;
        self.mass_injected += dm;

        let speed = (vx * vx + vy * vy + vz * vz).sqrt();
        let max_s = self.max_speed as f64;
        if speed > max_s {
            let scale = max_s / speed;
            vx *= scale;
            vy *= scale;
            vz *= scale;
        }
        let momentum = dm / volume * 0.5;
        let xi = x as isize;
        let yi = y as isize;
        let zi = z as isize;
        let nx = self.nx;
        let ny = self.ny;

        if !self.blocked_face(xi - 1, yi, zi, xi, yi, zi) {
            self.fx[(z * ny + y) * (nx + 1) + x] += (momentum * vx) as f32;
        }
        if !self.blocked_face(xi, yi, zi, xi + 1, yi, zi) {
            self.fx[(z * ny + y) * (nx + 1) + x + 1] += (momentum * vx) as f32;
        }
        if !self.blocked_face(xi, yi - 1, zi, xi, yi, zi) {
            self.fy[(z * (ny + 1) + y) * nx + x] += (momentum * vy) as f32;
        }
        if !self.blocked_face(xi, yi, zi, xi, yi + 1, zi) {
            self.fy[(z * (ny + 1) + y + 1) * nx + x] += (momentum * vy) as f32;
        }
        if !self.blocked_face(xi, yi, zi - 1, xi, yi, zi) {
            self.fz[(z * ny + y) * nx + x] += (momentum * vz) as f32;
        }
        if !self.blocked_face(xi, yi, zi, xi, yi, zi + 1) {
            self.fz[((z + 1) * ny + y) * nx + x] += (momentum * vz) as f32;
        }
    }

    #[inline]
    fn blocked_face(&self, ax: isize, ay: isize, az: isize, bx: isize, by: isize, bz: isize) -> bool {
        (self.inside(ax, ay, az) && self.solid[self.index(ax as usize, ay as usize, az as usize)] != 0)
            || (self.inside(bx, by, bz) && self.solid[self.index(bx as usize, by as usize, bz as usize)] != 0)
    }

    // ---- Queries -------------------------------------------------------------------------------------------------

    pub fn density(&self, x: usize, y: usize, z: usize) -> f32 {
        self.rho[self.index(x, y, z)]
    }

    #[allow(dead_code)]
    pub fn pressure(&self, x: usize, y: usize, z: usize) -> f32 {
        self.sound_speed * self.sound_speed * self.rho[self.index(x, y, z)]
    }

    pub fn heat(&self, x: usize, y: usize, z: usize) -> f32 {
        self.heat[self.index(x, y, z)]
    }

    pub fn fume(&self, x: usize, y: usize, z: usize) -> f32 {
        self.fume[self.index(x, y, z)]
    }

    #[allow(dead_code)]
    pub fn gauge_pressure(&self, x: usize, y: usize, z: usize) -> f32 {
        self.pressure(x, y, z) - self.ambient_pressure()
    }

    pub fn velocity(&self, x: usize, y: usize, z: usize) -> [f32; 3] {
        let r = self.density_floor.max(self.rho[self.index(x, y, z)]);
        let nx = self.nx;
        let ny = self.ny;
        let vx = 0.5 * (self.fx[(z * ny + y) * (nx + 1) + x] + self.fx[(z * ny + y) * (nx + 1) + x + 1]) / r;
        let vy = 0.5 * (self.fy[(z * (ny + 1) + y) * nx + x] + self.fy[(z * (ny + 1) + y + 1) * nx + x]) / r;
        let vz = 0.5 * (self.fz[(z * ny + y) * nx + x] + self.fz[((z + 1) * ny + y) * nx + x]) / r;
        [vx, vy, vz]
    }

    pub fn set_velocity(&mut self, x: usize, y: usize, z: usize, vx: f32, vy: f32, vz: f32) {
        let r = self.rho[self.index(x, y, z)];
        let nx = self.nx;
        let ny = self.ny;
        self.fx[(z * ny + y) * (nx + 1) + x] = r * vx;
        self.fx[(z * ny + y) * (nx + 1) + x + 1] = r * vx;
        self.fy[(z * (ny + 1) + y) * nx + x] = r * vy;
        self.fy[(z * (ny + 1) + y + 1) * nx + x] = r * vy;
        self.fz[(z * ny + y) * nx + x] = r * vz;
        self.fz[((z + 1) * ny + y) * nx + x] = r * vz;
        let b = self.brick_of(x, y, z);
        self.brick_warm[b] = 1;
    }

    pub fn excess_mass(&self) -> f64 {
        let base = self.density_floor.max(self.ambient_density);
        let mut sum = 0.0_f64;
        for (&r, &s) in self.rho.iter().zip(&self.solid) {
            if s == 0 {
                sum += (r - base) as f64;
            }
        }
        let h = self.h as f64;
        sum * h * h * h
    }

    pub fn total_mass(&self) -> f64 {
        let mut sum = 0.0_f64;
        for (&r, &s) in self.rho.iter().zip(&self.solid) {
            if s == 0 {
                sum += r as f64;
            }
        }
        let h = self.h as f64;
        sum * h * h * h
    }

    pub fn peak_gauge_pressure(&self) -> f32 {
        let pa = self.ambient_pressure();
        let c2 = self.sound_speed * self.sound_speed;
        let mut peak = 0.0_f32;
        for bz in 0..self.bnz {
            let z0 = bz * BRICK;
            let z1 = self.nz.min(z0 + BRICK);
            for by in 0..self.bny {
                let y0 = by * BRICK;
                let y1 = self.ny.min(y0 + BRICK);
                for bx in 0..self.bnx {
                    let b = self.brick_idx(bx, by, bz);
                    if self.brick_has_fluid[b] == 0 || (self.brick_warm[b] == 0 && !self.scan_all_bricks) {
                        continue;
                    }
                    let x0 = bx * BRICK;
                    let x1 = self.nx.min(x0 + BRICK);
                    for z in z0..z1 {
                        for y in y0..y1 {
                            let row = (z * self.ny + y) * self.nx;
                            for x in x0..x1 {
                                let c = row + x;
                                if self.solid[c] == 0 {
                                    peak = peak.max(c2 * self.rho[c] - pa);
                                }
                            }
                        }
                    }
                }
            }
        }
        peak
    }

    pub fn kinetic_energy(&self) -> f64 {
        let mut sum = 0.0_f64;
        for z in 0..self.nz {
            for y in 0..self.ny {
                for x in 0..self.nx {
                    let idx = self.index(x, y, z);
                    if self.solid[idx] != 0 {
                        continue;
                    }
                    let v = self.velocity(x, y, z);
                    sum += 0.5
                        * self.rho[idx] as f64
                        * (v[0] as f64 * v[0] as f64 + v[1] as f64 * v[1] as f64 + v[2] as f64 * v[2] as f64);
                }
            }
        }
        let h = self.h as f64;
        sum * h * h * h
    }

    pub fn mass_injected(&self) -> f64 {
        self.mass_injected
    }

    pub fn cells_last_step(&self) -> usize {
        self.cells_last_step
    }

    pub fn iterations_last_step(&self) -> usize {
        self.iterations_last_step
    }

    pub fn residual_last_step(&self) -> f32 {
        self.residual_last_step
    }

    pub fn active_box(&self) -> [i32; 6] {
        [
            self.x0 as i32,
            self.y0 as i32,
            self.z0 as i32,
            self.x1 as i32,
            self.y1 as i32,
            self.z1 as i32,
        ]
    }

    pub fn phase_nanos(&self) -> &[u64; PHASES_COUNT] {
        &self.phase_nanos
    }

    // ---- Step ----------------------------------------------------------------------------------------------------

    pub fn step(&mut self, dt: f32) {
        let mut t = Instant::now();
        if self.built_version != self.solid_version {
            self.rebuild_walls();
        }
        self.find_active_bricks();
        t = self.lap(0, t);

        if self.active_bricks.is_empty() {
            self.steam_rate = 0.0;
            self.latent_watts = 0.0;
            self.cells_last_step = 0;
            self.decay_tracers(dt);
            self.clear_sources();
            return;
        }

        if self.cells_last_step >= PARALLEL_CELLS {
            if let Some(pool) = &*crate::WORKERS {
                pool.install(|| self.step_active_parts(dt, t));
                return;
            }
        }
        self.step_active_parts(dt, t);
    }

    fn step_active_parts(&mut self, dt: f32, mut t: Instant) {
        self.compute_velocities();
        t = self.lap(1, t);

        if self.vorticity > 0.0 {
            self.confine_vorticity(dt);
        }
        if self.buoyancy > 0.0 {
            self.add_buoyancy(dt);
        }
        t = self.lap(2, t);

        self.advect_fluxes(dt);
        self.zero_wall_faces_in_active_bricks();
        t = self.lap(3, t);

        self.solve_pressure(dt);
        t = self.lap(4, t);

        self.advect_tracers(dt);
        self.mix_sources(dt);
        self.apply_water(dt);
        self.decay_tracers(dt);
        self.clear_sources();
        self.lap(5, t);
    }

    #[inline]
    fn lap(&mut self, phase: usize, since: Instant) -> Instant {
        let now = Instant::now();
        self.phase_nanos[phase] += now.duration_since(since).as_nanos() as u64;
        now
    }

    fn mix_sources(&mut self, dt: f32) {
        let nx = self.nx;
        let ny = self.ny;
        for &c in &self.source_cells {
            let added = self.source[c] * dt;
            let total = self.density_floor.max(self.rho[c]);
            let before = (total - added).max(0.0);
            let h = (self.heat[c] * before + self.source_heat[c] * dt) / total;
            let f = (self.fume[c] * before + self.source_fume[c] * dt) / total;
            self.heat[c] = h;
            self.fume[c] = f;
            if h != 0.0 || f != 0.0 {
                let x = c % nx;
                let y = (c / nx) % ny;
                let z = c / (nx * ny);
                self.tracer_x0 = self.tracer_x0.min(x);
                self.tracer_x1 = self.tracer_x1.max(x + 1);
                self.tracer_y0 = self.tracer_y0.min(y);
                self.tracer_y1 = self.tracer_y1.max(y + 1);
                self.tracer_z0 = self.tracer_z0.min(z);
                self.tracer_z1 = self.tracer_z1.max(z + 1);
            }
        }
    }

    /// Sprays {@code kg_per_s} of water into a cell for the coming step. It evaporates there as far as the gas in the cell
    /// has heat to give (see {@code apply_water}); what it cannot evaporate is dropped.
    pub fn add_water(&mut self, x: usize, y: usize, z: usize, kg_per_s: f64) {
        let c = self.index(x, y, z);
        if self.solid[c] != 0 || !(kg_per_s > 0.0) || !kg_per_s.is_finite() {
            return;
        }
        if self.water[c] == 0.0 {
            self.water_cells.push(c);
        }
        self.water[c] += kg_per_s as f32;
    }

    /// Water meets hot gas: per cell, the water that arrived this step evaporates until it is all gone or the gas has cooled
    /// to the steam's own temperature. The gas gives up {@code latent + warming} per kilogram, the steam adds its mass
    /// (so a closed volume pressurises) and is marked in the smoke tracer; the cell's heat is then the mixture's.
    fn apply_water(&mut self, dt: f32) {
        self.steam_rate = 0.0;
        self.latent_watts = 0.0;
        if self.water_cells.is_empty() || !(dt > 0.0) {
            return;
        }
        let volume = self.h * self.h * self.h;
        let per_kg = WATER_LATENT + WATER_WARMING;
        let c2 = self.sound_speed * self.sound_speed;
        let nx = self.nx;
        let ny = self.ny;
        let mut steam_kg = 0.0f64;
        for i in 0..self.water_cells.len() {
            let c = self.water_cells[i];
            if self.solid[c] != 0 || self.region[c] == 0 {
                continue;
            }
            let theta = self.heat[c];
            if theta <= STEAM_EXCESS {
                continue;
            }
            let rho = self.density_floor.max(self.rho[c]);
            let supplied = self.water[c] * dt / volume;
            let evaporable = rho * SPECIFIC_HEAT * (theta - STEAM_EXCESS) / per_kg;
            let m = supplied.min(evaporable);
            if !(m > 0.0) {
                continue;
            }
            let cooled = theta - m * per_kg / (rho * SPECIFIC_HEAT);
            let total = rho + m;
            self.heat[c] = (cooled * rho + STEAM_EXCESS * m) / total;
            self.fume[c] = (self.fume[c] * rho + m) / total;
            self.rho[c] = total;
            self.p[c] = c2 * total;
            steam_kg += (m * volume) as f64;
            let x = c % nx;
            let y = (c / nx) % ny;
            let z = c / (nx * ny);
            let b = self.brick_of(x, y, z);
            self.brick_warm[b] = 1;
            self.tracer_x0 = self.tracer_x0.min(x);
            self.tracer_x1 = self.tracer_x1.max(x + 1);
            self.tracer_y0 = self.tracer_y0.min(y);
            self.tracer_y1 = self.tracer_y1.max(y + 1);
            self.tracer_z0 = self.tracer_z0.min(z);
            self.tracer_z1 = self.tracer_z1.max(z + 1);
        }
        self.mass_injected += steam_kg;
        self.steam_rate = steam_kg / dt as f64;
        self.latent_watts = self.steam_rate * per_kg as f64;
    }

    /// Steam made in the last step, kg/s, and the heat it took from the gas, W.
    pub fn water_stats(&self) -> (f64, f64) {
        (self.steam_rate, self.latent_watts)
    }

    fn clear_sources(&mut self) {
        for &c in &self.water_cells {
            self.water[c] = 0.0;
        }
        self.water_cells.clear();
        for &c in &self.source_cells {
            self.source[c] = 0.0;
            self.source_heat[c] = 0.0;
            self.source_fume[c] = 0.0;
        }
        self.source_cells.clear();
    }

    // ---- Walls ---------------------------------------------------------------------------------------------------

    fn rebuild_walls(&mut self) {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let sy = nx;
        let sz = nx * ny;

        for z in 0..nz {
            for y in 0..ny {
                let row = (z * ny + y) * nx;
                for x in 0..nx {
                    let c = row + x;
                    let mut mask = 0u8;
                    if self.solid[c] == 0 && self.region[c] != 0 {
                        if x > 0 && self.solid[c - 1] == 0 && self.region[c - 1] != 0 {
                            mask |= 1;
                        }
                        if x + 1 < nx && self.solid[c + 1] == 0 && self.region[c + 1] != 0 {
                            mask |= 2;
                        }
                        if y > 0 && self.solid[c - sy] == 0 && self.region[c - sy] != 0 {
                            mask |= 4;
                        }
                        if y + 1 < ny && self.solid[c + sy] == 0 && self.region[c + sy] != 0 {
                            mask |= 8;
                        }
                        if z > 0 && self.solid[c - sz] == 0 && self.region[c - sz] != 0 {
                            mask |= 16;
                        }
                        if z + 1 < nz && self.solid[c + sz] == 0 && self.region[c + sz] != 0 {
                            mask |= 32;
                        }
                    }
                    self.fluid_mask[c] = mask;
                }
            }
        }

        for bz in 0..self.bnz {
            let z0 = bz * BRICK;
            let z1 = nz.min(z0 + BRICK);
            for by in 0..self.bny {
                let y0 = by * BRICK;
                let y1 = ny.min(y0 + BRICK);
                for bx in 0..self.bnx {
                    let x0 = bx * BRICK;
                    let x1 = nx.min(x0 + BRICK);
                    let mut has_fluid = 0u8;
                    let mut in_region = 0u8;
                    let mut full_region = 1u8;
                    for z in z0..z1 {
                        for y in y0..y1 {
                            let row = (z * ny + y) * nx;
                            for x in x0..x1 {
                                let c = row + x;
                                if self.region[c] != 0 {
                                    in_region = 1;
                                    if self.solid[c] == 0 {
                                        has_fluid = 1;
                                    }
                                } else {
                                    full_region = 0;
                                }
                            }
                        }
                    }
                    let b = self.brick_idx(bx, by, bz);
                    self.brick_in_region[b] = in_region;
                    self.brick_full_region[b] = full_region;
                    self.brick_has_fluid[b] = has_fluid;
                }
            }
        }

        self.flood_open_air();
        self.rebuild_open_sponge();
        self.built_version = self.solid_version;
    }

    fn flood_open_air(&mut self) {
        self.open_air.fill(0);
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let sy = nx;
        let sz = nx * ny;
        let mut head = 0usize;
        let mut tail = 0usize;

        for z in 0..nz {
            let z_edge = z == 0 || z == nz - 1;
            for y in 0..ny {
                let yz_edge = z_edge || y == 0 || y == ny - 1;
                let row = (z * ny + y) * nx;
                for x in 0..nx {
                    let c = row + x;
                    if self.solid[c] != 0 || self.region[c] == 0 {
                        continue;
                    }
                    let on_open_exit = yz_edge
                        || x == 0
                        || x == nx - 1
                        || (self.solid[c - 1] == 0 && self.region[c - 1] == 0)
                        || (self.solid[c + 1] == 0 && self.region[c + 1] == 0)
                        || (self.solid[c - sy] == 0 && self.region[c - sy] == 0)
                        || (self.solid[c + sy] == 0 && self.region[c + sy] == 0)
                        || (self.solid[c - sz] == 0 && self.region[c - sz] == 0)
                        || (self.solid[c + sz] == 0 && self.region[c + sz] == 0);
                    if on_open_exit && self.open_air[c] == 0 {
                        self.open_air[c] = 1;
                        self.flood_queue[tail] = c;
                        tail += 1;
                    }
                }
            }
        }

        while head < tail {
            let c = self.flood_queue[head];
            head += 1;
            let m = self.fluid_mask[c];
            if (m & 1) != 0 && self.open_air[c - 1] == 0 {
                self.open_air[c - 1] = 1;
                self.flood_queue[tail] = c - 1;
                tail += 1;
            }
            if (m & 2) != 0 && self.open_air[c + 1] == 0 {
                self.open_air[c + 1] = 1;
                self.flood_queue[tail] = c + 1;
                tail += 1;
            }
            if (m & 4) != 0 && self.open_air[c - sy] == 0 {
                self.open_air[c - sy] = 1;
                self.flood_queue[tail] = c - sy;
                tail += 1;
            }
            if (m & 8) != 0 && self.open_air[c + sy] == 0 {
                self.open_air[c + sy] = 1;
                self.flood_queue[tail] = c + sy;
                tail += 1;
            }
            if (m & 16) != 0 && self.open_air[c - sz] == 0 {
                self.open_air[c - sz] = 1;
                self.flood_queue[tail] = c - sz;
                tail += 1;
            }
            if (m & 32) != 0 && self.open_air[c + sz] == 0 {
                self.open_air[c + sz] = 1;
                self.flood_queue[tail] = c + sz;
                tail += 1;
            }
        }
    }

    fn rebuild_open_sponge(&mut self) {
        self.open_sponge.fill(0);
        self.open_sponge_cells.clear();
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let sy = nx;
        let sz = nx * ny;

        // Layer 2: outermost fluid cells touching the open domain boundary or open region exits.
        for z in 0..nz {
            let z_edge = z == 0 || z == nz - 1;
            for y in 0..ny {
                let yz_edge = z_edge || y == 0 || y == ny - 1;
                let row = (z * ny + y) * nx;
                for x in 0..nx {
                    let c = row + x;
                    if self.open_air[c] == 0 || self.solid[c] != 0 || self.region[c] == 0 {
                        continue;
                    }
                    let outer_exit = yz_edge
                        || x == 0
                        || x == nx - 1
                        || (self.solid[c - 1] == 0 && self.region[c - 1] == 0)
                        || (self.solid[c + 1] == 0 && self.region[c + 1] == 0)
                        || (self.solid[c - sy] == 0 && self.region[c - sy] == 0)
                        || (self.solid[c + sy] == 0 && self.region[c + sy] == 0)
                        || (self.solid[c - sz] == 0 && self.region[c - sz] == 0)
                        || (self.solid[c + sz] == 0 && self.region[c + sz] == 0);
                    if outer_exit {
                        self.open_sponge[c] = 2;
                        self.open_sponge_cells.push(c);
                    }
                }
            }
        }

        // Layer 1: one open cell inward from Layer 2 to damp outgoing waves smoothly without sealed-room leakage.
        let layer2_count = self.open_sponge_cells.len();
        for idx in 0..layer2_count {
            let c = self.open_sponge_cells[idx];
            let m = self.fluid_mask[c];
            let mut try_push = |nb: usize| {
                if self.open_air[nb] != 0 && self.open_sponge[nb] == 0 {
                    self.open_sponge[nb] = 1;
                    self.open_sponge_cells.push(nb);
                }
            };
            if (m & 1) != 0 { try_push(c - 1); }
            if (m & 2) != 0 { try_push(c + 1); }
            if (m & 4) != 0 { try_push(c - sy); }
            if (m & 8) != 0 { try_push(c + sy); }
            if (m & 16) != 0 { try_push(c - sz); }
            if (m & 32) != 0 { try_push(c + sz); }
        }
    }

    fn zero_wall_faces_in_active_bricks(&mut self) {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let sy = nx;
        let sz = nx * ny;
        for &b in &self.active_bricks {
            let (bx, by, bz) = self.brick_coords(b);
            let x0 = bx * BRICK;
            let x1 = nx.min(x0 + BRICK);
            let y0 = by * BRICK;
            let y1 = ny.min(y0 + BRICK);
            let z0 = bz * BRICK;
            let z1 = nz.min(z0 + BRICK);
            for z in z0..z1 {
                for y in y0..y1 {
                    let row = (z * ny + y) * nx;
                    let frow = (z * ny + y) * (nx + 1);
                    for x in x0..x1 {
                        let c = row + x;
                        if self.solid[c] != 0 {
                            self.fx[frow + x] = 0.0;
                            self.fx[frow + x + 1] = 0.0;
                            self.fy[(z * (ny + 1) + y) * nx + x] = 0.0;
                            self.fy[(z * (ny + 1) + y + 1) * nx + x] = 0.0;
                            self.fz[c] = 0.0;
                            self.fz[c + sz] = 0.0;
                        } else {
                            if x > 0 && self.solid[c - 1] != 0 { self.fx[frow + x] = 0.0; }
                            if x + 1 < nx && self.solid[c + 1] != 0 { self.fx[frow + x + 1] = 0.0; }
                            if y > 0 && self.solid[c - sy] != 0 { self.fy[(z * (ny + 1) + y) * nx + x] = 0.0; }
                            if y + 1 < ny && self.solid[c + sy] != 0 { self.fy[(z * (ny + 1) + y + 1) * nx + x] = 0.0; }
                            if z > 0 && self.solid[c - sz] != 0 { self.fz[c] = 0.0; }
                            if z + 1 < nz && self.solid[c + sz] != 0 { self.fz[c + sz] = 0.0; }
                        }
                    }
                }
            }
        }
    }

    #[inline(always)]
    fn brick_coords(&self, b: usize) -> (usize, usize, usize) {
        let bx = b % self.bnx;
        let by = (b / self.bnx) % self.bny;
        let bz = b / (self.bnx * self.bny);
        (bx, by, bz)
    }

    // ---- Sparse 4x4x4 active bricks ------------------------------------------------------------------------------

    fn find_active_bricks(&mut self) {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let bnx = self.bnx;
        let bny = self.bny;
        let bnz = self.bnz;
        let base = self.density_floor.max(self.ambient_density);
        let d_rho = (0.008 * base).max(1e-3);
        let d_flux = (2.2 * base).max(1e-3);

        self.brick_active.fill(0);
        let scan_all = self.scan_all_bricks;
        self.scan_all_bricks = false;

        for bz in 0..bnz {
            let z0 = bz * BRICK;
            let z1 = nz.min(z0 + BRICK);
            for by in 0..bny {
                let y0 = by * BRICK;
                let y1 = ny.min(y0 + BRICK);
                for bx in 0..bnx {
                    let b = (bz * bny + by) * bnx + bx;
                    if self.brick_has_fluid[b] == 0 || self.brick_in_region[b] == 0 {
                        continue;
                    }
                    if !scan_all && self.brick_warm[b] == 0 {
                        continue;
                    }
                    let x0 = bx * BRICK;
                    let x1 = nx.min(x0 + BRICK);
                    let mut busy = false;
                    'cell_scan: for z in z0..z1 {
                        for y in y0..y1 {
                            let row = (z * ny + y) * nx;
                            let frow = (z * ny + y) * (nx + 1);
                            let yrow = (z * (ny + 1) + y) * nx;
                            for x in x0..x1 {
                                let c = row + x;
                                if self.solid[c] != 0 || self.region[c] == 0 {
                                    continue;
                                }
                                let d = (self.rho[c] - base).abs();
                                if d > d_rho
                                    || self.heat[c] > 15.0
                                    || self.fx[frow + x].abs() > d_flux
                                    || self.fx[frow + x + 1].abs() > d_flux
                                    || self.fy[yrow + x].abs() > d_flux
                                    || self.fy[yrow + x + nx].abs() > d_flux
                                    || self.fz[c].abs() > d_flux
                                    || self.fz[c + nx * ny].abs() > d_flux
                                {
                                    busy = true;
                                    break 'cell_scan;
                                }
                            }
                        }
                    }
                    if busy {
                        self.mark_brick_halo(bx, by, bz);
                    }
                }
            }
        }

        for idx in 0..self.source_cells.len() {
            let c = self.source_cells[idx];
            let sx = c % nx;
            let sy = (c / nx) % ny;
            let sz = c / (nx * ny);
            self.mark_brick_halo(sx >> 2, sy >> 2, sz >> 2);
        }

        // Zero scratch fields on bricks that were active last step and became inactive now,
        // and collect active_bricks in Z-Y-X order.
        self.active_bricks.clear();
        let mut min_x = nx;
        let mut min_y = ny;
        let mut min_z = nz;
        let mut max_x = 0usize;
        let mut max_y = 0usize;
        let mut max_z = 0usize;
        let mut active_cells = 0usize;

        for b in 0..self.brick_active.len() {
            let act = self.brick_active[b];
            let prev = self.prev_brick_active[b];
            if act != prev {
                self.mg_dirty = true;
            }
            if act == 0 {
                if prev != 0 {
                    self.zero_brick_scratch(b);
                }
                continue;
            }
            self.brick_warm[b] = 1;
            self.active_bricks.push(b);
            let (bx, by, bz) = self.brick_coords(b);
            let x0 = bx * BRICK;
            let x1 = nx.min(x0 + BRICK);
            let y0 = by * BRICK;
            let y1 = ny.min(y0 + BRICK);
            let z0 = bz * BRICK;
            let z1 = nz.min(z0 + BRICK);
            min_x = min_x.min(x0);
            max_x = max_x.max(x1);
            min_y = min_y.min(y0);
            max_y = max_y.max(y1);
            min_z = min_z.min(z0);
            max_z = max_z.max(z1);
            active_cells += (x1 - x0) * (y1 - y0) * (z1 - z0);
        }
        self.prev_brick_active.copy_from_slice(&self.brick_active);

        self.active_spans.clear();
        self.z_span_range.fill((0, 0));
        self.lvl0_spans.clear();
        if !self.active_bricks.is_empty() {
            let bz0 = min_z >> 2;
            let bz1 = (max_z + BRICK - 1) >> 2;
            let by0 = min_y >> 2;
            let by1 = (max_y + BRICK - 1) >> 2;
            let bx0 = min_x >> 2;
            let bx1 = (max_x + BRICK - 1) >> 2;
            let lvl0_lx = self.mg_levels.first().map_or(0, |l| l.lx);
            let lvl0_ly = self.mg_levels.first().map_or(0, |l| l.ly);
            let lvl0_lz = self.mg_levels.first().map_or(0, |l| l.lz);

            for bz in bz0..bz1 {
                let fz0 = bz * 2;
                let fz1 = lvl0_lz.min(fz0 + 2);
                for by in by0..by1 {
                    let brow = (bz * bny + by) * bnx;
                    let fy0 = by * 2;
                    let fy1 = lvl0_ly.min(fy0 + 2);
                    let mut bx = bx0;
                    while bx < bx1 {
                        if self.brick_active[brow + bx] == 0 {
                            bx += 1;
                            continue;
                        }
                        let start_bx = bx;
                        while bx < bx1 && self.brick_active[brow + bx] != 0 {
                            bx += 1;
                        }
                        let fx0 = start_bx * 2;
                        let fx1 = lvl0_lx.min(bx * 2);
                        for fz in fz0..fz1 {
                            for fy in fy0..fy1 {
                                self.lvl0_spans.push(RowSpan { z: fz, y: fy, x0: fx0, x1: fx1 });
                            }
                        }
                    }
                }
            }

            for z in min_z..max_z {
                let z_start = self.active_spans.len();
                let bz = z >> 2;
                for y in min_y..max_y {
                    let by = y >> 2;
                    let brow = (bz * bny + by) * bnx;
                    let mut bx = bx0;
                    while bx < bx1 {
                        if self.brick_active[brow + bx] == 0 {
                            bx += 1;
                            continue;
                        }
                        let sx0 = bx * BRICK;
                        while bx < bx1 && self.brick_active[brow + bx] != 0 {
                            bx += 1;
                        }
                        let sx1 = nx.min(bx * BRICK);
                        self.active_spans.push(RowSpan { z, y, x0: sx0, x1: sx1 });
                    }
                }
                self.z_span_range[z] = (z_start, self.active_spans.len());
            }
        }

        if self.active_bricks.is_empty() {
            self.x0 = 0;
            self.x1 = 0;
            self.y0 = 0;
            self.y1 = 0;
            self.z0 = 0;
            self.z1 = 0;
            self.cells_last_step = 0;
        } else {
            self.x0 = min_x;
            self.x1 = max_x;
            self.y0 = min_y;
            self.y1 = max_y;
            self.z0 = min_z;
            self.z1 = max_z;
            self.cells_last_step = active_cells;
        }
    }

    #[inline]
    fn mark_brick_halo(&mut self, bx: usize, by: usize, bz: usize) {
        let bx0 = bx.saturating_sub(1);
        let bx1 = self.bnx.min(bx + 2);
        let by0 = by.saturating_sub(1);
        let by1 = self.bny.min(by + 2);
        let bz0 = bz.saturating_sub(1);
        let bz1 = self.bnz.min(bz + 2);
        for nbz in bz0..bz1 {
            for nby in by0..by1 {
                let row = (nbz * self.bny + nby) * self.bnx;
                for nbx in bx0..bx1 {
                    let nb = row + nbx;
                    if self.brick_has_fluid[nb] != 0 && self.brick_in_region[nb] != 0 {
                        self.brick_active[nb] = 1;
                    }
                }
            }
        }
    }

    fn zero_brick_scratch(&mut self, b: usize) {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let (bx, by, bz) = self.brick_coords(b);
        let x0 = bx * BRICK;
        let x1 = nx.min(x0 + BRICK);
        let y0 = by * BRICK;
        let y1 = ny.min(y0 + BRICK);
        let z0 = bz * BRICK;
        let z1 = nz.min(z0 + BRICK);
        for z in z0..z1 {
            for y in y0..y1 {
                let row = (z * ny + y) * nx;
                self.cu[row + x0..row + x1].fill(0.0);
                self.cv[row + x0..row + x1].fill(0.0);
                self.cw[row + x0..row + x1].fill(0.0);
                self.cg_q[row + x0..row + x1].fill(0.0);
                self.cg_d[row + x0..row + x1].fill(0.0);
                self.cg_z[row + x0..row + x1].fill(0.0);
                self.wmag[row + x0..row + x1].fill(0.0);
            }
        }
        // Keep coarse MG levels 0 and 1 clean on deactivated bricks.
        if let Some(lvl0) = self.mg_levels.get_mut(0) {
            let cx0 = bx * 2;
            let cx1 = lvl0.lx.min(cx0 + 2);
            let cy0 = by * 2;
            let cy1 = lvl0.ly.min(cy0 + 2);
            let cz0 = bz * 2;
            let cz1 = lvl0.lz.min(cz0 + 2);
            for cz in cz0..cz1 {
                for cy in cy0..cy1 {
                    for cx in cx0..cx1 {
                        let i = lvl0.idx(cx, cy, cz);
                        lvl0.u[i] = 0.0;
                    }
                }
            }
        }
        if let Some(lvl1) = self.mg_levels.get_mut(1) {
            if bx < lvl1.lx && by < lvl1.ly && bz < lvl1.lz {
                let i = lvl1.idx(bx, by, bz);
                lvl1.u[i] = 0.0;
            }
        }
    }

    // ---- Velocities ----------------------------------------------------------------------------------------------

    fn compute_velocities(&mut self) {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let bnx = self.bnx;
        let bny = self.bny;
        let bnz = self.bnz;
        let cap = self.max_speed;
        let floor = self.density_floor;
        let sy = nx;
        let c_stride = ny * nx;

        // Compute face velocities on active spans (+1 border face on outer active brick sides)
        for &span in &self.active_spans {
            let z = span.z;
            let y = span.y;
            let x0 = span.x0;
            let x1 = span.x1;
            let row = (z * ny + y) * nx;
            let frow = (z * ny + y) * (nx + 1);

            // X faces: x0..=x1 (x0 and x1 are boundary faces; x0+1..x1 are strictly interior)
            {
                let left = if x0 > 0 { self.rho[row + x0 - 1] } else { self.rho[row] };
                let right = self.rho[row + x0];
                let r = floor.max(0.5 * (left + right));
                self.ux[frow + x0] = clamp_f32(self.fx[frow + x0] / r, -cap, cap);
            }
            for x in (x0 + 1)..x1 {
                let c = row + x;
                let r = floor.max(0.5 * (self.rho[c - 1] + self.rho[c]));
                self.ux[frow + x] = clamp_f32(self.fx[frow + x] / r, -cap, cap);
            }
            {
                let left = self.rho[row + x1 - 1];
                let right = if x1 < nx { self.rho[row + x1] } else { left };
                let r = floor.max(0.5 * (left + right));
                self.ux[frow + x1] = clamp_f32(self.fx[frow + x1] / r, -cap, cap);
            }

            // Y faces: row y over x0..x1
            let yrow = (z * (ny + 1) + y) * nx;
            if y > 0 {
                let brow = row - sy;
                for x in x0..x1 {
                    let r = floor.max(0.5 * (self.rho[brow + x] + self.rho[row + x]));
                    self.uy[yrow + x] = clamp_f32(self.fy[yrow + x] / r, -cap, cap);
                }
            } else {
                for x in x0..x1 {
                    let r = floor.max(self.rho[row + x]);
                    self.uy[yrow + x] = clamp_f32(self.fy[yrow + x] / r, -cap, cap);
                }
            }
            if y + 1 == ny {
                let top_yrow = (z * (ny + 1) + ny) * nx;
                for x in x0..x1 {
                    let r = floor.max(self.rho[row + x]);
                    self.uy[top_yrow + x] = clamp_f32(self.fy[top_yrow + x] / r, -cap, cap);
                }
            } else if (y & 3) == 3 {
                let above_brow = ((z >> 2) * bny + ((y >> 2) + 1)) * bnx;
                let top_yrow = (z * (ny + 1) + y + 1) * nx;
                let arow = row + sy;
                let mut bx = x0 >> 2;
                let bx_end = (x1 + BRICK - 1) >> 2;
                while bx < bx_end {
                    if self.brick_active[above_brow + bx] == 0 {
                        let fx0 = bx * BRICK;
                        let fx1 = nx.min(fx0 + BRICK);
                        for x in fx0..fx1 {
                            let r = floor.max(0.5 * (self.rho[row + x] + self.rho[arow + x]));
                            self.uy[top_yrow + x] = clamp_f32(self.fy[top_yrow + x] / r, -cap, cap);
                        }
                    }
                    bx += 1;
                }
            }

            // Z faces: plane z over x0..x1
            if z > 0 {
                let back_row = row - c_stride;
                for x in x0..x1 {
                    let r = floor.max(0.5 * (self.rho[back_row + x] + self.rho[row + x]));
                    self.uz[row + x] = clamp_f32(self.fz[row + x] / r, -cap, cap);
                }
            } else {
                for x in x0..x1 {
                    let r = floor.max(self.rho[row + x]);
                    self.uz[row + x] = clamp_f32(self.fz[row + x] / r, -cap, cap);
                }
            }
            if z + 1 == nz {
                let frow_z = (nz * ny + y) * nx;
                for x in x0..x1 {
                    let r = floor.max(self.rho[row + x]);
                    self.uz[frow_z + x] = clamp_f32(self.fz[frow_z + x] / r, -cap, cap);
                }
            } else if (z & 3) == 3 && (z >> 2) + 1 < bnz {
                let front_brow = (((z >> 2) + 1) * bny + (y >> 2)) * bnx;
                let frow_z = row + c_stride;
                let mut bx = x0 >> 2;
                let bx_end = (x1 + BRICK - 1) >> 2;
                while bx < bx_end {
                    if self.brick_active[front_brow + bx] == 0 {
                        let fx0 = bx * BRICK;
                        let fx1 = nx.min(fx0 + BRICK);
                        for x in fx0..fx1 {
                            let r = floor.max(0.5 * (self.rho[row + x] + self.rho[frow_z + x]));
                            self.uz[frow_z + x] = clamp_f32(self.fz[frow_z + x] / r, -cap, cap);
                        }
                    }
                    bx += 1;
                }
            }
        }

        // Compute cell-centered velocities cu, cv, cw on active spans
        for &span in &self.active_spans {
            let z = span.z;
            let y = span.y;
            let row = (z * ny + y) * nx;
            let frow = (z * ny + y) * (nx + 1);
            let uy0 = (z * (ny + 1) + y) * nx;
            let uy1 = uy0 + nx;
            let uz0 = row;
            let uz1 = uz0 + c_stride;
            for x in span.x0..span.x1 {
                let c = row + x;
                if self.solid[c] != 0 {
                    self.cu[c] = 0.0;
                    self.cv[c] = 0.0;
                    self.cw[c] = 0.0;
                } else {
                    self.cu[c] = 0.5 * (self.ux[frow + x] + self.ux[frow + x + 1]);
                    self.cv[c] = 0.5 * (self.uy[uy0 + x] + self.uy[uy1 + x]);
                    self.cw[c] = 0.5 * (self.uz[uz0 + x] + self.uz[uz1 + x]);
                }
            }
        }
    }

    // ---- Forces --------------------------------------------------------------------------------------------------

    fn confine_vorticity(&mut self, dt: f32) {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        if nx < 4 || ny < 4 || nz < 4 {
            return;
        }
        let sy = nx;
        let sz = nx * ny;
        let k = 0.5 / self.h;

        for &span in &self.active_spans {
            let z = span.z;
            let y = span.y;
            if z == 0 || z + 1 == nz || y == 0 || y + 1 == ny {
                continue;
            }
            let x0 = span.x0.max(1);
            let x1 = span.x1.min(nx - 1);
            let row = (z * ny + y) * nx;
            for x in x0..x1 {
                let c = row + x;
                if self.solid[c] != 0 {
                    self.wx[c] = 0.0;
                    self.wy[c] = 0.0;
                    self.wz[c] = 0.0;
                    self.wmag[c] = 0.0;
                } else {
                    let a = (self.cw[c + sy] - self.cw[c - sy] - (self.cv[c + sz] - self.cv[c - sz])) * k;
                    let b_v = (self.cu[c + sz] - self.cu[c - sz] - (self.cw[c + 1] - self.cw[c - 1])) * k;
                    let d = (self.cv[c + 1] - self.cv[c - 1] - (self.cu[c + sy] - self.cu[c - sy])) * k;
                    self.wx[c] = a;
                    self.wy[c] = b_v;
                    self.wz[c] = d;
                    self.wmag[c] = (a * a + b_v * b_v + d * d).sqrt();
                }
            }
        }

        let cap = 0.5 * self.max_speed / dt.max(1e-6);
        let scale = self.vorticity * self.h;
        let inv2h = 0.5 / self.h;

        for &span in &self.active_spans {
            let z = span.z;
            let y = span.y;
            if z < 2 || z >= nz - 2 || y < 2 || y >= ny - 2 {
                continue;
            }
            let x0 = span.x0.max(2);
            let x1 = span.x1.min(nx - 2);
            let row = (z * ny + y) * nx;
            let fxi_row = (z * ny + y) * (nx + 1);
            let fyi_row = (z * (ny + 1) + y) * nx;
            for x in x0..x1 {
                let c = row + x;
                if self.solid[c] != 0 || self.wmag[c] < 1e-3 {
                    continue;
                }
                let g0 = (self.wmag[c + 1] - self.wmag[c - 1]) * inv2h;
                let g1 = (self.wmag[c + sy] - self.wmag[c - sy]) * inv2h;
                let g2 = (self.wmag[c + sz] - self.wmag[c - sz]) * inv2h;
                let inv_len = 1.0 / ((g0 * g0 + g1 * g1 + g2 * g2).sqrt() + 1e-6);
                let n0 = g0 * inv_len;
                let n1 = g1 * inv_len;
                let n2 = g2 * inv_len;
                let fxv = clamp_f32(scale * (n1 * self.wz[c] - n2 * self.wy[c]), -cap, cap);
                let fyv = clamp_f32(scale * (n2 * self.wx[c] - n0 * self.wz[c]), -cap, cap);
                let fzv = clamp_f32(scale * (n0 * self.wy[c] - n1 * self.wx[c]), -cap, cap);
                let r = 0.5 * self.rho[c] * dt;
                let fxi = fxi_row + x;
                self.fx[fxi] += r * fxv;
                self.fx[fxi + 1] += r * fxv;
                let fyi = fyi_row + x;
                self.fy[fyi] += r * fyv;
                self.fy[fyi + nx] += r * fyv;
                self.fz[c] += r * fzv;
                self.fz[c + sz] += r * fzv;
            }
        }
    }

    fn add_buoyancy(&mut self, dt: f32) {
        let nx = self.nx;
        let ny = self.ny;
        let coeff = self.buoyancy * self.gravity * dt;
        for idx in 0..self.active_bricks.len() {
            let b = self.active_bricks[idx];
            let (bx, by, bz) = self.brick_coords(b);
            let x0 = bx * BRICK;
            let x1 = nx.min(x0 + BRICK);
            let y0 = (by * BRICK).max(1);
            let y1 = ny.min(by * BRICK + BRICK);
            let z0 = bz * BRICK;
            let z1 = self.nz.min(z0 + BRICK);
            for z in z0..z1 {
                for y in y0..y1 {
                    let above_row = (z * ny + y) * nx;
                    let below_row = above_row - nx;
                    let yrow = (z * (ny + 1) + y) * nx;
                    for x in x0..x1 {
                        let below = below_row + x;
                        let above = above_row + x;
                        if self.solid[below] != 0 || self.solid[above] != 0 {
                            continue;
                        }
                        let hot = 0.5 * (self.heat[below] + self.heat[above]);
                        if hot <= 0.01 {
                            continue;
                        }
                        let r = 0.5 * (self.rho[below] + self.rho[above]);
                        self.fy[yrow + x] += r * coeff * hot;
                    }
                }
            }
        }
    }

    // ---- Advection -----------------------------------------------------------------------------------------------

    fn advect_fluxes(&mut self, dt: f32) {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let bnx = self.bnx;
        let bny = self.bny;
        let s = dt / self.h;
        let sy = nx;
        let sz = nx * ny;
        let fx_plane_len = (nx + 1) * ny;
        let fy_plane_len = nx * (ny + 1);
        let fz_plane_len = nx * ny;

        assert!(self.fx.len() >= fx_plane_len * nz);
        assert!(self.fy.len() >= fy_plane_len * nz);
        assert!(self.fz.len() >= fz_plane_len * (nz + 1));

        let max_fx_x = (nx + 1) as f32 - 1.001;
        let max_fx_y = ny as f32 - 1.001;
        let max_fx_z = nz as f32 - 1.001;

        let max_fy_x = nx as f32 - 1.001;
        let max_fy_y = (ny + 1) as f32 - 1.001;
        let max_fy_z = nz as f32 - 1.001;

        let max_fz_x = nx as f32 - 1.001;
        let max_fz_y = ny as f32 - 1.001;
        let max_fz_z = (nz + 1) as f32 - 1.001;

        let advect_plane = |z: usize, gx_p: &mut [f32], gy_p: &mut [f32], gz_p: &mut [f32]| {
            let (zs, ze) = self.z_span_range[z];
            if zs >= ze {
                return;
            }
            let zf = z as f32;
            let bz = z >> 2;
            for &span in &self.active_spans[zs..ze] {
                let y = span.y;
                let x0 = span.x0;
                let x1 = span.x1;
                let yf = y as f32;
                let row = (z * ny + y) * nx;
                let frow = (z * ny + y) * (nx + 1);
                let pfrow = y * (nx + 1);
                let pyrow = y * nx;
                let yrow = (z * (ny + 1) + y) * nx;
                let bx_start = x0 >> 2;
                let bx_end = (x1 + BRICK - 1) >> 2;
                let by = y >> 2;

                // X faces: x0+1..x1 are strictly interior active faces
                for x in (x0 + 1)..x1 {
                    let c = row + x;
                    let v = 0.5 * (self.cv[c - 1] + self.cv[c]);
                    let w = 0.5 * (self.cw[c - 1] + self.cw[c]);
                    gx_p[pfrow + x] = sample_slice(
                        &self.fx,
                        nx + 1,
                        ny,
                        max_fx_x,
                        max_fx_y,
                        max_fx_z,
                        x as f32 - clamp_f32(self.ux[frow + x] * s, -MAX_TRACE, MAX_TRACE),
                        yf - clamp_f32(v * s, -MAX_TRACE, MAX_TRACE),
                        zf - clamp_f32(w * s, -MAX_TRACE, MAX_TRACE),
                    );
                }

                // Y faces: row y (only interior faces where y-1 is also active)
                if y > 0 {
                    if (y & 3) != 0 {
                        for x in x0..x1 {
                            let c = row + x;
                            let u = 0.5 * (self.cu[c - sy] + self.cu[c]);
                            let w = 0.5 * (self.cw[c - sy] + self.cw[c]);
                            gy_p[pyrow + x] = sample_slice(
                                &self.fy,
                                nx,
                                ny + 1,
                                max_fy_x,
                                max_fy_y,
                                max_fy_z,
                                x as f32 - clamp_f32(u * s, -MAX_TRACE, MAX_TRACE),
                                yf - clamp_f32(self.uy[yrow + x] * s, -MAX_TRACE, MAX_TRACE),
                                zf - clamp_f32(w * s, -MAX_TRACE, MAX_TRACE),
                            );
                        }
                    } else {
                        let below_brow = (bz * bny + (by - 1)) * bnx;
                        for bx in bx_start..bx_end {
                            if self.brick_active[below_brow + bx] != 0 {
                                let fx0 = bx * BRICK;
                                let fx1 = nx.min(fx0 + BRICK);
                                for x in fx0..fx1 {
                                    let c = row + x;
                                    let u = 0.5 * (self.cu[c - sy] + self.cu[c]);
                                    let w = 0.5 * (self.cw[c - sy] + self.cw[c]);
                                    gy_p[pyrow + x] = sample_slice(
                                        &self.fy,
                                        nx,
                                        ny + 1,
                                        max_fy_x,
                                        max_fy_y,
                                        max_fy_z,
                                        x as f32 - clamp_f32(u * s, -MAX_TRACE, MAX_TRACE),
                                        yf - clamp_f32(self.uy[yrow + x] * s, -MAX_TRACE, MAX_TRACE),
                                        zf - clamp_f32(w * s, -MAX_TRACE, MAX_TRACE),
                                    );
                                }
                            }
                        }
                    }
                }

                // Z faces: plane z (only interior faces where z-1 is also active)
                if z > 0 {
                    if (z & 3) != 0 {
                        for x in x0..x1 {
                            let c = row + x;
                            let u = 0.5 * (self.cu[c - sz] + self.cu[c]);
                            let v = 0.5 * (self.cv[c - sz] + self.cv[c]);
                            gz_p[pyrow + x] = sample_slice(
                                &self.fz,
                                nx,
                                ny,
                                max_fz_x,
                                max_fz_y,
                                max_fz_z,
                                x as f32 - clamp_f32(u * s, -MAX_TRACE, MAX_TRACE),
                                yf - clamp_f32(v * s, -MAX_TRACE, MAX_TRACE),
                                zf - clamp_f32(self.uz[c] * s, -MAX_TRACE, MAX_TRACE),
                            );
                        }
                    } else {
                        let back_brow = ((bz - 1) * bny + by) * bnx;
                        for bx in bx_start..bx_end {
                            if self.brick_active[back_brow + bx] != 0 {
                                let fx0 = bx * BRICK;
                                let fx1 = nx.min(fx0 + BRICK);
                                for x in fx0..fx1 {
                                    let c = row + x;
                                    let u = 0.5 * (self.cu[c - sz] + self.cu[c]);
                                    let v = 0.5 * (self.cv[c - sz] + self.cv[c]);
                                    gz_p[pyrow + x] = sample_slice(
                                        &self.fz,
                                        nx,
                                        ny,
                                        max_fz_x,
                                        max_fz_y,
                                        max_fz_z,
                                        x as f32 - clamp_f32(u * s, -MAX_TRACE, MAX_TRACE),
                                        yf - clamp_f32(v * s, -MAX_TRACE, MAX_TRACE),
                                        zf - clamp_f32(self.uz[c] * s, -MAX_TRACE, MAX_TRACE),
                                    );
                                }
                            }
                        }
                    }
                }
            }
        };

        if self.cells_last_step >= PARALLEL_CELLS && crate::WORKERS.is_some() {
            self.gx
                .par_chunks_mut(fx_plane_len)
                .zip(self.gy.par_chunks_mut(fy_plane_len))
                .zip(self.gz[..fz_plane_len * nz].par_chunks_mut(fz_plane_len))
                .enumerate()
                .for_each(|(z, ((gx_p, gy_p), gz_p))| advect_plane(z, gx_p, gy_p, gz_p));
        } else {
            for z in self.z0..self.z1 {
                let gx_p = &mut self.gx[z * fx_plane_len..(z + 1) * fx_plane_len];
                let gy_p = &mut self.gy[z * fy_plane_len..(z + 1) * fy_plane_len];
                let gz_p = &mut self.gz[z * fz_plane_len..(z + 1) * fz_plane_len];
                advect_plane(z, gx_p, gy_p, gz_p);
            }
        }

        let copy_back_plane = |z: usize, fx_p: &mut [f32], fy_p: &mut [f32], fz_p: &mut [f32]| {
            let (zs, ze) = self.z_span_range[z];
            if zs >= ze {
                return;
            }
            let bz = z >> 2;
            let gx_p = &self.gx[z * fx_plane_len..(z + 1) * fx_plane_len];
            let gy_p = &self.gy[z * fy_plane_len..(z + 1) * fy_plane_len];
            let gz_p = &self.gz[z * fz_plane_len..(z + 1) * fz_plane_len];
            for &span in &self.active_spans[zs..ze] {
                let y = span.y;
                let x0 = span.x0;
                let x1 = span.x1;
                let pfrow = y * (nx + 1);
                if x0 + 1 < x1 {
                    fx_p[pfrow + x0 + 1..pfrow + x1].copy_from_slice(&gx_p[pfrow + x0 + 1..pfrow + x1]);
                }
                let pyrow = y * nx;
                if y > 0 {
                    if (y & 3) != 0 {
                        fy_p[pyrow + x0..pyrow + x1].copy_from_slice(&gy_p[pyrow + x0..pyrow + x1]);
                    } else {
                        let below_brow = (bz * bny + ((y >> 2) - 1)) * bnx;
                        let mut bx = x0 >> 2;
                        let bx_end = (x1 + BRICK - 1) >> 2;
                        while bx < bx_end {
                            if self.brick_active[below_brow + bx] != 0 {
                                let fx0 = bx * BRICK;
                                let fx1 = nx.min(fx0 + BRICK);
                                fy_p[pyrow + fx0..pyrow + fx1].copy_from_slice(&gy_p[pyrow + fx0..pyrow + fx1]);
                            }
                            bx += 1;
                        }
                    }
                }
                if z > 0 {
                    if (z & 3) != 0 {
                        fz_p[pyrow + x0..pyrow + x1].copy_from_slice(&gz_p[pyrow + x0..pyrow + x1]);
                    } else {
                        let back_brow = ((bz - 1) * bny + (y >> 2)) * bnx;
                        let mut bx = x0 >> 2;
                        let bx_end = (x1 + BRICK - 1) >> 2;
                        while bx < bx_end {
                            if self.brick_active[back_brow + bx] != 0 {
                                let fx0 = bx * BRICK;
                                let fx1 = nx.min(fx0 + BRICK);
                                fz_p[pyrow + fx0..pyrow + fx1].copy_from_slice(&gz_p[pyrow + fx0..pyrow + fx1]);
                            }
                            bx += 1;
                        }
                    }
                }
            }
        };

        if self.cells_last_step >= PARALLEL_CELLS && crate::WORKERS.is_some() {
            self.fx
                .par_chunks_mut(fx_plane_len)
                .zip(self.fy.par_chunks_mut(fy_plane_len))
                .zip(self.fz[..fz_plane_len * nz].par_chunks_mut(fz_plane_len))
                .enumerate()
                .for_each(|(z, ((fx_p, fy_p), fz_p))| copy_back_plane(z, fx_p, fy_p, fz_p));
        } else {
            for z in self.z0..self.z1 {
                let fx_p = &mut self.fx[z * fx_plane_len..(z + 1) * fx_plane_len];
                let fy_p = &mut self.fy[z * fy_plane_len..(z + 1) * fy_plane_len];
                let fz_p = &mut self.fz[z * fz_plane_len..(z + 1) * fz_plane_len];
                copy_back_plane(z, fx_p, fy_p, fz_p);
            }
        }
    }

    // ---- Pressure (Sparse Brick MGCG) ----------------------------------------------------------------------------

    #[inline(always)]
    fn divergence(&self, c: usize, x: usize, y: usize, z: usize) -> f32 {
        let fxi = (z * self.ny + y) * (self.nx + 1) + x;
        let fyi = (z * (self.ny + 1) + y) * self.nx + x;
        let fzi = c;
        (self.fx[fxi + 1] - self.fx[fxi]
            + self.fy[fyi + self.nx] - self.fy[fyi]
            + self.fz[fzi + self.nx * self.ny] - self.fz[fzi])
            / self.h
    }

    fn solve_pressure(&mut self, dt: f32) {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let sy = nx;
        let sz = nx * ny;

        let c2 = self.sound_speed * self.sound_speed;
        let k = dt * dt / (self.h * self.h);
        let p_ambient = self.ambient_pressure();
        let rho_ambient = p_ambient / c2;
        let base = 1.0 / c2;

        let mut fluid: usize = 0;
        for idx in 0..self.active_bricks.len() {
            let b = self.active_bricks[idx];
            let (bx, by, bz) = self.brick_coords(b);
            let x0 = bx * BRICK;
            let x1 = nx.min(x0 + BRICK);
            let y0 = by * BRICK;
            let y1 = ny.min(y0 + BRICK);
            let z0 = bz * BRICK;
            let z1 = nz.min(z0 + BRICK);

            let interior_brick = bx > 0
                && bx + 1 < self.bnx
                && by > 0
                && by + 1 < self.bny
                && bz > 0
                && bz + 1 < self.bnz
                && x1 - x0 == BRICK
                && y1 - y0 == BRICK
                && z1 - z0 == BRICK
                && self.brick_full_region[b] != 0
                && self.brick_full_region[b - 1] != 0
                && self.brick_full_region[b + 1] != 0
                && self.brick_full_region[b - self.bnx] != 0
                && self.brick_full_region[b + self.bnx] != 0
                && self.brick_full_region[b - self.bnx * self.bny] != 0
                && self.brick_full_region[b + self.bnx * self.bny] != 0
                && self.brick_active[b - 1] != 0
                && self.brick_active[b + 1] != 0
                && self.brick_active[b - self.bnx] != 0
                && self.brick_active[b + self.bnx] != 0
                && self.brick_active[b - self.bnx * self.bny] != 0
                && self.brick_active[b + self.bnx * self.bny] != 0;

            for z in z0..z1 {
                for y in y0..y1 {
                    let row = (z * ny + y) * nx;
                    for x in x0..x1 {
                        let c = row + x;
                        if self.solid[c] != 0 || self.region[c] == 0 {
                            self.rhs[c] = 0.0;
                            self.cg_diag[c] = 1.0;
                            self.cg_inv[c] = 0.0;
                            self.cg_gas[c] = 0;
                            self.cg_q[c] = 0.0;
                            continue;
                        }
                        fluid += 1;
                        let mut rhs_val =
                            (self.rho[c] - rho_ambient) - dt * self.divergence(c, x, y, z) + dt * self.source[c];
                        let (diag, mask) = if interior_brick {
                            let m = self.fluid_mask[c];
                            (base + k * m.count_ones() as f32, m)
                        } else {
                            let mut d_sum = base;
                            let mut m = 0u8;
                            // -x
                            if x == 0 {
                                d_sum += OPEN_BOUNDARY_K * k;
                            } else if self.solid[c - 1] == 0 {
                                if self.region[c - 1] == 0 {
                                    d_sum += OPEN_BOUNDARY_K * k;
                                } else {
                                    let nb = self.brick_of(x - 1, y, z);
                                    if self.brick_active[nb] != 0 {
                                        d_sum += k;
                                        m |= 1;
                                    } else {
                                        d_sum += 2.0 * k;
                                        rhs_val += 2.0 * k * (c2 * self.rho[c - 1] - p_ambient);
                                    }
                                }
                            }
                            // +x
                            if x + 1 == nx {
                                d_sum += OPEN_BOUNDARY_K * k;
                            } else if self.solid[c + 1] == 0 {
                                if self.region[c + 1] == 0 {
                                    d_sum += OPEN_BOUNDARY_K * k;
                                } else {
                                    let nb = self.brick_of(x + 1, y, z);
                                    if self.brick_active[nb] != 0 {
                                        d_sum += k;
                                        m |= 2;
                                    } else {
                                        d_sum += 2.0 * k;
                                        rhs_val += 2.0 * k * (c2 * self.rho[c + 1] - p_ambient);
                                    }
                                }
                            }
                            // -y
                            if y == 0 {
                                d_sum += OPEN_BOUNDARY_K * k;
                            } else if self.solid[c - sy] == 0 {
                                if self.region[c - sy] == 0 {
                                    d_sum += OPEN_BOUNDARY_K * k;
                                } else {
                                    let nb = self.brick_of(x, y - 1, z);
                                    if self.brick_active[nb] != 0 {
                                        d_sum += k;
                                        m |= 4;
                                    } else {
                                        d_sum += 2.0 * k;
                                        rhs_val += 2.0 * k * (c2 * self.rho[c - sy] - p_ambient);
                                    }
                                }
                            }
                            // +y
                            if y + 1 == ny {
                                d_sum += OPEN_BOUNDARY_K * k;
                            } else if self.solid[c + sy] == 0 {
                                if self.region[c + sy] == 0 {
                                    d_sum += OPEN_BOUNDARY_K * k;
                                } else {
                                    let nb = self.brick_of(x, y + 1, z);
                                    if self.brick_active[nb] != 0 {
                                        d_sum += k;
                                        m |= 8;
                                    } else {
                                        d_sum += 2.0 * k;
                                        rhs_val += 2.0 * k * (c2 * self.rho[c + sy] - p_ambient);
                                    }
                                }
                            }
                            // -z
                            if z == 0 {
                                d_sum += OPEN_BOUNDARY_K * k;
                            } else if self.solid[c - sz] == 0 {
                                if self.region[c - sz] == 0 {
                                    d_sum += OPEN_BOUNDARY_K * k;
                                } else {
                                    let nb = self.brick_of(x, y, z - 1);
                                    if self.brick_active[nb] != 0 {
                                        d_sum += k;
                                        m |= 16;
                                    } else {
                                        d_sum += 2.0 * k;
                                        rhs_val += 2.0 * k * (c2 * self.rho[c - sz] - p_ambient);
                                    }
                                }
                            }
                            // +z
                            if z + 1 == nz {
                                d_sum += OPEN_BOUNDARY_K * k;
                            } else if self.solid[c + sz] == 0 {
                                if self.region[c + sz] == 0 {
                                    d_sum += OPEN_BOUNDARY_K * k;
                                } else {
                                    let nb = self.brick_of(x, y, z + 1);
                                    if self.brick_active[nb] != 0 {
                                        d_sum += k;
                                        m |= 32;
                                    } else {
                                        d_sum += 2.0 * k;
                                        rhs_val += 2.0 * k * (c2 * self.rho[c + sz] - p_ambient);
                                    }
                                }
                            }
                            (d_sum, m)
                        };
                        self.cg_diag[c] = diag;
                        self.cg_inv[c] = 1.0 / diag;
                        self.cg_gas[c] = mask;
                        self.rhs[c] = rhs_val;
                        self.cg_q[c] = self.p[c] - p_ambient;
                    }
                }
            }
        }

        let use_mg = self.active_bricks.len() >= 8 && self.mg_levels.len() >= 2;
        if use_mg
            && (self.mg_dirty
                || self.mg_solid_version != self.solid_version
                || self.mg_k_bits != k.to_bits())
        {
            self.build_mg_hierarchy_sparse(k);
            self.mg_dirty = false;
            self.mg_solid_version = self.solid_version;
            self.mg_k_bits = k.to_bits();
        }

        // r = b - A q
        self.apply_a_bricks_q_to_a(k);
        let mut r_diag_norm = 0.0_f64;
        for &span in &self.active_spans {
            let row = (span.z * ny + span.y) * nx;
            for x in span.x0..span.x1 {
                let c = row + x;
                let r = if self.solid[c] != 0 {
                    0.0
                } else {
                    self.rhs[c] - self.cg_a[c]
                };
                self.cg_r[c] = r;
                r_diag_norm += r as f64 * (r as f64 * self.cg_inv[c] as f64);
            }
        }

        let mut rz = if use_mg {
            self.mg_precondition_sparse(k)
        } else {
            for &span in &self.active_spans {
                let row = (span.z * ny + span.y) * nx;
                for x in span.x0..span.x1 {
                    let c = row + x;
                    self.cg_z[c] = self.cg_r[c] * self.cg_inv[c];
                }
            }
            r_diag_norm
        };

        for &span in &self.active_spans {
            let row = (span.z * ny + span.y) * nx;
            self.cg_d[row + span.x0..row + span.x1].copy_from_slice(&self.cg_z[row + span.x0..row + span.x1]);
        }

        let tol_limit = (self.pressure_tolerance as f64).powi(2) * fluid as f64 / (base + 6.0 * k) as f64;
        let mut sweeps = 0usize;

        for _ in 0..self.pressure_iterations {
            if r_diag_norm <= tol_limit || rz <= 0.0 {
                break;
            }
            let dq = self.apply_a_and_dot_bricks(k);
            if dq <= 0.0 {
                break;
            }
            let alpha = (rz / dq) as f32;
            r_diag_norm = self.update_qr_and_norm_bricks(alpha);
            sweeps += 1;
            if r_diag_norm <= tol_limit {
                break;
            }

            let rz_new = if use_mg {
                self.mg_precondition_sparse(k)
            } else {
                for &span in &self.active_spans {
                    let row = (span.z * ny + span.y) * nx;
                    for x in span.x0..span.x1 {
                        let c = row + x;
                        self.cg_z[c] = self.cg_r[c] * self.cg_inv[c];
                    }
                }
                r_diag_norm
            };
            if rz_new <= 0.0 {
                break;
            }
            let beta = (rz_new / rz) as f32;
            rz = rz_new;
            for &span in &self.active_spans {
                let row = (span.z * ny + span.y) * nx;
                for x in span.x0..span.x1 {
                    let c = row + x;
                    self.cg_d[c] = self.cg_z[c] + beta * self.cg_d[c];
                }
            }
        }

        self.iterations_last_step = sweeps;
        self.residual_last_step = ((r_diag_norm * (base + 6.0 * k) as f64) / fluid.max(1) as f64).sqrt() as f32;

        for &span in &self.active_spans {
            let row = (span.z * ny + span.y) * nx;
            for x in span.x0..span.x1 {
                let c = row + x;
                if self.solid[c] == 0 && self.region[c] != 0 {
                    self.p[c] = p_ambient + self.cg_q[c];
                }
            }
        }

        self.correct_fluxes_bricks(dt, p_ambient);
        self.exchange_with_shell_bricks(dt, c2);

        for idx in 0..self.active_spans.len() {
            let span = self.active_spans[idx];
            let z = span.z;
            let y = span.y;
            let row = (z * ny + y) * nx;
            for x in span.x0..span.x1 {
                let c = row + x;
                if self.solid[c] != 0 || self.region[c] == 0 {
                    continue;
                }
                let r = self
                    .density_floor
                    .max(self.rho[c] - dt * self.divergence(c, x, y, z) + dt * self.source[c]);
                self.rho[c] = r;
                self.p[c] = c2 * r;
            }
        }

        self.apply_open_sponge(dt, c2);
    }

    fn apply_a_bricks(&self, src: &[f32], dst: &mut [f32], k: f32) {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let sz = nx * ny;
        let cells = sz * nz;
        assert!(src.len() >= cells && dst.len() >= cells && self.cg_diag.len() >= cells);

        if self.cells_last_step >= PARALLEL_CELLS && crate::WORKERS.is_some() {
            dst[..cells].par_chunks_mut(sz).enumerate().for_each(|(z, dst_p)| {
                let (zs, ze) = self.z_span_range[z];
                if zs < ze {
                    apply_a_plane(
                        src,
                        dst_p,
                        &self.cg_diag,
                        &self.cg_gas,
                        &self.active_spans[zs..ze],
                        nx,
                        ny,
                        nz,
                        z,
                        k,
                    );
                }
            });
        } else {
            for z in self.z0..self.z1 {
                let (zs, ze) = self.z_span_range[z];
                if zs < ze {
                    apply_a_plane(
                        src,
                        &mut dst[z * sz..(z + 1) * sz],
                        &self.cg_diag,
                        &self.cg_gas,
                        &self.active_spans[zs..ze],
                        nx,
                        ny,
                        nz,
                        z,
                        k,
                    );
                }
            }
        }
    }

    #[inline]
    fn apply_a_bricks_q_to_a(&mut self, k: f32) {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let sz = nx * ny;
        let cells = sz * nz;
        assert!(self.cg_q.len() >= cells && self.cg_a.len() >= cells && self.cg_diag.len() >= cells);

        if self.cells_last_step >= PARALLEL_CELLS && crate::WORKERS.is_some() {
            let src = &self.cg_q;
            let diag = &self.cg_diag;
            let gas = &self.cg_gas;
            let spans = &self.active_spans;
            let z_ranges = &self.z_span_range;
            self.cg_a[..cells].par_chunks_mut(sz).enumerate().for_each(|(z, dst_p)| {
                let (zs, ze) = z_ranges[z];
                if zs < ze {
                    apply_a_plane(src, dst_p, diag, gas, &spans[zs..ze], nx, ny, nz, z, k);
                }
            });
        } else {
            for z in self.z0..self.z1 {
                let (zs, ze) = self.z_span_range[z];
                if zs < ze {
                    apply_a_plane(
                        &self.cg_q,
                        &mut self.cg_a[z * sz..(z + 1) * sz],
                        &self.cg_diag,
                        &self.cg_gas,
                        &self.active_spans[zs..ze],
                        nx,
                        ny,
                        nz,
                        z,
                        k,
                    );
                }
            }
        }
    }

    fn apply_a_and_dot_bricks(&mut self, k: f32) -> f64 {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let sz = nx * ny;
        let cells = sz * nz;
        assert!(self.cg_d.len() >= cells && self.cg_a.len() >= cells && self.cg_diag.len() >= cells);

        let plane_fn = |z: usize, dst_p: &mut [f32]| -> f64 {
            let (zs, ze) = self.z_span_range[z];
            if zs >= ze {
                return 0.0;
            }
            let spans = &self.active_spans[zs..ze];
            apply_a_plane(&self.cg_d, dst_p, &self.cg_diag, &self.cg_gas, spans, nx, ny, nz, z, k);
            let d_plane = &self.cg_d[z * sz..(z + 1) * sz];
            let mut sum = 0.0_f64;
            for &span in spans {
                let row = span.y * nx;
                for x in span.x0..span.x1 {
                    sum += d_plane[row + x] as f64 * dst_p[row + x] as f64;
                }
            }
            sum
        };

        if self.cells_last_step >= PARALLEL_CELLS && crate::WORKERS.is_some() {
            self.cg_a[..cells]
                .par_chunks_mut(sz)
                .enumerate()
                .map(|(z, dst_p)| plane_fn(z, dst_p))
                .sum()
        } else {
            let mut sum = 0.0_f64;
            for z in self.z0..self.z1 {
                sum += plane_fn(z, &mut self.cg_a[z * sz..(z + 1) * sz]);
            }
            sum
        }
    }

    fn update_qr_and_norm_bricks(&mut self, alpha: f32) -> f64 {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let sz = nx * ny;
        let cells = sz * nz;

        let plane_fn = |z: usize, q_p: &mut [f32], r_p: &mut [f32]| -> f64 {
            let (zs, ze) = self.z_span_range[z];
            if zs >= ze {
                return 0.0;
            }
            let d_p = &self.cg_d[z * sz..(z + 1) * sz];
            let a_p = &self.cg_a[z * sz..(z + 1) * sz];
            let inv_p = &self.cg_inv[z * sz..(z + 1) * sz];
            let mut sum = 0.0_f64;
            for &span in &self.active_spans[zs..ze] {
                let row = span.y * nx;
                for x in span.x0..span.x1 {
                    let c = row + x;
                    let inv_c = inv_p[c];
                    let mask = if inv_c > 0.0 { 1.0_f32 } else { 0.0_f32 };
                    q_p[c] += alpha * d_p[c] * mask;
                    let rn = (r_p[c] - alpha * a_p[c]) * mask;
                    r_p[c] = rn;
                    sum += rn as f64 * (rn as f64 * inv_c as f64);
                }
            }
            sum
        };

        if self.cells_last_step >= PARALLEL_CELLS && crate::WORKERS.is_some() {
            self.cg_q[..cells]
                .par_chunks_mut(sz)
                .zip(self.cg_r[..cells].par_chunks_mut(sz))
                .enumerate()
                .map(|(z, (q_p, r_p))| plane_fn(z, q_p, r_p))
                .sum()
        } else {
            let mut sum = 0.0_f64;
            let (zs_q, zs_r) = (&mut self.cg_q, &mut self.cg_r);
            for z in self.z0..self.z1 {
                let (zs, ze) = self.z_span_range[z];
                if zs >= ze {
                    continue;
                }
                let off = z * sz;
                for &span in &self.active_spans[zs..ze] {
                    let row = off + span.y * nx;
                    for x in span.x0..span.x1 {
                        let c = row + x;
                        let inv_c = self.cg_inv[c];
                        let mask = if inv_c > 0.0 { 1.0_f32 } else { 0.0_f32 };
                        zs_q[c] += alpha * self.cg_d[c] * mask;
                        let rn = (zs_r[c] - alpha * self.cg_a[c]) * mask;
                        zs_r[c] = rn;
                        sum += rn as f64 * (rn as f64 * inv_c as f64);
                    }
                }
            }
            sum
        }
    }

    fn build_mg_hierarchy_sparse(&mut self, k: f32) {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;

        for lvl in &mut self.mg_levels {
            lvl.zero_all();
        }

        let bnx = self.bnx;
        let bny = self.bny;

        // Level 0 (2x2x2 cells per 4x4x4 brick)
        {
            let lvl0 = &mut self.mg_levels[0];
            for &b in &self.active_bricks {
                let (bx, by, bz) = brick_coords(b, bnx, bny);
                let x0 = bx * BRICK;
                let x1 = nx.min(x0 + BRICK);
                let y0 = by * BRICK;
                let y1 = ny.min(y0 + BRICK);
                let z0 = bz * BRICK;
                let z1 = nz.min(z0 + BRICK);
                for z in z0..z1 {
                    let cz = z >> 1;
                    for y in y0..y1 {
                        let cy = y >> 1;
                        let row = (z * ny + y) * nx;
                        for x in x0..x1 {
                            let c = row + x;
                            if self.solid[c] != 0 || self.region[c] == 0 {
                                continue;
                            }
                            let cx = x >> 1;
                            let ci = lvl0.idx(cx, cy, cz);
                            let m = self.cg_gas[c];
                            let mut d_contrib = self.cg_diag[c];
                            if (m & 1) != 0 {
                                if (x & 1) == 0 { lvl0.w0[ci] += k; } else { d_contrib -= k; }
                            }
                            if (m & 2) != 0 {
                                if (x & 1) == 1 { lvl0.w1[ci] += k; } else { d_contrib -= k; }
                            }
                            if (m & 4) != 0 {
                                if (y & 1) == 0 { lvl0.w2[ci] += k; } else { d_contrib -= k; }
                            }
                            if (m & 8) != 0 {
                                if (y & 1) == 1 { lvl0.w3[ci] += k; } else { d_contrib -= k; }
                            }
                            if (m & 16) != 0 {
                                if (z & 1) == 0 { lvl0.w4[ci] += k; } else { d_contrib -= k; }
                            }
                            if (m & 32) != 0 {
                                if (z & 1) == 1 { lvl0.w5[ci] += k; } else { d_contrib -= k; }
                            }
                            lvl0.diag[ci] += d_contrib;
                        }
                    }
                }
                let cx0 = bx * 2;
                let cx1 = lvl0.lx.min(cx0 + 2);
                let cy0 = by * 2;
                let cy1 = lvl0.ly.min(cy0 + 2);
                let cz0 = bz * 2;
                let cz1 = lvl0.lz.min(cz0 + 2);
                for cz in cz0..cz1 {
                    for cy in cy0..cy1 {
                        for cx in cx0..cx1 {
                            let ci = lvl0.idx(cx, cy, cz);
                            let d = lvl0.diag[ci];
                            if d > 0.0 {
                                lvl0.inv_diag[ci] = 1.0 / d;
                            }
                        }
                    }
                }
            }
        }

        // Levels 1..depth (coarsen full tiny levels from level 0 upward)
        let depth = self.mg_levels.len();
        for l in 1..depth {
            let (left, right) = self.mg_levels.split_at_mut(l);
            let fine = &left[l - 1];
            let coarse = &mut right[0];
            if l == 1 {
                for &b in &self.active_bricks {
                    let (bx, by, bz) = brick_coords(b, bnx, bny);
                    let fx0 = bx * 2;
                    let fx1 = fine.lx.min(fx0 + 2);
                    let fy0 = by * 2;
                    let fy1 = fine.ly.min(fy0 + 2);
                    let fz0 = bz * 2;
                    let fz1 = fine.lz.min(fz0 + 2);
                    let ci = coarse.idx(bx, by, bz);
                    let mut d_sum = 0.0_f32;
                    for fz in fz0..fz1 {
                        for fy in fy0..fy1 {
                            for fx in fx0..fx1 {
                                let fi = fine.idx(fx, fy, fz);
                                let fdiag = fine.diag[fi];
                                if fdiag <= 0.0 {
                                    continue;
                                }
                                let mut d_contrib = fdiag;
                                let w0 = fine.w0[fi];
                                if w0 > 0.0 {
                                    if (fx & 1) == 0 { coarse.w0[ci] += w0; } else { d_contrib -= w0; }
                                }
                                let w1 = fine.w1[fi];
                                if w1 > 0.0 {
                                    if (fx & 1) == 1 { coarse.w1[ci] += w1; } else { d_contrib -= w1; }
                                }
                                let w2 = fine.w2[fi];
                                if w2 > 0.0 {
                                    if (fy & 1) == 0 { coarse.w2[ci] += w2; } else { d_contrib -= w2; }
                                }
                                let w3 = fine.w3[fi];
                                if w3 > 0.0 {
                                    if (fy & 1) == 1 { coarse.w3[ci] += w3; } else { d_contrib -= w3; }
                                }
                                let w4 = fine.w4[fi];
                                if w4 > 0.0 {
                                    if (fz & 1) == 0 { coarse.w4[ci] += w4; } else { d_contrib -= w4; }
                                }
                                let w5 = fine.w5[fi];
                                if w5 > 0.0 {
                                    if (fz & 1) == 1 { coarse.w5[ci] += w5; } else { d_contrib -= w5; }
                                }
                                d_sum += d_contrib;
                            }
                        }
                    }
                    coarse.diag[ci] = d_sum;
                    coarse.inv_diag[ci] = if d_sum > 0.0 { 1.0 / d_sum } else { 0.0 };
                }
            } else {
                for gz in 0..fine.lz {
                    let cz = gz >> 1;
                    for gy in 0..fine.ly {
                        let cy = gy >> 1;
                        for gx in 0..fine.lx {
                            let fi = fine.idx(gx, gy, gz);
                            let fdiag = fine.diag[fi];
                            if fdiag <= 0.0 {
                                continue;
                            }
                            let ci = coarse.idx(gx >> 1, cy, cz);
                            let mut d_contrib = fdiag;
                            let w0 = fine.w0[fi];
                            if w0 > 0.0 {
                                if (gx & 1) == 0 { coarse.w0[ci] += w0; } else { d_contrib -= w0; }
                            }
                            let w1 = fine.w1[fi];
                            if w1 > 0.0 {
                                if (gx & 1) == 1 { coarse.w1[ci] += w1; } else { d_contrib -= w1; }
                            }
                            let w2 = fine.w2[fi];
                            if w2 > 0.0 {
                                if (gy & 1) == 0 { coarse.w2[ci] += w2; } else { d_contrib -= w2; }
                            }
                            let w3 = fine.w3[fi];
                            if w3 > 0.0 {
                                if (gy & 1) == 1 { coarse.w3[ci] += w3; } else { d_contrib -= w3; }
                            }
                            let w4 = fine.w4[fi];
                            if w4 > 0.0 {
                                if (gz & 1) == 0 { coarse.w4[ci] += w4; } else { d_contrib -= w4; }
                            }
                            let w5 = fine.w5[fi];
                            if w5 > 0.0 {
                                if (gz & 1) == 1 { coarse.w5[ci] += w5; } else { d_contrib -= w5; }
                            }
                            coarse.diag[ci] += d_contrib;
                        }
                    }
                }
                for i in 0..coarse.diag.len() {
                    let d = coarse.diag[i];
                    coarse.inv_diag[i] = if d > 0.0 { 1.0 / d } else { 0.0 };
                }
            }
        }
    }

    fn mg_precondition_sparse(&mut self, k: f32) -> f64 {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let sy = nx;
        let sz = nx * ny;

        let use_par = self.cells_last_step >= PARALLEL_CELLS && crate::WORKERS.is_some();

        // Pre-smooth from zero initial guess: u1 = omega * D^-1 * r, and zero mg_levels[0].rhs on active bricks.
        if use_par {
            let cells = sz * nz;
            let cg_r = &self.cg_r;
            let cg_inv = &self.cg_inv;
            let z_ranges = &self.z_span_range;
            let spans = &self.active_spans;
            self.cg_z[..cells].par_chunks_mut(sz).enumerate().for_each(|(z, z_p)| {
                let (zs, ze) = z_ranges[z];
                if zs >= ze {
                    return;
                }
                let off = z * sz;
                for &span in &spans[zs..ze] {
                    let p_row = span.y * nx;
                    let row = off + p_row;
                    for x in span.x0..span.x1 {
                        let c = row + x;
                        z_p[p_row + x] = JACOBI_OMEGA * cg_r[c] * cg_inv[c];
                    }
                }
            });
        } else {
            for &span in &self.active_spans {
                let row = (span.z * ny + span.y) * nx;
                for x in span.x0..span.x1 {
                    let c = row + x;
                    self.cg_z[c] = JACOBI_OMEGA * self.cg_r[c] * self.cg_inv[c];
                }
            }
        }
        {
            let lvl0 = &mut self.mg_levels[0];
            for &span in &self.lvl0_spans {
                let row = ((span.z + 1) * lvl0.py + (span.y + 1)) * lvl0.px + 1;
                lvl0.rhs[row + span.x0..row + span.x1].fill(0.0);
            }
        }

        // Compute residual (r - A u1) and restrict into mg_levels[0].rhs over active_spans.
        {
            let lvl0 = &mut self.mg_levels[0];
            let plane0 = lvl0.px * lvl0.py;
            let cg_z = &self.cg_z;
            let cg_r = &self.cg_r;
            let cg_diag = &self.cg_diag;
            let cg_inv = &self.cg_inv;
            let cg_gas = &self.cg_gas;
            let z_ranges = &self.z_span_range;
            let spans = &self.active_spans;
            let lvl0_px = lvl0.px;
            let lvl0_lz = lvl0.lz;

            let restrict_cz = |cz: usize, rhs_plane: &mut [f32]| {
                let z_end = nz.min(cz * 2 + 2);
                for z in (cz * 2)..z_end {
                    let (zs, ze) = z_ranges[z];
                    if zs >= ze {
                        continue;
                    }
                    let z_edge = z == 0 || z == nz - 1;
                    for &span in &spans[zs..ze] {
                        let y = span.y;
                        let cy = y >> 1;
                        let row = (z * ny + y) * nx;
                        let base_ci = (cy + 1) * lvl0_px + 1;
                        if z_edge || y == 0 || y == ny - 1 {
                            for x in span.x0..span.x1 {
                                let c = row + x;
                                if cg_inv[c] == 0.0 { continue; }
                                let au = masked_at(cg_z, cg_diag, cg_gas, c, k, sy, sz);
                                rhs_plane[base_ci + (x >> 1)] += cg_r[c] - au;
                            }
                            continue;
                        }
                        let mut xa = span.x0;
                        let mut xb = span.x1;
                        if xa == 0 {
                            if cg_inv[row] > 0.0 {
                                let au = masked_at(cg_z, cg_diag, cg_gas, row, k, sy, sz);
                                rhs_plane[base_ci] += cg_r[row] - au;
                            }
                            xa = 1;
                        }
                        if xb == nx {
                            let c = row + nx - 1;
                            if cg_inv[c] > 0.0 {
                                let au = masked_at(cg_z, cg_diag, cg_gas, c, k, sy, sz);
                                rhs_plane[base_ci + ((nx - 1) >> 1)] += cg_r[c] - au;
                            }
                            xb = nx - 1;
                        }
                        for x in xa..xb {
                            let c = row + x;
                            if cg_inv[c] == 0.0 { continue; }
                            let au = unsafe {
                                *cg_diag.get_unchecked(c) * *cg_z.get_unchecked(c)
                                    - k * (*cg_z.get_unchecked(c - 1)
                                        + *cg_z.get_unchecked(c + 1)
                                        + *cg_z.get_unchecked(c - sy)
                                        + *cg_z.get_unchecked(c + sy)
                                        + *cg_z.get_unchecked(c - sz)
                                        + *cg_z.get_unchecked(c + sz))
                            };
                            rhs_plane[base_ci + (x >> 1)] += cg_r[c] - au;
                        }
                    }
                }
            };

            if use_par {
                lvl0.rhs[plane0..(lvl0_lz + 1) * plane0]
                    .par_chunks_mut(plane0)
                    .enumerate()
                    .for_each(|(cz, rhs_plane)| restrict_cz(cz, rhs_plane));
            } else {
                for cz in 0..lvl0_lz {
                    restrict_cz(cz, &mut lvl0.rhs[(cz + 1) * plane0..(cz + 2) * plane0]);
                }
            }
        }

        // Downward V-cycle
        let depth = self.mg_levels.len();
        // Level 0 -> Level 1 (sparse over lvl0_spans)
        {
            let (left, right) = self.mg_levels.split_at_mut(1);
            let lvl0 = &mut left[0];
            let lvl1 = &mut right[0];
            rbgs_lvl0_zero_start(lvl0, &self.lvl0_spans);
            rbgs_lvl0_pass(lvl0, 0, &self.lvl0_spans);
            rbgs_lvl0_pass(lvl0, 1, &self.lvl0_spans);
            lvl1.rhs.fill(0.0);
            let sy0 = lvl0.px;
            let sz0 = lvl0.px * lvl0.py;
            for &span in &self.lvl0_spans {
                let cz = span.z >> 1;
                let cy = span.y >> 1;
                let row = ((span.z + 1) * lvl0.py + (span.y + 1)) * lvl0.px + 1;
                let base_ci = ((cz + 1) * lvl1.py + (cy + 1)) * lvl1.px + 1;
                for fx in span.x0..span.x1 {
                    let i = row + fx;
                    if lvl0.diag[i] <= 0.0 {
                        continue;
                    }
                    let au = lvl0.diag[i] * lvl0.u[i]
                        - (lvl0.w0[i] * lvl0.u[i - 1]
                            + lvl0.w1[i] * lvl0.u[i + 1]
                            + lvl0.w2[i] * lvl0.u[i - sy0]
                            + lvl0.w3[i] * lvl0.u[i + sy0]
                            + lvl0.w4[i] * lvl0.u[i - sz0]
                            + lvl0.w5[i] * lvl0.u[i + sz0]);
                    lvl1.rhs[base_ci + (fx >> 1)] += lvl0.rhs[i] - au;
                }
            }
        }

        for l in 1..depth.saturating_sub(1) {
            {
                let lvl = &mut self.mg_levels[l];
                rbgs_coarse_zero_start(lvl);
                rbgs_coarse_pass(lvl, 0);
                rbgs_coarse_pass(lvl, 1);
                compute_coarse_res(lvl);
            }
            let (left, right) = self.mg_levels.split_at_mut(l + 1);
            let fine = &left[l];
            let coarse = &mut right[0];
            coarse.rhs.fill(0.0);
            for gz in 0..fine.lz {
                let cz = gz >> 1;
                for gy in 0..fine.ly {
                    let cy = gy >> 1;
                    for gx in 0..fine.lx {
                        let fi = fine.idx(gx, gy, gz);
                        if fine.diag[fi] <= 0.0 {
                            continue;
                        }
                        let ci = coarse.idx(gx >> 1, cy, cz);
                        coarse.rhs[ci] += fine.res[fi];
                    }
                }
            }
        }

        // Coarsest level solve
        {
            let last = &mut self.mg_levels[depth - 1];
            rbgs_coarse_zero_start(last);
            for _ in 0..8 {
                rbgs_coarse_pass(last, 0);
                rbgs_coarse_pass(last, 1);
            }
        }

        // Upward V-cycle (symmetric post-smoothing: Black then Red)
        for l in (1..depth.saturating_sub(1)).rev() {
            {
                let (left, right) = self.mg_levels.split_at_mut(l + 1);
                let fine = &mut left[l];
                let coarse = &right[0];
                for gz in 0..fine.lz {
                    let cz = gz >> 1;
                    for gy in 0..fine.ly {
                        let cy = gy >> 1;
                        for gx in 0..fine.lx {
                            let fi = fine.idx(gx, gy, gz);
                            if fine.diag[fi] > 0.0 {
                                fine.u[fi] += coarse.u[coarse.idx(gx >> 1, cy, cz)];
                            }
                        }
                    }
                }
            }
            let lvl = &mut self.mg_levels[l];
            rbgs_coarse_pass(lvl, 1);
            rbgs_coarse_pass(lvl, 0);
            rbgs_coarse_pass(lvl, 1);
            rbgs_coarse_pass(lvl, 0);
        }

        // Prolongate Level 1 -> Level 0 (sparse over lvl0_spans) + post-smooth Level 0
        {
            let (left, right) = self.mg_levels.split_at_mut(1);
            let lvl0 = &mut left[0];
            let lvl1 = &right[0];
            for &span in &self.lvl0_spans {
                let cz = span.z >> 1;
                let cy = span.y >> 1;
                let row = ((span.z + 1) * lvl0.py + (span.y + 1)) * lvl0.px + 1;
                let base_ci = ((cz + 1) * lvl1.py + (cy + 1)) * lvl1.px + 1;
                for fx in span.x0..span.x1 {
                    let i = row + fx;
                    if lvl0.diag[i] > 0.0 {
                        lvl0.u[i] += lvl1.u[base_ci + (fx >> 1)];
                    }
                }
            }
            rbgs_lvl0_pass(lvl0, 1, &self.lvl0_spans);
            rbgs_lvl0_pass(lvl0, 0, &self.lvl0_spans);
            rbgs_lvl0_pass(lvl0, 1, &self.lvl0_spans);
            rbgs_lvl0_pass(lvl0, 0, &self.lvl0_spans);
        }

        // Prolongate Level 0 -> fine grid (sparse over active_spans)
        if use_par {
            let lvl0 = &self.mg_levels[0];
            let cg_inv = &self.cg_inv;
            let z_ranges = &self.z_span_range;
            let spans = &self.active_spans;
            let cells = sz * nz;
            self.cg_z[..cells].par_chunks_mut(sz).enumerate().for_each(|(z, z_p)| {
                let (zs, ze) = z_ranges[z];
                if zs >= ze {
                    return;
                }
                let cz = z >> 1;
                let off = z * sz;
                for &span in &spans[zs..ze] {
                    let cy = span.y >> 1;
                    let base_ci = ((cz + 1) * lvl0.py + (cy + 1)) * lvl0.px + 1;
                    let p_row = span.y * nx;
                    let row = off + p_row;
                    for x in span.x0..span.x1 {
                        if cg_inv[row + x] > 0.0 {
                            z_p[p_row + x] += lvl0.u[base_ci + (x >> 1)];
                        }
                    }
                }
            });
        } else {
            let lvl0 = &self.mg_levels[0];
            for &span in &self.active_spans {
                let cz = span.z >> 1;
                let cy = span.y >> 1;
                let base_ci = ((cz + 1) * lvl0.py + (cy + 1)) * lvl0.px + 1;
                let row = (span.z * ny + span.y) * nx;
                for x in span.x0..span.x1 {
                    let c = row + x;
                    if self.cg_inv[c] > 0.0 {
                        self.cg_z[c] += lvl0.u[base_ci + (x >> 1)];
                    }
                }
            }
        }

        // Post-smooth fine grid over active_spans + accumulate r·z
        {
            let mut tmp_a = std::mem::take(&mut self.cg_a);
            self.apply_a_bricks(&self.cg_z, &mut tmp_a, k);
            self.cg_a = tmp_a;
        }
        if use_par {
            let cg_inv = &self.cg_inv;
            let cg_r = &self.cg_r;
            let cg_a = &self.cg_a;
            let z_ranges = &self.z_span_range;
            let spans = &self.active_spans;
            let cells = sz * nz;
            self.cg_z[..cells]
                .par_chunks_mut(sz)
                .enumerate()
                .map(|(z, z_p)| {
                    let (zs, ze) = z_ranges[z];
                    if zs >= ze {
                        return 0.0_f64;
                    }
                    let off = z * sz;
                    let mut sum = 0.0_f64;
                    for &span in &spans[zs..ze] {
                        let p_row = span.y * nx;
                        let row = off + p_row;
                        for x in span.x0..span.x1 {
                            let c = row + x;
                            let zn = z_p[p_row + x] + JACOBI_OMEGA * cg_inv[c] * (cg_r[c] - cg_a[c]);
                            z_p[p_row + x] = zn;
                            sum += cg_r[c] as f64 * zn as f64;
                        }
                    }
                    sum
                })
                .sum()
        } else {
            let mut rz = 0.0_f64;
            for &span in &self.active_spans {
                let row = (span.z * ny + span.y) * nx;
                for x in span.x0..span.x1 {
                    let c = row + x;
                    let zn = self.cg_z[c] + JACOBI_OMEGA * self.cg_inv[c] * (self.cg_r[c] - self.cg_a[c]);
                    self.cg_z[c] = zn;
                    rz += self.cg_r[c] as f64 * zn as f64;
                }
            }
            rz
        }
    }

    fn correct_fluxes_bricks(&mut self, dt: f32, p_ambient: f32) {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let bnx = self.bnx;
        let bny = self.bny;
        let bnz = self.bnz;
        let sy = nx;
        let sz = nx * ny;
        let half = 0.5 * self.h;
        let inv = dt / self.h;
        let inv_half = dt / half;
        let inv_open = OPEN_BOUNDARY_K * inv;
        let c2 = self.sound_speed * self.sound_speed;

        for &span in &self.active_spans {
            let z = span.z;
            let y = span.y;
            let x0 = span.x0;
            let x1 = span.x1;
            let row = (z * ny + y) * nx;
            let frow = (z * ny + y) * (nx + 1);
            let bx_start = x0 >> 2;
            let bx_end = (x1 + BRICK - 1) >> 2;
            let by = y >> 2;
            let bz = z >> 2;

            // X faces: x0 and x1 are inactive/domain boundary faces; x0+1..x1 are inside active spans.
            {
                let bl = row + x0;
                if self.solid[bl] == 0 && self.region[bl] != 0 && (x0 == 0 || self.solid[bl - 1] == 0) {
                    if x0 == 0 || self.region[bl - 1] == 0 {
                        self.fx[frow + x0] -= inv_open * (self.p[bl] - p_ambient);
                    } else {
                        let p_out = c2 * self.rho[bl - 1];
                        self.fx[frow + x0] -= inv_half * (self.p[bl] - p_out);
                    }
                }
            }
            for x in (x0 + 1)..x1 {
                let a = row + x - 1;
                let right = row + x;
                if self.solid[a] == 0 && self.solid[right] == 0 {
                    let ra = self.region[a];
                    let rb = self.region[right];
                    if ra != 0 && rb != 0 {
                        self.fx[frow + x] -= inv * (self.p[right] - self.p[a]);
                    } else if ra != 0 {
                        self.fx[frow + x] -= inv_open * (p_ambient - self.p[a]);
                    } else if rb != 0 {
                        self.fx[frow + x] -= inv_open * (self.p[right] - p_ambient);
                    }
                }
            }
            {
                let ar = row + x1 - 1;
                if self.solid[ar] == 0 && self.region[ar] != 0 && (x1 == nx || self.solid[ar + 1] == 0) {
                    if x1 == nx || self.region[ar + 1] == 0 {
                        self.fx[frow + x1] -= inv_open * (p_ambient - self.p[ar]);
                    } else {
                        let p_out = c2 * self.rho[ar + 1];
                        self.fx[frow + x1] -= inv_half * (p_out - self.p[ar]);
                    }
                }
            }

            // Y faces: row y
            let yrow = (z * (ny + 1) + y) * nx;
            if y == 0 {
                for x in x0..x1 {
                    let bl = row + x;
                    if self.solid[bl] == 0 && self.region[bl] != 0 {
                        self.fy[yrow + x] -= inv_open * (self.p[bl] - p_ambient);
                    }
                }
            } else if (y & 3) != 0 {
                for x in x0..x1 {
                    let a = row + x - sy;
                    let above = row + x;
                    if self.solid[a] == 0 && self.solid[above] == 0 {
                        let ra = self.region[a];
                        let rb = self.region[above];
                        if ra != 0 && rb != 0 {
                            self.fy[yrow + x] -= inv * (self.p[above] - self.p[a]);
                        } else if ra != 0 {
                            self.fy[yrow + x] -= inv_open * (p_ambient - self.p[a]);
                        } else if rb != 0 {
                            self.fy[yrow + x] -= inv_open * (self.p[above] - p_ambient);
                        }
                    }
                }
            } else {
                let below_brow = (bz * bny + (by - 1)) * bnx;
                for bx in bx_start..bx_end {
                    let fx0 = bx * BRICK;
                    let fx1 = nx.min(fx0 + BRICK);
                    if self.brick_active[below_brow + bx] != 0 {
                        for x in fx0..fx1 {
                            let a = row + x - sy;
                            let above = row + x;
                            if self.solid[a] == 0 && self.solid[above] == 0 {
                                let ra = self.region[a];
                                let rb = self.region[above];
                                if ra != 0 && rb != 0 {
                                    self.fy[yrow + x] -= inv * (self.p[above] - self.p[a]);
                                } else if ra != 0 {
                                    self.fy[yrow + x] -= inv_open * (p_ambient - self.p[a]);
                                } else if rb != 0 {
                                    self.fy[yrow + x] -= inv_open * (self.p[above] - p_ambient);
                                }
                            }
                        }
                    } else {
                        for x in fx0..fx1 {
                            let bl = row + x;
                            if self.solid[bl] == 0 && self.region[bl] != 0 && self.solid[bl - sy] == 0 {
                                if self.region[bl - sy] == 0 {
                                    self.fy[yrow + x] -= inv_open * (self.p[bl] - p_ambient);
                                } else {
                                    let p_out = c2 * self.rho[bl - sy];
                                    self.fy[yrow + x] -= inv_half * (self.p[bl] - p_out);
                                }
                            }
                        }
                    }
                }
            }
            if y + 1 == ny {
                let top_yrow = (z * (ny + 1) + ny) * nx;
                for x in x0..x1 {
                    let ar = row + x;
                    if self.solid[ar] == 0 && self.region[ar] != 0 {
                        self.fy[top_yrow + x] -= inv_open * (p_ambient - self.p[ar]);
                    }
                }
            } else if (y & 3) == 3 {
                let top_yrow = (z * (ny + 1) + y + 1) * nx;
                let above_brow = (bz * bny + (by + 1)) * bnx;
                for bx in bx_start..bx_end {
                    if by + 1 >= bny || self.brick_active[above_brow + bx] == 0 {
                        let fx0 = bx * BRICK;
                        let fx1 = nx.min(fx0 + BRICK);
                        for x in fx0..fx1 {
                            let ar = row + x;
                            if self.solid[ar] == 0 && self.region[ar] != 0 && self.solid[ar + sy] == 0 {
                                if self.region[ar + sy] == 0 {
                                    self.fy[top_yrow + x] -= inv_open * (p_ambient - self.p[ar]);
                                } else {
                                    let p_out = c2 * self.rho[ar + sy];
                                    self.fy[top_yrow + x] -= inv_half * (p_out - self.p[ar]);
                                }
                            }
                        }
                    }
                }
            }

            // Z faces: plane z
            if z == 0 {
                for x in x0..x1 {
                    let bl = row + x;
                    if self.solid[bl] == 0 && self.region[bl] != 0 {
                        self.fz[bl] -= inv_open * (self.p[bl] - p_ambient);
                    }
                }
            } else if (z & 3) != 0 {
                for x in x0..x1 {
                    let a = row + x - sz;
                    let front = row + x;
                    if self.solid[a] == 0 && self.solid[front] == 0 {
                        let ra = self.region[a];
                        let rb = self.region[front];
                        if ra != 0 && rb != 0 {
                            self.fz[front] -= inv * (self.p[front] - self.p[a]);
                        } else if ra != 0 {
                            self.fz[front] -= inv_open * (p_ambient - self.p[a]);
                        } else if rb != 0 {
                            self.fz[front] -= inv_open * (self.p[front] - p_ambient);
                        }
                    }
                }
            } else {
                let back_brow = ((bz - 1) * bny + by) * bnx;
                for bx in bx_start..bx_end {
                    let fx0 = bx * BRICK;
                    let fx1 = nx.min(fx0 + BRICK);
                    if self.brick_active[back_brow + bx] != 0 {
                        for x in fx0..fx1 {
                            let a = row + x - sz;
                            let front = row + x;
                            if self.solid[a] == 0 && self.solid[front] == 0 {
                                let ra = self.region[a];
                                let rb = self.region[front];
                                if ra != 0 && rb != 0 {
                                    self.fz[front] -= inv * (self.p[front] - self.p[a]);
                                } else if ra != 0 {
                                    self.fz[front] -= inv_open * (p_ambient - self.p[a]);
                                } else if rb != 0 {
                                    self.fz[front] -= inv_open * (self.p[front] - p_ambient);
                                }
                            }
                        }
                    } else {
                        for x in fx0..fx1 {
                            let bl = row + x;
                            if self.solid[bl] == 0 && self.region[bl] != 0 && self.solid[bl - sz] == 0 {
                                if self.region[bl - sz] == 0 {
                                    self.fz[bl] -= inv_open * (self.p[bl] - p_ambient);
                                } else {
                                    let p_out = c2 * self.rho[bl - sz];
                                    self.fz[bl] -= inv_half * (self.p[bl] - p_out);
                                }
                            }
                        }
                    }
                }
            }
            if z + 1 == nz {
                let frow_z = (nz * ny + y) * nx;
                for x in x0..x1 {
                    let ar = row + x;
                    if self.solid[ar] == 0 && self.region[ar] != 0 {
                        self.fz[frow_z + x] -= inv_open * (p_ambient - self.p[ar]);
                    }
                }
            } else if (z & 3) == 3 {
                let frow_z = row + sz;
                let front_brow = ((bz + 1) * bny + by) * bnx;
                for bx in bx_start..bx_end {
                    if bz + 1 >= bnz || self.brick_active[front_brow + bx] == 0 {
                        let fx0 = bx * BRICK;
                        let fx1 = nx.min(fx0 + BRICK);
                        for x in fx0..fx1 {
                            let ar = row + x;
                            if self.solid[ar] == 0 && self.region[ar] != 0 && self.solid[ar + sz] == 0 {
                                if self.region[ar + sz] == 0 {
                                    self.fz[frow_z + x] -= inv_open * (p_ambient - self.p[ar]);
                                } else {
                                    let p_out = c2 * self.rho[ar + sz];
                                    self.fz[frow_z + x] -= inv_half * (p_out - self.p[ar]);
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fn apply_open_sponge(&mut self, dt: f32, c2: f32) {
        if self.open_sponge_cells.is_empty() {
            return;
        }
        let base = self.density_floor.max(self.ambient_density);
        let sigma_outer = 1.0 - (-dt / SPONGE_TAU).exp();
        let sigma_inner = 0.45 * sigma_outer;
        let nx = self.nx;
        let ny = self.ny;
        for &c in &self.open_sponge_cells {
            let layer = self.open_sponge[c];
            if layer == 0 || self.solid[c] != 0 || self.region[c] == 0 {
                continue;
            }
            let x = c % nx;
            let y = (c / nx) % ny;
            let z = c / (nx * ny);
            let b = self.brick_of(x, y, z);
            if self.brick_active[b] == 0 {
                continue;
            }
            let sigma = if layer >= 2 { sigma_outer } else { sigma_inner };
            let r = self.density_floor.max(base + (self.rho[c] - base) * (1.0 - sigma));
            self.rho[c] = r;
            self.p[c] = c2 * r;
        }
    }

    fn exchange_with_shell_bricks(&mut self, dt: f32, c2: f32) {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        let inv = dt / self.h;
        let sy = nx;
        let sz = nx * ny;

        for idx in 0..self.active_bricks.len() {
            let b = self.active_bricks[idx];
            let (bx, by, bz) = self.brick_coords(b);
            let x0 = bx * BRICK;
            let x1 = nx.min(x0 + BRICK);
            let y0 = by * BRICK;
            let y1 = ny.min(y0 + BRICK);
            let z0 = bz * BRICK;
            let z1 = nz.min(z0 + BRICK);

            let neg_x_inactive = bx > 0 && self.brick_active[b - 1] == 0;
            let pos_x_inactive = bx + 1 < self.bnx && self.brick_active[b + 1] == 0;
            let neg_y_inactive = by > 0 && self.brick_active[b - self.bnx] == 0;
            let pos_y_inactive = by + 1 < self.bny && self.brick_active[b + self.bnx] == 0;
            let neg_z_inactive = bz > 0 && self.brick_active[b - self.bnx * self.bny] == 0;
            let pos_z_inactive = bz + 1 < self.bnz && self.brick_active[b + self.bnx * self.bny] == 0;

            if neg_x_inactive || pos_x_inactive {
                for z in z0..z1 {
                    for y in y0..y1 {
                        let row = (z * ny + y) * nx;
                        let frow = (z * ny + y) * (nx + 1);
                        if neg_x_inactive && self.solid[row + x0 - 1] == 0 && self.solid[row + x0] == 0 {
                            self.shell_mass(row + x0 - 1, -inv * self.fx[frow + x0], c2, b - 1);
                        }
                        if pos_x_inactive && self.solid[row + x1] == 0 && self.solid[row + x1 - 1] == 0 {
                            self.shell_mass(row + x1, inv * self.fx[frow + x1], c2, b + 1);
                        }
                    }
                }
            }
            if neg_y_inactive || pos_y_inactive {
                for z in z0..z1 {
                    for x in x0..x1 {
                        let lo = (z * ny + y0) * nx + x;
                        let hi = (z * ny + y1 - 1) * nx + x;
                        if neg_y_inactive && self.solid[lo - sy] == 0 && self.solid[lo] == 0 {
                            self.shell_mass(lo - sy, -inv * self.fy[(z * (ny + 1) + y0) * nx + x], c2, b - self.bnx);
                        }
                        if pos_y_inactive && self.solid[hi + sy] == 0 && self.solid[hi] == 0 {
                            self.shell_mass(hi + sy, inv * self.fy[(z * (ny + 1) + y1) * nx + x], c2, b + self.bnx);
                        }
                    }
                }
            }
            if neg_z_inactive || pos_z_inactive {
                let b_sz = self.bnx * self.bny;
                for y in y0..y1 {
                    for x in x0..x1 {
                        let lo = (z0 * ny + y) * nx + x;
                        let hi = ((z1 - 1) * ny + y) * nx + x;
                        if neg_z_inactive && self.solid[lo - sz] == 0 && self.solid[lo] == 0 {
                            self.shell_mass(lo - sz, -inv * self.fz[lo], c2, b - b_sz);
                        }
                        if pos_z_inactive && self.solid[hi + sz] == 0 && self.solid[hi] == 0 {
                            self.shell_mass(hi + sz, inv * self.fz[z1 * sz + y * nx + x], c2, b + b_sz);
                        }
                    }
                }
            }
        }
    }

    #[inline(always)]
    fn shell_mass(&mut self, cell: usize, delta_density: f32, c2: f32, brick: usize) {
        if self.open_air[cell] != 0 || self.region[cell] == 0 {
            return;
        }
        let r = self.density_floor.max(self.rho[cell] + delta_density);
        self.rho[cell] = r;
        self.p[cell] = c2 * r;
        self.brick_warm[brick] = 1;
    }

    // ---- Tracers -------------------------------------------------------------------------------------------------

    fn advect_tracers(&mut self, dt: f32) {
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;
        if self.tracer_x0 >= self.tracer_x1 {
            return;
        }
        let pad = MAX_TRACE as usize + 1;
        let sx0 = self.tracer_x0.saturating_sub(pad);
        let sx1 = nx.min(self.tracer_x1 + pad);
        let sy0 = self.tracer_y0.saturating_sub(pad);
        let sy1 = ny.min(self.tracer_y1 + pad);
        let sz0 = self.tracer_z0.saturating_sub(pad);
        let sz1 = nz.min(self.tracer_z1 + pad);

        let sy = nx;
        let sz = nx * ny;
        let s = dt / self.h;
        let trace_cap = (self.max_speed * s).min(MAX_TRACE);
        let max_x = nx as f32 - 1.001;
        let max_y = ny as f32 - 1.001;
        let max_z = nz as f32 - 1.001;

        assert!(self.heat.len() >= sz * nz && self.fume.len() >= sz * nz);

        let advect_plane = |z: usize, hn_p: &mut [f32], fn_p: &mut [f32]| {
            let (zs, ze) = self.z_span_range[z];
            if zs >= ze {
                return;
            }
            let zf = z as f32;
            for &span in &self.active_spans[zs..ze] {
                let y = span.y;
                if y < sy0 || y >= sy1 {
                    continue;
                }
                let x0 = span.x0.max(sx0);
                let x1 = span.x1.min(sx1);
                if x0 >= x1 {
                    continue;
                }
                let yf = y as f32;
                let p_row = y * nx;
                let row = z * sz + p_row;
                for x in x0..x1 {
                    let c = row + x;
                    if self.solid[c] != 0 || self.region[c] == 0 {
                        hn_p[p_row + x] = 0.0;
                        fn_p[p_row + x] = 0.0;
                        continue;
                    }
                    let bx_pos = clamp_f32(x as f32 - clamp_f32(self.cu[c] * s, -trace_cap, trace_cap), 0.0, max_x);
                    let by_pos = clamp_f32(yf - clamp_f32(self.cv[c] * s, -trace_cap, trace_cap), 0.0, max_y);
                    let bz_pos = clamp_f32(zf - clamp_f32(self.cw[c] * s, -trace_cap, trace_cap), 0.0, max_z);
                    let i = bx_pos as usize;
                    let j = by_pos as usize;
                    let k = bz_pos as usize;
                    let tx = bx_pos - i as f32;
                    let ty = by_pos - j as f32;
                    let tz = bz_pos - k as f32;
                    let otx = 1.0 - tx;
                    let oty = 1.0 - ty;
                    let otz = 1.0 - tz;
                    let base = (k * ny + j) * nx + i;
                    let w000 = otx * oty * otz;
                    let w100 = tx * oty * otz;
                    let w010 = otx * ty * otz;
                    let w110 = tx * ty * otz;
                    let w001 = otx * oty * tz;
                    let w101 = tx * oty * tz;
                    let w011 = otx * ty * tz;
                    let w111 = tx * ty * tz;
                    unsafe {
                        let hp = self.heat.as_ptr().add(base);
                        let fp = self.fume.as_ptr().add(base);
                        hn_p[p_row + x] = w000 * *hp
                            + w100 * *hp.add(1)
                            + w010 * *hp.add(sy)
                            + w110 * *hp.add(sy + 1)
                            + w001 * *hp.add(sz)
                            + w101 * *hp.add(sz + 1)
                            + w011 * *hp.add(sz + sy)
                            + w111 * *hp.add(sz + sy + 1);
                        fn_p[p_row + x] = w000 * *fp
                            + w100 * *fp.add(1)
                            + w010 * *fp.add(sy)
                            + w110 * *fp.add(sy + 1)
                            + w001 * *fp.add(sz)
                            + w101 * *fp.add(sz + 1)
                            + w011 * *fp.add(sz + sy)
                            + w111 * *fp.add(sz + sy + 1);
                    }
                }
            }
        };

        let use_par = self.cells_last_step >= PARALLEL_CELLS && crate::WORKERS.is_some();
        if use_par {
            self.heat_next[sz0 * sz..sz1 * sz]
                .par_chunks_mut(sz)
                .zip(self.fume_next[sz0 * sz..sz1 * sz].par_chunks_mut(sz))
                .enumerate()
                .for_each(|(dz, (hn_p, fn_p))| advect_plane(sz0 + dz, hn_p, fn_p));
        } else {
            for z in sz0..sz1 {
                advect_plane(
                    z,
                    &mut self.heat_next[z * sz..(z + 1) * sz],
                    &mut self.fume_next[z * sz..(z + 1) * sz],
                );
            }
        }

        let copy_plane = |z: usize, h_p: &mut [f32], f_p: &mut [f32]| -> [usize; 6] {
            let mut b = [nx, 0, ny, 0, nz, 0];
            let (zs, ze) = self.z_span_range[z];
            if zs >= ze {
                return b;
            }
            let hn_p = &self.heat_next[z * sz..(z + 1) * sz];
            let fn_p = &self.fume_next[z * sz..(z + 1) * sz];
            let mut plane_has = false;
            for &span in &self.active_spans[zs..ze] {
                let y = span.y;
                if y < sy0 || y >= sy1 {
                    continue;
                }
                let x0 = span.x0.max(sx0);
                let x1 = span.x1.min(sx1);
                if x0 >= x1 {
                    continue;
                }
                let p_row = y * nx;
                let mut row_has = false;
                for x in x0..x1 {
                    let hn = hn_p[p_row + x];
                    let fn_ = fn_p[p_row + x];
                    h_p[p_row + x] = hn;
                    f_p[p_row + x] = fn_;
                    if hn != 0.0 || fn_ != 0.0 {
                        b[0] = b[0].min(x);
                        b[1] = b[1].max(x + 1);
                        row_has = true;
                    }
                }
                if row_has {
                    b[2] = b[2].min(y);
                    b[3] = b[3].max(y + 1);
                    plane_has = true;
                }
            }
            if plane_has {
                b[4] = z;
                b[5] = z + 1;
            }
            b
        };

        let bounds = if use_par {
            self.heat[sz0 * sz..sz1 * sz]
                .par_chunks_mut(sz)
                .zip(self.fume[sz0 * sz..sz1 * sz].par_chunks_mut(sz))
                .enumerate()
                .map(|(dz, (h_p, f_p))| copy_plane(sz0 + dz, h_p, f_p))
                .reduce(
                    || [nx, 0, ny, 0, nz, 0],
                    |a, b| [
                        a[0].min(b[0]),
                        a[1].max(b[1]),
                        a[2].min(b[2]),
                        a[3].max(b[3]),
                        a[4].min(b[4]),
                        a[5].max(b[5]),
                    ],
                )
        } else {
            let mut a = [nx, 0, ny, 0, nz, 0];
            for z in sz0..sz1 {
                let b = copy_plane(z, &mut self.heat[z * sz..(z + 1) * sz], &mut self.fume[z * sz..(z + 1) * sz]);
                a = [
                    a[0].min(b[0]),
                    a[1].max(b[1]),
                    a[2].min(b[2]),
                    a[3].max(b[3]),
                    a[4].min(b[4]),
                    a[5].max(b[5]),
                ];
            }
            a
        };

        self.tracer_x0 = self.tracer_x0.min(bounds[0]);
        self.tracer_x1 = self.tracer_x1.max(bounds[1]);
        self.tracer_y0 = self.tracer_y0.min(bounds[2]);
        self.tracer_y1 = self.tracer_y1.max(bounds[3]);
        self.tracer_z0 = self.tracer_z0.min(bounds[4]);
        self.tracer_z1 = self.tracer_z1.max(bounds[5]);
    }

    fn decay_tracers(&mut self, dt: f32) {
        if self.heat_decay_seconds <= 0.0 {
            return;
        }
        self.step_counter += 1;
        if (self.step_counter & 7) != 0 {
            return;
        }
        let keep_heat = (-8.0 * dt / self.heat_decay_seconds).exp();
        let keep_fume = (-8.0 * dt / (self.heat_decay_seconds * 2.0)).exp();
        let relax_far = self.far_field_seconds > 0.0;
        let keep_rho = if relax_far {
            (-8.0 * dt / self.far_field_seconds).exp()
        } else {
            1.0
        };
        let base = self.density_floor.max(self.ambient_density);
        let c2 = self.sound_speed * self.sound_speed;
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;

        for bz in 0..self.bnz {
            let z0 = bz * BRICK;
            let z1 = nz.min(z0 + BRICK);
            for by in 0..self.bny {
                let y0 = by * BRICK;
                let y1 = ny.min(y0 + BRICK);
                for bx in 0..self.bnx {
                    let b = self.brick_idx(bx, by, bz);
                    if self.brick_warm[b] == 0 {
                        continue;
                    }
                    let active = self.brick_active[b] != 0;
                    let x0 = bx * BRICK;
                    let x1 = nx.min(x0 + BRICK);
                    let mut still_warm = active;
                    for z in z0..z1 {
                        for y in y0..y1 {
                            let row = (z * ny + y) * nx;
                            for x in x0..x1 {
                                let c = row + x;
                                let h = self.heat[c] * keep_heat;
                                let f = self.fume[c] * keep_fume;
                                self.heat[c] = h;
                                self.fume[c] = f;
                                if !active {
                                    if relax_far && self.open_air[c] != 0 {
                                        let d = self.rho[c] - base;
                                        if d != 0.0 {
                                            let next = base + d * keep_rho;
                                            self.rho[c] = next;
                                            self.p[c] = c2 * next;
                                        }
                                    }
                                    if !still_warm && (h > 1e-3 || f > 1e-4 || (self.rho[c] - base).abs() > 1e-4) {
                                        still_warm = true;
                                    }
                                }
                            }
                        }
                    }
                    if !still_warm {
                        self.brick_warm[b] = 0;
                    }
                }
            }
        }
    }

    // ---- Wall faces & Telemetry bulk extraction ------------------------------------------------------------------

    pub fn collect_wall_faces(&self, min_gauge: f32, min_watts: f32) -> Vec<WallFace> {
        let mut out = Vec::new();
        let area = self.h * self.h;
        let pa = self.ambient_pressure();
        let c2 = self.sound_speed * self.sound_speed;
        let nx = self.nx;
        let ny = self.ny;
        let nz = self.nz;

        // Visit solid cells touching any active brick (including solid cells inside active bricks
        // and the 1-cell border of neighboring bricks).
        for &b in &self.active_bricks {
            let (bx, by, bz) = self.brick_coords(b);
            let gx0 = bx * BRICK;
            let gx1 = nx.min(gx0 + BRICK);
            let gy0 = by * BRICK;
            let gy1 = ny.min(gy0 + BRICK);
            let gz0 = bz * BRICK;
            let gz1 = nz.min(gz0 + BRICK);

            for gz in gz0..gz1 {
                for gy in gy0..gy1 {
                    let grow = (gz * ny + gy) * nx;
                    for gx in gx0..gx1 {
                        let gcell = grow + gx;
                        if self.solid[gcell] != 0 || self.region[gcell] == 0 {
                            continue;
                        }
                        let v = self.velocity(gx, gy, gz);
                        let v2 = v[0] * v[0] + v[1] * v[1] + v[2] * v[2];
                        let r = self.rho[gcell];
                        let excess = self.heat[gcell];
                        let gauge = c2 * r - pa;

                        for d in 0..6usize {
                            let axis = d >> 1;
                            // Direction from solid into gas is `sign`, so solid sits at `gas - sign`.
                            let sign: isize = if (d & 1) == 0 { -1 } else { 1 };
                            let sx_i = gx as isize - if axis == 0 { sign } else { 0 };
                            let sy_i = gy as isize - if axis == 1 { sign } else { 0 };
                            let sz_i = gz as isize - if axis == 2 { sign } else { 0 };
                            if !self.inside(sx_i, sy_i, sz_i) {
                                continue;
                            }
                            let solid_cell = self.index(sx_i as usize, sy_i as usize, sz_i as usize);
                            if self.solid[solid_cell] == 0 {
                                continue;
                            }
                            let normal_speed = v[axis];
                            let along = (v2 - normal_speed * normal_speed).max(0.0).sqrt();
                            let coeff = NATURAL_CONVECTION.max(r * along * SPECIFIC_HEAT * STANTON);
                            let watts = coeff * excess * area;
                            let shear = 0.5 * r * SKIN_FRICTION * along * along;
                            if gauge.abs() < min_gauge && watts < min_watts && shear < MIN_SHEAR {
                                continue;
                            }
                            out.push(WallFace {
                                cell: solid_cell as i32,
                                nx: if axis == 0 { sign as i8 } else { 0 },
                                ny: if axis == 1 { sign as i8 } else { 0 },
                                nz: if axis == 2 { sign as i8 } else { 0 },
                                gauge,
                                watts,
                                shear,
                            });
                        }
                    }
                }
            }
        }
        out
    }

    pub fn collect_telemetry(&self, max_cells: usize, min_gauge: f32, min_heat: f32) -> Vec<(i32, f32, f32)> {
        let pa = self.ambient_pressure();
        let c2 = self.sound_speed * self.sound_speed;
        let mut entries: Vec<(f32, i32, f32, f32)> = Vec::new();
        for bz in 0..self.bnz {
            let z0 = bz * BRICK;
            let z1 = self.nz.min(z0 + BRICK);
            for by in 0..self.bny {
                let y0 = by * BRICK;
                let y1 = self.ny.min(y0 + BRICK);
                for bx in 0..self.bnx {
                    let b = self.brick_idx(bx, by, bz);
                    if self.brick_has_fluid[b] == 0 || self.brick_warm[b] == 0 {
                        continue;
                    }
                    let x0 = bx * BRICK;
                    let x1 = self.nx.min(x0 + BRICK);
                    for z in z0..z1 {
                        for y in y0..y1 {
                            let row = (z * self.ny + y) * self.nx;
                            for x in x0..x1 {
                                let idx = row + x;
                                if self.solid[idx] != 0 || self.region[idx] == 0 {
                                    continue;
                                }
                                let g = c2 * self.rho[idx] - pa;
                                let h = self.heat[idx];
                                if g.abs() < min_gauge && h < min_heat {
                                    continue;
                                }
                                let score = g.abs() / 2000.0 + h / 500.0;
                                let packed = (x as i32) | ((y as i32) << 8) | ((z as i32) << 16);
                                entries.push((score, packed, g, h));
                            }
                        }
                    }
                }
            }
        }
        if entries.len() > max_cells {
            entries.select_nth_unstable_by(max_cells, |a, b| b.0.total_cmp(&a.0));
            entries.truncate(max_cells);
        }
        entries.sort_unstable_by(|a, b| b.0.total_cmp(&a.0));
        entries.into_iter().map(|(_, p, g, h)| (p, g, h)).collect()
    }
}

// ---- Standalone hot kernels ----------------------------------------------------------------------------------

#[inline(always)]
fn brick_coords(b: usize, bnx: usize, bny: usize) -> (usize, usize, usize) {
    let bx = b % bnx;
    let by = (b / bnx) % bny;
    let bz = b / (bnx * bny);
    (bx, by, bz)
}

#[inline(always)]
fn clamp_f32(v: f32, lo: f32, hi: f32) -> f32 {
    v.max(lo).min(hi)
}

#[inline(always)]
fn sample_slice(
    field: &[f32],
    ex: usize,
    ey: usize,
    max_x: f32,
    max_y: f32,
    max_z: f32,
    x: f32,
    y: f32,
    z: f32,
) -> f32 {
    let x = clamp_f32(x, 0.0, max_x);
    let y = clamp_f32(y, 0.0, max_y);
    let z = clamp_f32(z, 0.0, max_z);
    let i = x as usize;
    let j = y as usize;
    let k = z as usize;
    let fx0 = x - i as f32;
    let fy0 = y - j as f32;
    let fz0 = z - k as f32;
    let base = (k * ey + j) * ex + i;
    let dy = ex;
    let dz = ey * ex;
    unsafe {
        let ptr = field.as_ptr();
        let a000 = *ptr.add(base);
        let a100 = *ptr.add(base + 1);
        let a010 = *ptr.add(base + dy);
        let a110 = *ptr.add(base + dy + 1);
        let a001 = *ptr.add(base + dz);
        let a101 = *ptr.add(base + dz + 1);
        let a011 = *ptr.add(base + dz + dy);
        let a111 = *ptr.add(base + dz + dy + 1);
        let c00 = a000 + (a100 - a000) * fx0;
        let c10 = a010 + (a110 - a010) * fx0;
        let c01 = a001 + (a101 - a001) * fx0;
        let c11 = a011 + (a111 - a011) * fx0;
        let c0 = c00 + (c10 - c00) * fy0;
        let c1 = c01 + (c11 - c01) * fy0;
        c0 + (c1 - c0) * fz0
    }
}

#[inline(always)]
fn apply_a_plane(
    src: &[f32],
    dst_plane: &mut [f32],
    diag: &[f32],
    gas_mask: &[u8],
    spans: &[RowSpan],
    nx: usize,
    ny: usize,
    nz: usize,
    z: usize,
    k: f32,
) {
    let sy = nx;
    let sz = nx * ny;
    let plane_off = z * sz;
    let z_edge = z == 0 || z == nz - 1;
    for &span in spans {
        let y = span.y;
        let row = plane_off + y * nx;
        let p_row = y * nx;
        if z_edge || y == 0 || y == ny - 1 {
            for x in span.x0..span.x1 {
                dst_plane[p_row + x] = masked_at(src, diag, gas_mask, row + x, k, sy, sz);
            }
            continue;
        }
        let mut xa = span.x0;
        let mut xb = span.x1;
        if xa == 0 {
            dst_plane[p_row] = masked_at(src, diag, gas_mask, row, k, sy, sz);
            xa = 1;
        }
        if xb == nx {
            dst_plane[p_row + nx - 1] = masked_at(src, diag, gas_mask, row + nx - 1, k, sy, sz);
            xb = nx - 1;
        }
        for x in xa..xb {
            let c = row + x;
            dst_plane[p_row + x] = unsafe {
                *diag.get_unchecked(c) * *src.get_unchecked(c)
                    - k * (*src.get_unchecked(c - 1)
                        + *src.get_unchecked(c + 1)
                        + *src.get_unchecked(c - sy)
                        + *src.get_unchecked(c + sy)
                        + *src.get_unchecked(c - sz)
                        + *src.get_unchecked(c + sz))
            };
        }
    }
}

#[inline(always)]
fn masked_at(src: &[f32], diag: &[f32], gas_mask: &[u8], c: usize, k: f32, sy: usize, sz: usize) -> f32 {
    let m = gas_mask[c];
    let mut sum = 0.0_f32;
    if (m & 1) != 0 {
        sum += src[c - 1];
    }
    if (m & 2) != 0 {
        sum += src[c + 1];
    }
    if (m & 4) != 0 {
        sum += src[c - sy];
    }
    if (m & 8) != 0 {
        sum += src[c + sy];
    }
    if (m & 16) != 0 {
        sum += src[c - sz];
    }
    if (m & 32) != 0 {
        sum += src[c + sz];
    }
    diag[c] * src[c] - k * sum
}

fn rbgs_lvl0_zero_start(lvl: &mut MgLevel, spans: &[RowSpan]) {
    for &span in spans {
        let row = ((span.z + 1) * lvl.py + (span.y + 1)) * lvl.px + 1;
        let mut parity = (span.x0 ^ span.y ^ span.z) & 1;
        for fx in span.x0..span.x1 {
            let i = row + fx;
            lvl.u[i] = if parity == 0 {
                lvl.rhs[i] * lvl.inv_diag[i]
            } else {
                0.0
            };
            parity ^= 1;
        }
    }
    rbgs_lvl0_pass(lvl, 1, spans);
}

fn rbgs_lvl0_pass(lvl: &mut MgLevel, color: usize, spans: &[RowSpan]) {
    let sy = lvl.px;
    let sz = lvl.px * lvl.py;
    for &span in spans {
        let row = ((span.z + 1) * lvl.py + (span.y + 1)) * lvl.px + 1;
        let mut fx = span.x0 + ((span.x0 ^ span.y ^ span.z ^ color) & 1);
        while fx < span.x1 {
            let i = row + fx;
            let inv = lvl.inv_diag[i];
            if inv > 0.0 {
                let sum = lvl.w0[i] * lvl.u[i - 1]
                    + lvl.w1[i] * lvl.u[i + 1]
                    + lvl.w2[i] * lvl.u[i - sy]
                    + lvl.w3[i] * lvl.u[i + sy]
                    + lvl.w4[i] * lvl.u[i - sz]
                    + lvl.w5[i] * lvl.u[i + sz];
                lvl.u[i] = (lvl.rhs[i] + sum) * inv;
            }
            fx += 2;
        }
    }
}

fn rbgs_coarse_zero_start(lvl: &mut MgLevel) {
    lvl.u.fill(0.0);
    for gz in 0..lvl.lz {
        for gy in 0..lvl.ly {
            let base = ((gz + 1) * lvl.py + (gy + 1)) * lvl.px + 1;
            let mut gx = (gy ^ gz) & 1;
            while gx < lvl.lx {
                let i = base + gx;
                lvl.u[i] = lvl.rhs[i] * lvl.inv_diag[i];
                gx += 2;
            }
        }
    }
    rbgs_coarse_pass(lvl, 1);
}

fn rbgs_coarse_pass(lvl: &mut MgLevel, color: usize) {
    let sy = lvl.px;
    let sz = lvl.px * lvl.py;
    for gz in 0..lvl.lz {
        for gy in 0..lvl.ly {
            let base = ((gz + 1) * lvl.py + (gy + 1)) * lvl.px + 1;
            let mut gx = (gy ^ gz ^ color) & 1;
            while gx < lvl.lx {
                let i = base + gx;
                let inv = lvl.inv_diag[i];
                if inv > 0.0 {
                    let sum = lvl.w0[i] * lvl.u[i - 1]
                        + lvl.w1[i] * lvl.u[i + 1]
                        + lvl.w2[i] * lvl.u[i - sy]
                        + lvl.w3[i] * lvl.u[i + sy]
                        + lvl.w4[i] * lvl.u[i - sz]
                        + lvl.w5[i] * lvl.u[i + sz];
                    lvl.u[i] = (lvl.rhs[i] + sum) * inv;
                }
                gx += 2;
            }
        }
    }
}

fn compute_coarse_res(lvl: &mut MgLevel) {
    let sy = lvl.px;
    let sz = lvl.px * lvl.py;
    for gz in 0..lvl.lz {
        for gy in 0..lvl.ly {
            let base = ((gz + 1) * lvl.py + (gy + 1)) * lvl.px + 1;
            for gx in 0..lvl.lx {
                let i = base + gx;
                if lvl.diag[i] <= 0.0 {
                    lvl.res[i] = 0.0;
                    continue;
                }
                let au = lvl.diag[i] * lvl.u[i]
                    - (lvl.w0[i] * lvl.u[i - 1]
                        + lvl.w1[i] * lvl.u[i + 1]
                        + lvl.w2[i] * lvl.u[i - sy]
                        + lvl.w3[i] * lvl.u[i + sy]
                        + lvl.w4[i] * lvl.u[i - sz]
                        + lvl.w5[i] * lvl.u[i + sz]);
                lvl.res[i] = lvl.rhs[i] - au;
            }
        }
    }
}
