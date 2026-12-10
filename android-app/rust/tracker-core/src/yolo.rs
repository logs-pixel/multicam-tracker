use crate::types::{BBox, Detection};
use crate::yuv::LetterboxInfo;

pub const COCO_NUM_CLASSES: usize = 80;

/// YOLOv8 출력 텐서 [1, 84, N] (channels-first) 고속 디코딩 + NMS
/// raw 길이 = (4 + num_classes) * num_anchors
pub fn decode_yolov8_output(
    raw: &[f32],
    letterbox: LetterboxInfo,
    conf_thresh: f32,
    iou_thresh: f32,
    max_detections: usize,
) -> Vec<Detection> {
    let channels = 4 + COCO_NUM_CLASSES;
    if raw.len() < channels {
        return Vec::new();
    }
    let num_anchors = raw.len() / channels;
    if num_anchors == 0 {
        return Vec::new();
    }

    let mut candidates = Vec::with_capacity(32);

    for a in 0..num_anchors {
        // 최고 클래스 점수 찾기
        let mut best_cls = -1i16;
        let mut best_score = conf_thresh;
        for c in 0..COCO_NUM_CLASSES {
            let score = raw[(4 + c) * num_anchors + a];
            if score > best_score {
                best_score = score;
                best_cls = c as i16;
            }
        }
        if best_cls < 0 {
            continue;
        }

        let cx_in = raw[a];
        let cy_in = raw[num_anchors + a];
        let w_in = raw[2 * num_anchors + a];
        let h_in = raw[3 * num_anchors + a];

        // Letterbox 역변환 -> 세로 정방향 정규화 좌표 (0..1)
        let cx = ((cx_in - letterbox.pad_x) / letterbox.scale) / letterbox.upright_w.max(1.0);
        let cy = ((cy_in - letterbox.pad_y) / letterbox.scale) / letterbox.upright_h.max(1.0);
        let w = (w_in / letterbox.scale) / letterbox.upright_w.max(1.0);
        let h = (h_in / letterbox.scale) / letterbox.upright_h.max(1.0);

        if w < 0.02 || h < 0.02 || cx < 0.0 || cx > 1.0 || cy < 0.0 || cy > 1.0 {
            continue;
        }

        candidates.push(Detection {
            bbox: BBox { cx, cy, w, h }.clamped(),
            class_id: best_cls,
            confidence: best_score.clamp(0.0, 1.0),
            distance_m: 0.0,
            azimuth_deg: 0.0,
        });
    }

    // 신뢰도 내림차순 정렬 후 NMS
    candidates.sort_by(|a, b| b.confidence.total_cmp(&a.confidence));

    let mut kept: Vec<Detection> = Vec::with_capacity(max_detections);
    for det in candidates {
        let suppressed = kept
            .iter()
            .any(|k| k.class_id == det.class_id && k.bbox.iou(&det.bbox) > iou_thresh);
        if !suppressed {
            kept.push(det);
            if kept.len() >= max_detections {
                break;
            }
        }
    }
    kept
}

/// COCO 클래스별 평균 실물 높이(미터) - 핀홀 거리 추정 정밀도 향상용
pub fn coco_reference_height_m(class_id: i16) -> f32 {
    match class_id {
        0 => 1.70,  // person
        1 => 1.05,  // bicycle
        2 => 1.50,  // car
        3 => 1.15,  // motorcycle
        5 => 3.10,  // bus
        7 => 2.80,  // truck
        15 => 0.28, // cat
        16 => 0.55, // dog
        24 => 0.48, // backpack
        26 => 0.35, // handbag
        39 => 0.24, // bottle
        41 => 0.11, // cup
        56 => 0.85, // chair
        62 => 0.65, // tv
        63 => 0.26, // laptop
        67 => 0.15, // cell phone
        _ => 1.20,  // 일반 중형 객체 기본값
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn decodes_single_yolov8_detection() {
        let num_anchors = 2;
        let mut raw = vec![0.0f32; 84 * num_anchors];
        // anchor 0: person (class 0) at center (160, 160), size 80x160
        raw[0] = 160.0;
        raw[num_anchors] = 160.0;
        raw[2 * num_anchors] = 80.0;
        raw[3 * num_anchors] = 160.0;
        raw[4 * num_anchors] = 0.88;

        let lb = LetterboxInfo {
            input_size: 320,
            scale: 0.5,
            pad_x: 0.0,
            pad_y: 0.0,
            upright_w: 640.0,
            upright_h: 640.0,
        };
        let dets = decode_yolov8_output(&raw, lb, 0.25, 0.45, 10);
        assert_eq!(dets.len(), 1);
        assert_eq!(dets[0].class_id, 0);
        assert!((dets[0].bbox.cx - 0.5).abs() < 0.02);
    }
}
