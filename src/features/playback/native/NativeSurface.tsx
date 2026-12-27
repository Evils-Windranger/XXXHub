import { forwardRef, useLayoutEffect, useRef } from "react";
import { isAndroid } from "../../../shared/api/api";
import { DanmakuCanvas } from "../../danmaku/DanmakuCanvas";
import type { VideoHandle } from "../VideoSurface";
import { startNative, type NativeProps } from "./controller";
import "./native.css";

export default forwardRef<VideoHandle, NativeProps>(function NativeSurface(props, forwarded) {
  const host = useRef<HTMLDivElement>(null);
  const canvas = useRef<HTMLCanvasElement>(null);
  const media = useRef<HTMLVideoElement>(null);
  const current = useRef(props);
  current.current = props;
  const session = useRef<ReturnType<typeof startNative> | null>(null);
  const { route, streamKey, measurementKey, volume, muted, rate, backgroundPlay, videoElementRef } = props;
  useLayoutEffect(() => {
    const video = media.current!;
    const adapter = startNative(() => current.current, host.current!, video, canvas.current);
    session.current = adapter;
    return () => {
      session.current = null;
      adapter.cleanup();
    };
  }, [route, streamKey, measurementKey]);
  useLayoutEffect(() => {
    const instance = session.current!;
    if (typeof forwarded === "function") forwarded(instance.handle);
    else if (forwarded) forwarded.current = instance.handle;
    if (videoElementRef) videoElementRef.current = media.current;
    return () => {
      if (typeof forwarded === "function") forwarded(null);
      else if (forwarded) forwarded.current = null;
      if (videoElementRef) videoElementRef.current = null;
    };
  }, [forwarded, videoElementRef, route, streamKey, measurementKey]);
  useLayoutEffect(() => { session.current?.handle.mute(!!muted); }, [muted]);
  useLayoutEffect(() => { session.current?.handle.volume(volume ?? 1); }, [volume]);
  useLayoutEffect(() => { session.current?.handle.rate(rate ?? 1); }, [rate]);
  useLayoutEffect(() => { session.current?.adjustFit(); }, [route, streamKey, measurementKey, props.fit]);
  useLayoutEffect(() => { session.current?.applyPlay(); }, [backgroundPlay]);
  return (
    <div ref={host} data-hg-video-surface="1" className="relative isolate h-full w-full" onClick={props.onClick}>
      <video hidden aria-hidden="true" ref={media} preload="none" />
      {!isAndroid && <canvas ref={canvas} className={`relative z-[1] w-full h-full bg-black ${props.className ?? ""}`}
        style={{ objectFit: props.fit ?? "contain" }} />}
      {props.danmaku && <DanmakuCanvas videoRef={media} active {...props.danmaku} />}
    </div>
  );
});
