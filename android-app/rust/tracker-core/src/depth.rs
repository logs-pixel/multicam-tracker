use crate::calibration::MultiCamCalibration;
use crate::kalman::DepthKalman1D;
use crate::types::{BBox, DepthSource, FrameMeta, LensRole};

/// Camera2 CONTROL_AF_STATE 상수 중 초점 잠금 상태
const AF_PASSIVE_FOCUSED: i32 = 2;
const AF_FOCUSED_LOCKED: i32 = 4;

/// 3단계 우선순위 하이브리드 거리 추정기
/// 1) 물리 렌즈 베이스라인 + 스테레오 시차 삼각측량
/// 2) Camera2 LENS_FOCUS_DISTANCE (디옵터)
/// 3) 핀홀 카메라 모델 (초점거리·센서 크기·객체 픽셀 높이)
#[derive(Debug, Default)]
pub struct HybridDepthEstimator {
    depth_kf: DepthKalman1D,
    /// 기준 객체 높이(미터) - 기본값: 사람/일반 중형 객체 기준 1.65m
    reference_height_m: f32,
}

impl HybridDepthEstimator {
    pub fn new(reference_height_m: f32) -> Self {
        Self {
            depth_kf: DepthKalman1D::default(),
            reference_height_m: reference_height_m.clamp(0.15, 5.0),
        }
    }

    pub fn reset(&mut self) {
        self.depth_kf.reset();
    }

    pub fn estimate(
        &mut self,
        cal: &MultiCamCalibration,
        uw_box: Option<BBox>,
        aux_role: LensRole,
        aux_box: Option<BBox>,
        main_meta: Option<&FrameMeta>,
        dt_sec: f32,
    ) -> (f32, DepthSource, f32) {
        // 1순위: 스테레오 시차 삼각측량 (UW + Aux 동시 포착 시)
        if let (Some(uw), Some(aux)) = (uw_box, aux_box) {
            if aux_role != LensRole::UltraWide {
                if let Some(stereo_m) = self.estimate_stereo(cal, uw, aux_role, aux) {
                    let smooth = self.depth_kf.update(stereo_m, 0.35, dt_sec);
                    return (smooth, DepthSource::StereoTriangulation, self.depth_kf.velocity);
                }
            }
        }

        // 2순위: Camera2 LENS_FOCUS_DISTANCE (AF 잠금 상태 + 유효 디옵터)
        if let Some(meta) = main_meta {
            let af_valid = meta.af_state == AF_PASSIVE_FOCUSED || meta.af_state == AF_FOCUSED_LOCKED;
            if af_valid && meta.focus_distance_diopters > 0.08 && meta.focus_distance_diopters < 12.0 {
                let focus_m = (1.0 / meta.focus_distance_diopters).clamp(0.2, 15.0);
                let smooth = self.depth_kf.update(focus_m, 0.45, dt_sec);
                return (smooth, DepthSource::LensFocusDistance, self.depth_kf.velocity);
            }
        }

        // 3순위: 핀홀 카메라 모델 (보조 캠 우선, 없으면 초광각 사용)
        let (role, bbox) = match (aux_box, uw_box) {
            (Some(b), _) => (aux_role, b),
            (None, Some(b)) => (LensRole::UltraWide, b),
            (None, None) => return (self.depth_kf.value, DepthSource::None, 0.0),
        };

        if let Some(pinhole_m) = self.estimate_pinhole(cal, role, bbox) {
            let smooth = self.depth_kf.update(pinhole_m, 1.2, dt_sec);
            return (smooth, DepthSource::PinholeModel, self.depth_kf.velocity);
        }

        (self.depth_kf.value, DepthSource::None, 0.0)
    }

    fn estimate_stereo(
        &self,
        cal: &MultiCamCalibration,
        uw_box: BBox,
        aux_role: LensRole,
        aux_box: BBox,
    ) -> Option<f32> {
        let baseline = cal.baseline_meters(LensRole::UltraWide, aux_role);
        let r_uw = cal.unproject_ray(LensRole::UltraWide, uw_box.cx, uw_box.cy);
        let r_aux = cal.unproject_ray(aux_role, aux_box.cx, aux_box.cy);

        // 두 광선 사이 각도 시차(라디안)로 근사 삼각측량: Z ≈ B / tan(Δθ)
        let cos_angle = r_uw.dot(&r_aux).clamp(-1.0, 1.0);
        let angle_rad = cos_angle.acos();
        if angle_rad < 0.0008 || angle_rad > 0.5 {
            return None;
        }
        let z = baseline / angle_rad.tan();
        if (0.35..=40.0).contains(&z) {
            Some(z)
        } else {
            None
        }
    }

    fn estimate_pinhole(&self, cal: &MultiCamCalibration, role: LensRole, bbox: BBox) -> Option<f32> {
        let lens = cal.lens(role);
        if bbox.h <= 0.015 || lens.sensor_height_mm <= 0.1 || lens.focal_length_mm <= 0.1 {
            return None;
        }
        // 이미지 상의 물리 높이(mm) = bbox.h * sensor_height_mm
        let image_height_mm = bbox.h * lens.sensor_height_mm;
        let z_m = (lens.focal_length_mm * self.reference_height_m) / image_height_mm;
        if (0.3..=250.0).contains(&z_m) {
            Some(z_m)
        } else {
            None
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pinhole_fallback_estimates_reasonable_distance() {
        let cal = MultiCamCalibration::default();
        let mut est = HybridDepthEstimator::new(1.7);
        let bbox = BBox { cx: 0.5, cy: 0.5, w: 0.15, h: 0.30 };
        let (dist, src, _) = est.estimate(&cal, Some(bbox), LensRole::Wide, Some(bbox), None, 0.033);
        assert!(dist > 1.0 && dist < 20.0);
        assert_eq!(src, DepthSource::PinholeModel);
    }
}
