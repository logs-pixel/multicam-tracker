## 이 앱

- 웹 홈(`/`): 갤럭시 S25+ 전용 3중 카메라 실시간 물체 추적 앱(MultiCam Tracker)의 토스·애플 스타일 APK 다운로드 및 설치 안내 페이지. GitHub 릴리스에서 최신 arm64 APK(`v0.5.0`)와 빌드 상태를 자동 조회한다.
- 안드로이드·Rust 앱 소스(`android-app/`): 갤럭시 S25+(Android 15 · Snapdragon 8 Elite) 최적화. YOLOv8n 320×320(XNNPACK 6스레드) + Rust 3×3 병렬 추적(96×128 루마) 초저지연 파이프라인, 토스·애플 스타일 미니멀 HUD(상단 다이나믹 필 + 0.6x/1x/3x/자동 배율 휠 + PIP·구역경보·MP4 녹화·필터 4대 액션), 테슬라 FSD 스타일 3D 리얼리티뷰(60fps 보간·3면 광원 셰이딩·주행 리본·드래그 틸트/오빗), 다중 타겟 동시 잠금(`#1~#4`)을 포함한다. 레이더 미니맵과 예측선, AR 3D 토글 등 비본질 UI는 제거했다.
- GitHub 저장소(`logs-pixel/multicam-tracker`): `main` 푸시 시 GitHub Actions가 YOLOv8n(320×320) ONNX 모델 추출, Rust 단위 테스트, `cargo-ndk` arm64 빌드, Android APK 생성 및 최신 릴리스(`v0.5.0`) 게시를 자동 수행한다.
