package com.example.multicamtracker.camera

enum class StreamMode(val code: Int, val label: String) {
    /** 3개 물리 카메라 전부 YUV + 메인 프리뷰 (총 4-스트림) */
    ALL_THREE_QUAD(4, "3-CAM FULL"),

    /** 3개 물리 카메라 동시 오픈 (메인 프리뷰 + UW YUV + 나머지 렌즈 YUV, 총 3-스트림) */
    ALL_THREE_TRIPLE(3, "3-CAM"),

    /** ISP 대역폭 제약 시 폴백: UW(YUV) + 메인 프리뷰 (2-스트림) */
    DUAL_STREAM_FALLBACK(2, "2-CAM")
}
