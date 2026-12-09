## 이 앱

- 웹 홈(`/`): 안드로이드 3중 카메라 실시간 물체 추적 앱(MultiCam Tracker)의 APK 다운로드 및 설치 안내 페이지. GitHub 릴리스에서 최신 arm64 APK 파일과 빌드 상태를 자동으로 불러와 내려받기 버튼을 제공한다.
- 안드로이드·Rust 앱 소스(`android-app/`): 후면 초광각·광각·망원 물리 카메라 자동 분류 및 3-스트림/2-스트림 폴백, Rust 네이티브 추적·칼만 필터·3단계 거리 추정 엔진, Jetpack Compose 30Hz 실시간 텔레메트리 HUD를 포함한다.
- GitHub 저장소(`logs-pixel/multicam-tracker`): `main` 푸시 시 GitHub Actions가 Rust 단위 테스트, `cargo-ndk` arm64 빌드, Android APK 생성 및 릴리스(`v0.1.0`) 게시를 자동 수행한다.
