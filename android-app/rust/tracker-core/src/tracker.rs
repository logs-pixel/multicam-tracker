use std::collections::VecDeque;
use std::time::Instant;

use rayon::prelude::*;

use crate::calibration::MultiCamCalibration;
use crate::depth::HybridDepthEstimator;
use crate::kalman::BBoxKalmanFilter;
use crate::types::{
    BBox, DepthSource, Detection, FrameMeta, LensCalibration, LensRole, TelemetrySnapshot,
    TrackStatus, TrailPoint, MAX_CANDIDATE_DETECTIONS, MAX_TRAIL_POINTS,
};
use crate::yuv::{ncc_score, LetterboxInfo, LumaFrame};
use crate::yolo::decode_yolov8_output;

const PATCH_SIZE: usize = 16;

pub trait ObjectDetector: Send + Sync {
    fn refine_roi(&self, frame: &LumaFrame, prior: BBox, template: &[f32]) -> Option<(BBox, f32)>;
}

/// YOLO 미탐지 프레임 보완용 고속 NCC 템플릿 추적기
#[derive(Debug, Default)]
pub struct NccTemplateTracker;

impl ObjectDetector for NccTemplateTracker {
    fn refine_roi(&self, frame: &LumaFrame, prior: BBox, template: &[f32]) -> Option<(BBox, f32)> {
        if template.len() != PATCH_SIZE * PATCH_SIZE {
            return None;
        }
        let step_x = (prior.w * 0.18).clamp(0.012, 0.05);
        let step_y = (prior.h * 0.18).clamp(0.012, 0.05);
        let offsets: Vec<(i32, i32)> = (-3..=3)
            .flat_map(|dy| (-3..=3).map(move |dx| (dx, dy)))
            .collect();

        let best = offsets
            .par_iter()
            .map(|&(dx, dy)| {
                let cand = BBox {
                    cx: (prior.cx + dx as f32 * step_x).clamp(0.04, 0.96),
                    cy: (prior.cy + dy as f32 * step_y).clamp(0.04, 0.96),
                    w: prior.w,
                    h: prior.h,
                }
                .clamped();
                let patch = frame.extract_patch(cand.cx, cand.cy, cand.w, cand.h, PATCH_SIZE);
                let score = ncc_score(template, &patch);
                (cand, score)
            })
            .reduce_with(|a, b| if a.1 >= b.1 { a } else { b });

        best.and_then(|(b, score)| {
            if score >= 0.42 {
                let conf = ((score - 0.30) / 0.65).clamp(0.15, 0.95);
                Some((b, conf))
            } else {
                None
            }
        })
    }
}

pub struct MultiCamTrackerEngine {
    calibration: MultiCamCalibration,
    ncc_backup: Box<dyn ObjectDetector>,
    uw_kf: BBoxKalmanFilter,
    aux_kf: BBoxKalmanFilter,
    depth_estimator: HybridDepthEstimator,

    uw_template: Option<Vec<f32>>,
    aux_template: Option<Vec<f32>>,
    last_uw_frame: Option<LumaFrame>,
    last_aux_frame: Option<LumaFrame>,
    last_main_meta: Option<FrameMeta>,

    /// 최신 YOLOv8 탐지 후보 (메인 화면 기준)
    latest_candidates: Vec<Detection>,
    latest_uw_detections: Vec<Detection>,
    last_yolo_ts_ns: i64,

    active_main_lens: LensRole,
    recommended_main_lens: LensRole,
    stream_mode: u8,
    thermal_status: u8,

    has_target: bool,
    target_class_id: i16,
    uw_lost_frames: u32,
    aux_lost_frames: u32,
    last_uw_ts_ns: i64,
    last_aux_ts_ns: i64,

    lens_status: [TrackStatus; 3],
    lens_fps: [f32; 3],
    last_frame_ts: [i64; 3],
    last_distance_m: f32,
    last_depth_source: DepthSource,
    last_speed_mps: f32,
    last_confidence: f32,
    last_infer_ms: f32,
    last_jni_ms: f32,
    dropped_frames: u32,
    trail: VecDeque<TrailPoint>,
    frame_counter: u64,
}

impl Default for MultiCamTrackerEngine {
    fn default() -> Self {
        Self::new()
    }
}

impl MultiCamTrackerEngine {
    pub fn new() -> Self {
        Self {
            calibration: MultiCamCalibration::default(),
            ncc_backup: Box::new(NccTemplateTracker),
            uw_kf: BBoxKalmanFilter::default(),
            aux_kf: BBoxKalmanFilter::default(),
            depth_estimator: HybridDepthEstimator::new(1.65),
            uw_template: None,
            aux_template: None,
            last_uw_frame: None,
            last_aux_frame: None,
            last_main_meta: None,
            latest_candidates: Vec::with_capacity(MAX_CANDIDATE_DETECTIONS),
            latest_uw_detections: Vec::new(),
            last_yolo_ts_ns: 0,
            active_main_lens: LensRole::Wide,
            recommended_main_lens: LensRole::Wide,
            stream_mode: 3,
            thermal_status: 0,
            has_target: false,
            target_class_id: -1,
            uw_lost_frames: 0,
            aux_lost_frames: 0,
            last_uw_ts_ns: 0,
            last_aux_ts_ns: 0,
            lens_status: [TrackStatus::Standby; 3],
            lens_fps: [0.0; 3],
            last_frame_ts: [0; 3],
            last_distance_m: 0.0,
            last_depth_source: DepthSource::None,
            last_speed_mps: 0.0,
            last_confidence: 0.0,
            last_infer_ms: 0.0,
            last_jni_ms: 0.0,
            dropped_frames: 0,
            trail: VecDeque::with_capacity(MAX_TRAIL_POINTS),
            frame_counter: 0,
        }
    }

    pub fn configure_lens(&mut self, cal: LensCalibration) {
        self.calibration.set_lens(cal);
    }

    pub fn lens_orientation(&self, role: LensRole) -> u16 {
        self.calibration.lens(role).sensor_orientation
    }

    pub fn set_stream_mode(&mut self, mode: u8, active_main: LensRole) {
        self.stream_mode = mode;
        if self.active_main_lens != active_main {
            self.active_main_lens = active_main;
            self.aux_template = None;
            self.aux_kf.clear();
        }
    }

    pub fn set_thermal_status(&mut self, status: u8) {
        self.thermal_status = status;
    }

    /// 사용자가 메인 프리뷰를 터치 -> 가장 가까운 YOLO 탐지 박스에 자동 스냅(Lock-on)
    pub fn set_target_tap(&mut self, norm_x: f32, norm_y: f32) {
        let tx = norm_x.clamp(0.05, 0.95);
        let ty = norm_y.clamp(0.05, 0.95);

        // 1) 터치 좌표를 포함하는 YOLO 후보 중 중심 거리가 가장 가까운 박스 선택
        let matched_det = self
            .latest_candidates
            .iter()
            .filter(|d| d.bbox.contains_point(tx, ty))
            .min_by(|a, b| {
                let da = (a.bbox.cx - tx).hypot(a.bbox.cy - ty);
                let db = (b.bbox.cx - tx).hypot(b.bbox.cy - ty);
                da.total_cmp(&db)
            })
            .copied()
            .or_else(|| {
                // 2) 근접(0.14 이내) YOLO 후보가 있으면 스냅
                self.latest_candidates
                    .iter()
                    .min_by(|a, b| {
                        let da = (a.bbox.cx - tx).hypot(a.bbox.cy - ty);
                        let db = (b.bbox.cx - tx).hypot(b.bbox.cy - ty);
                        da.total_cmp(&db)
                    })
                    .filter(|d| (d.bbox.cx - tx).hypot(d.bbox.cy - ty) < 0.14)
                    .copied()
            });

        let (main_box, cls_id, init_conf) = if let Some(det) = matched_det {
            (det.bbox, det.class_id, det.confidence)
        } else {
            (
                BBox { cx: tx, cy: ty, w: 0.18, h: 0.22 }.clamped(),
                -1,
                0.75,
            )
        };

        self.target_class_id = cls_id;
        self.depth_estimator.reset();
        self.depth_estimator.set_class_id(cls_id);
        self.last_confidence = init_conf;

        let init_depth = if self.last_distance_m > 0.5 { self.last_distance_m } else { 3.5 };
        let uw_box = self
            .calibration
            .project_bbox(self.active_main_lens, LensRole::UltraWide, main_box, init_depth)
            .unwrap_or(BBox { cx: 0.5, cy: 0.5, w: 0.12, h: 0.14 });

        self.uw_kf.reset(uw_box);
        self.aux_kf.reset(main_box);
        self.has_target = true;
        self.uw_lost_frames = 0;
        self.aux_lost_frames = 0;
        self.trail.clear();
        self.trail.push_back(TrailPoint { x: main_box.cx, y: main_box.cy });

        if let Some(ref f) = self.last_uw_frame {
            self.uw_template = Some(f.extract_patch(uw_box.cx, uw_box.cy, uw_box.w, uw_box.h, PATCH_SIZE));
        } else {
            self.uw_template = None;
        }
        if let Some(ref f) = self.last_aux_frame {
            self.aux_template = Some(f.extract_patch(main_box.cx, main_box.cy, main_box.w, main_box.h, PATCH_SIZE));
        } else {
            self.aux_template = None;
        }
    }

    pub fn clear_target(&mut self) {
        self.has_target = false;
        self.target_class_id = -1;
        self.uw_kf.clear();
        self.aux_kf.clear();
        self.uw_template = None;
        self.aux_template = None;
        self.depth_estimator.reset();
        self.trail.clear();
        self.lens_status = [TrackStatus::Standby; 3];
        self.last_confidence = 0.0;
        self.last_distance_m = 0.0;
        self.last_speed_mps = 0.0;
        self.last_depth_source = DepthSource::None;
    }

    /// ONNX Runtime에서 추론된 YOLOv8 원시 출력 텐서를 받아 디코딩·NMS·타겟 매칭(ByteTrack 스타일) 수행
    pub fn ingest_yolo_output(
        &mut self,
        role: LensRole,
        raw_output: &[f32],
        letterbox: LetterboxInfo,
        infer_ms: f32,
        timestamp_ns: i64,
    ) {
        self.last_infer_ms = if self.last_infer_ms <= 0.1 {
            infer_ms
        } else {
            self.last_infer_ms * 0.7 + infer_ms * 0.3
        };

        let dets = decode_yolov8_output(raw_output, letterbox, 0.28, 0.45, MAX_CANDIDATE_DETECTIONS);
        let dt = if self.last_yolo_ts_ns > 0 && timestamp_ns > self.last_yolo_ts_ns {
            ((timestamp_ns - self.last_yolo_ts_ns) as f32 / 1e9).clamp(0.015, 0.3)
        } else {
            0.05
        };
        self.last_yolo_ts_ns = timestamp_ns;

        if role == LensRole::UltraWide {
            self.latest_uw_detections = dets.clone();
            // 2-스트림 모드이거나 Aux 후보가 없을 때 UW 탐지를 메인 화면 좌표로 투영해 후보로 제공
            if self.stream_mode == 2 {
                let depth_hint = if self.last_distance_m > 0.5 { self.last_distance_m } else { 3.5 };
                self.latest_candidates = dets
                    .iter()
                    .filter_map(|d| {
                        self.calibration
                            .project_bbox(LensRole::UltraWide, self.active_main_lens, d.bbox, depth_hint)
                            .map(|proj| Detection {
                                bbox: proj,
                                class_id: d.class_id,
                                confidence: d.confidence,
                            })
                    })
                    .take(MAX_CANDIDATE_DETECTIONS)
                    .collect();
            }

            if self.has_target {
                let pred = self.uw_kf.predict(dt);
                if let Some(best) = self.match_target_detection(&dets, pred) {
                    let updated = self.uw_kf.update(best.bbox, best.confidence);
                    self.uw_lost_frames = 0;
                    self.last_confidence = best.confidence;
                    if self.target_class_id < 0 {
                        self.target_class_id = best.class_id;
                        self.depth_estimator.set_class_id(best.class_id);
                    }
                    self.lens_status[LensRole::UltraWide.index()] = TrackStatus::Locked;

                    if let Some(ref f) = self.last_uw_frame {
                        self.uw_template = Some(f.extract_patch(
                            updated.cx, updated.cy, updated.w, updated.h, PATCH_SIZE,
                        ));
                    }

                    // 2-스트림 폴백이거나 보조 캠이 놓친 경우 UW YOLO 결과로 즉시 메인 화면 복구
                    if self.stream_mode == 2 || self.aux_lost_frames > 3 {
                        let depth_hint = if self.last_distance_m > 0.5 { self.last_distance_m } else { 3.5 };
                        if let Some(proj) = self.calibration.project_bbox(
                            LensRole::UltraWide,
                            self.active_main_lens,
                            updated,
                            depth_hint,
                        ) {
                            self.aux_kf.update(proj, best.confidence * 0.85);
                            self.push_trail(proj);
                        }
                    }
                }
            }
        } else {
            // 광각 / 망원 메인 보조 캠 YOLO 결과
            self.latest_candidates = dets.clone();
            let active_idx = self.active_main_lens.index();

            if self.has_target {
                let pred = self.aux_kf.predict(dt);
                if let Some(best) = self.match_target_detection(&dets, pred) {
                    let updated = self.aux_kf.update(best.bbox, best.confidence);
                    self.aux_lost_frames = 0;
                    self.last_confidence = best.confidence;
                    if self.target_class_id < 0 {
                        self.target_class_id = best.class_id;
                        self.depth_estimator.set_class_id(best.class_id);
                    }
                    self.lens_status[active_idx] = TrackStatus::Assist;
                    self.push_trail(updated);

                    if let Some(ref f) = self.last_aux_frame {
                        self.aux_template = Some(f.extract_patch(
                            updated.cx, updated.cy, updated.w, updated.h, PATCH_SIZE,
                        ));
                    }

                    // Aux에서 고신뢰도 Lock 시 UW 칼만도 동기화 보정
                    let depth_hint = if self.last_distance_m > 0.5 { self.last_distance_m } else { 3.5 };
                    if let Some(uw_proj) = self.calibration.project_bbox(
                        self.active_main_lens,
                        LensRole::UltraWide,
                        updated,
                        depth_hint,
                    ) {
                        self.uw_kf.update(uw_proj, best.confidence * 0.6);
                    }
                }
            }
        }

        if self.has_target {
            let uw_box = if self.uw_lost_frames <= 6 { Some(self.uw_kf.current_bbox()) } else { None };
            let aux_box = if self.aux_lost_frames <= 6 { Some(self.aux_kf.current_bbox()) } else { None };
            self.update_depth_and_speed(uw_box, aux_box, dt);
            self.update_lens_recommendation();
        }
    }

    /// 현재 추적 중인 타겟과 가장 잘 일치하는 YOLO 탐지 박스 선택 (클래스 일치 + IoU + 중심 거리)
    fn match_target_detection(&self, dets: &[Detection], pred: BBox) -> Option<Detection> {
        let mut best: Option<(Detection, f32)> = None;
        for &d in dets {
            let class_bonus = if self.target_class_id >= 0 && d.class_id == self.target_class_id {
                0.35
            } else if self.target_class_id < 0 {
                0.15
            } else {
                -0.25
            };
            let iou = pred.iou(&d.bbox);
            let center_dist = (pred.cx - d.bbox.cx).hypot(pred.cy - d.bbox.cy);
            if iou < 0.05 && center_dist > 0.25 {
                continue;
            }
            let dist_score = (1.0 - center_dist * 3.0).clamp(0.0, 1.0);
            let total = iou * 0.55 + dist_score * 0.25 + d.confidence * 0.20 + class_bonus;
            if total > 0.35 && best.map_or(true, |(_, bs)| total > bs) {
                best = Some((d, total));
            }
        }
        best.map(|(d, _)| d)
    }

    /// 고속 Luma 프레임 처리 (YOLO 추론 사이 프레임 보간 + FPS/거리/핸드오버 유지)
    pub fn process_frame(&mut self, meta: FrameMeta, luma: LumaFrame) {
        let start = Instant::now();
        self.frame_counter += 1;
        self.last_jni_ms = meta.jni_latency_ms;

        let idx = meta.role.index();
        let prev_ts = self.last_frame_ts[idx];
        if prev_ts > 0 && meta.timestamp_ns > prev_ts {
            let dt_s = (meta.timestamp_ns - prev_ts) as f32 / 1e9;
            if dt_s > 0.002 && dt_s < 1.0 {
                let inst_fps = 1.0 / dt_s;
                self.lens_fps[idx] = if self.lens_fps[idx] <= 0.1 {
                    inst_fps
                } else {
                    self.lens_fps[idx] * 0.8 + inst_fps * 0.2
                };
            }
        }
        self.last_frame_ts[idx] = meta.timestamp_ns;

        if self.thermal_status >= 3 && self.frame_counter % 2 == 0 {
            self.dropped_frames = self.dropped_frames.saturating_add(1);
            return;
        }

        match meta.role {
            LensRole::UltraWide => self.handle_uw_frame(meta, luma),
            LensRole::Wide | LensRole::Tele => self.handle_aux_frame(meta, luma),
        }

        self.update_lens_recommendation();
        let track_ms = start.elapsed().as_secs_f32() * 1000.0;
        if self.last_infer_ms <= 0.1 {
            self.last_infer_ms = track_ms;
        }
    }

    fn handle_uw_frame(&mut self, meta: FrameMeta, luma: LumaFrame) {
        let dt = if self.last_uw_ts_ns > 0 && meta.timestamp_ns > self.last_uw_ts_ns {
            ((meta.timestamp_ns - self.last_uw_ts_ns) as f32 / 1e9).clamp(0.01, 0.2)
        } else {
            0.033
        };
        self.last_uw_ts_ns = meta.timestamp_ns;

        if !self.has_target {
            self.last_uw_frame = Some(luma);
            self.lens_status[LensRole::UltraWide.index()] = TrackStatus::Standby;
            return;
        }

        let pred = self.uw_kf.predict(dt);
        if self.uw_template.is_none() {
            self.uw_template = Some(luma.extract_patch(pred.cx, pred.cy, pred.w, pred.h, PATCH_SIZE));
        }

        if let Some(ref tpl) = self.uw_template {
            if let Some((matched, conf)) = self.ncc_backup.refine_roi(&luma, pred, tpl) {
                self.uw_kf.update(matched, conf * 0.65);
                self.uw_lost_frames = 0;
                self.lens_status[LensRole::UltraWide.index()] = TrackStatus::Locked;
            } else {
                self.uw_lost_frames += 1;
                self.lens_status[LensRole::UltraWide.index()] = if self.uw_lost_frames > 18 {
                    TrackStatus::Lost
                } else {
                    TrackStatus::Searching
                };
            }
        }

        let uw_box = self.uw_kf.current_bbox();
        if self.stream_mode == 2 || self.aux_lost_frames > 5 {
            let depth_hint = if self.last_distance_m > 0.5 { self.last_distance_m } else { 3.5 };
            if let Some(proj) = self.calibration.project_bbox(
                LensRole::UltraWide,
                self.active_main_lens,
                uw_box,
                depth_hint,
            ) {
                self.aux_kf.update(proj, 0.50);
                self.push_trail(proj);
            }
        }

        let aux_box = if self.aux_kf.is_initialized() && self.aux_lost_frames <= 6 {
            Some(self.aux_kf.current_bbox())
        } else {
            None
        };
        self.update_depth_and_speed(Some(uw_box), aux_box, dt);
        self.last_uw_frame = Some(luma);
    }

    fn handle_aux_frame(&mut self, meta: FrameMeta, luma: LumaFrame) {
        self.last_main_meta = Some(meta);
        let dt = if self.last_aux_ts_ns > 0 && meta.timestamp_ns > self.last_aux_ts_ns {
            ((meta.timestamp_ns - self.last_aux_ts_ns) as f32 / 1e9).clamp(0.01, 0.2)
        } else {
            0.033
        };
        self.last_aux_ts_ns = meta.timestamp_ns;

        let active_idx = self.active_main_lens.index();
        let other_idx = if self.active_main_lens == LensRole::Wide {
            LensRole::Tele.index()
        } else {
            LensRole::Wide.index()
        };
        self.lens_status[other_idx] = TrackStatus::Standby;

        if !self.has_target {
            self.last_aux_frame = Some(luma);
            self.lens_status[active_idx] = TrackStatus::Standby;
            return;
        }

        let depth_hint = if self.last_distance_m > 0.5 { self.last_distance_m } else { 3.5 };
        let uw_proj = self.calibration.project_bbox(
            LensRole::UltraWide,
            self.active_main_lens,
            self.uw_kf.current_bbox(),
            depth_hint,
        );

        let pred = if self.aux_kf.is_initialized() {
            let p = self.aux_kf.predict(dt);
            if self.aux_lost_frames > 4 { uw_proj.unwrap_or(p) } else { p }
        } else {
            uw_proj.unwrap_or(BBox { cx: 0.5, cy: 0.5, w: 0.18, h: 0.22 })
        };

        if self.aux_template.is_none() {
            self.aux_template = Some(luma.extract_patch(pred.cx, pred.cy, pred.w, pred.h, PATCH_SIZE));
        }

        if let Some(ref tpl) = self.aux_template {
            if let Some((matched, conf)) = self.ncc_backup.refine_roi(&luma, pred, tpl) {
                let updated = self.aux_kf.update(matched, conf * 0.65);
                self.aux_lost_frames = 0;
                self.lens_status[active_idx] = TrackStatus::Assist;
                self.push_trail(updated);
            } else {
                self.aux_lost_frames += 1;
                if let Some(proj) = uw_proj {
                    self.aux_kf.update(proj, 0.40);
                    self.push_trail(proj);
                }
                self.lens_status[active_idx] = if self.aux_lost_frames > 15 {
                    TrackStatus::Lost
                } else {
                    TrackStatus::Searching
                };
            }
        }

        let uw_box = if self.uw_lost_frames <= 6 { Some(self.uw_kf.current_bbox()) } else { None };
        let aux_box = if self.aux_lost_frames <= 6 { Some(self.aux_kf.current_bbox()) } else { None };
        self.update_depth_and_speed(uw_box, aux_box, dt);
        self.last_aux_frame = Some(luma);
    }

    fn update_depth_and_speed(&mut self, uw_box: Option<BBox>, aux_box: Option<BBox>, dt_sec: f32) {
        let (dist_m, src, radial_mps) = self.depth_estimator.estimate(
            &self.calibration,
            uw_box,
            self.active_main_lens,
            aux_box,
            self.last_main_meta.as_ref(),
            dt_sec,
        );
        self.last_distance_m = dist_m;
        self.last_depth_source = src;

        let (vx_norm, vy_norm) = self.aux_kf.velocity_norm_per_sec();
        let lens = self.calibration.lens(self.active_main_lens);
        let hfov_rad = lens.hfov_deg.to_radians();
        let vfov_rad = lens.vfov_deg.to_radians();
        let v_x = vx_norm * hfov_rad * dist_m;
        let v_y = vy_norm * vfov_rad * dist_m;
        let speed = (v_x * v_x + v_y * v_y + radial_mps * radial_mps).sqrt();
        self.last_speed_mps = self.last_speed_mps * 0.75 + speed.clamp(0.0, 60.0) * 0.25;
    }

    fn update_lens_recommendation(&mut self) {
        if !self.has_target || !self.calibration.is_configured(LensRole::Tele) {
            self.recommended_main_lens = LensRole::Wide;
            return;
        }
        let main_box = self.aux_kf.current_bbox();
        let dist = self.last_distance_m;

        match self.active_main_lens {
            LensRole::Wide => {
                if dist >= 8.0 && main_box.w < 0.22 && main_box.h < 0.25 {
                    self.recommended_main_lens = LensRole::Tele;
                } else {
                    self.recommended_main_lens = LensRole::Wide;
                }
            }
            LensRole::Tele => {
                if dist <= 5.5 || main_box.w > 0.65 || main_box.h > 0.70 || self.aux_lost_frames > 10 {
                    self.recommended_main_lens = LensRole::Wide;
                } else {
                    self.recommended_main_lens = LensRole::Tele;
                }
            }
            LensRole::UltraWide => {
                self.recommended_main_lens = LensRole::Wide;
            }
        }
    }

    fn push_trail(&mut self, bbox: BBox) {
        if self.trail.len() >= MAX_TRAIL_POINTS {
            self.trail.pop_front();
        }
        self.trail.push_back(TrailPoint { x: bbox.cx, y: bbox.cy });
    }

    pub fn snapshot(&self) -> TelemetrySnapshot {
        let main_box = self.aux_kf.current_bbox();
        let (az, el) = if self.has_target {
            self.calibration.target_angles_deg(self.active_main_lens, main_box)
        } else {
            (0.0, 0.0)
        };

        TelemetrySnapshot {
            lens_status: self.lens_status,
            active_main_lens: self.active_main_lens,
            recommended_main_lens: self.recommended_main_lens,
            stream_mode: self.stream_mode,
            has_target: self.has_target,
            target_class_id: self.target_class_id,
            target_box_main: main_box,
            target_box_uw: self.uw_kf.current_bbox(),
            distance_m: self.last_distance_m,
            depth_source: self.last_depth_source,
            speed_mps: self.last_speed_mps,
            azimuth_deg: az,
            elevation_deg: el,
            confidence: self.last_confidence,
            lens_fps: self.lens_fps,
            inference_latency_ms: self.last_infer_ms,
            jni_latency_ms: self.last_jni_ms,
            dropped_frames: self.dropped_frames,
            thermal_status: self.thermal_status,
            trail: self.trail.iter().copied().collect(),
            candidates: self.latest_candidates.iter().take(MAX_CANDIDATE_DETECTIONS).copied().collect(),
        }
    }
}
