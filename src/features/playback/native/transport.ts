import { invoke } from "@tauri-apps/api/core";
import { isAndroid } from "../../../shared/api/api";

export type Clock = {
  time: number; duration: number; paused: boolean; ended: boolean;
  ready: boolean; error: boolean; width: number; height: number;
};
type Action = "open" | "play" | "pause" | "close" | "status" | "volume" | "rate" | "fit" | "seek" | "layout";

// A command chain per lease preserves ordering (especially pause during startup).
// Creating a new surface must not resurrect a disposed pending open.
export function connect(route: string, failed: () => void) {
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  const session = Array.from(bytes, b => b.toString(16).padStart(2, "0")).join("");
  let disposed = false, opened = false;
  let queue = Promise.resolve();
  function send(action: Action, value?: number, rect?: number[]): Promise<Clock | undefined> {
    const result = queue.then(async () => {
      if (disposed && (action !== "close" || !opened)) return;
      if (action === "open") opened = true;
      return invoke<Clock>("native_player_command", {
        session, action, value, rect, route: action === "open" ? route : undefined,
      });
    }).catch(() => { if (!disposed) failed(); return undefined; });
    queue = result.then(() => {});
    return result;
  }
  void send("open");
  return {
    send,
    // Unsupported track operations are nonfatal. Serialize them with seek/close
    // without allowing a rejected menu request to break the playback queue.
    trackCommand<T>(action: "tracks" | "audio" | "subtitle", value?: number): Promise<T> {
      const result = queue.then(async () => {
        if (disposed || !opened) throw new Error();
        const data = await invoke<T>("native_player_command", { session, action, value });
        if (disposed) throw new Error();
        return data;
      });
      queue = result.then(() => {}, () => {});
      return result;
    },
    frame: (width: number, height: number) =>
      invoke<ArrayBuffer>("native_player_frame", { session, width, height }),
    close() {
      if (!disposed) {
        disposed = true;
        void send("close");
      }
      return queue;
    },
  };
}

export type Transport = ReturnType<typeof connect>;

export function renderFrames(player: Transport, canvas: HTMLCanvasElement, clock: Clock, failed: () => void) {
  const context = canvas.getContext("2d", { alpha: false });
  if (!context) { failed(); return () => {}; }
  let stopped = false, busy = false, painted = false;
  let timer = 0, firstRequest = 0;
  function schedule(delay: number) {
    window.clearTimeout(timer);
    if (!stopped && !document.hidden) timer = window.setTimeout(paint, delay);
  }
  function visibility() {
    firstRequest = 0;
    if (!busy) schedule(0);
  }
  async function paint() {
    if (stopped || busy || document.hidden) return;
    const { width, height } = clock;
    const box = canvas.getBoundingClientRect();
    if (!width || !height || !box.width || !box.height) {
      firstRequest = 0;
      schedule(160);
      return;
    }
    const start = performance.now();
    firstRequest ||= start;
    if (!painted && start - firstRequest > 8000) { failed(); return; }
    // 裁切或拉伸时按需求较高的一轴取样，保持源比例，由 CSS 完成最终适配。
    const fit = canvas.style.objectFit;
    const scale = fit === "cover" || fit === "fill" ? Math.max : Math.min;
    const demand = scale(box.width / width, box.height / height) * (window.devicePixelRatio || 1);
    const ratio = Math.min(1, demand, 1920 / Math.max(width, height), 1080 / Math.min(width, height));
    const w = Math.max(1, Math.round(width * ratio));
    const h = Math.max(1, Math.round(height * ratio));
    busy = true;
    try {
      const data = await player.frame(w, h);
      if (stopped) return;
      if (data.byteLength) {
        if (data.byteLength !== w * h * 4) throw new Error();
        const image = new ImageData(new Uint8ClampedArray(data), w, h);
        if (canvas.width !== w) canvas.width = w;
        if (canvas.height !== h) canvas.height = h;
        context!.putImageData(image, 0, 0);
        painted = true;
      }
    } catch { if (!stopped) failed(); return; }
    finally { busy = false; }
    // 暂停后仍拉取跳转、字幕和尺寸更新；后台不再发起 IPC。
    const interval = (clock.paused || clock.ended) && painted ? 150 : 1000 / 30;
    schedule(Math.max(0, Math.ceil(interval - (performance.now() - start))));
  }
  document.addEventListener("visibilitychange", visibility);
  void paint();
  return () => {
    stopped = true;
    window.clearTimeout(timer);
    document.removeEventListener("visibilitychange", visibility);
  };
}

// Media3 renders into a TextureView below the WebView. Clear only the
// active player's ancestors, never touch overlays or their input handlers.
export function exposeTexture(player: Transport, host: HTMLDivElement) {
  if (!isAndroid) return () => {};
  const parents: HTMLElement[] = [];
  for (let p: HTMLElement | null = host; p; p = p.parentElement) {
    parents.push(p);
    p.classList.add("hg-native-underlay");
  }
  let prev = "", raf = 0, dirty = false;
  const unit = (n: number) => Math.min(1, Math.max(0, n));
  const position = () => {
    raf = requestAnimationFrame(position);
    if (dirty || !innerWidth || !innerHeight) return;
    const { left, top, width, height } = host.getBoundingClientRect();
    const rect = [unit(left / innerWidth), unit(top / innerHeight), unit(width / innerWidth), unit(height / innerHeight)];
    const next = rect.map(n => n.toFixed(4)).join(",");
    if (prev === next) return;
    prev = next; dirty = true;
    void player.send("layout", undefined, rect).then(() => { dirty = false; });
  };
  position();
  return () => {
    cancelAnimationFrame(raf);
    parents.forEach(p => p.classList.remove("hg-native-underlay"));
  };
}
