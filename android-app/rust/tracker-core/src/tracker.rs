use std::collections::VecDeque;
use std::time::Instant;

use rayon::prelude::*;

use crate::calibration::MultiCamCalibration;
use crate::depth::HybridDepthEstimator;
use crate::kalman::BBoxKalmanFilter;
use crate::types::{
    BBox, DepthSource, FrameMeta, LensCalibration, LensRole, TelemetrySnapshot, TrackStatus,
    TrailPoint, MAX_TRAIL_POINTS,
};
use crate::yuv::{ncc_score, LumaFrame};

const PATCH_SIZE: usize = 16;

/// 추후 ONNX Runtime(YOLOv8n/v11n) 또는 tract 모델로 교체 가능한 탐지기 트레이트
pub trait ObjectDetector: Send + Sync {
    fn refine_roi(&self, frame: &LumaFrame, prior: BBox, template: &[f32]) -> Option<(BBox, f32)>;
}

/// 기본 내장 초경량 병렬 NCC 템플릿 매처 (별도 모델 파일 없이 즉시 동작)
#[derive(Debug, Default)]
pub struct NccTemplateTracker;

impl ObjectDetector for NccTemplateTracker {
    fn refine_roi(&self, frame: &LumaFrame, prior: BBox, template: &[f32]) -> Option<(BBox, f32)> {
        if template.len() != PATCH_SIZE * PATCH_SIZE {
            return None;
        }
        // 예측 위치 주변 7x7 격자 탐색 (rayon 병렬 평가)
        let step_x = (prior.w * 0.22).clamp(0.015, 0.06);
        let step_y = (prior.h * 0.22).clamp(0.015, 0.06);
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
            // NCC 0.35 이상을 유효 매칭으로 간주, 0..1 신뢰도로 정규화
            if score >= 0.35 {
                let conf = ((score - 0.25) / 0.70).clamp(0.1, 0.99);
                Some((b, conf))
            } else {
                None
            }
        })
    }
}

pub struct MultiCamTrackerEngine {
    calibration: MultiCamCalibration,
    detector: Box<dyn ObjectDetector>,
    uw_kf: BBoxKalmanFilter,
    aux_kf: BBoxKalmanFilter,
    depth_estimator: HybridDepthEstimator,

    uw_template: Option<Vec<f32>>,
    aux_template: Option<Vec<f32>>,
    last_uw_frame: Option<LumaFrame>,
    last_aux_frame: Option<LumaFrame>,
    last_main_meta: Option<FrameMeta>,

    active_main_lens: LensRole,
    recommended_main_lens: LensRole,
    stream_mode: u8,
    thermal_status: u8,

    has_target: bool,
    uw_lost_frames: u32,
    aux_lost_frames: u32,
    last_uw_ts_ns: i64,
    last_aux_ts_ns: i64,

    // 텔레메트리 지표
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
            detector: Box::new(NccTemplateTracker),
            uw_kf: BBoxKalmanFilter::default(),
            aux_kf: BBoxKalmanFilter::default(),
            depth_estimator: HybridDepthEstimator::new(1.65),
            uw_template: None,
            aux_template: None,
            last_uw_frame: None,
            last_aux_frame: None,
            last_main_meta: None,
            active_main_lens: LensRole::Wide,
            recommended_main_lens: LensRole::Wide,
            stream_mode: 3,
            thermal_status: 0,
            has_target: false,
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

    /// 사용자가 메인 프리뷰(active_main_lens)를 터치해 타겟 지정
    pub fn set_target_tap(&mut self, norm_x: f32, norm_y: f32) {
        let main_box = BBox {
            cx: norm_x.clamp(0.08, 0.92),
            cy: norm_y.clamp(0.08, 0.92),
            w: 0.18,
            h: 0.22,
        }
        .clamped();

        let init_depth = if self.last_distance_m > 0.5 { self.last_distance_m } else { 4.0 };
        let uw_box = self
            .calibration
            .project_bbox(self.active_main_lens, LensRole::UltraWide, main_box, init_depth)
            .unwrap_or(BBox { cx: 0.5, cy: 0.5, w: 0.12, h: 0.14 });

        self.uw_kf.reset(uw_box);
        self.aux_kf.reset(main_box);
        self.depth_estimator.reset();
        self.has_target = true;
        self.uw_lost_frames = 0;
        self.aux_lost_frames = 0;
        self.trail.clear();
        self.trail.push_back(TrailPoint { x: main_box.cx, y: main_box.cy });

        // 최신 프레임이 있다면 즉시 템플릿 추출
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

    /// JNI로부터 프레임 수신 및 추적/핸드오버/거리 추정 갱신
    pub fn process_frame(&mut self, meta: FrameMeta, luma: LumaFrame) {
        let start = Instant::now();
        self.frame_counter += 1;
        self.last_jni_ms = meta.jni_latency_ms;

        // 렌즈별 입력 FPS EMA 갱신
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

        // 발열 심각(SEVERE=3 이상) 시 짝수 프레임 스킵해 발열 억제
        if self.thermal_status >= 3 && self.frame_counter % 2 == 0 {
            self.dropped_frames = self.dropped_frames.saturating_add(1);
            return;
        }

        match meta.role {
            LensRole::UltraWide => self.handle_uw_frame(meta, luma),
            LensRole::Wide | LensRole::Tele => self.handle_aux_frame(meta, luma),
        }

        self.update_lens_recommendation();
        self.last_infer_ms = start.elapsed().as_secs_f32() * 1000.0;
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
            if let Some((matched, conf)) = self.detector.refine_roi(&luma, pred, tpl) {
                let updated = self.uw_kf.update(matched, conf);
                self.uw_lost_frames = 0;
                self.last_confidence = conf;
                self.lens_status[LensRole::UltraWide.index()] = TrackStatus::Locked;

                // 템플릿 완만한 적응 업데이트 (드리프트 방지)
                if conf > 0.65 {
                    let fresh = luma.extract_patch(updated.cx, updated.cy, updated.w, updated.h, PATCH_SIZE);
                    if let Some(ref mut t) = self.uw_template {
                        for (old, new_v) in t.iter_mut().zip(fresh.iter()) {
                            *old = *old * 0.92 + *new_v * 0.08;
                        }
                    }
                }
            } else {
                self.uw_lost_frames += 1;
                self.last_confidence *= 0.85;
                self.lens_status[LensRole::UltraWide.index()] = if self.uw_lost_frames > 15 {
                    TrackStatus::Lost
                } else {
                    TrackStatus::Searching
                };
            }
        }

        // 2-스트림 폴백이거나 보조 캠이 놓친 경우: UW 좌표를 메인 화면에 투영해 즉시 복구
        let uw_box = self.uw_kf.current_bbox();
        if self.stream_mode == 2 || self.aux_lost_frames > 5 {
            let depth_hint = if self.last_distance_m > 0.5 { self.last_distance_m } else { 4.0 };
            if let Some(proj) = self.calibration.project_bbox(
                LensRole::UltraWide,
                self.active_main_lens,
                uw_box,
                depth_hint,
            ) {
                self.aux_kf.update(proj, 0.55);
                self.push_trail(proj);
            }
        }

        // 거리 및 속도 갱신
        let aux_box = if self.aux_kf.is_initialized() && self.aux_lost_frames <= 5 {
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

        // 초광각 추적 좌표를 현재 메인 렌즈로 투영한 prior 결합
        let depth_hint = if self.last_distance_m > 0.5 { self.last_distance_m } else { 4.0 };
        let uw_proj = self.calibration.project_bbox(
            LensRole::UltraWide,
            self.active_main_lens,
            self.uw_kf.current_bbox(),
            depth_hint,
        );

        let pred = if self.aux_kf.is_initialized() {
            let p = self.aux_kf.predict(dt);
            if self.aux_lost_frames > 3 {
                uw_proj.unwrap_or(p)
            } else {
                p
            }
        } else {
            uw_proj.unwrap_or(BBox { cx: 0.5, cy: 0.5, w: 0.18, h: 0.22 })
        };

        if self.aux_template.is_none() {
            self.aux_template = Some(luma.extract_patch(pred.cx, pred.cy, pred.w, pred.h, PATCH_SIZE));
        }

        if let Some(ref tpl) = self.aux_template {
            if let Some((matched, conf)) = self.detector.refine_roi(&luma, pred, tpl) {
                let updated = self.aux_kf.update(matched, conf);
                self.aux_lost_frames = 0;
                self.last_confidence = (self.last_confidence * 0.4 + conf * 0.6).clamp(0.0, 0.99);
                self.lens_status[active_idx] = TrackStatus::Assist;
                self.push_trail(updated);
            } else {
                self.aux_lost_frames += 1;
                // 보조 캠이 놓쳐도 초광각 투영 좌표로 즉시 핸드오버 재포착 준비
                if let Some(proj) = uw_proj {
                    self.aux_kf.update(proj, 0.4);
                    self.push_trail(proj);
                }
                self.lens_status[active_idx] = if self.aux_lost_frames > 12 {
                    TrackStatus::Lost
                } else {
                    TrackStatus::Searching
                };
            }
        }

        let uw_box = if self.uw_lost_frames <= 5 { Some(self.uw_kf.current_bbox()) } else { None };
        let aux_box = if self.aux_lost_frames <= 5 { Some(self.aux_kf.current_bbox()) } else { None };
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

        // 횡방향 속도(v_trans = Z * ω) + 종방향 속도(v_rad) 합성
        let (vx_norm, vy_norm) = self.aux_kf.velocity_norm_per_sec();
        let lens = self.calibration.lens(self.active_main_lens);
        let hfov_rad = lens.hfov_deg.to_radians();
        let vfov_rad = lens.vfov_deg.to_radians();
        let v_x = vx_norm * hfov_rad * dist_m;
        let v_y = vy_norm * vfov_rad * dist_m;
        let speed = (v_x * v_x + v_y * v_y + radial_mps * radial_mps).sqrt();
        self.last_speed_mps = (self.last_speed_mps * 0.75 + speed.clamp(0.0, 60.0) * 0.25);
    }

    /// 거리 및 바운딩 박스 크기 기반 광각 <-> 망원 자동 추천 (히스테리시스 포함)
    fn update_lens_recommendation(&mut self) {
        if !self.has_target || !self.calibration.is_configured(LensRole::Tele) {
            self.recommended_main_lens = LensRole::Wide;
            return;
        }
        let main_box = self.aux_kf.current_bbox();
        let dist = self.last_distance_m;

        match self.active_main_lens {
            LensRole::Wide => {
                // 타겟이 8m 이상 멀어지고 박스 크기가 작으면 망원 추천
                if dist >= 8.0 && main_box.w < 0.22 && main_box.h < 0.25 {
                    self.recommended_main_lens = LensRole::Tele;
                } else {
                    self.recommended_main_lens = LensRole::Wide;
                }
            }
            LensRole::Tele => {
                // 타겟이 5.5m 이내로 가까워지거나 화면을 너무 채우면 광각 복귀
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
        }
    }
}
