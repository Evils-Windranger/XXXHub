package com.hghubx.media

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.annotation.Keep
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import org.json.JSONObject

// Both editions use this exact JNI name. Never install a JavascriptInterface
// for native playback: the Rust lease owner is the only caller.
@Keep
@androidx.annotation.OptIn(UnstableApi::class)
object NativePlayerBridge {
  private val main = Handler(Looper.getMainLooper())
  @Volatile private var host: Host? = null

  private external fun register()

  fun bind(owner: LifecycleOwner, web: WebView, background: () -> Boolean = { false }) {
    if (owner.lifecycle.currentState == Lifecycle.State.DESTROYED) return
    try { register() } catch (_: UnsatisfiedLinkError) { return }
    host?.destroy()
    val next = Host(owner.lifecycle, web, background)
    host = next
    owner.lifecycle.addObserver(next)
  }

  fun backgroundChanged(owner: LifecycleOwner) {
    host?.takeIf { it.lifecycle === owner.lifecycle }?.pauseIfHidden()
  }

  // Rust SERIAL orders calls; capture the binding before posting so queued
  // work cannot cross an Activity recreation. A timed-out close still drains.
  fun request(
    session: String, action: String, url: String,
    x: Double, y: Double, w: Double, h: Double,
  ): String? {
    val bound = host ?: return null
    if (Looper.myLooper() == Looper.getMainLooper()) return null
    val task = FutureTask<String?> {
      if (host !== bound) null else bound.execute(session, action, url, x, y, w, h)
    }
    if (!main.post(task)) return null
    return try {
      task.get(5, TimeUnit.SECONDS)
    } catch (_: Exception) {
      if (action != "close") task.cancel(false)
      null
    }
  }

  private class Host(
    val lifecycle: Lifecycle,
    val web: WebView,
    val background: () -> Boolean,
  ) : LifecycleEventObserver {
    private var active: Playback? = null

    override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
      when (event) {
        Lifecycle.Event.ON_STOP -> pauseIfHidden()
        Lifecycle.Event.ON_DESTROY -> destroy()
        else -> Unit
      }
    }

    private fun allowed() = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) || background()

    fun pauseIfHidden() {
      if (!allowed()) active?.player?.pause()
    }

    fun destroy() {
      if (host === this) host = null
      lifecycle.removeObserver(this)
      close()
    }

    private fun close() {
      val old = active ?: return
      active = null
      old.release()
    }

    fun execute(
      session: String, action: String, url: String,
      x: Double, y: Double, w: Double, h: Double,
    ): String? {
      if (action == "open") {
        if (!allowed() || !web.isAttachedToWindow || !web.isHardwareAccelerated) return null
        val parent = web.parent as? FrameLayout ?: return null
        val segment = NativeSegment(session, url)
        close()
        val next = Playback(session, web, parent, segment)
        active = next
        try {
          next.prepare()
          return next.status()
        } catch (_: Throwable) {
          close()
          return null
        }
      }
      val current = active?.takeIf { it.session == session }
      if (action == "close") {
        if (current != null) close()
        return "null"
      }
      current ?: return null
      val player = current.player
      when (action) {
        "layout" -> {
          current.layout(doubleArrayOf(x, y, w, h))
          return "null"
        }
        "fit" -> current.fit(x.toInt())
        "play" -> {
          if (!allowed() || current.failed) return null
          if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
          player.play()
        }
        "pause" -> player.pause()
        "seek" -> player.seekTo((x * 1000).roundToLong())
        "volume" -> player.volume = x.toFloat()
        "rate" -> player.setPlaybackSpeed(x.toFloat())
        "status" -> Unit
        else -> return null
      }
      return current.status()
    }
  }
}

@androidx.annotation.OptIn(UnstableApi::class)
private class Playback(
  val session: String,
  private val web: WebView,
  private val parent: FrameLayout,
  private val segment: NativeSegment,
) : Player.Listener {
  private val layer = FrameLayout(web.context).apply {
    setBackgroundColor(Color.BLACK)
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    descendantFocusability = FrameLayout.FOCUS_BLOCK_DESCENDANTS
    isClickable = false
    isFocusable = false
  }
  private val texture = TextureView(web.context).apply {
    isClickable = false
    isFocusable = false
  }
  private var rect: DoubleArray? = null
  private var size = VideoSize.UNKNOWN
  private var rendered = false
  private var released = false
  var failed = false
    private set
  private val resized = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> resize() }

  val player: ExoPlayer

  init {
    Log.setLogLevel(Log.LOG_LEVEL_OFF)
    val renderers = DefaultRenderersFactory(web.context)
      .setMediaCodecSelector(MediaCodecSelector { mime, secure, tunneling ->
        val codecs = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
        if (mime.startsWith("video/")) codecs.sortedByDescending { it.hardwareAccelerated } else codecs
      })
      .setEnableDecoderFallback(true)
    player = ExoPlayer.Builder(web.context, renderers)
      .setLooper(Looper.getMainLooper())
      .setUsePlatformDiagnostics(false)
      .setHandleAudioBecomingNoisy(true)
      .build()
  }

  fun prepare() {
    // Keep the texture attached even before the first layout: paused playback
    // needs a real surface for onRenderedFirstFrame. WebView stays on top.
    layer.addView(texture, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
    parent.addView(layer, parent.indexOfChild(web), FrameLayout.LayoutParams(1, 1))
    web.addOnLayoutChangeListener(resized)
    val source = ProgressiveMediaSource.Factory(segment)
      .setDrmSessionManagerProvider { DrmSessionManager.DRM_UNSUPPORTED }
      .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0))
      .createMediaSource(MediaItem.fromUri(NativeSegment.mediaUri))
    player.addListener(this)
    player.playWhenReady = false
    player.setVideoTextureView(texture)
    player.setMediaSource(source)
    player.prepare()
  }

  override fun onPlayerError(error: PlaybackException) {
    if (!released) failed = true
  }

  override fun onPlaybackStateChanged(playbackState: Int) {
    if (released) return
    if ((playbackState == Player.STATE_READY && !player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) ||
        (playbackState == Player.STATE_ENDED && !rendered)) {
      failed = true
      player.pause()
    }
  }

  override fun onRenderedFirstFrame() {
    if (!released) rendered = true
  }

  override fun onVideoSizeChanged(videoSize: VideoSize) {
    if (released) return
    size = videoSize
    resize()
  }

  fun status(): String {
    val ended = player.playbackState == Player.STATE_ENDED
    return JSONObject()
      .put("time", player.currentPosition.coerceAtLeast(0L) / 1000.0)
      .put("duration", player.duration.coerceAtLeast(0L) / 1000.0)
      .put("paused", !player.playWhenReady || ended || failed)
      .put("ended", ended)
      .put("ready", rendered && !failed)
      .put("error", failed)
      .put("width", size.width)
      .put("height", size.height)
      .toString()
  }

  fun layout(bounds: DoubleArray) {
    if (rect?.contentEquals(bounds) == true) return
    if (rect == null) web.setBackgroundColor(Color.TRANSPARENT)
    rect = bounds
    resize()
  }

  private var fitMode = 0

  fun fit(value: Int) {
    fitMode = value
    resize()
  }

  private fun resize() {
    val (x, y, w, h) = rect ?: return
    if (released) return
    val left = (x * web.width).roundToInt()
    val top = (y * web.height).roundToInt()
    val width = ((x + w).coerceAtMost(1.0) * web.width).roundToInt() - left
    val height = ((y + h).coerceAtMost(1.0) * web.height).roundToInt() - top
    layer.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.LEFT or Gravity.TOP).apply {
      leftMargin = web.left - parent.paddingLeft + left
      topMargin = web.top - parent.paddingTop + top
    }
    val ratio = size.width.toDouble() * size.pixelWidthHeightRatio / size.height
    val fit = ratio.isFinite() && ratio > 0 && fitMode != 2
    fun extent(view: Int, natural: Int) = if (fitMode == 1) maxOf(view, natural) else minOf(view, natural)
    val tw = if (fit) extent(width, (height * ratio).roundToInt()) else width
    val th = if (fit) extent(height, (width / ratio).roundToInt()) else height
    texture.layoutParams = FrameLayout.LayoutParams(tw, th, Gravity.CENTER)
  }

  fun release() {
    released = true
    web.removeOnLayoutChangeListener(resized)
    segment.cancel()
    runCatching { player.removeListener(this) }
    runCatching { player.clearVideoTextureView(texture) }
    runCatching { player.release() }
    parent.removeView(layer)
    // Both editions inherit tauri.conf.json's opaque window/WebView color.
    if (rect != null) web.setBackgroundColor(0xff071218.toInt())
  }
}
