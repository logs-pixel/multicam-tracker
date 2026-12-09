use rayon::prelude::*;

/// 세로(Portrait) 화면 기준으로 회전 보정된 Luma 프레임
#[derive(Debug, Clone)]
pub struct LumaFrame {
    pub width: usize,
    pub height: usize,
    pub data: Vec<u8>,
}

/// Letterbox 변환 정보 (320x320 입력 텐서 <-> 정규화 0..1 화면 좌표 복원용)
#[derive(Debug, Clone, Copy)]
pub struct LetterboxInfo {
    pub input_size: usize,
    pub scale: f32,
    pub pad_x: f32,
    pub pad_y: f32,
    pub upright_w: f32,
    pub upright_h: f32,
}

/// 회전된 세로(Portrait) 좌표 (ux, uy) -> 원본 센서 좌표 (sx, sy) 매핑
#[inline]
fn map_upright_to_sensor(
    ux: usize,
    uy: usize,
    upright_w: usize,
    upright_h: usize,
    src_w: usize,
    src_h: usize,
    rotation_deg: u16,
) -> (usize, usize) {
    match rotation_deg % 360 {
        // 일반 안드로이드 후면 카메라: 센서 90도 시계방향 회전 시 세로 화면이 됨
        90 => {
            let sx = (uy * src_w / upright_h).min(src_w - 1);
            let sy = ((upright_w - 1 - ux) * src_h / upright_w).min(src_h - 1);
            (sx, sy)
        }
        270 => {
            let sx = ((upright_h - 1 - uy) * src_w / upright_h).min(src_w - 1);
            let sy = (ux * src_h / upright_w).min(src_h - 1);
            (sx, sy)
        }
        180 => {
            let sx = ((upright_w - 1 - ux) * src_w / upright_w).min(src_w - 1);
            let sy = ((upright_h - 1 - uy) * src_h / upright_h).min(src_h - 1);
            (sx, sy)
        }
        _ => {
            let sx = (ux * src_w / upright_w).min(src_w - 1);
            let sy = (uy * src_h / upright_h).min(src_h - 1);
            (sx, sy)
        }
    }
}

impl LumaFrame {
    /// Y 평면을 센서 회전(sensor_orientation)에 맞춰 세로 정방향으로 고속 다운샘플 추출
    pub fn from_y_plane_rotated(
        y_plane: &[u8],
        src_w: usize,
        src_h: usize,
        row_stride: usize,
        dst_w: usize,
        dst_h: usize,
        rotation_deg: u16,
    ) -> Self {
        let mut out = vec![0u8; dst_w * dst_h];
        if src_w == 0 || src_h == 0 || row_stride < src_w || y_plane.is_empty() {
            return Self { width: dst_w, height: dst_h, data: out };
        }

        out.par_chunks_mut(dst_w).enumerate().for_each(|(uy, row)| {
            for (ux, px) in row.iter_mut().enumerate() {
                let (sx, sy) = map_upright_to_sensor(ux, uy, dst_w, dst_h, src_w, src_h, rotation_deg);
                let idx = sy * row_stride + sx;
                if idx < y_plane.len() {
                    *px = y_plane[idx];
                }
            }
        });

        Self {
            width: dst_w,
            height: dst_h,
            data: out,
        }
    }

    pub fn extract_patch(&self, cx: f32, cy: f32, bw: f32, bh: f32, patch_size: usize) -> Vec<f32> {
        let mut patch = vec![0.0f32; patch_size * patch_size];
        if self.width == 0 || self.height == 0 {
            return patch;
        }
        let x0 = ((cx - bw * 0.5) * self.width as f32).max(0.0);
        let y0 = ((cy - bh * 0.5) * self.height as f32).max(0.0);
        let pw = (bw * self.width as f32).max(2.0);
        let ph = (bh * self.height as f32).max(2.0);

        for py in 0..patch_size {
            let sy = (y0 + (py as f32 + 0.5) / patch_size as f32 * ph)
                .clamp(0.0, (self.height - 1) as f32) as usize;
            let row_off = sy * self.width;
            for px in 0..patch_size {
                let sx = (x0 + (px as f32 + 0.5) / patch_size as f32 * pw)
                    .clamp(0.0, (self.width - 1) as f32) as usize;
                patch[py * patch_size + px] = self.data[row_off + sx] as f32;
            }
        }
        normalize_zero_mean_unit_var(&mut patch);
        patch
    }
}

/// YUV_420_888 (Y, U, V) -> 세로 정방향 Letterbox CHW Float32 텐서 [1, 3, S, S] (0.0..1.0)
/// Rayon으로 병렬 변환하여 320x320 기준 1~2ms 이내 완료
#[allow(clippy::too_many_arguments)]
pub fn yuv420_to_yolo_chw_tensor(
    y_plane: &[u8],
    u_plane: &[u8],
    v_plane: &[u8],
    src_w: usize,
    src_h: usize,
    y_row_stride: usize,
    uv_row_stride: usize,
    uv_pixel_stride: usize,
    rotation_deg: u16,
    input_size: usize,
    out_chw: &mut [f32],
) -> LetterboxInfo {
    let plane_len = input_size * input_size;
    let (upright_w, upright_h) = if rotation_deg % 180 == 90 {
        (src_h as f32, src_w as f32)
    } else {
        (src_w as f32, src_h as f32)
    };

    let scale = (input_size as f32 / upright_w.max(1.0)).min(input_size as f32 / upright_h.max(1.0));
    let new_w = (upright_w * scale).round() as usize;
    let new_h = (upright_h * scale).round() as usize;
    let pad_x = ((input_size - new_w) / 2) as f32;
    let pad_y = ((input_size - new_h) / 2) as f32;

    if out_chw.len() < plane_len * 3 || src_w == 0 || src_h == 0 {
        return LetterboxInfo {
            input_size,
            scale,
            pad_x,
            pad_y,
            upright_w,
            upright_h,
        };
    }

    // 회색(114/255 ≈ 0.447) 패딩 초기화
    let (r_plane, gb_planes) = out_chw.split_at_mut(plane_len);
    let (g_plane, b_plane) = gb_planes.split_at_mut(plane_len);

    let pad_val = 114.0f32 / 255.0;
    let pad_xi = pad_x as usize;
    let pad_yi = pad_y as usize;
    let uw_usize = upright_w.max(1.0) as usize;
    let uh_usize = upright_h.max(1.0) as usize;

    r_plane
        .par_chunks_mut(input_size)
        .zip(g_plane.par_chunks_mut(input_size))
        .zip(b_plane.par_chunks_mut(input_size))
        .enumerate()
        .for_each(|(ty, ((r_row, g_row), b_row))| {
            if ty < pad_yi || ty >= pad_yi + new_h {
                r_row.fill(pad_val);
                g_row.fill(pad_val);
                b_row.fill(pad_val);
                return;
            }
            let uy = (((ty - pad_yi) as f32) / scale).min(upright_h - 1.0) as usize;

            for tx in 0..input_size {
                if tx < pad_xi || tx >= pad_xi + new_w {
                    r_row[tx] = pad_val;
                    g_row[tx] = pad_val;
                    b_row[tx] = pad_val;
                    continue;
                }
                let ux = (((tx - pad_xi) as f32) / scale).min(upright_w - 1.0) as usize;
                let (sx, sy) = map_upright_to_sensor(ux, uy, uw_usize, uh_usize, src_w, src_h, rotation_deg);

                let y_idx = sy * y_row_stride + sx;
                let uv_idx = (sy >> 1) * uv_row_stride + (sx >> 1) * uv_pixel_stride;

                let yv = if y_idx < y_plane.len() { y_plane[y_idx] as f32 } else { 0.0 };
                let uv = if uv_idx < u_plane.len() { u_plane[uv_idx] as f32 - 128.0 } else { 0.0 };
                let vv = if uv_idx < v_plane.len() { v_plane[uv_idx] as f32 - 128.0 } else { 0.0 };

                let r = (yv + 1.402 * vv).clamp(0.0, 255.0) * (1.0 / 255.0);
                let g = (yv - 0.344136 * uv - 0.714136 * vv).clamp(0.0, 255.0) * (1.0 / 255.0);
                let b = (yv + 1.772 * uv).clamp(0.0, 255.0) * (1.0 / 255.0);

                r_row[tx] = r;
                g_row[tx] = g;
                b_row[tx] = b;
            }
        });

    LetterboxInfo {
        input_size,
        scale,
        pad_x,
        pad_y,
        upright_w,
        upright_h,
    }
}

pub fn normalize_zero_mean_unit_var(v: &mut [f32]) {
    if v.is_empty() {
        return;
    }
    let n = v.len() as f32;
    let mean = v.iter().sum::<f32>() / n;
    let mut var = 0.0f32;
    for x in v.iter_mut() {
        *x -= mean;
        var += *x * *x;
    }
    let std = (var / n).sqrt().max(1e-3);
    for x in v.iter_mut() {
        *x /= std;
    }
}

pub fn ncc_score(a: &[f32], b: &[f32]) -> f32 {
    if a.len() != b.len() || a.is_empty() {
        return 0.0;
    }
    let dot: f32 = a.iter().zip(b.iter()).map(|(x, y)| x * y).sum();
    (dot / a.len() as f32).clamp(-1.0, 1.0)
}
