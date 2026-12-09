use tracker_core::{TelemetrySnapshot, MAX_TRAIL_POINTS};

/// Kotlin DirectByteBuffer (Little-Endian)에 고정 포맷으로 직렬화 (GC 할당 0)
/// 총 크기: 헤더/필드 104 bytes + trail (최대 24 * 8 = 192 bytes) = 최대 296 bytes
pub fn write_telemetry_to_buf(snap: &TelemetrySnapshot, out: &mut [u8]) -> usize {
    if out.len() < 320 {
        return 0;
    }
    let mut off = 0usize;

    let mut put_u8 = |v: u8| {
        out[off] = v;
        off += 1;
    };
    let mut put_u32 = |v: u32| {
        out[off..off + 4].copy_from_slice(&v.to_le_bytes());
        off += 4;
    };
    let mut put_f32 = |v: f32| {
        out[off..off + 4].copy_from_slice(&v.to_le_bytes());
        off += 4;
    };

    // 0..8: 상태 바이트 (8 bytes)
    put_u8(snap.lens_status[0] as u8);
    put_u8(snap.lens_status[1] as u8);
    put_u8(snap.lens_status[2] as u8);
    put_u8(snap.active_main_lens as u8);
    put_u8(snap.recommended_main_lens as u8);
    put_u8(snap.stream_mode);
    put_u8(if snap.has_target { 1 } else { 0 });
    put_u8(snap.depth_source as u8);

    // 8..12: thermal + trail_len + padding (4 bytes)
    put_u8(snap.thermal_status);
    let trail_len = snap.trail.len().min(MAX_TRAIL_POINTS) as u8;
    put_u8(trail_len);
    put_u8(0);
    put_u8(0);

    // 12..16: dropped_frames
    put_u32(snap.dropped_frames);

    // 16..32: target_box_main (cx, cy, w, h)
    put_f32(snap.target_box_main.cx);
    put_f32(snap.target_box_main.cy);
    put_f32(snap.target_box_main.w);
    put_f32(snap.target_box_main.h);

    // 32..48: target_box_uw (cx, cy, w, h)
    put_f32(snap.target_box_uw.cx);
    put_f32(snap.target_box_uw.cy);
    put_f32(snap.target_box_uw.w);
    put_f32(snap.target_box_uw.h);

    // 48..68: target telemetry
    put_f32(snap.distance_m);
    put_f32(snap.speed_mps);
    put_f32(snap.azimuth_deg);
    put_f32(snap.elevation_deg);
    put_f32(snap.confidence);

    // 68..88: system telemetry (fps[3], infer_ms, jni_ms)
    put_f32(snap.lens_fps[0]);
    put_f32(snap.lens_fps[1]);
    put_f32(snap.lens_fps[2]);
    put_f32(snap.inference_latency_ms);
    put_f32(snap.jni_latency_ms);

    // 88..: trail points (x, y)
    for pt in snap.trail.iter().take(MAX_TRAIL_POINTS) {
        put_f32(pt.x);
        put_f32(pt.y);
    }

    off
}
