use rayon::prelude::*;

/// YUV_420_888의 Y(Luma) 평면을 다운샘플링한 경량 그레이스케일 프레임
#[derive(Debug, Clone)]
pub struct LumaFrame {
    pub width: usize,
    pub height: usize,
    pub data: Vec<u8>,
}

impl LumaFrame {
    /// JNI에서 받은 Y 평면 슬라이스를 목표 해상도(예: 160x120)로 고속 다운샘플 복사
    pub fn from_y_plane_downsampled(
        y_plane: &[u8],
        src_w: usize,
        src_h: usize,
        row_stride: usize,
        dst_w: usize,
        dst_h: usize,
    ) -> Self {
        let mut out = vec![0u8; dst_w * dst_h];
        if src_w == 0 || src_h == 0 || row_stride < src_w || y_plane.is_empty() {
            return Self { width: dst_w, height: dst_h, data: out };
        }

        out.par_chunks_mut(dst_w).enumerate().for_each(|(dy, row)| {
            let sy = (dy * src_h / dst_h).min(src_h - 1);
            let row_offset = sy * row_stride;
            if row_offset >= y_plane.len() {
                return;
            }
            for (dx, px) in row.iter_mut().enumerate() {
                let sx = (dx * src_w / dst_w).min(src_w - 1);
                let idx = row_offset + sx;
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

    /// 정규화 BBox 영역에서 고정 크기(patch_size x patch_size) Luma 패치 추출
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

/// 정규화 상관계수 (NCC: -1.0 .. 1.0)
pub fn ncc_score(a: &[f32], b: &[f32]) -> f32 {
    if a.len() != b.len() || a.is_empty() {
        return 0.0;
    }
    let dot: f32 = a.iter().zip(b.iter()).map(|(x, y)| x * y).sum();
    (dot / a.len() as f32).clamp(-1.0, 1.0)
}
