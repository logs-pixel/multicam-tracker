use tracker_core::{
    TelemetrySnapshot, MAX_CANDIDATE_DETECTIONS, MAX_LOCKED_TARGETS, MAX_TRAIL_POINTS,
};

struct BufWriter<'a> {
    out: &'a mut [u8],
    off: usize,
}

impl<'a> BufWriter<'a> {
    fn new(out: &'a mut [u8]) -> Self {
        Self { out, off: 0 }
    }

    fn put_u8(&mut self, v: u8) {
        self.out[self.off] = v;
        self.off += 1;
    }

    fn put_i16(&mut self, v: i16) {
        self.out[self.off..self.off + 2].copy_from_slice(&v.to_le_bytes());
        self.off += 2;
    }

    fn put_u32(&mut self, v: u32) {
        self.out[self.off..self.off + 4].copy_from_slice(&v.to_le_bytes());
        self.off += 4;
    }

    fn put_f32(&mut self, v: f32) {
        self.out[self.off..self.off + 4].copy_from_slice(&v.to_le_bytes());
        self.off += 4;
    }
}

/// Kotlin DirectByteBuffer (Little-Endian, 2048 bytes)에 직렬화 (GC 할당 0)
pub fn write_telemetry_to_buf(snap: &TelemetrySnapshot, out: &mut [u8]) -> usize {
    if out.len() < 1536 {
        return 0;
    }
    let mut w = BufWriter::new(out);

    // Header 0..12
    w.put_u8(snap.lens_status[0] as u8);
    w.put_u8(snap.lens_status[1] as u8);
    w.put_u8(snap.lens_status[2] as u8);
    w.put_u8(snap.active_main_lens as u8);
    w.put_u8(snap.recommended_main_lens as u8);
    w.put_u8(snap.stream_mode);
    w.put_u8(snap.thermal_status);
    w.put_u8(snap.active_cam_count);

    let target_len = snap.targets.len().min(MAX_LOCKED_TARGETS) as u8;
    let trail_len = snap.primary_trail.len().min(MAX_TRAIL_POINTS) as u8;
    let cand_len = snap.candidates.len().min(MAX_CANDIDATE_DETECTIONS) as u8;
    w.put_u8(target_len);
    w.put_u8(trail_len);
    w.put_u8(cand_len);
    w.put_u8(0); // pad

    // 12..16
    w.put_u32(snap.dropped_frames);

    // 16..36: System telemetry (5 floats)
    w.put_f32(snap.lens_fps[0]);
    w.put_f32(snap.lens_fps[1]);
    w.put_f32(snap.lens_fps[2]);
    w.put_f32(snap.inference_latency_ms);
    w.put_f32(snap.jni_latency_ms);

    // Locked targets (each: u8 slot_id, u8 depth_source, i16 class_id, 9 floats = 40 bytes)
    for t in snap.targets.iter().take(MAX_LOCKED_TARGETS) {
        w.put_u8(t.slot_id);
        w.put_u8(t.depth_source);
        w.put_i16(t.class_id);
        w.put_f32(t.bbox_main.cx);
        w.put_f32(t.bbox_main.cy);
        w.put_f32(t.bbox_main.w);
        w.put_f32(t.bbox_main.h);
        w.put_f32(t.distance_m);
        w.put_f32(t.speed_mps);
        w.put_f32(t.azimuth_deg);
        w.put_f32(t.elevation_deg);
        w.put_f32(t.confidence);
    }

    // Primary trail points (2 floats each)
    for pt in snap.primary_trail.iter().take(MAX_TRAIL_POINTS) {
        w.put_f32(pt.x);
        w.put_f32(pt.y);
    }

    // Candidate detections for HUD & Reality View (8 floats each)
    for det in snap.candidates.iter().take(MAX_CANDIDATE_DETECTIONS) {
        w.put_f32(det.bbox.cx);
        w.put_f32(det.bbox.cy);
        w.put_f32(det.bbox.w);
        w.put_f32(det.bbox.h);
        w.put_f32(det.confidence);
        w.put_f32(det.class_id as f32);
        w.put_f32(det.distance_m);
        w.put_f32(det.azimuth_deg);
    }

    w.off
}
