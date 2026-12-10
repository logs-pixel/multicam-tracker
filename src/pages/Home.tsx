import { useCallback, useEffect, useState } from "react";

const GITHUB_OWNER = "logs-pixel";
const GITHUB_REPO = "multicam-tracker";
const DEFAULT_TAG = "v0.5.0";
const DEFAULT_APK_NAME = "multicam-tracker-v0.5.0-arm64.apk";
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

const HIGHLIGHTS = [
  {
    eyebrow: "초저지연 파이프라인",
    title: "320×320 XNNPACK + Rust 3×3 추적",
    desc: "NNAPI 파티션 스파이크를 없애고 Snapdragon 8 Elite SIMD 6스레드와 경량 Rust 추적기로 100ms 이내 응답을 목표로 설계했어요.",
  },
  {
    eyebrow: "테슬라 FSD 스타일",
    title: "3D 리얼리티뷰",
    desc: "감지된 사람·차량·이륜차·사물을 60fps 위치 보간, 3면 광원 셰이딩, 주행 경로 리본으로 3D 공간에 표현해요. 드래그로 틸트와 회전을 조절할 수 있어요.",
  },
  {
    eyebrow: "토스·애플 미니멀 HUD",
    title: "본질 기능만 남긴 조작",
    desc: "상단 다이나믹 필과 [0.6x · 1x · 3x · 자동] 배율 휠, 핵심 4개 액션(PIP · 구역경보 · MP4 녹화 · 필터)으로 한 손 조작에 맞췄어요.",
  },
  {
    eyebrow: "다중 타겟 & 3중 카메라",
    title: "최대 4개 동시 잠금과 PIP 스왑",
    desc: "화면을 탭해 최대 4개 대상을 동시에 잠그고 거리·속도를 비교할 수 있어요. PIP 보조 렌즈 창을 탭하면 메인 렌즈와 바로 바뀌어요.",
  },
];

const LENSES = [
  { zoom: "0.6x", name: "초광각 (UW)", desc: "직접 전환 · PIP 보조 · 광역 상시 감시" },
  { zoom: "1x", name: "광각 (Wide)", desc: "메인 프리뷰 · 3:4 무왜곡 비율 보정" },
  { zoom: "3x", name: "망원 (Tele)", desc: "원거리 자동 전환 · 3중 시차 거리 융합" },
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
  const [showGuide, setShowGuide] = useState(false);
  const [release, setRelease] = useState<LiveReleaseState>({
    status: "checking",
    tag: DEFAULT_TAG,
    apkName: DEFAULT_APK_NAME,
    apkUrl: null,
    sizeBytes: null,
    updatedAt: null,
    runUrl: ACTIONS_URL,
    note: "최신 릴리스와 빌드 상태를 확인하고 있어요.",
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
        const apkAsset = (relJson.assets || []).find(
          (a: { name?: string }) => typeof a.name === "string" && a.name.endsWith(".apk"),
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
            note: "최신 arm64 안드로이드 APK가 준비되어 바로 설치할 수 있어요.",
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
          note: "새 버전 APK를 빌드하고 있어요. 보통 3분 정도 걸려요.",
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
          note: "최근 자동 빌드가 실패했어요. 빌드 기록을 확인해 주세요.",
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
          note: "릴리스를 게시하는 중이에요. 잠시 후 새로고침해 주세요.",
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
        note: "직접 다운로드 링크로 연결했어요.",
      });
    }
  }, []);

  useEffect(() => {
    fetchReleaseStatus();
  }, [fetchReleaseStatus]);

  const badge =
    release.status === "ready"
      ? { text: `${release.tag} 설치 가능`, cls: "bg-[#E8F3FF] text-[#1B64DA]" }
      : release.status === "failed"
        ? { text: "빌드 확인 필요", cls: "bg-[#FFECEC] text-[#D93025]" }
        : { text: "빌드 진행 중", cls: "bg-[#FFF4E5] text-[#B45309]" };

  return (
    <div className="min-h-screen bg-[#F9FAFB] text-[#191F28] [word-break:keep-all]">
      <header className="sticky top-0 z-10 border-b border-[#E5E8EB]/80 bg-white/90 backdrop-blur-md">
        <div className="mx-auto flex max-w-4xl items-center justify-between px-5 py-3.5">
          <div className="flex items-center gap-2.5">
            <span className="inline-flex h-8 w-8 items-center justify-center rounded-xl bg-[#191F28] text-xs font-bold text-white">
              MC
            </span>
            <span className="text-[15px] font-bold tracking-[-0.02em]">MultiCam Tracker</span>
          </div>
          <span className={`rounded-full px-3 py-1 text-xs font-semibold ${badge.cls}`}>
            {badge.text}
          </span>
        </div>
      </header>

      <main className="mx-auto max-w-4xl px-5 py-10 sm:py-14 space-y-10">
        {/* Hero & Download Card */}
        <section className="space-y-6">
          <div className="space-y-3 max-w-2xl">
            <p className="text-sm font-semibold text-[#3182F6]">
              갤럭시 S25+ · Android 15 · arm64 최적화
            </p>
            <h1 className="text-3xl sm:text-[40px] font-bold tracking-[-0.03em] leading-[1.22] text-[#191F28]">
              군더더기 없이 빠르게,
              <br />
              3중 카메라 실시간 추적
            </h1>
            <p className="text-[15px] sm:text-base leading-[1.75] text-[#4E5968]">
              0.6x·1x·3x 렌즈를 한 손으로 전환하고 최대 4개 대상을 동시에 추적해요.
              테슬라 스타일 3D 리얼리티뷰와 HUD 포함 MP4 녹화까지 본질 기능만 남겼어요.
            </p>
          </div>

          <div className="rounded-3xl bg-white p-6 sm:p-7 shadow-[0_2px_20px_rgba(0,0,0,0.04)] border border-[#E5E8EB]/70 space-y-5">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <div className="space-y-0.5">
                <p className="text-[15px] font-bold text-[#191F28]">{release.apkName}</p>
                <p className="text-xs text-[#6B7684]">
                  {release.sizeBytes ? formatBytes(release.sizeBytes) : "arm64-v8a"}
                  {release.updatedAt ? ` · ${formatKoreanDate(release.updatedAt)}` : ""}
                </p>
              </div>
              <button
                type="button"
                onClick={fetchReleaseStatus}
                className="rounded-xl bg-[#F2F4F6] px-3.5 py-2 text-xs font-semibold text-[#333D4B] hover:bg-[#E5E8EB] transition"
              >
                상태 새로고침
              </button>
            </div>

            <p className="text-sm text-[#4E5968]">{release.note}</p>

            <div className="flex flex-wrap items-center gap-3">
              {release.apkUrl ? (
                <a
                  href={release.apkUrl}
                  className="inline-flex items-center justify-center rounded-2xl bg-[#3182F6] px-6 py-3.5 text-sm font-bold text-white hover:bg-[#1B64DA] transition"
                >
                  APK 다운로드 ({release.tag})
                </a>
              ) : (
                <a
                  href={release.runUrl || ACTIONS_URL}
                  target="_blank"
                  rel="noreferrer"
                  className="inline-flex items-center justify-center rounded-2xl bg-[#191F28] px-6 py-3.5 text-sm font-bold text-white hover:bg-[#333D4B] transition"
                >
                  빌드 진행 상황 보기
                </a>
              )}

              <a
                href={RELEASES_URL}
                target="_blank"
                rel="noreferrer"
                className="inline-flex items-center justify-center rounded-2xl border border-[#E5E8EB] bg-white px-5 py-3.5 text-sm font-semibold text-[#333D4B] hover:bg-[#F9FAFB] transition"
              >
                모든 릴리스
              </a>

              <button
                type="button"
                onClick={() => setShowGuide((v) => !v)}
                className="ml-auto text-sm font-semibold text-[#3182F6] hover:underline"
              >
                {showGuide ? "설치 방법 접기" : "설치 방법 보기"}
              </button>
            </div>

            {showGuide && (
              <ol className="rounded-2xl bg-[#F9FAFB] p-5 text-sm leading-[1.8] text-[#333D4B] space-y-1.5 list-decimal list-inside">
                <li>갤럭시 S25+에서 위 <strong>APK 다운로드</strong> 버튼을 눌러 파일을 저장하세요.</li>
                <li>내 파일 앱에서 APK를 열고 <strong>출처를 알 수 없는 앱 설치</strong>를 허용해 주세요.</li>
                <li>앱 실행 후 카메라 권한을 허용하면 후면 3중 물리 렌즈를 자동으로 잡아요.</li>
                <li>화면을 탭해 최대 4개 대상을 잠그거나 상단에서 <strong>리얼리티</strong> 모드로 전환해 보세요.</li>
              </ol>
            )}
          </div>
        </section>

        {/* 3 Lenses Strip */}
        <section className="grid gap-3 sm:grid-cols-3">
          {LENSES.map((lens) => (
            <div
              key={lens.zoom}
              className="rounded-2xl bg-white p-5 border border-[#E5E8EB]/70 space-y-1.5"
            >
              <div className="flex items-center justify-between">
                <span className="text-sm font-bold text-[#191F28]">{lens.name}</span>
                <span className="rounded-full bg-[#F2F4F6] px-2.5 py-0.5 text-xs font-bold text-[#3182F6]">
                  {lens.zoom}
                </span>
              </div>
              <p className="text-xs leading-[1.7] text-[#4E5968]">{lens.desc}</p>
            </div>
          ))}
        </section>

        {/* v0.5.0 Highlights */}
        <section className="space-y-4">
          <div className="flex items-center justify-between">
            <h2 className="text-lg font-bold tracking-[-0.02em] text-[#191F28]">
              v0.5.0 핵심 업그레이드
            </h2>
            <a
              href={REPO_URL}
              target="_blank"
              rel="noreferrer"
              className="text-xs font-semibold text-[#6B7684] hover:text-[#191F28]"
            >
              소스 코드 보기
            </a>
          </div>
          <div className="grid gap-4 sm:grid-cols-2">
            {HIGHLIGHTS.map((item) => (
              <div
                key={item.title}
                className="rounded-2xl bg-white p-5 border border-[#E5E8EB]/70 space-y-1.5"
              >
                <p className="text-xs font-semibold text-[#3182F6]">{item.eyebrow}</p>
                <h3 className="text-[15px] font-bold text-[#191F28]">{item.title}</h3>
                <p className="text-xs leading-[1.75] text-[#4E5968]">{item.desc}</p>
              </div>
            ))}
          </div>
        </section>
      </main>
    </div>
  );
}
