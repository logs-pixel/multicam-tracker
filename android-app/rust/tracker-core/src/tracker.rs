use std::collections::VecDeque;
use std::time::Instant;

use rayon::prelude::*;

use crate::calibration::MultiCamCalibration;
use crate::depth::HybridDepthEstimator;
use crate::kalman::BBoxKalmanFilter;
use crate::reid::AppearanceDescriptor;
use crate::types::{
    BBox, ClassFilter, DepthSource, Detection, FrameMeta, LensCalibration, LensRole,
    TelemetrySnapshot, TrackStatus, TrailPoint, MAX_CANDIDATE_DETECTIONS, MAX_TRAIL_POINTS,
};
use crate::yolo::decode_yolov8_output;
use crate::yuv::{ncc_score, LetterboxInfo, LumaFrame};

const PATCH_SIZE: usize = 16;

pub trait ObjectDetector: Send + Sync {
    fn refine_roi(&self, frame: &LumaFrame, prior: BBox, template: &[f32]) -> Option<(BBox, f32)>;
}

/// YOLO 추론 사이 프레임 보간 + 가려짐 보완용 고속 병렬 NCC 매처
#[derive(Debug, Default)]
pub struct NccTemplateTracker;

impl ObjectDetector for NccTemplateTracker {
    fn refine_roi(&self, frame: &LumaFrame, prior: BBox, template: &[f32]) -> Option<(BBox, f32)> {
        if template.len() != PATCH_SIZE * PATCH_SIZE {
            return None;
        }
        let step_x = (prior.w * 0.16).clamp(0.01, 0.045);
        let step_y = (prior.h * 0.16).clamp(0.01, 0.045);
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
            if score >= 0.44 {
                let conf = ((score - 0.30) / 0.65).clamp(0.15, 0.94);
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
    /// 3개 물리 카메라(UW=0, WIDE=1, TELE=2) 각각의 독립 칼만 필터
    kfs: [BBoxKalmanFilter; 3],
    templates: [Option<Vec<f32>>; 3],
    reid_desc: [Option<AppearanceDescriptor>; 3],
    last_frames: [Option<LumaFrame>; 3],
    lost_frames: [u32; 3],
    last_ts_ns: [i64; 3],

    depth_estimator: HybridDepthEstimator,
    last_main_meta: Option<FrameMeta>,

    /// 최신 YOLOv8 탐지 후보 (메인 화면 기준)
    latest_candidates: Vec<Detection>,
    last_yolo_ts_ns: i64,

    active_main_lens: LensRole,
    recommended_main_lens: LensRole,
    stream_mode: u8,
    thermal_status: u8,
    class_filter: ClassFilter,

    /// 자이로스코프 각속도(rad/s) - 손떨림/패닝 속도 보정용
    gyro_rad_s: [f32; 3],

    has_target: bool,
    target_class_id: i16,

    lens_status: [TrackStatus; 3],
    lens_fps: [f32; 3],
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
            kfs: [
                BBoxKalmanFilter::default(),
                BBoxKalmanFilter::default(),
                BBoxKalmanFilter::default(),
            ],
            templates: [None, None, None],
            reid_desc: [None, None, None],
            last_frames: [None, None, None],
            lost_frames: [0; 3],
            last_ts_ns: [0; 3],
            depth_estimator: HybridDepthEstimator::new(1.65),
            last_main_meta: None,
            latest_candidates: Vec::with_capacity(MAX_CANDIDATE_DETECTIONS),
            last_yolo_ts_ns: 0,
            active_main_lens: LensRole::Wide,
            recommended_main_lens: LensRole::Wide,
            stream_mode: 4,
            thermal_status: 0,
            class_filter: ClassFilter::All,
            gyro_rad_s: [0.0; 3],
            has_target: false,
            target_class_id: -1,
            lens_status: [TrackStatus::Standby; 3],
            lens_fps: [0.0; 3],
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
        self.active_main_lens = active_main;
    }

    pub fn set_thermal_status(&mut self, status: u8) {
        self.thermal_status = status;
    }

    pub fn set_class_filter(&mut self, filter_code: u8) {
        self.class_filter = ClassFilter::from_u8(filter_code);
    }

    pub fn set_gyro(&mut self, gx: f32, gy: f32, gz: f32) {
        self.gyro_rad_s = [gx, gy, gz];
    }

    /// 사용자가 메인 프리뷰를 터치 -> 가장 가까운 YOLO 탐지 박스에 자동 스냅(Lock-on)하고 3개 렌즈 모두 초기화
    pub fn set_target_tap(&mut self, norm_x: f32, norm_y: f32) {
        let tx = norm_x.clamp(0.04, 0.96);
        let ty = norm_y.clamp(0.04, 0.96);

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
                self.latest_candidates
                    .iter()
                    .min_by(|a, b| {
                        let da = (a.bbox.cx - tx).hypot(a.bbox.cy - ty);
                        let db = (b.bbox.cx - tx).hypot(b.bbox.cy - ty);
                        da.total_cmp(&db)
                    })
                    .filter(|d| (d.bbox.cx - tx).hypot(d.bbox.cy - ty) < 0.15)
                    .copied()
            });

        let (main_box, cls_id, init_conf) = if let Some(det) = matched_det {
            (det.bbox, det.class_id, det.confidence)
        } else {
            (BBox { cx: tx, cy: ty, w: 0.18, h: 0.22 }.clamped(), -1, 0.75)
        };

        self.target_class_id = cls_id;
        self.depth_estimator.reset();
        self.depth_estimator.set_class_id(cls_id);
        self.last_confidence = init_conf;

        let init_depth = if self.last_distance_m > 0.5 { self.last_distance_m } else { 3.5 };
        let main_role = self.active_main_lens;

        for role in [LensRole::UltraWide, LensRole::Wide, LensRole::Tele] {
            let idx = role.index();
            let projected = self
                .calibration
                .project_bbox(main_role, role, main_box, init_depth)
                .unwrap_or(BBox { cx: 0.5, cy: 0.5, w: 0.14, h: 0.16 });
            self.kfs[idx].reset(projected);
            self.lost_frames[idx] = 0;

            if let Some(ref f) = self.last_frames[idx] {
                self.templates[idx] =
                    Some(f.extract_patch(projected.cx, projected.cy, projected.w, projected.h, PATCH_SIZE));
                self.reid_desc[idx] =
                    Some(AppearanceDescriptor::extract(f, projected.cx, projected.cy, projected.w, projected.h));
            } else {
                self.templates[idx] = None;
                self.reid_desc[idx] = None;
            }
        }

        self.has_target = true;
        self.trail.clear();
        self.trail.push_back(TrailPoint { x: main_box.cx, y: main_box.cy });
    }

    pub fn clear_target(&mut self) {
        self.has_target = false;
        self.target_class_id = -1;
        for i in 0..3 {
            self.kfs[i].clear();
            self.templates[i] = None;
            self.reid_desc[i] = None;
            self.lost_frames[i] = 0;
            self.lens_status[i] = TrackStatus::Standby;
        }
        self.depth_estimator.reset();
        self.trail.clear();
        self.last_confidence = 0.0;
        self.last_distance_m = 0.0;
        self.last_speed_mps = 0.0;
        self.last_depth_source = DepthSource::None;
    }

    /// ONNX Runtime YOLOv8n(640x640) 출력 디코딩 + ByteTrack 2단계(High/Low conf) + Re-ID 매칭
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

        // ByteTrack을 위해 낮은 임계값(0.16)까지 디코딩한 뒤 High(>=0.38) / Low(0.16..0.38)로 분리
        let all_dets: Vec<Detection> = decode_yolov8_output(raw_output, letterbox, 0.16, 0.45, 24)
            .into_iter()
            .filter(|d| self.class_filter.allows(d.class_id))
            .collect();

        let high_dets: Vec<Detection> = all_dets.iter().copied().filter(|d| d.confidence >= 0.35).collect();
        let low_dets: Vec<Detection> = all_dets.iter().copied().filter(|d| d.confidence < 0.35).collect();

        let dt = if self.last_yolo_ts_ns > 0 && timestamp_ns > self.last_yolo_ts_ns {
            ((timestamp_ns - self.last_yolo_ts_ns) as f32 / 1e9).clamp(0.015, 0.3)
        } else {
            0.05
        };
        self.last_yolo_ts_ns = timestamp_ns;

        // 메인 출력 렌즈(또는 2-스트림 UW 투영)의 후보 박스를 HUD용으로 갱신
        if role == self.active_main_lens {
            self.latest_candidates = high_dets.iter().take(MAX_CANDIDATE_DETECTIONS).copied().collect();
        } else if role == LensRole::UltraWide && self.stream_mode <= 2 {
            let depth_hint = if self.last_distance_m > 0.5 { self.last_distance_m } else { 3.5 };
            self.latest_candidates = high_dets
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

        if !self.has_target {
            return;
        }

        let idx = role.index();
        let pred = self.kfs[idx].predict(dt);

        // ByteTrack 1단계: High-conf 매칭 -> 실패 시 2단계: Low-conf + Re-ID 복구 매칭
        let matched = self
            .match_with_reid(idx, &high_dets, pred, 0.32)
            .or_else(|| self.match_with_reid(idx, &low_dets, pred, 0.42));

        if let Some(best) = matched {
            let updated = self.kfs[idx].update(best.bbox, best.confidence);
            self.lost_frames[idx] = 0;
            self.last_confidence = (self.last_confidence * 0.3 + best.confidence * 0.7).clamp(0.0, 0.99);
            if self.target_class_id < 0 {
                self.target_class_id = best.class_id;
                self.depth_estimator.set_class_id(best.class_id);
            }
            self.lens_status[idx] = if role == LensRole::UltraWide {
                TrackStatus::Locked
            } else {
                TrackStatus::Assist
            };

            if let Some(ref f) = self.last_frames[idx] {
                self.templates[idx] = Some(f.extract_patch(
                    updated.cx, updated.cy, updated.w, updated.h, PATCH_SIZE,
                ));
                let fresh_reid = AppearanceDescriptor::extract(f, updated.cx, updated.cy, updated.w, updated.h);
                if let Some(ref mut prev) = self.reid_desc[idx] {
                    prev.blend_update(&fresh_reid, 0.12);
                } else {
                    self.reid_desc[idx] = Some(fresh_reid);
                }
            }

            if role == self.active_main_lens {
                self.push_trail(updated);
            }

            // 교차 렌즈 동기화: 현재 렌즈의 고신뢰도 Lock 결과를 놓친 다른 렌즈로 투영 보정
            let depth_hint = if self.last_distance_m > 0.5 { self.last_distance_m } else { 3.5 };
            for other in [LensRole::UltraWide, LensRole::Wide, LensRole::Tele] {
                if other == role {
                    continue;
                }
                let o_idx = other.index();
                if self.lost_frames[o_idx] > 3 || !self.kfs[o_idx].is_initialized() {
                    if let Some(proj) = self.calibration.project_bbox(role, other, updated, depth_hint) {
                        self.kfs[o_idx].update(proj, best.confidence * 0.6);
                        if other == self.active_main_lens {
                            self.push_trail(proj);
                        }
                    }
                }
            }
        }

        self.refresh_tricam_depth_and_speed(dt);
        self.update_lens_recommendation();
    }

    fn match_with_reid(
        &self,
        lens_idx: usize,
        dets: &[Detection],
        pred: BBox,
        min_score: f32,
    ) -> Option<Detection> {
        let mut best: Option<(Detection, f32)> = None;
        let frame_opt = self.last_frames[lens_idx].as_ref();
        let ref_reid = self.reid_desc[lens_idx].as_ref();

        for &d in dets {
            let class_bonus = if self.target_class_id >= 0 && d.class_id == self.target_class_id {
                0.30
            } else if self.target_class_id < 0 {
                0.10
            } else {
                -0.30
            };
            let iou = pred.iou(&d.bbox);
            let center_dist = (pred.cx - d.bbox.cx).hypot(pred.cy - d.bbox.cy);
            if iou < 0.03 && center_dist > 0.28 {
                continue;
            }
            let dist_score = (1.0 - center_dist * 2.8).clamp(0.0, 1.0);

            let reid_sim = match (frame_opt, ref_reid) {
                (Some(f), Some(r)) => {
                    let cand_reid = AppearanceDescriptor::extract(f, d.bbox.cx, d.bbox.cy, d.bbox.w, d.bbox.h);
                    r.similarity(&cand_reid)
                }
                _ => 0.5,
            };

            let total = iou * 0.40 + dist_score * 0.20 + reid_sim * 0.25 + d.confidence * 0.15 + class_bonus;
            if total >= min_score && best.map_or(true, |(_, bs)| total > bs) {
                best = Some((d, total));
            }
        }
        best.map(|(d, _)| d)
    }

    /// 3개 물리 카메라(UW / WIDE / TELE)에서 들어오는 Luma 프레임 고속 처리
    pub fn process_frame(&mut self, meta: FrameMeta, luma: LumaFrame) {
        let start = Instant::now();
        self.frame_counter += 1;
        self.last_jni_ms = meta.jni_latency_ms;

        let idx = meta.role.index();
        let prev_ts = self.last_ts_ns[idx];
        let dt = if prev_ts > 0 && meta.timestamp_ns > prev_ts {
            let dt_s = (meta.timestamp_ns - prev_ts) as f32 / 1e9;
            if dt_s > 0.002 && dt_s < 1.0 {
                let inst_fps = 1.0 / dt_s;
                self.lens_fps[idx] = if self.lens_fps[idx] <= 0.1 {
                    inst_fps
                } else {
                    self.lens_fps[idx] * 0.8 + inst_fps * 0.2
                };
            }
            dt_s.clamp(0.01, 0.2)
        } else {
            0.033
        };
        self.last_ts_ns[idx] = meta.timestamp_ns;

        if meta.role == self.active_main_lens {
            self.last_main_meta = Some(meta);
        }

        if self.thermal_status >= 3 && self.frame_counter % 2 == 0 {
            self.dropped_frames = self.dropped_frames.saturating_add(1);
            return;
        }

        if !self.has_target {
            self.last_frames[idx] = Some(luma);
            self.lens_status[idx] = TrackStatus::Standby;
            return;
        }

        let pred = if self.kfs[idx].is_initialized() {
            self.kfs[idx].predict(dt)
        } else {
            let depth_hint = if self.last_distance_m > 0.5 { self.last_distance_m } else { 3.5 };
            self.calibration
                .project_bbox(
                    LensRole::UltraWide,
                    meta.role,
                    self.kfs[LensRole::UltraWide.index()].current_bbox(),
                    depth_hint,
                )
                .unwrap_or(BBox { cx: 0.5, cy: 0.5, w: 0.16, h: 0.18 })
        };

        if self.templates[idx].is_none() {
            self.templates[idx] = Some(luma.extract_patch(pred.cx, pred.cy, pred.w, pred.h, PATCH_SIZE));
        }

        if let Some(ref tpl) = self.templates[idx] {
            if let Some((matched, conf)) = self.ncc_backup.refine_roi(&luma, pred, tpl) {
                let updated = self.kfs[idx].update(matched, conf * 0.6);
                self.lost_frames[idx] = 0;
                self.lens_status[idx] = if meta.role == LensRole::UltraWide {
                    TrackStatus::Locked
                } else {
                    TrackStatus::Assist
                };
                if meta.role == self.active_main_lens {
                    self.push_trail(updated);
                }
            } else {
                self.lost_frames[idx] += 1;
                // 놓친 경우 UW 추적 좌표로 즉시 재투영 복구
                if meta.role != LensRole::UltraWide && self.lost_frames[LensRole::UltraWide.index()] <= 5 {
                    let depth_hint = if self.last_distance_m > 0.5 { self.last_distance_m } else { 3.5 };
                    if let Some(proj) = self.calibration.project_bbox(
                        LensRole::UltraWide,
                        meta.role,
                        self.kfs[LensRole::UltraWide.index()].current_bbox(),
                        depth_hint,
                    ) {
                        self.kfs[idx].update(proj, 0.35);
                        if meta.role == self.active_main_lens {
                            self.push_trail(proj);
                        }
                    }
                }
                self.lens_status[idx] = if self.lost_frames[idx] > 16 {
                    TrackStatus::Lost
                } else {
                    TrackStatus::Searching
                };
            }
        }

        self.last_frames[idx] = Some(luma);
        self.refresh_tricam_depth_and_speed(dt);
        self.update_lens_recommendation();

        let track_ms = start.elapsed().as_secs_f32() * 1000.0;
        if self.last_infer_ms <= 0.1 {
            self.last_infer_ms = track_ms;
        }
    }

    fn refresh_tricam_depth_and_speed(&mut self, dt_sec: f32) {
        let boxes = [
            if self.kfs[0].is_initialized() && self.lost_frames[0] <= 6 { Some(self.kfs[0].current_bbox()) } else { None },
            if self.kfs[1].is_initialized() && self.lost_frames[1] <= 6 { Some(self.kfs[1].current_bbox()) } else { None },
            if self.kfs[2].is_initialized() && self.lost_frames[2] <= 6 { Some(self.kfs[2].current_bbox()) } else { None },
        ];
        let (dist_m, src, radial_mps) = self.depth_estimator.estimate_tricam(
            &self.calibration,
            boxes,
            self.active_main_lens,
            self.last_main_meta.as_ref(),
            dt_sec,
        );
        self.last_distance_m = dist_m;
        self.last_depth_source = src;

        // 자이로스코프 각속도를 차감해 카메라 손떨림/패닝으로 인한 허위 속도 제거
        let main_idx = self.active_main_lens.index();
        let (vx_norm, vy_norm) = self.kfs[main_idx].velocity_norm_per_sec();
        let lens = self.calibration.lens(self.active_main_lens);
        let omega_x = vx_norm * lens.hfov_deg.to_radians() - self.gyro_rad_s[1] * 0.65;
        let omega_y = vy_norm * lens.vfov_deg.to_radians() - self.gyro_rad_s[0] * 0.65;
        let v_x = omega_x * dist_m;
        let v_y = omega_y * dist_m;
        let speed = (v_x * v_x + v_y * v_y + radial_mps * radial_mps).sqrt();
        self.last_speed_mps = self.last_speed_mps * 0.78 + speed.clamp(0.0, 60.0) * 0.22;
    }

    fn update_lens_recommendation(&mut self) {
        if !self.has_target || !self.calibration.is_configured(LensRole::Tele) {
            self.recommended_main_lens = LensRole::Wide;
            return;
        }
        let main_box = self.kfs[self.active_main_lens.index()].current_bbox();
        let dist = self.last_distance_m;

        match self.active_main_lens {
            LensRole::Wide => {
                if dist >= 7.5 && main_box.w < 0.24 && main_box.h < 0.26 {
                    self.recommended_main_lens = LensRole::Tele;
                } else {
                    self.recommended_main_lens = LensRole::Wide;
                }
            }
            LensRole::Tele => {
                if dist <= 5.0 || main_box.w > 0.65 || main_box.h > 0.70 || self.lost_frames[2] > 10 {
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
        let main_idx = self.active_main_lens.index();
        let main_box = self.kfs[main_idx].current_bbox();
        let (az, el) = if self.has_target {
            self.calibration.target_angles_deg(self.active_main_lens, main_box)
        } else {
            (0.0, 0.0)
        };

        // 0.8초 뒤 예측 위치 (리드 포인트)
        let (vx, vy) = self.kfs[main_idx].velocity_norm_per_sec();
        let lead = TrailPoint {
            x: (main_box.cx + vx * 0.8).clamp(0.02, 0.98),
            y: (main_box.cy + vy * 0.8).clamp(0.02, 0.98),
        };

        // 활성 카메라 수 (최근 FPS가 1 이상인 물리 렌즈 개수)
        let active_cams = self.lens_fps.iter().filter(|&&f| f >= 1.0).count() as u8;

        TelemetrySnapshot {
            lens_status: self.lens_status,
            active_main_lens: self.active_main_lens,
            recommended_main_lens: self.recommended_main_lens,
            stream_mode: self.stream_mode,
            has_target: self.has_target,
            target_class_id: self.target_class_id,
            target_box_main: main_box,
            target_box_uw: self.kfs[LensRole::UltraWide.index()].current_bbox(),
            predicted_lead_pt: lead,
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
            active_cam_count: active_cams,
            trail: self.trail.iter().copied().collect(),
            candidates: self.latest_candidates.iter().take(MAX_CANDIDATE_DETECTIONS).copied().collect(),
        }
    }
}
