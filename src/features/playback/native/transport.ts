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
  let stopped = false, timer = 0, painted = false;
  let firstRequest = 0;
  async function paint() {
    if (stopped) return;
    if (document.hidden || !clock.width || !clock.height) {
      firstRequest = 0;
      timer = window.setTimeout(paint, 160);
      return;
    }
    firstRequest ||= performance.now();
    if (!painted && performance.now() - firstRequest > 8000) { failed(); return; }
    const ratio = Math.min(1, 960 / Math.max(clock.width, clock.height), 720 / Math.min(clock.width, clock.height));
    const w = Math.max(1, Math.round(clock.width * ratio));
    const h = Math.max(1, Math.round(clock.height * ratio));
    try {
      const data = await player.frame(w, h);
      if (stopped) return;
      const rgba = new Uint8ClampedArray(data);
      if (rgba.length) {
        if (rgba.length !== w * h * 4) throw new Error();
        if (canvas.width !== w || canvas.height !== h) { canvas.width = w; canvas.height = h; }
        context!.putImageData(new ImageData(rgba, w, h), 0, 0);
        painted = true;
      }
    } catch { if (!stopped) failed(); return; }
    // Keep at most one IPC frame in flight. A paused seek still needs a redraw.
    timer = window.setTimeout(paint, clock.paused && painted ? 150 : 32);
  }
  void paint();
  return () => { stopped = true; window.clearTimeout(timer); };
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
