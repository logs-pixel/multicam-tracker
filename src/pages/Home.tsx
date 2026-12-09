import { useCallback, useEffect, useState } from "react";

const GITHUB_OWNER = "logs-pixel";
const GITHUB_REPO = "multicam-tracker";
const DEFAULT_TAG = "v0.2.0";
const DEFAULT_APK_NAME = "multicam-tracker-v0.2.0-arm64.apk";
const REPO_URL = `https://github.com/${GITHUB_OWNER}/${GITHUB_REPO}`;
const RELEASES_URL = `${REPO_URL}/releases`;
const ACTIONS_URL = `${REPO_URL}/actions`;

interface LiveReleaseState {
  status: "checking" | "building" | "ready" | "failed";
  tag: string;
  apkName: string;
  apkUrl: string | null;
  sizeBytes: number | null;
  updatedAt: string | null;
  runUrl: string | null;
  note: string;
}

const LENSES = [
  { name: "초광각 (UW)", role: "상시 메인 추적", spec: "640×480 YUV · 이탈 방지", badge: "LOCKED" },
  { name: "광각 (Wide)", role: "메인 프리뷰 · 근중거리", spec: "1080p 출력 + 720p ROI 보조", badge: "ASSIST" },
  { name: "망원 (Tele)", role: "원거리 자동 전환", spec: "8m 이상 원거리 자동 핸드오버", badge: "STANDBY" },
];

const DEPTH_STACK = [
  { step: "1순위", title: "물리 렌즈 시차 삼각측량", desc: "렌즈 간 베이스라인과 초광각↔보조 매칭 중심점의 각도 시차로 거리 계산" },
  { step: "2순위", title: "초점 거리 메타데이터", desc: "AF 잠금 상태의 디옵터 초점 거리(1/d)로 근·중거리 정밀 보정" },
  { step: "3순위", title: "핀홀 카메라 모델", desc: "초점거리·센서 물리 크기·객체 픽셀 높이로 원거리 안정 추정" },
];

const INCLUDED_MODULES = [
  { title: "YOLOv8n ONNX + NNAPI NPU 가속", desc: "320×320 YOLOv8n 모델 내장, NNAPI/XNNPACK 비동기 추론과 실시간 후보 박스 자동 스냅" },
  { title: "센서 회전 보정 + Rust 병렬 엔진", desc: "후면 카메라 90° 센서 회전 보정, Rayon YUV→RGB 텐서 변환, 8-상태 칼만·클래스별 거리 추정" },
  { title: "Camera2 3중 물리 렌즈 매니저", desc: "35mm 환산 초점거리로 초광각·광각·망원 자동 식별, 3-스트림 불가 시 2-스트림 안전 폴백" },
  { title: "실시간 텔레메트리 HUD", desc: "30Hz 바운딩 박스·이동 궤적·클래스명·거리/속도/편차 각도·AI 추론 지연·발열 상태 표시" },
];

function formatBytes(bytes: number | null): string {
  if (!bytes || bytes <= 0) return "";
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

function formatKoreanDate(iso: string | null): string {
  if (!iso) return "";
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return "";
  return `${d.getFullYear()}년 ${d.getMonth() + 1}월 ${d.getDate()}일 ${String(d.getHours()).padStart(2, "0")}:${String(d.getMinutes()).padStart(2, "0")}`;
}

export default function Home() {
  const [showGuide, setShowGuide] = useState(true);
  const [release, setRelease] = useState<LiveReleaseState>({
    status: "checking",
    tag: DEFAULT_TAG,
    apkName: DEFAULT_APK_NAME,
    apkUrl: null,
    sizeBytes: null,
    updatedAt: null,
    runUrl: ACTIONS_URL,
    note: "GitHub 릴리스와 빌드 상태를 확인하고 있어요.",
  });

  const fetchReleaseStatus = useCallback(async () => {
    setRelease((prev) => ({ ...prev, status: "checking", note: "최신 APK 빌드 상태를 확인하고 있어요." }));
    try {
      const [relRes, runRes] = await Promise.all([
        fetch(`https://api.github.com/repos/${GITHUB_OWNER}/${GITHUB_REPO}/releases/latest`, {
          headers: { Accept: "application/vnd.github+json" },
        }),
        fetch(`https://api.github.com/repos/${GITHUB_OWNER}/${GITHUB_REPO}/actions/runs?per_page=1`, {
          headers: { Accept: "application/vnd.github+json" },
        }),
      ]);

      let latestRunUrl = ACTIONS_URL;
      let latestRunStatus = "";
      let latestRunConclusion = "";

      if (runRes.ok) {
        const runJson = await runRes.json();
        const run = runJson?.workflow_runs?.[0];
        if (run) {
          latestRunUrl = run.html_url || ACTIONS_URL;
          latestRunStatus = run.status || "";
          latestRunConclusion = run.conclusion || "";
        }
      }

      if (relRes.ok) {
        const relJson = await relRes.json();
        const apkAsset = (relJson.assets || []).find((a: { name?: string }) =>
          typeof a.name === "string" && a.name.endsWith(".apk")
        );
        if (apkAsset?.browser_download_url) {
          setRelease({
            status: "ready",
            tag: relJson.tag_name || DEFAULT_TAG,
            apkName: apkAsset.name,
            apkUrl: apkAsset.browser_download_url,
            sizeBytes: apkAsset.size || null,
            updatedAt: apkAsset.updated_at || relJson.published_at || null,
            runUrl: latestRunUrl,
            note: "최신 arm64 안드로이드 APK가 준비되어 바로 내려받을 수 있어요.",
          });
          return;
        }
      }

      if (latestRunStatus === "queued" || latestRunStatus === "in_progress") {
        setRelease({
          status: "building",
          tag: DEFAULT_TAG,
          apkName: DEFAULT_APK_NAME,
          apkUrl: null,
          sizeBytes: null,
          updatedAt: null,
          runUrl: latestRunUrl,
          note: "GitHub에서 Rust 코어와 안드로이드 APK를 빌드하고 있어요. 보통 3~5분 걸려요.",
        });
      } else if (latestRunConclusion === "failure") {
        setRelease({
          status: "failed",
          tag: DEFAULT_TAG,
          apkName: DEFAULT_APK_NAME,
          apkUrl: null,
          sizeBytes: null,
          updatedAt: null,
          runUrl: latestRunUrl,
          note: "최근 자동 빌드가 실패했어요. 빌드 로그를 확인해 주세요.",
        });
      } else {
        setRelease({
          status: "building",
          tag: DEFAULT_TAG,
          apkName: DEFAULT_APK_NAME,
          apkUrl: null,
          sizeBytes: null,
          updatedAt: null,
          runUrl: latestRunUrl,
          note: "빌드가 곧 시작되거나 릴리스를 게시하는 중이에요. 잠시 후 새로고침해 주세요.",
        });
      }
    } catch {
      setRelease({
        status: "ready",
        tag: DEFAULT_TAG,
        apkName: DEFAULT_APK_NAME,
        apkUrl: `${REPO_URL}/releases/latest/download/${DEFAULT_APK_NAME}`,
        sizeBytes: null,
        updatedAt: null,
        runUrl: ACTIONS_URL,
        note: "직접 릴리스 다운로드 링크로 연결했어요.",
      });
    }
  }, []);

  useEffect(() => {
    fetchReleaseStatus();
  }, [fetchReleaseStatus]);

  const statusBadge =
    release.status === "ready"
      ? { text: "APK 다운로드 가능", cls: "bg-emerald-50 text-emerald-700 border-emerald-200" }
      : release.status === "failed"
        ? { text: "빌드 확인 필요", cls: "bg-red-50 text-red-700 border-red-200" }
        : { text: "GitHub 빌드 진행 중", cls: "bg-amber-50 text-amber-700 border-amber-200" };

  return (
    <div className="min-h-screen bg-[#F8FAFC] text-[#0F172A] [word-break:keep-all]">
      <header className="border-b border-slate-200 bg-white/95 backdrop-blur sticky top-0 z-10">
        <div className="mx-auto flex max-w-5xl items-center justify-between px-5 py-4 gap-3">
          <div className="flex items-center gap-3">
            <span className="inline-flex h-8 w-8 items-center justify-center rounded-lg bg-[#1D4ED8] text-sm font-bold text-white">
              MC
            </span>
            <span className="text-base font-bold tracking-tight">MultiCam Tracker</span>
          </div>
          <div className="flex items-center gap-2 text-xs font-medium">
            <span className="hidden sm:inline rounded-full bg-slate-100 px-2.5 py-1 text-slate-700">
              Android 13+ · arm64
            </span>
            <span className={`rounded-full px-2.5 py-1 border ${statusBadge.cls}`}>
              {statusBadge.text}
            </span>
          </div>
        </div>
      </header>

      <main className="mx-auto max-w-5xl px-5 py-9 space-y-8">
        <section className="grid gap-8 md:grid-cols-12 items-start">
          <div className="md:col-span-7 space-y-5">
            <h1 className="text-3xl md:text-4xl font-bold tracking-[-0.02em] leading-tight text-slate-900">
              후면 3중 카메라 실시간 물체 추적 앱
            </h1>
            <p className="text-base leading-[1.75] text-slate-600">
              초광각 카메라로 타겟을 놓치지 않고 상시 추적하면서, 예상 거리에 따라 광각과 망원 화면을 자동으로 전환합니다.
              핵심 비전·좌표 매핑·칼만 필터·거리 추정은 모두 Rust 네이티브 엔진으로 동작합니다.
            </p>

            <div className="rounded-xl border border-slate-200 bg-white p-4 space-y-3">
              <div className="flex flex-wrap items-center justify-between gap-2 text-xs text-slate-600">
                <span className="font-semibold text-slate-900">{release.apkName}</span>
                <span>
                  {release.sizeBytes ? `${formatBytes(release.sizeBytes)}` : "arm64-v8a"}
                  {release.updatedAt ? ` · ${formatKoreanDate(release.updatedAt)}` : ""}
                </span>
              </div>
              <p className="text-sm text-slate-600">{release.note}</p>

              <div className="flex flex-wrap items-center gap-2.5 pt-1">
                {release.apkUrl ? (
                  <a
                    href={release.apkUrl}
                    className="inline-flex items-center justify-center rounded-lg bg-[#1D4ED8] px-5 py-2.5 text-sm font-semibold text-white hover:bg-blue-700 transition"
                  >
                    APK 다운로드 ({release.tag})
                  </a>
                ) : (
                  <a
                    href={release.runUrl || ACTIONS_URL}
                    target="_blank"
                    rel="noreferrer"
                    className="inline-flex items-center justify-center rounded-lg bg-[#0F172A] px-5 py-2.5 text-sm font-semibold text-white hover:bg-slate-800 transition"
                  >
                    GitHub 빌드 진행 보기
                  </a>
                )}

                <button
                  type="button"
                  onClick={fetchReleaseStatus}
                  className="rounded-lg border border-slate-300 bg-white px-4 py-2.5 text-sm font-medium text-slate-700 hover:bg-slate-50"
                >
                  상태 새로고침
                </button>

                <a
                  href={RELEASES_URL}
                  target="_blank"
                  rel="noreferrer"
                  className="rounded-lg border border-slate-200 bg-slate-50 px-3.5 py-2.5 text-sm font-medium text-slate-700 hover:bg-slate-100"
                >
                  릴리스 페이지
                </a>
              </div>
            </div>

            <div>
              <button
                type="button"
                onClick={() => setShowGuide((v) => !v)}
                className="text-sm font-semibold text-[#1D4ED8] hover:underline"
              >
                {showGuide ? "안드로이드 설치 방법 숨기기" : "안드로이드 설치 방법 보기"}
              </button>
              {showGuide && (
                <ol className="mt-3 rounded-xl border border-slate-200 bg-white p-5 text-sm leading-[1.75] text-slate-700 space-y-1.5 list-decimal list-inside">
                  <li>안드로이드 13 이상 스마트폰에서 위 <strong>APK 다운로드</strong> 버튼을 눌러 파일을 저장하세요.</li>
                  <li>내 파일 앱에서 APK를 열고 <strong>출처를 알 수 없는 앱 설치</strong>를 허용한 뒤 설치하세요.</li>
                  <li>앱 실행 후 카메라 권한을 허용하면 후면 초광각·광각·망원 물리 렌즈를 자동 분류해요.</li>
                  <li>프리뷰 화면에서 추적할 대상을 터치하면 거리·속도·편차 각도와 궤적이 실시간 표시돼요.</li>
                </ol>
              )}
            </div>
          </div>

          <div className="md:col-span-5 rounded-2xl border border-slate-200 bg-white p-5 space-y-4">
            <div className="flex items-center justify-between border-b border-slate-100 pb-3">
              <span className="text-sm font-semibold text-slate-900">3중 물리 카메라 파이프라인</span>
              <span className="text-xs text-slate-500">3↔2 스트림 자동 폴백</span>
            </div>
            <div className="space-y-3">
              {LENSES.map((lens) => (
                <div key={lens.name} className="rounded-xl border border-slate-100 bg-slate-50/70 p-3.5">
                  <div className="flex items-center justify-between">
                    <span className="text-sm font-semibold text-slate-900">{lens.name}</span>
                    <span className="rounded px-2 py-0.5 text-[11px] font-semibold bg-emerald-50 text-emerald-700 border border-emerald-200">
                      {lens.badge}
                    </span>
                  </div>
                  <p className="mt-1 text-xs font-medium text-slate-700">{lens.role}</p>
                  <p className="text-xs text-slate-500">{lens.spec}</p>
                </div>
              ))}
            </div>
          </div>
        </section>

        <section className="rounded-2xl border border-slate-200 bg-white p-6 space-y-4">
          <h2 className="text-lg font-bold tracking-tight text-slate-900">다중 렌즈 하이브리드 거리 추정</h2>
          <div className="grid gap-4 md:grid-cols-3">
            {DEPTH_STACK.map((item) => (
              <div key={item.step} className="rounded-xl border border-slate-100 bg-slate-50/60 p-4 space-y-1.5">
                <span className="text-xs font-semibold text-[#1D4ED8]">{item.step}</span>
                <h3 className="text-sm font-bold text-slate-900">{item.title}</h3>
                <p className="text-xs leading-[1.7] text-slate-600">{item.desc}</p>
              </div>
            ))}
          </div>
        </section>

        <section className="rounded-2xl border border-slate-200 bg-white p-6 space-y-4">
          <div className="flex items-center justify-between">
            <h2 className="text-lg font-bold tracking-tight text-slate-900">APK에 포함된 핵심 모듈 (1~5단계)</h2>
            <a
              href={REPO_URL}
              target="_blank"
              rel="noreferrer"
              className="text-xs font-semibold text-[#1D4ED8] hover:underline"
            >
              소스 코드 보기
            </a>
          </div>
          <div className="grid gap-4 sm:grid-cols-2">
            {INCLUDED_MODULES.map((m) => (
              <div key={m.title} className="rounded-xl border border-slate-100 bg-slate-50/50 p-4 space-y-1">
                <h3 className="text-sm font-bold text-slate-900">{m.title}</h3>
                <p className="text-xs leading-[1.7] text-slate-600">{m.desc}</p>
              </div>
            ))}
          </div>
        </section>
      </main>
    </div>
  );
}
