use tracker_core::{TelemetrySnapshot, MAX_CANDIDATE_DETECTIONS, MAX_TRAIL_POINTS};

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

/// Kotlin DirectByteBuffer (Little-Endian, 1024 bytes)에 직렬화 (GC 할당 0)
pub fn write_telemetry_to_buf(snap: &TelemetrySnapshot, out: &mut [u8]) -> usize {
    if out.len() < 768 {
        return 0;
    }
    let mut w = BufWriter::new(out);

    // 0..8
    w.put_u8(snap.lens_status[0] as u8);
    w.put_u8(snap.lens_status[1] as u8);
    w.put_u8(snap.lens_status[2] as u8);
    w.put_u8(snap.active_main_lens as u8);
    w.put_u8(snap.recommended_main_lens as u8);
    w.put_u8(snap.stream_mode);
    w.put_u8(if snap.has_target { 1 } else { 0 });
    w.put_u8(snap.depth_source as u8);

    // 8..16
    w.put_u8(snap.thermal_status);
    let trail_len = snap.trail.len().min(MAX_TRAIL_POINTS) as u8;
    let cand_len = snap.candidates.len().min(MAX_CANDIDATE_DETECTIONS) as u8;
    w.put_u8(trail_len);
    w.put_u8(cand_len);
    w.put_u8(snap.active_cam_count);
    w.put_i16(snap.target_class_id);
    w.put_u8(0);
    w.put_u8(0);

    // 16..20
    w.put_u32(snap.dropped_frames);

    // 20..36: target_box_main
    w.put_f32(snap.target_box_main.cx);
    w.put_f32(snap.target_box_main.cy);
    w.put_f32(snap.target_box_main.w);
    w.put_f32(snap.target_box_main.h);

    // 36..52: target_box_uw
    w.put_f32(snap.target_box_uw.cx);
    w.put_f32(snap.target_box_uw.cy);
    w.put_f32(snap.target_box_uw.w);
    w.put_f32(snap.target_box_uw.h);

    // 52..60: predicted_lead_pt
    w.put_f32(snap.predicted_lead_pt.x);
    w.put_f32(snap.predicted_lead_pt.y);

    // 60..80: target telemetry
    w.put_f32(snap.distance_m);
    w.put_f32(snap.speed_mps);
    w.put_f32(snap.azimuth_deg);
    w.put_f32(snap.elevation_deg);
    w.put_f32(snap.confidence);

    // 80..100: system telemetry
    w.put_f32(snap.lens_fps[0]);
    w.put_f32(snap.lens_fps[1]);
    w.put_f32(snap.lens_fps[2]);
    w.put_f32(snap.inference_latency_ms);
    w.put_f32(snap.jni_latency_ms);

    // trail points
    for pt in snap.trail.iter().take(MAX_TRAIL_POINTS) {
        w.put_f32(pt.x);
        w.put_f32(pt.y);
    }

    // candidate detections
    for det in snap.candidates.iter().take(MAX_CANDIDATE_DETECTIONS) {
        w.put_f32(det.bbox.cx);
        w.put_f32(det.bbox.cy);
        w.put_f32(det.bbox.w);
        w.put_f32(det.bbox.h);
        w.put_f32(det.confidence);
        w.put_f32(det.class_id as f32);
    }

    w.off
}
