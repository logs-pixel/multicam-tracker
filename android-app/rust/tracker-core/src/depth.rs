use crate::calibration::MultiCamCalibration;
use crate::kalman::DepthKalman1D;
use crate::types::{BBox, DepthSource, FrameMeta, LensRole};
use crate::yolo::coco_reference_height_m;

const AF_PASSIVE_FOCUSED: i32 = 2;
const AF_FOCUSED_LOCKED: i32 = 4;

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

    pub fn estimate(
        &mut self,
        cal: &MultiCamCalibration,
        uw_box: Option<BBox>,
        aux_role: LensRole,
        aux_box: Option<BBox>,
        main_meta: Option<&FrameMeta>,
        dt_sec: f32,
    ) -> (f32, DepthSource, f32) {
        // 1순위: 스테레오 시차 삼각측량
        if let (Some(uw), Some(aux)) = (uw_box, aux_box) {
            if aux_role != LensRole::UltraWide {
                if let Some(stereo_m) = self.estimate_stereo(cal, uw, aux_role, aux) {
                    let smooth = self.depth_kf.update(stereo_m, 0.30, dt_sec);
                    return (smooth, DepthSource::StereoTriangulation, self.depth_kf.velocity);
                }
            }
        }

        // 2순위: Camera2 LENS_FOCUS_DISTANCE
        if let Some(meta) = main_meta {
            let af_valid = meta.af_state == AF_PASSIVE_FOCUSED || meta.af_state == AF_FOCUSED_LOCKED;
            if af_valid && meta.focus_distance_diopters > 0.08 && meta.focus_distance_diopters < 12.0 {
                let focus_m = (1.0 / meta.focus_distance_diopters).clamp(0.2, 15.0);
                let smooth = self.depth_kf.update(focus_m, 0.40, dt_sec);
                return (smooth, DepthSource::LensFocusDistance, self.depth_kf.velocity);
            }
        }

        // 3순위: 클래스 실물 높이 반영 핀홀 카메라 모델
        let (role, bbox) = match (aux_box, uw_box) {
            (Some(b), _) => (aux_role, b),
            (None, Some(b)) => (LensRole::UltraWide, b),
            (None, None) => return (self.depth_kf.value, DepthSource::None, 0.0),
        };

        if let Some(pinhole_m) = self.estimate_pinhole(cal, role, bbox) {
            let smooth = self.depth_kf.update(pinhole_m, 0.90, dt_sec);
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
        // 세로(Portrait) 화면 기준: 센서가 90도 회전되어 있으면 화면 높이 = 센서 물리 너비(sensor_width_mm)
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
    fn pinhole_uses_class_height() {
        let cal = MultiCamCalibration::default();
        let mut est = HybridDepthEstimator::new(1.7);
        est.set_class_id(0); // person = 1.70m
        let bbox = BBox { cx: 0.5, cy: 0.5, w: 0.15, h: 0.30 };
        let (dist, src, _) = est.estimate(&cal, Some(bbox), LensRole::Wide, Some(bbox), None, 0.033);
        assert!(dist > 1.0 && dist < 20.0);
        assert_eq!(src, DepthSource::PinholeModel);
    }
}
