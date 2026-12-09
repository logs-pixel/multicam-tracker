use crate::calibration::MultiCamCalibration;
use crate::kalman::DepthKalman1D;
use crate::types::{BBox, DepthSource, FrameMeta, LensRole};
use crate::yolo::coco_reference_height_m;

const AF_PASSIVE_FOCUSED: i32 = 2;
const AF_FOCUSED_LOCKED: i32 = 4;

/// 3중 카메라 멀티-베이스라인 삼각측량 + AF 디옵터 + 클래스별 핀홀 가중 융합 거리 추정기
#[derive(Debug, Default)]
pub struct HybridDepthEstimator {
    depth_kf: DepthKalman1D,
    reference_height_m: f32,
}

impl HybridDepthEstimator {
    pub fn new(reference_height_m: f32) -> Self {
        Self {
            depth_kf: DepthKalman1D::default(),
            reference_height_m: reference_height_m.clamp(0.10, 5.0),
        }
    }

    pub fn set_class_id(&mut self, class_id: i16) {
        self.reference_height_m = if class_id >= 0 {
            coco_reference_height_m(class_id)
        } else {
            1.20
        };
    }

    pub fn reset(&mut self) {
        self.depth_kf.reset();
    }

    /// 3개 렌즈(UW, WIDE, TELE) 각각의 최신 바운딩 박스와 메인 메타데이터를 융합해 거리 계산
    pub fn estimate_tricam(
        &mut self,
        cal: &MultiCamCalibration,
        boxes: [Option<BBox>; 3],
        active_main: LensRole,
        main_meta: Option<&FrameMeta>,
        dt_sec: f32,
    ) -> (f32, DepthSource, f32) {
        let mut weighted_sum = 0.0f32;
        let mut weight_total = 0.0f32;
        let mut stereo_pairs = 0u8;

        // 1순위: 3개 물리 렌즈 쌍(UW-WIDE, WIDE-TELE, UW-TELE) 멀티-베이스라인 삼각측량
        let pairs = [
            (LensRole::UltraWide, LensRole::Wide),
            (LensRole::Wide, LensRole::Tele),
            (LensRole::UltraWide, LensRole::Tele),
        ];
        for (a, b) in pairs {
            if let (Some(ba), Some(bb)) = (boxes[a.index()], boxes[b.index()]) {
                if let Some((z, baseline)) = self.estimate_stereo_pair(cal, a, ba, b, bb) {
                    // 베이스라인이 길수록(예: UW↔TELE) 높은 가중치 부여
                    let w = (baseline * 100.0).clamp(0.5, 4.0);
                    weighted_sum += z * w;
                    weight_total += w;
                    stereo_pairs += 1;
                }
            }
        }

        // 2순위: Camera2 LENS_FOCUS_DISTANCE (AF 잠금 상태)
        let mut has_focus = false;
        if let Some(meta) = main_meta {
            let af_valid = meta.af_state == AF_PASSIVE_FOCUSED || meta.af_state == AF_FOCUSED_LOCKED;
            if af_valid && meta.focus_distance_diopters > 0.08 && meta.focus_distance_diopters < 12.0 {
                let focus_m = (1.0 / meta.focus_distance_diopters).clamp(0.2, 15.0);
                // 근거리(5m 이내)에서는 AF 초점 거리 신뢰도가 매우 높음
                let w = if focus_m < 5.0 { 2.5 } else { 1.0 };
                weighted_sum += focus_m * w;
                weight_total += w;
                has_focus = true;
            }
        }

        // 3순위: 클래스 실물 높이 기반 핀홀 모델 (활성 메인 렌즈 우선)
        let pinhole_lens_box = boxes[active_main.index()]
            .map(|b| (active_main, b))
            .or_else(|| boxes[LensRole::Wide.index()].map(|b| (LensRole::Wide, b)))
            .or_else(|| boxes[LensRole::UltraWide.index()].map(|b| (LensRole::UltraWide, b)));

        if let Some((role, bbox)) = pinhole_lens_box {
            if let Some(pinhole_m) = self.estimate_pinhole(cal, role, bbox) {
                let w = if weight_total > 0.0 { 0.7 } else { 1.0 };
                weighted_sum += pinhole_m * w;
                weight_total += w;
            }
        }

        if weight_total <= 0.0 {
            return (self.depth_kf.value, DepthSource::None, 0.0);
        }

        let fused_m = weighted_sum / weight_total;
        let (src, variance) = if stereo_pairs >= 2 {
            (DepthSource::TriCamFused, 0.20)
        } else if stereo_pairs == 1 {
            (DepthSource::StereoTriangulation, 0.30)
        } else if has_focus {
            (DepthSource::LensFocusDistance, 0.40)
        } else {
            (DepthSource::PinholeModel, 0.85)
        };

        let smooth = self.depth_kf.update(fused_m, variance, dt_sec);
        (smooth, src, self.depth_kf.velocity)
    }

    fn estimate_stereo_pair(
        &self,
        cal: &MultiCamCalibration,
        role_a: LensRole,
        box_a: BBox,
        role_b: LensRole,
        box_b: BBox,
    ) -> Option<(f32, f32)> {
        let baseline = cal.baseline_meters(role_a, role_b);
        let ra = cal.unproject_ray(role_a, box_a.cx, box_a.cy);
        let rb = cal.unproject_ray(role_b, box_b.cx, box_b.cy);

        let cos_angle = ra.dot(&rb).clamp(-1.0, 1.0);
        let angle_rad = cos_angle.acos();
        if angle_rad < 0.0007 || angle_rad > 0.55 {
            return None;
        }
        let z = baseline / angle_rad.tan();
        if (0.35..=50.0).contains(&z) {
            Some((z, baseline))
        } else {
            None
        }
    }

    fn estimate_pinhole(&self, cal: &MultiCamCalibration, role: LensRole, bbox: BBox) -> Option<f32> {
        let lens = cal.lens(role);
        let effective_sensor_h = if lens.sensor_orientation % 180 == 90 {
            lens.sensor_width_mm
        } else {
            lens.sensor_height_mm
        };
        if bbox.h <= 0.015 || effective_sensor_h <= 0.1 || lens.focal_length_mm <= 0.1 {
            return None;
        }
        let image_height_mm = bbox.h * effective_sensor_h;
        let z_m = (lens.focal_length_mm * self.reference_height_m) / image_height_mm;
        if (0.25..=250.0).contains(&z_m) {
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
    fn tricam_pinhole_estimates_reasonable_distance() {
        let cal = MultiCamCalibration::default();
        let mut est = HybridDepthEstimator::new(1.7);
        est.set_class_id(0);
        let bbox = BBox { cx: 0.5, cy: 0.5, w: 0.15, h: 0.30 };
        let (dist, src, _) = est.estimate_tricam(&cal, [Some(bbox), Some(bbox), None], LensRole::Wide, None, 0.033);
        assert!(dist > 1.0 && dist < 25.0);
        assert_ne!(src, DepthSource::None);
    }
}
