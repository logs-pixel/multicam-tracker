use nalgebra::{Quaternion, UnitQuaternion, Vector3};

use crate::types::{BBox, LensCalibration, LensRole};

/// 다중 물리 렌즈 간 내부(Intrinsic)·외부(Extrinsic) 파라미터 및 좌표 투영기
#[derive(Debug, Clone)]
pub struct MultiCamCalibration {
    lenses: [LensCalibration; 3],
    configured: [bool; 3],
}

impl Default for MultiCamCalibration {
    fn default() -> Self {
        let mut uw = LensCalibration::default();
        uw.role = LensRole::UltraWide;
        uw.focal_length_mm = 2.2;
        uw.hfov_deg = 115.0;
        uw.vfov_deg = 92.0;

        let wide = LensCalibration::default();

        let mut tele = LensCalibration::default();
        tele.role = LensRole::Tele;
        tele.focal_length_mm = 18.0;
        tele.hfov_deg = 22.0;
        tele.vfov_deg = 17.0;
        tele.pose_translation = [0.022, 0.0, 0.0];

        Self {
            lenses: [uw, wide, tele],
            configured: [false; 3],
        }
    }
}

impl MultiCamCalibration {
    pub fn set_lens(&mut self, cal: LensCalibration) {
        let idx = cal.role.index();
        self.lenses[idx] = cal;
        self.configured[idx] = true;
    }

    pub fn lens(&self, role: LensRole) -> &LensCalibration {
        &self.lenses[role.index()]
    }

    pub fn is_configured(&self, role: LensRole) -> bool {
        self.configured[role.index()]
    }

    /// 두 물리 렌즈 간 베이스라인 거리(미터). Pose 미제공 시 플래그십 평균 18mm 가정.
    pub fn baseline_meters(&self, a: LensRole, b: LensRole) -> f32 {
        let ta = Vector3::from(self.lens(a).pose_translation);
        let tb = Vector3::from(self.lens(b).pose_translation);
        let dist = (ta - tb).norm();
        if dist > 0.002 {
            dist
        } else {
            0.018
        }
    }

    /// 정규화 화면 좌표 (u, v in 0..1) -> 카메라 좌표계 단위 방향 벡터
    pub fn unproject_ray(&self, role: LensRole, u: f32, v: f32) -> Vector3<f32> {
        let c = self.lens(role);
        let w = (c.active_w.max(1)) as f32;
        let h = (c.active_h.max(1)) as f32;
        let fx = c.intrinsic[0].max(1.0);
        let fy = c.intrinsic[1].max(1.0);
        let cx = c.intrinsic[2];
        let cy = c.intrinsic[3];

        let x = (u * w - cx) / fx;
        let y = (v * h - cy) / fy;
        Vector3::new(x, y, 1.0).normalize()
    }

    /// 카메라 좌표계 3D 점 -> 정규화 화면 좌표 (u, v in 0..1)
    pub fn project_point(&self, role: LensRole, p: Vector3<f32>) -> Option<(f32, f32)> {
        if p.z <= 1e-4 {
            return None;
        }
        let c = self.lens(role);
        let w = (c.active_w.max(1)) as f32;
        let h = (c.active_h.max(1)) as f32;
        let fx = c.intrinsic[0].max(1.0);
        let fy = c.intrinsic[1].max(1.0);
        let cx = c.intrinsic[2];
        let cy = c.intrinsic[3];

        let u = (fx * (p.x / p.z) + cx) / w;
        let v = (fy * (p.y / p.z) + cy) / h;
        Some((u, v))
    }

    /// 소스 렌즈의 바운딩 박스를 예상 거리(depth_m) 기준으로 타겟 렌즈 화면에 투영
    pub fn project_bbox(&self, from: LensRole, to: LensRole, bbox: BBox, depth_m: f32) -> Option<BBox> {
        if from == to {
            return Some(bbox);
        }
        let z = depth_m.clamp(0.4, 200.0);
        let ray_from = self.unproject_ray(from, bbox.cx, bbox.cy);
        let p_from = ray_from * z;

        let cal_from = self.lens(from);
        let cal_to = self.lens(to);

        let q_from = UnitQuaternion::from_quaternion(Quaternion::new(
            cal_from.pose_rotation[3],
            cal_from.pose_rotation[0],
            cal_from.pose_rotation[1],
            cal_from.pose_rotation[2],
        ));
        let q_to = UnitQuaternion::from_quaternion(Quaternion::new(
            cal_to.pose_rotation[3],
            cal_to.pose_rotation[0],
            cal_to.pose_rotation[1],
            cal_to.pose_rotation[2],
        ));
        let t_from = Vector3::from(cal_from.pose_translation);
        let t_to = Vector3::from(cal_to.pose_translation);

        // From -> Device -> To 변환
        let p_dev = q_from * p_from + t_from;
        let p_to = q_to.inverse() * (p_dev - t_to);

        let (u, v) = self.project_point(to, p_to)?;
        // FOV 비율에 따른 바운딩 박스 크기 스케일링
        let scale_x = (cal_from.hfov_deg / cal_to.hfov_deg.max(1.0)).clamp(0.15, 8.0);
        let scale_y = (cal_from.vfov_deg / cal_to.vfov_deg.max(1.0)).clamp(0.15, 8.0);

        let projected = BBox {
            cx: u,
            cy: v,
            w: (bbox.w * scale_x).clamp(0.03, 0.98),
            h: (bbox.h * scale_y).clamp(0.03, 0.98),
        };

        // 타겟 렌즈 시야 밖이면 None
        if projected.cx < -0.15 || projected.cx > 1.15 || projected.cy < -0.15 || projected.cy > 1.15 {
            None
        } else {
            Some(projected.clamped())
        }
    }

    /// 화면 중심 대비 편차 각도 (Azimuth: 좌-/우+, Elevation: 하-/상+) 계산 (도 단위)
    pub fn target_angles_deg(&self, role: LensRole, bbox: BBox) -> (f32, f32) {
        let ray = self.unproject_ray(role, bbox.cx, bbox.cy);
        let azimuth = ray.x.atan2(ray.z).to_degrees();
        let elevation = (-ray.y).atan2(ray.z).to_degrees();
        (azimuth, elevation)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn projects_center_from_uw_to_wide() {
        let cal = MultiCamCalibration::default();
        let uw_box = BBox { cx: 0.5, cy: 0.5, w: 0.1, h: 0.1 };
        let projected = cal.project_bbox(LensRole::UltraWide, LensRole::Wide, uw_box, 5.0).unwrap();
        assert!((projected.cx - 0.5).abs() < 0.05);
        assert!(projected.w > uw_box.w);
    }
}
