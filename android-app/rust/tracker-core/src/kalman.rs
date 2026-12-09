use nalgebra::{Matrix4, SMatrix, SVector, Vector4};

use crate::types::BBox;

type Mat8 = SMatrix<f32, 8, 8>;
type Mat4x8 = SMatrix<f32, 4, 8>;
type Mat8x4 = SMatrix<f32, 8, 4>;
type Vec8 = SVector<f32, 8>;

/// 8-상태 바운딩 박스 칼만 필터: [cx, cy, w, h, vx, vy, vw, vh]
#[derive(Debug, Clone)]
pub struct BBoxKalmanFilter {
    x: Vec8,
    p: Mat8,
    h: Mat4x8,
    r: Matrix4<f32>,
    initialized: bool,
}

impl Default for BBoxKalmanFilter {
    fn default() -> Self {
        let mut h = Mat4x8::zeros();
        h[(0, 0)] = 1.0;
        h[(1, 1)] = 1.0;
        h[(2, 2)] = 1.0;
        h[(3, 3)] = 1.0;

        let r = Matrix4::from_diagonal(&Vector4::new(0.0004, 0.0004, 0.001, 0.001));
        Self {
            x: Vec8::zeros(),
            p: Mat8::identity() * 0.05,
            h,
            r,
            initialized: false,
        }
    }
}

impl BBoxKalmanFilter {
    pub fn reset(&mut self, bbox: BBox) {
        self.x = Vec8::from_row_slice(&[bbox.cx, bbox.cy, bbox.w, bbox.h, 0.0, 0.0, 0.0, 0.0]);
        self.p = Mat8::identity() * 0.02;
        self.initialized = true;
    }

    pub fn clear(&mut self) {
        self.initialized = false;
    }

    pub fn is_initialized(&self) -> bool {
        self.initialized
    }

    pub fn predict(&mut self, dt_sec: f32) -> BBox {
        if !self.initialized {
            return BBox::default();
        }
        let dt = dt_sec.clamp(0.005, 0.25);
        let mut f = Mat8::identity();
        f[(0, 4)] = dt;
        f[(1, 5)] = dt;
        f[(2, 6)] = dt;
        f[(3, 7)] = dt;

        let q_pos = 0.0008 * dt;
        let q_vel = 0.015 * dt;
        let q = Mat8::from_diagonal(&Vec8::from_row_slice(&[
            q_pos, q_pos, q_pos, q_pos, q_vel, q_vel, q_vel, q_vel,
        ]));

        self.x = f * self.x;
        self.p = f * self.p * f.transpose() + q;
        self.current_bbox()
    }

    pub fn update(&mut self, meas: BBox, confidence: f32) -> BBox {
        if !self.initialized {
            self.reset(meas);
            return meas;
        }
        let z = Vector4::new(meas.cx, meas.cy, meas.w, meas.h);
        let scale = (1.5 - confidence.clamp(0.1, 1.0)).max(0.4);
        let r_eff = self.r * scale;

        let y = z - self.h * self.x;
        let s = self.h * self.p * self.h.transpose() + r_eff;
        if let Some(s_inv) = s.try_inverse() {
            let k: Mat8x4 = self.p * self.h.transpose() * s_inv;
            self.x += k * y;
            let i8 = Mat8::identity();
            self.p = (i8 - k * self.h) * self.p;
        }
        self.current_bbox()
    }

    pub fn current_bbox(&self) -> BBox {
        BBox {
            cx: self.x[0],
            cy: self.x[1],
            w: self.x[2],
            h: self.x[3],
        }
        .clamped()
    }

    pub fn velocity_norm_per_sec(&self) -> (f32, f32) {
        (self.x[4], self.x[5])
    }
}

/// 1D 거리 스무딩 칼만 필터 (미터)
#[derive(Debug, Clone)]
pub struct DepthKalman1D {
    pub value: f32,
    pub velocity: f32,
    p: f32,
    initialized: bool,
}

impl Default for DepthKalman1D {
    fn default() -> Self {
        Self {
            value: 0.0,
            velocity: 0.0,
            p: 1.0,
            initialized: false,
        }
    }
}

impl DepthKalman1D {
    pub fn reset(&mut self) {
        self.initialized = false;
        self.value = 0.0;
        self.velocity = 0.0;
        self.p = 1.0;
    }

    pub fn update(&mut self, measured_m: f32, meas_variance: f32, dt_sec: f32) -> f32 {
        let z = measured_m.clamp(0.25, 250.0);
        if !self.initialized {
            self.value = z;
            self.velocity = 0.0;
            self.p = meas_variance;
            self.initialized = true;
            return self.value;
        }
        let dt = dt_sec.clamp(0.01, 0.5);
        let prev = self.value;
        // Predict
        self.p += 0.15 * dt;
        // Update
        let k = self.p / (self.p + meas_variance.max(0.01));
        self.value += k * (z - self.value);
        self.p *= 1.0 - k;
        self.velocity = (self.value - prev) / dt;
        self.value
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn kalman_tracks_linear_motion() {
        let mut kf = BBoxKalmanFilter::default();
        kf.reset(BBox { cx: 0.2, cy: 0.5, w: 0.1, h: 0.1 });
        for step in 1..=10 {
            kf.predict(0.033);
            kf.update(
                BBox { cx: 0.2 + step as f32 * 0.02, cy: 0.5, w: 0.1, h: 0.1 },
                0.9,
            );
        }
        let pred = kf.predict(0.033);
        assert!(pred.cx > 0.40);
    }
}
