package com.hghubx.media

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.BufferedInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket

// Private wire contract with ios_media_http.rs. No Android-wide cleartext
// exception, URL handlers, ambient cookies, proxy selection or redirect handling.
// Media3 only ever sees this constant, including in diagnostics and exceptions.
@UnstableApi
internal class NativeSegment(private val session: String, private val source: String) : DataSource.Factory {
  companion object {
    val mediaUri: Uri = Uri.parse("hgmedia:segment")
    private val route = Regex("""http://127\.0\.0\.1:([1-9][0-9]{0,4})(/[0-9a-f]{64}/seg\?native=([0-9a-f]{32}))""")
  }

  private val port: Int
  private val target: String
  private var closed = false
  private val sockets = mutableSetOf<Socket>()

  init {
    val match = requireNotNull(route.matchEntire(source))
    require(match.groupValues[3] == session)
    port = match.groupValues[1].toInt()
    require(port in 1..65535)
    target = match.groupValues[2]
  }

  // Each player owns its socket set. Late reads from a released loader must
  // never acquire sockets from the next attempt, even on the same lease.
  fun newAttempt() = NativeSegment(session, source)

  override fun createDataSource(): DataSource = SegmentReader(this)

  @Synchronized
  fun acquire(): Socket {
    if (closed) throw IOException()
    return Socket(Proxy.NO_PROXY).also { sockets.add(it) }
  }

  @Synchronized
  fun drop(socket: Socket) {
    sockets.remove(socket)
    runCatching { socket.close() }
  }

  @Synchronized
  fun cancel() {
    closed = true
    for (socket in sockets) runCatching { socket.close() }
    sockets.clear()
  }

  fun connect(socket: Socket, position: Long): BufferedInputStream {
    val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    socket.soTimeout = 30000
    socket.connect(InetSocketAddress(loopback, port), 3000)
    val request = "GET $target HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n" +
      "Range: bytes=$position-\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n"
    socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
    return BufferedInputStream(socket.getInputStream(), 32768)
  }
}

@UnstableApi
private class SegmentReader(private val segment: NativeSegment) : BaseDataSource(true) {
  private var socket: Socket? = null
  private var input: BufferedInputStream? = null
  private var started = false
  private var position = 0L
  private var total = -1L
  private var end = -1L

  override fun getUri(): Uri? = if (started) NativeSegment.mediaUri else null

  override fun open(dataSpec: DataSpec): Long {
    if (dataSpec.uri != NativeSegment.mediaUri || dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET ||
        dataSpec.length != C.LENGTH_UNSET.toLong() || dataSpec.httpBody != null) throw IOException()
    transferInitializing(dataSpec)
    position = dataSpec.position
    total = -1L
    openWindow()
    started = true
    transferStarted(dataSpec)
    return if (total < 0) C.LENGTH_UNSET.toLong() else total - position
  }

  // A cache hit can cover just the beginning of an open-ended Range.
  // Report the resource length, not the length of that first response.
  private fun openWindow() {
    disconnect()
    try {
      val next = segment.acquire()
      socket = next
      val stream = segment.connect(next, position)
      val lines = readHeaders(stream)
      val status = lines.first().split(' ').getOrNull(1)
      val headers = HashMap<String, String>()
      for (line in lines.drop(1)) {
        val name = line.substringBefore(':').lowercase()
        if (name !in setOf("content-length", "content-range", "transfer-encoding", "content-encoding")) continue
        if (headers.put(name, line.substringAfter(':').trim()) != null) throw IOException()
      }
      if ("transfer-encoding" in headers || "content-encoding" in headers) throw IOException()
      val length = headers["content-length"]?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: throw IOException() }
      val range = headers["content-range"]
      when (status) {
        "200" -> {
          if (position != 0L || range != null) throw IOException()
          total = length ?: -1L
          end = total
        }
        "206" -> {
          val parts = range?.removePrefix("bytes ")?.split('-', '/') ?: throw IOException()
          if (!range.startsWith("bytes ") || parts.size != 3 || parts[0].toLongOrNull() != position) throw IOException()
          val last = parts[1].toLongOrNull() ?: throw IOException()
          val size = parts[2].toLongOrNull() ?: throw IOException()
          if (last < position || last >= size || (total >= 0 && total != size)) throw IOException()
          end = last + 1
          if (length != null && length != end - position) throw IOException()
          total = size
        }
        "416" -> {
          if (range != "bytes */$position" || total >= 0) throw IOException()
          total = position
          end = position
        }
        else -> throw IOException()
      }
      input = stream
    } catch (e: IOException) {
      disconnect()
      throw e
    }
  }

  private fun readHeaders(stream: BufferedInputStream): List<String> {
    val bytes = ByteArray(16384)
    var tail = 0
    for (i in bytes.indices) {
      val b = stream.read()
      if (b < 0) throw IOException()
      bytes[i] = b.toByte()
      tail = (tail shl 8) or b
      if (tail == 0x0d0a0d0a) return String(bytes, 0, i - 3, Charsets.US_ASCII).split("\r\n")
    }
    throw IOException()
  }

  override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
    if (length == 0) return 0
    if (position == total) return C.RESULT_END_OF_INPUT
    if (position == end) openWindow()
    val limit = if (end < 0) length else minOf(length.toLong(), end - position).toInt()
    val count = input?.read(buffer, offset, limit) ?: throw IOException()
    if (count < 0) {
      if (end >= 0) throw IOException()
      return C.RESULT_END_OF_INPUT
    }
    position += count
    bytesTransferred(count)
    return count
  }

  private fun disconnect() {
    socket?.let { segment.drop(it) }
    socket = null
    input = null
  }

  override fun close() {
    disconnect()
    if (started) {
      started = false
      transferEnded()
    }
  }
}
