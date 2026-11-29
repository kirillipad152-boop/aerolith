use super::*;

pub(super) const AIR_DENSITY: f64 = 1.225;
pub(super) const WATER_DENSITY: f64 = 1000.0;

#[derive(Clone, Copy, PartialEq)]
enum Gravity {
    Uniform(Vec3),
    Planet {
        center: Vec3,
        radius: f64,
        surface: f64,
    },
}

#[derive(Clone, Copy, PartialEq)]
pub(super) struct Environment {
    gravity: Gravity,
    air_density: f64,
    reference_altitude: f64,
    scale_height: f64,
    pub water_density: f64,
}

impl Default for Environment {
    fn default() -> Self {
        Self {
            gravity: Gravity::Uniform(Vec3::new(0., -GRAVITY, 0.)),
            air_density: AIR_DENSITY,
            reference_altitude: 0.,
            scale_height: 0.,
            water_density: WATER_DENSITY,
        }
    }
}

impl Environment {
    pub fn parse(values: &[f64]) -> Result<Self> {
        let &[kind, x, y, z, radius, surface, air_density, reference_altitude, scale_height, water_density] =
            values
        else {
            return Err(Fault::Argument("invalid flight environment length"));
        };
        bound([air_density, water_density], 0., 100_000., "density out of range")?;
        bound([scale_height], 0., f64::MAX, "invalid scale height")?;
        if !reference_altitude.is_finite() {
            return Err(Fault::Argument("invalid reference altitude"));
        }
        let vector = Vec3::new(x, y, z);
        let gravity = match kind {
            0.0 => {
                bound([x, y, z], -10_000., 10_000., "uniform gravity out of range")?;
                Gravity::Uniform(vector)
            }
            1.0 => {
                bound([x, y, z], -MAX_WORLD_COORD, MAX_WORLD_COORD, "planet center out of range")?;
                bound([radius], 0., 64_000_000., "planet radius out of range")?;
                if radius == 0. {
                    return Err(Fault::Argument("planet radius must be positive"));
                }
                bound([surface], 0., 10_000., "surface gravity out of range")?;
                Gravity::Planet {
                    center: vector,
                    radius,
                    surface,
                }
            }
            _ => return Err(Fault::Argument("unknown gravity model")),
        };
        Ok(Self {
            gravity,
            air_density,
            reference_altitude,
            scale_height,
            water_density,
        })
    }

    pub fn gravity_at(self, position: Vec3) -> Vec3 {
        match self.gravity {
            Gravity::Uniform(acceleration) => acceleration,
            Gravity::Planet { center, radius, surface } => {
                let offset = center - position;
                let distance = offset.norm();
                if distance == 0. {
                    return Vec3::zeros();
                }
                let falloff = if distance < radius {
                    distance / radius
                } else {
                    (radius / distance).powi(2)
                };
                offset / distance * (surface * falloff)
            }
        }
    }

    pub fn air_density_at(self, position: Vec3) -> f64 {
        if self.air_density == 0. || self.scale_height == 0. {
            return self.air_density;
        }
        let altitude = match self.gravity {
            Gravity::Uniform(_) => position.y,
            Gravity::Planet { center, radius, .. } => (position - center).norm() - radius,
        };
        self.air_density * (-(altitude - self.reference_altitude).max(0.) / self.scale_height).exp()
    }

    /// The calm solver's idea of support assumes down is uniformly -Y.
    pub fn has_vertical_gravity(self) -> bool {
        matches!(self.gravity, Gravity::Uniform(g) if g.x == 0. && g.z == 0. && g.y <= 0.)
    }

    pub fn is_force_free(self) -> bool {
        matches!(self.gravity, Gravity::Uniform(g) if g == Vec3::zeros())
            && self.air_density == 0. && self.water_density == 0.
    }
}
