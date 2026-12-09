#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum LensRole {
    UltraWide = 0,
    Wide = 1,
    Tele = 2,
}

impl LensRole {
    pub fn from_u8(v: u8) -> Self {
        match v {
            0 => LensRole::UltraWide,
            2 => LensRole::Tele,
            _ => LensRole::Wide,
        }
    }

    pub fn index(self) -> usize {
        self as usize
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum TrackStatus {
    Standby = 0,
    Searching = 1,
    Locked = 2,
    Assist = 3,
    Lost = 4,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum DepthSource {
    None = 0,
    StereoTriangulation = 1,
    LensFocusDistance = 2,
    PinholeModel = 3,
    TriCamFused = 4,
}

/// 클래스 필터 모드 (0=전체, 1=사람, 2=차량, 3=동물, 4=사물)
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum ClassFilter {
    All = 0,
    Person = 1,
    Vehicle = 2,
    Animal = 3,
    Object = 4,
}

impl ClassFilter {
    pub fn from_u8(v: u8) -> Self {
        match v {
            1 => Self::Person,
            2 => Self::Vehicle,
            3 => Self::Animal,
            4 => Self::Object,
            _ => Self::All,
        }
    }

    pub fn allows(self, class_id: i16) -> bool {
        match self {
            Self::All => true,
            Self::Person => class_id == 0,
            Self::Vehicle => matches!(class_id, 1..=8),
            Self::Animal => matches!(class_id, 14..=23),
            Self::Object => !matches!(class_id, 0..=8 | 14..=23),
        }
    }
}

#[derive(Debug, Clone, Copy, Default)]
pub struct BBox {
    /// 정규화 중심 X (0.0..1.0, 세로 화면 기준)
    pub cx: f32,
    /// 정규화 중심 Y (0.0..1.0, 세로 화면 기준)
    pub cy: f32,
    /// 정규화 너비 (0.0..1.0)
    pub w: f32,
    /// 정규화 높이 (0.0..1.0)
    pub h: f32,
}

impl BBox {
    pub fn clamped(self) -> Self {
        let w = self.w.clamp(0.02, 0.98);
        let h = self.h.clamp(0.02, 0.98);
        Self {
            cx: self.cx.clamp(w * 0.5, 1.0 - w * 0.5),
            cy: self.cy.clamp(h * 0.5, 1.0 - h * 0.5),
            w,
            h,
        }
    }

    pub fn iou(&self, other: &BBox) -> f32 {
        let x1 = (self.cx - self.w * 0.5).max(other.cx - other.w * 0.5);
        let y1 = (self.cy - self.h * 0.5).max(other.cy - other.h * 0.5);
        let x2 = (self.cx + self.w * 0.5).min(other.cx + other.w * 0.5);
        let y2 = (self.cy + self.h * 0.5).min(other.cy + other.h * 0.5);
        let inter = (x2 - x1).max(0.0) * (y2 - y1).max(0.0);
        let union = self.w * self.h + other.w * other.h - inter;
        if union <= 1e-6 { 0.0 } else { inter / union }
    }

    pub fn contains_point(&self, x: f32, y: f32) -> bool {
        (x - self.cx).abs() <= self.w * 0.55 && (y - self.cy).abs() <= self.h * 0.55
    }
}

#[derive(Debug, Clone, Copy, Default)]
pub struct Detection {
    pub bbox: BBox,
    pub class_id: i16,
    pub confidence: f32,
}

#[derive(Debug, Clone, Copy)]
pub struct LensCalibration {
    pub role: LensRole,
    pub focal_length_mm: f32,
    pub sensor_width_mm: f32,
    pub sensor_height_mm: f32,
    pub hfov_deg: f32,
    pub vfov_deg: f32,
    pub intrinsic: [f32; 5],
    pub pose_rotation: [f32; 4],
    pub pose_translation: [f32; 3],
    pub active_w: u32,
    pub active_h: u32,
    pub sensor_orientation: u16,
}

impl Default for LensCalibration {
    fn default() -> Self {
        Self {
            role: LensRole::Wide,
            focal_length_mm: 5.5,
            sensor_width_mm: 7.2,
            sensor_height_mm: 5.4,
            hfov_deg: 68.0,
            vfov_deg: 53.0,
            intrinsic: [3000.0, 3000.0, 2000.0, 1500.0, 0.0],
            pose_rotation: [0.0, 0.0, 0.0, 1.0],
            pose_translation: [0.0, 0.0, 0.0],
            active_w: 4000,
            active_h: 3000,
            sensor_orientation: 90,
        }
    }
}

#[derive(Debug, Clone, Copy)]
pub struct FrameMeta {
    pub role: LensRole,
    pub timestamp_ns: i64,
    pub width: u32,
    pub height: u32,
    pub focus_distance_diopters: f32,
    pub af_state: i32,
    pub focal_length_mm: f32,
    pub zoom_ratio: f32,
    pub jni_latency_ms: f32,
}

#[derive(Debug, Clone, Copy, Default)]
pub struct TrailPoint {
    pub x: f32,
    pub y: f32,
}

pub const MAX_TRAIL_POINTS: usize = 24;
pub const MAX_CANDIDATE_DETECTIONS: usize = 10;

#[derive(Debug, Clone)]
pub struct TelemetrySnapshot {
    pub lens_status: [TrackStatus; 3],
    pub active_main_lens: LensRole,
    pub recommended_main_lens: LensRole,
    pub stream_mode: u8,
    pub has_target: bool,
    pub target_class_id: i16,
    pub target_box_main: BBox,
    pub target_box_uw: BBox,
    /// 0.8초 뒤 예측 위치 (리드 포인트, 정규화 좌표)
    pub predicted_lead_pt: TrailPoint,
    pub distance_m: f32,
    pub depth_source: DepthSource,
    pub speed_mps: f32,
    pub azimuth_deg: f32,
    pub elevation_deg: f32,
    pub confidence: f32,
    pub lens_fps: [f32; 3],
    pub inference_latency_ms: f32,
    pub jni_latency_ms: f32,
    pub dropped_frames: u32,
    pub thermal_status: u8,
    pub active_cam_count: u8,
    pub trail: Vec<TrailPoint>,
    pub candidates: Vec<Detection>,
}

impl Default for TelemetrySnapshot {
    fn default() -> Self {
        Self {
            lens_status: [TrackStatus::Standby; 3],
            active_main_lens: LensRole::Wide,
            recommended_main_lens: LensRole::Wide,
            stream_mode: 4,
            has_target: false,
            target_class_id: -1,
            target_box_main: BBox::default(),
            target_box_uw: BBox::default(),
            predicted_lead_pt: TrailPoint { x: 0.5, y: 0.5 },
            distance_m: 0.0,
            depth_source: DepthSource::None,
            speed_mps: 0.0,
            azimuth_deg: 0.0,
            elevation_deg: 0.0,
            confidence: 0.0,
            lens_fps: [0.0; 3],
            inference_latency_ms: 0.0,
            jni_latency_ms: 0.0,
            dropped_frames: 0,
            thermal_status: 0,
            active_cam_count: 0,
            trail: Vec::with_capacity(MAX_TRAIL_POINTS),
            candidates: Vec::with_capacity(MAX_CANDIDATE_DETECTIONS),
        }
    }
}
