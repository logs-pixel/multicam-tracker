use std::collections::VecDeque;
use std::time::Instant;

use rayon::prelude::*;

use crate::calibration::MultiCamCalibration;
use crate::depth::HybridDepthEstimator;
use crate::kalman::BBoxKalmanFilter;
use crate::reid::AppearanceDescriptor;
use crate::types::{
    BBox, ClassFilter, DepthSource, Detection, FrameMeta, LensCalibration, LensRole,
    LockedTargetSnapshot, TelemetrySnapshot, TrackStatus, TrailPoint, MAX_CANDIDATE_DETECTIONS,
    MAX_LOCKED_TARGETS, MAX_TRAIL_POINTS,
};
use crate::yolo::{coco_reference_height_m, decode_yolov8_output};
use crate::yuv::{ncc_score, LetterboxInfo, LumaFrame};

const PATCH_SIZE: usize = 16;

fn ncc_refine(frame: &LumaFrame, prior: BBox, template: &[f32]) -> Option<(BBox, f32)> {
    if template.len() != PATCH_SIZE * PATCH_SIZE {
        return None;
    }
    let step_x = (prior.w * 0.15).clamp(0.01, 0.04);
    let step_y = (prior.h * 0.15).clamp(0.01, 0.04);
    // 3x3 초고속 병렬 탐색 (프레임당 < 1.2ms)
    let offsets: [(i32, i32); 9] = [
        (-1, -1), (0, -1), (1, -1),
        (-1,  0), (0,  0), (1,  0),
        (-1,  1), (0,  1), (1,  1),
    ];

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
        if score >= 0.46 {
            let conf = ((score - 0.30) / 0.65).clamp(0.15, 0.94);
            Some((b, conf))
        } else {
            None
        }
    })
}

/// 개별 잠금 타겟 슬롯 (#1 ~ #4)
struct TargetSlot {
    slot_id: u8,
    class_id: i16,
    kfs: [BBoxKalmanFilter; 3],
    templates: [Option<Vec<f32>>; 3],
    reid_desc: [Option<AppearanceDescriptor>; 3],
    lost_frames: [u32; 3],
    depth_estimator: HybridDepthEstimator,
    distance_m: f32,
    depth_source: DepthSource,
    speed_mps: f32,
    confidence: f32,
    trail: VecDeque<TrailPoint>,
}

impl TargetSlot {
    fn new(slot_id: u8, class_id: i16, init_conf: f32) -> Self {
        let mut est = HybridDepthEstimator::new(1.65);
        est.set_class_id(class_id);
        Self {
            slot_id,
            class_id,
            kfs: [
                BBoxKalmanFilter::default(),
                BBoxKalmanFilter::default(),
                BBoxKalmanFilter::default(),
            ],
            templates: [None, None, None],
            reid_desc: [None, None, None],
            lost_frames: [0; 3],
            depth_estimator: est,
            distance_m: 0.0,
            depth_source: DepthSource::None,
            speed_mps: 0.0,
            confidence: init_conf,
            trail: VecDeque::with_capacity(MAX_TRAIL_POINTS),
        }
    }

    fn push_trail(&mut self, bbox: BBox) {
        if self.trail.len() >= MAX_TRAIL_POINTS {
            self.trail.pop_front();
        }
        self.trail.push_back(TrailPoint { x: bbox.cx, y: bbox.cy });
    }
}

pub struct MultiCamTrackerEngine {
    calibration: MultiCamCalibration,
    targets: Vec<TargetSlot>,
    last_frames: [Option<LumaFrame>; 3],
    last_ts_ns: [i64; 3],
    last_main_meta: Option<FrameMeta>,

    latest_candidates: Vec<Detection>,
    last_yolo_ts_ns: i64,

    active_main_lens: LensRole,
    recommended_main_lens: LensRole,
    stream_mode: u8,
    thermal_status: u8,
    class_filter: ClassFilter,
    gyro_rad_s: [f32; 3],

    lens_status: [TrackStatus; 3],
    lens_fps: [f32; 3],
    last_infer_ms: f32,
    last_jni_ms: f32,
    dropped_frames: u32,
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
            targets: Vec::with_capacity(MAX_LOCKED_TARGETS),
            last_frames: [None, None, None],
            last_ts_ns: [0; 3],
            last_main_meta: None,
            latest_candidates: Vec::with_capacity(MAX_CANDIDATE_DETECTIONS),
            last_yolo_ts_ns: 0,
            active_main_lens: LensRole::Wide,
            recommended_main_lens: LensRole::Wide,
            stream_mode: 4,
            thermal_status: 0,
            class_filter: ClassFilter::All,
            gyro_rad_s: [0.0; 3],
            lens_status: [TrackStatus::Standby; 3],
            lens_fps: [0.0; 3],
            last_infer_ms: 0.0,
            last_jni_ms: 0.0,
            dropped_frames: 0,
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

    /// 다중 타겟 토글 터치:
    /// - 이미 잠긴 타겟 박스를 다시 터치하면 해당 타겟만 개별 해제
    /// - 새 위치/객체를 터치하면 #1~#4 빈 슬롯에 추가 잠금 (최대 4개 동시 추적)
    pub fn set_target_tap(&mut self, norm_x: f32, norm_y: f32) {
        let tx = norm_x.clamp(0.04, 0.96);
        let ty = norm_y.clamp(0.04, 0.96);
        let main_idx = self.active_main_lens.index();

        // 1) 이미 잠긴 타겟을 터치했는지 확인 -> 해당 타겟만 해제
        if let Some(pos) = self.targets.iter().position(|t| {
            t.kfs[main_idx].is_initialized() && t.kfs[main_idx].current_bbox().contains_point(tx, ty)
        }) {
            self.targets.remove(pos);
            if self.targets.is_empty() {
                self.lens_status = [TrackStatus::Standby; 3];
            }
            return;
        }

        // 2) 최대 4개 도달 시 가장 오래된 슬롯 교체
        if self.targets.len() >= MAX_LOCKED_TARGETS {
            self.targets.remove(0);
        }

        // 사용 가능한 최소 슬롯 번호 (1..=4) 할당
        let slot_id = (1..=MAX_LOCKED_TARGETS as u8)
            .find(|id| !self.targets.iter().any(|t| t.slot_id == *id))
            .unwrap_or(1);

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
                    .filter(|d| (d.bbox.cx - tx).hypot(d.bbox.cy - ty) < 0.14)
                    .copied()
            });

        let (main_box, cls_id, init_conf, init_dist) = if let Some(det) = matched_det {
            (
                det.bbox,
                det.class_id,
                det.confidence,
                if det.distance_m > 0.4 { det.distance_m } else { 3.5 },
            )
        } else {
            (BBox { cx: tx, cy: ty, w: 0.16, h: 0.20 }.clamped(), -1, 0.75, 3.5)
        };

        let mut slot = TargetSlot::new(slot_id, cls_id, init_conf);
        slot.distance_m = init_dist;
        let main_role = self.active_main_lens;

        for role in [LensRole::UltraWide, LensRole::Wide, LensRole::Tele] {
            let idx = role.index();
            let projected = self
                .calibration
                .project_bbox(main_role, role, main_box, init_dist)
                .unwrap_or(BBox { cx: 0.5, cy: 0.5, w: 0.14, h: 0.16 });
            slot.kfs[idx].reset(projected);
            slot.lost_frames[idx] = 0;

            if let Some(ref f) = self.last_frames[idx] {
                slot.templates[idx] =
                    Some(f.extract_patch(projected.cx, projected.cy, projected.w, projected.h, PATCH_SIZE));
                slot.reid_desc[idx] =
                    Some(AppearanceDescriptor::extract(f, projected.cx, projected.cy, projected.w, projected.h));
            }
        }
        slot.push_trail(main_box);
        self.targets.push(slot);
    }

    pub fn clear_target(&mut self) {
        self.targets.clear();
        self.lens_status = [TrackStatus::Standby; 3];
    }

    fn estimate_candidate_3d(&self, role: LensRole, det: &mut Detection) {
        let lens = self.calibration.lens(role);
        let eff_sensor_h = if lens.sensor_orientation % 180 == 90 {
            lens.sensor_width_mm
        } else {
            lens.sensor_height_mm
        };
        let ref_h = if det.class_id >= 0 {
            coco_reference_height_m(det.class_id)
        } else {
            1.20
        };
        let img_h_mm = (det.bbox.h * eff_sensor_h).max(0.05);
        det.distance_m = ((lens.focal_length_mm * ref_h) / img_h_mm).clamp(0.4, 80.0);
        let (az, _) = self.calibration.target_angles_deg(role, det.bbox);
        det.azimuth_deg = az;
    }

    /// YOLOv8n (416x416) 고속 디코딩 + 다중 타겟 ByteTrack/Re-ID 1:1 할당 + 리얼리티뷰 3D 좌표 계산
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
            self.last_infer_ms * 0.65 + infer_ms * 0.35
        };

        let mut all_dets: Vec<Detection> = decode_yolov8_output(raw_output, letterbox, 0.18, 0.45, 24)
            .into_iter()
            .filter(|d| self.class_filter.allows(d.class_id))
            .collect();

        for d in &mut all_dets {
            self.estimate_candidate_3d(role, d);
        }

        let high_dets: Vec<Detection> = all_dets.iter().copied().filter(|d| d.confidence >= 0.35).collect();
        let low_dets: Vec<Detection> = all_dets.iter().copied().filter(|d| d.confidence < 0.35).collect();

        let dt = if self.last_yolo_ts_ns > 0 && timestamp_ns > self.last_yolo_ts_ns {
            ((timestamp_ns - self.last_yolo_ts_ns) as f32 / 1e9).clamp(0.012, 0.25)
        } else {
            0.033
        };
        self.last_yolo_ts_ns = timestamp_ns;

        if role == self.active_main_lens {
            self.latest_candidates = high_dets.iter().take(MAX_CANDIDATE_DETECTIONS).copied().collect();
        } else if role == LensRole::UltraWide && self.stream_mode <= 2 {
            let mut projected_list = Vec::with_capacity(MAX_CANDIDATE_DETECTIONS);
            for d in high_dets.iter().take(MAX_CANDIDATE_DETECTIONS) {
                if let Some(proj) = self.calibration.project_bbox(
                    LensRole::UltraWide,
                    self.active_main_lens,
                    d.bbox,
                    d.distance_m.max(1.5),
                ) {
                    let mut pd = Detection {
                        bbox: proj,
                        class_id: d.class_id,
                        confidence: d.confidence,
                        distance_m: d.distance_m,
                        azimuth_deg: d.azimuth_deg,
                    };
                    self.estimate_candidate_3d(self.active_main_lens, &mut pd);
                    projected_list.push(pd);
                }
            }
            self.latest_candidates = projected_list;
        }

        if self.targets.is_empty() {
            return;
        }

        let idx = role.index();
        let mut used_high = vec![false; high_dets.len()];
        let mut used_low = vec![false; low_dets.len()];

        for t_i in 0..self.targets.len() {
            let pred = self.targets[t_i].kfs[idx].predict(dt);

            let matched = Self::match_slot_with_reid(
                &self.targets[t_i],
                self.last_frames[idx].as_ref(),
                idx,
                &high_dets,
                &mut used_high,
                pred,
                0.30,
            )
            .or_else(|| {
                Self::match_slot_with_reid(
                    &self.targets[t_i],
                    self.last_frames[idx].as_ref(),
                    idx,
                    &low_dets,
                    &mut used_low,
                    pred,
                    0.42,
                )
            });

            if let Some(best) = matched {
                let slot = &mut self.targets[t_i];
                let updated = slot.kfs[idx].update(best.bbox, best.confidence);
                slot.lost_frames[idx] = 0;
                slot.confidence = (slot.confidence * 0.3 + best.confidence * 0.7).clamp(0.0, 0.99);
                if slot.class_id < 0 {
                    slot.class_id = best.class_id;
                    slot.depth_estimator.set_class_id(best.class_id);
                }

                if let Some(ref f) = self.last_frames[idx] {
                    slot.templates[idx] =
                        Some(f.extract_patch(updated.cx, updated.cy, updated.w, updated.h, PATCH_SIZE));
                    let fresh_reid = AppearanceDescriptor::extract(f, updated.cx, updated.cy, updated.w, updated.h);
                    if let Some(ref mut prev) = slot.reid_desc[idx] {
                        prev.blend_update(&fresh_reid, 0.14);
                    } else {
                        slot.reid_desc[idx] = Some(fresh_reid);
                    }
                }

                if role == self.active_main_lens {
                    slot.push_trail(updated);
                }

                // 교차 렌즈 동기화
                let depth_hint = if slot.distance_m > 0.5 { slot.distance_m } else { 3.5 };
                for other in [LensRole::UltraWide, LensRole::Wide, LensRole::Tele] {
                    if other == role {
                        continue;
                    }
                    let o_idx = other.index();
                    if slot.lost_frames[o_idx] > 3 || !slot.kfs[o_idx].is_initialized() {
                        if let Some(proj) = self.calibration.project_bbox(role, other, updated, depth_hint) {
                            slot.kfs[o_idx].update(proj, best.confidence * 0.6);
                        }
                    }
                }
            }
        }

        self.refresh_all_targets_depth_and_status(dt);
    }

    fn match_slot_with_reid(
        slot: &TargetSlot,
        frame_opt: Option<&LumaFrame>,
        lens_idx: usize,
        dets: &[Detection],
        used: &mut [bool],
        pred: BBox,
        min_score: f32,
    ) -> Option<Detection> {
        let mut best: Option<(usize, Detection, f32)> = None;
        let ref_reid = slot.reid_desc[lens_idx].as_ref();

        for (i, &d) in dets.iter().enumerate() {
            if used[i] {
                continue;
            }
            let class_bonus = if slot.class_id >= 0 && d.class_id == slot.class_id {
                0.30
            } else if slot.class_id < 0 {
                0.10
            } else {
                -0.30
            };
            let iou = pred.iou(&d.bbox);
            let center_dist = (pred.cx - d.bbox.cx).hypot(pred.cy - d.bbox.cy);
            if iou < 0.03 && center_dist > 0.26 {
                continue;
            }
            let dist_score = (1.0 - center_dist * 3.0).clamp(0.0, 1.0);
            let reid_sim = match (frame_opt, ref_reid) {
                (Some(f), Some(r)) => {
                    let cand_reid = AppearanceDescriptor::extract(f, d.bbox.cx, d.bbox.cy, d.bbox.w, d.bbox.h);
                    r.similarity(&cand_reid)
                }
                _ => 0.5,
            };

            let total = iou * 0.42 + dist_score * 0.20 + reid_sim * 0.23 + d.confidence * 0.15 + class_bonus;
            if total >= min_score && best.map_or(true, |(_, _, bs)| total > bs) {
                best = Some((i, d, total));
            }
        }

        if let Some((i, d, _)) = best {
            used[i] = true;
            Some(d)
        } else {
            None
        }
    }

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

        if self.targets.is_empty() {
            self.last_frames[idx] = Some(luma);
            self.lens_status[idx] = TrackStatus::Standby;
            return;
        }

        for slot in &mut self.targets {
            let pred = if slot.kfs[idx].is_initialized() {
                slot.kfs[idx].predict(dt)
            } else {
                let depth_hint = if slot.distance_m > 0.5 { slot.distance_m } else { 3.5 };
                self.calibration
                    .project_bbox(
                        LensRole::UltraWide,
                        meta.role,
                        slot.kfs[LensRole::UltraWide.index()].current_bbox(),
                        depth_hint,
                    )
                    .unwrap_or(BBox { cx: 0.5, cy: 0.5, w: 0.14, h: 0.16 })
            };

            if slot.templates[idx].is_none() {
                slot.templates[idx] = Some(luma.extract_patch(pred.cx, pred.cy, pred.w, pred.h, PATCH_SIZE));
            }

            if let Some(ref tpl) = slot.templates[idx] {
                if let Some((matched, conf)) = ncc_refine(&luma, pred, tpl) {
                    let updated = slot.kfs[idx].update(matched, conf * 0.55);
                    slot.lost_frames[idx] = 0;
                    if meta.role == self.active_main_lens {
                        slot.push_trail(updated);
                    }
                } else {
                    slot.lost_frames[idx] += 1;
                    if meta.role != LensRole::UltraWide && slot.lost_frames[LensRole::UltraWide.index()] <= 5 {
                        let depth_hint = if slot.distance_m > 0.5 { slot.distance_m } else { 3.5 };
                        if let Some(proj) = self.calibration.project_bbox(
                            LensRole::UltraWide,
                            meta.role,
                            slot.kfs[LensRole::UltraWide.index()].current_bbox(),
                            depth_hint,
                        ) {
                            slot.kfs[idx].update(proj, 0.35);
                        }
                    }
                }
            }
        }

        self.last_frames[idx] = Some(luma);
        self.refresh_all_targets_depth_and_status(dt);

        let track_ms = start.elapsed().as_secs_f32() * 1000.0;
        if self.last_infer_ms <= 0.1 {
            self.last_infer_ms = track_ms;
        }
    }

    fn refresh_all_targets_depth_and_status(&mut self, dt_sec: f32) {
        let main_idx = self.active_main_lens.index();
        let lens = *self.calibration.lens(self.active_main_lens);

        for slot in &mut self.targets {
            let boxes = [
                if slot.kfs[0].is_initialized() && slot.lost_frames[0] <= 6 { Some(slot.kfs[0].current_bbox()) } else { None },
                if slot.kfs[1].is_initialized() && slot.lost_frames[1] <= 6 { Some(slot.kfs[1].current_bbox()) } else { None },
                if slot.kfs[2].is_initialized() && slot.lost_frames[2] <= 6 { Some(slot.kfs[2].current_bbox()) } else { None },
            ];
            let (dist_m, src, radial_mps) = slot.depth_estimator.estimate_tricam(
                &self.calibration,
                boxes,
                self.active_main_lens,
                self.last_main_meta.as_ref(),
                dt_sec,
            );
            slot.distance_m = dist_m;
            slot.depth_source = src;

            let (vx_norm, vy_norm) = slot.kfs[main_idx].velocity_norm_per_sec();
            let omega_x = vx_norm * lens.hfov_deg.to_radians() - self.gyro_rad_s[1] * 0.65;
            let omega_y = vy_norm * lens.vfov_deg.to_radians() - self.gyro_rad_s[0] * 0.65;
            let v_x = omega_x * dist_m;
            let v_y = omega_y * dist_m;
            let speed = (v_x * v_x + v_y * v_y + radial_mps * radial_mps).sqrt();
            slot.speed_mps = slot.speed_mps * 0.78 + speed.clamp(0.0, 60.0) * 0.22;
        }

        // 렌즈별 상태 갱신 (최소 하나의 타겟이라도 추적 중이면 LOCKED/ASSIST)
        for role in [LensRole::UltraWide, LensRole::Wide, LensRole::Tele] {
            let i = role.index();
            if self.targets.is_empty() {
                self.lens_status[i] = TrackStatus::Standby;
            } else if self.targets.iter().any(|t| t.lost_frames[i] <= 3) {
                self.lens_status[i] = if role == self.active_main_lens {
                    TrackStatus::Locked
                } else {
                    TrackStatus::Assist
                };
            } else if self.targets.iter().any(|t| t.lost_frames[i] <= 16) {
                self.lens_status[i] = TrackStatus::Searching;
            } else {
                self.lens_status[i] = TrackStatus::Lost;
            }
        }

        // 주 타겟(#1) 기준 자동 렌즈 추천
        if let Some(primary) = self.targets.first() {
            if self.calibration.is_configured(LensRole::Tele) {
                let b = primary.kfs[main_idx].current_bbox();
                let dist = primary.distance_m;
                self.recommended_main_lens = match self.active_main_lens {
                    LensRole::Wide if dist >= 7.5 && b.w < 0.24 && b.h < 0.26 => LensRole::Tele,
                    LensRole::Tele if dist <= 5.0 || b.w > 0.65 || primary.lost_frames[2] > 10 => LensRole::Wide,
                    other => other,
                };
            }
        }
    }

    pub fn snapshot(&self) -> TelemetrySnapshot {
        let main_idx = self.active_main_lens.index();
        let active_cams = self.lens_fps.iter().filter(|&&f| f >= 1.0).count() as u8;

        let targets: Vec<LockedTargetSnapshot> = self
            .targets
            .iter()
            .take(MAX_LOCKED_TARGETS)
            .map(|slot| {
                let main_box = slot.kfs[main_idx].current_bbox();
                let (az, el) = self.calibration.target_angles_deg(self.active_main_lens, main_box);
                LockedTargetSnapshot {
                    slot_id: slot.slot_id,
                    class_id: slot.class_id,
                    bbox_main: main_box,
                    distance_m: slot.distance_m,
                    speed_mps: slot.speed_mps,
                    azimuth_deg: az,
                    elevation_deg: el,
                    confidence: slot.confidence,
                    depth_source: slot.depth_source as u8,
                }
            })
            .collect();

        let primary_trail = self
            .targets
            .first()
            .map(|t| t.trail.iter().copied().collect())
            .unwrap_or_default();

        TelemetrySnapshot {
            lens_status: self.lens_status,
            active_main_lens: self.active_main_lens,
            recommended_main_lens: self.recommended_main_lens,
            stream_mode: self.stream_mode,
            thermal_status: self.thermal_status,
            active_cam_count: active_cams,
            dropped_frames: self.dropped_frames,
            lens_fps: self.lens_fps,
            inference_latency_ms: self.last_infer_ms,
            jni_latency_ms: self.last_jni_ms,
            targets,
            primary_trail,
            candidates: self.latest_candidates.iter().take(MAX_CANDIDATE_DETECTIONS).copied().collect(),
        }
    }
}
