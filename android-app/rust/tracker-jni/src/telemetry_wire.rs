use tracker_core::{TelemetrySnapshot, MAX_TRAIL_POINTS};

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

    fn put_u32(&mut self, v: u32) {
        self.out[self.off..self.off + 4].copy_from_slice(&v.to_le_bytes());
        self.off += 4;
    }

    fn put_f32(&mut self, v: f32) {
        self.out[self.off..self.off + 4].copy_from_slice(&v.to_le_bytes());
        self.off += 4;
    }
}

/// Kotlin DirectByteBuffer (Little-Endian)에 고정 포맷으로 직렬화 (GC 할당 0)
pub fn write_telemetry_to_buf(snap: &TelemetrySnapshot, out: &mut [u8]) -> usize {
    if out.len() < 320 {
        return 0;
    }
    let mut w = BufWriter::new(out);

    // 0..8: 상태 바이트 (8 bytes)
    w.put_u8(snap.lens_status[0] as u8);
    w.put_u8(snap.lens_status[1] as u8);
    w.put_u8(snap.lens_status[2] as u8);
    w.put_u8(snap.active_main_lens as u8);
    w.put_u8(snap.recommended_main_lens as u8);
    w.put_u8(snap.stream_mode);
    w.put_u8(if snap.has_target { 1 } else { 0 });
    w.put_u8(snap.depth_source as u8);

    // 8..12: thermal + trail_len + padding (4 bytes)
    w.put_u8(snap.thermal_status);
    let trail_len = snap.trail.len().min(MAX_TRAIL_POINTS) as u8;
    w.put_u8(trail_len);
    w.put_u8(0);
    w.put_u8(0);

    // 12..16: dropped_frames
    w.put_u32(snap.dropped_frames);

    // 16..32: target_box_main (cx, cy, w, h)
    w.put_f32(snap.target_box_main.cx);
    w.put_f32(snap.target_box_main.cy);
    w.put_f32(snap.target_box_main.w);
    w.put_f32(snap.target_box_main.h);

    // 32..48: target_box_uw (cx, cy, w, h)
    w.put_f32(snap.target_box_uw.cx);
    w.put_f32(snap.target_box_uw.cy);
    w.put_f32(snap.target_box_uw.w);
    w.put_f32(snap.target_box_uw.h);

    // 48..68: target telemetry
    w.put_f32(snap.distance_m);
    w.put_f32(snap.speed_mps);
    w.put_f32(snap.azimuth_deg);
    w.put_f32(snap.elevation_deg);
    w.put_f32(snap.confidence);

    // 68..88: system telemetry (fps[3], infer_ms, jni_ms)
    w.put_f32(snap.lens_fps[0]);
    w.put_f32(snap.lens_fps[1]);
    w.put_f32(snap.lens_fps[2]);
    w.put_f32(snap.inference_latency_ms);
    w.put_f32(snap.jni_latency_ms);

    // 88..: trail points (x, y)
    for pt in snap.trail.iter().take(MAX_TRAIL_POINTS) {
        w.put_f32(pt.x);
        w.put_f32(pt.y);
    }

    w.off
}
