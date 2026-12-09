use crate::yuv::LumaFrame;

/// 경량 Appearance Re-ID 기술자:
/// 16-bin Luma 히스토그램 + 8-bin Sobel 엣지 방향 히스토그램(HOG) 결합.
/// 두 객체가 교차할 때 ID-Switch를 방지하고, 가려짐(Occlusion) 후 재포착 정확도를 크게 높임.
#[derive(Debug, Clone)]
pub struct AppearanceDescriptor {
    pub luma_hist: [f32; 16],
    pub edge_hist: [f32; 8],
}

impl AppearanceDescriptor {
    pub fn extract(frame: &LumaFrame, cx: f32, cy: f32, bw: f32, bh: f32) -> Self {
        let mut luma_hist = [0.0f32; 16];
        let mut edge_hist = [0.0f32; 8];
        if frame.width < 4 || frame.height < 4 {
            return Self { luma_hist, edge_hist };
        }

        let x0 = ((cx - bw * 0.5) * frame.width as f32).clamp(1.0, (frame.width - 2) as f32) as usize;
        let y0 = ((cy - bh * 0.5) * frame.height as f32).clamp(1.0, (frame.height - 2) as f32) as usize;
        let x1 = ((cx + bw * 0.5) * frame.width as f32).clamp((x0 + 1) as f32, (frame.width - 1) as f32) as usize;
        let y1 = ((cy + bh * 0.5) * frame.height as f32).clamp((y0 + 1) as f32, (frame.height - 1) as f32) as usize;

        let step_x = ((x1 - x0) / 16).max(1);
        let step_y = ((y1 - y0) / 16).max(1);

        let mut y = y0;
        while y < y1 {
            let row = y * frame.width;
            let row_up = (y - 1) * frame.width;
            let row_dn = (y + 1) * frame.width;
            let mut x = x0;
            while x < x1 {
                let v = frame.data[row + x];
                luma_hist[(v >> 4) as usize] += 1.0;

                // 간이 엣지 기울기 (Gx, Gy)
                let gx = frame.data[row + x + 1] as f32 - frame.data[row + x - 1] as f32;
                let gy = frame.data[row_dn + x] as f32 - frame.data[row_up + x] as f32;
                let mag = gx.hypot(gy);
                if mag > 8.0 {
                    let angle = gy.atan2(gx) + std::f32::consts::PI; // 0..2PI
                    let bin = ((angle / (2.0 * std::f32::consts::PI)) * 8.0) as usize % 8;
                    edge_hist[bin] += mag;
                }
                x += step_x;
            }
            y += step_y;
        }

        normalize_l1(&mut luma_hist);
        normalize_l1(&mut edge_hist);
        Self { luma_hist, edge_hist }
    }

    /// Bhattacharyya 유사도 (0.0..1.0)
    pub fn similarity(&self, other: &Self) -> f32 {
        let luma_sim: f32 = self
            .luma_hist
            .iter()
            .zip(other.luma_hist.iter())
            .map(|(a, b)| (a * b).sqrt())
            .sum();
        let edge_sim: f32 = self
            .edge_hist
            .iter()
            .zip(other.edge_hist.iter())
            .map(|(a, b)| (a * b).sqrt())
            .sum();
        (luma_sim * 0.55 + edge_sim * 0.45).clamp(0.0, 1.0)
    }

    pub fn blend_update(&mut self, fresh: &Self, alpha: f32) {
        let a = alpha.clamp(0.02, 0.35);
        for (o, n) in self.luma_hist.iter_mut().zip(fresh.luma_hist.iter()) {
            *o = *o * (1.0 - a) + *n * a;
        }
        for (o, n) in self.edge_hist.iter_mut().zip(fresh.edge_hist.iter()) {
            *o = *o * (1.0 - a) + *n * a;
        }
        normalize_l1(&mut self.luma_hist);
        normalize_l1(&mut self.edge_hist);
    }
}

fn normalize_l1(v: &mut [f32]) {
    let sum: f32 = v.iter().sum();
    if sum > 1e-6 {
        for x in v.iter_mut() {
            *x /= sum;
        }
    }
}
