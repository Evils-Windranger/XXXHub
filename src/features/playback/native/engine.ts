import { isAndroid, platform } from "../../../shared/api/api";
import { STORAGE_KEYS } from "../../../shared/storage/storage";
import { isDirectMediaUrl, isFlvMediaUrl, playbackSource } from "../mediaTransport";

export const nativePlatform = isAndroid || ["windows", "macos", "linux"].includes(platform);
export type Preference = "auto" | "native" | "web";
export function preference(): Preference {
  try {
    const mode = localStorage.getItem(STORAGE_KEYS.directPlayer);
    if (mode === "web" || mode === "native") return mode;
  } catch { /* private context */ }
  return "auto";
}

export function directRoute(src: string, direct = false, flv = false) {
  if (!nativePlatform || !src || !("__TAURI_INTERNALS__" in window) ||
      isFlvMediaUrl(src, flv) || !isDirectMediaUrl(src, direct)) return "";
  const { route } = playbackSource(src, false, direct, false);
  return route.startsWith("/seg?") ? route : "";
}

// A timeupdate/playing event proves the media clock is running, not that
// the decoder delivered pictures. Never count seeks, background or stalls.
export function watchFrames(video: HTMLVideoElement, failed: () => void) {
  let start = 0, last = -1, travel = 0, frames = -1;
  let stopped = false;
  const reset = () => { start = 0; last = -1; travel = 0; frames = -1; };
  const sample = () => {
    if (stopped || document.hidden || video.paused || video.seeking || video.ended ||
        video.readyState < 2 || video.error || !video.isConnected) { reset(); return; }
    const time = video.currentTime;
    const delta = time - last;
    let total = -1;
    try {
      total = video.getVideoPlaybackQuality?.().totalVideoFrames ??
        (video as HTMLVideoElement & { webkitDecodedFrameCount?: number }).webkitDecodedFrameCount ?? -1;
    } catch { /* unsupported by older WebViews */ }
    const hasSize = video.videoWidth > 0 && video.videoHeight > 0;
    // Unknown counters and a non-zero size are not evidence of decoder failure.
    if (hasSize && total <= 0 || total > frames || last < 0 || delta < 0 || delta > Math.max(1, video.playbackRate * 1.4)) {
      reset();
    } else if (delta > 0) {
      start ||= performance.now();
      travel += delta;
      if (travel >= 2.5 && performance.now() - start >= (hasSize ? 6000 : 3200)) {
        stopped = true;
        failed();
      }
    }
    last = time;
    frames = total;
  };
  const events = ["pause", "seeking", "waiting", "emptied", "ratechange"];
  events.forEach(key => video.addEventListener(key, reset));
  video.addEventListener("timeupdate", sample);
  document.addEventListener("visibilitychange", reset);
  return () => {
    stopped = true;
    events.forEach(key => video.removeEventListener(key, reset));
    video.removeEventListener("timeupdate", sample);
    document.removeEventListener("visibilitychange", reset);
  };
}
