/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

@file:Suppress("DEPRECATION_ERROR")

package com.facebook.react.modules.network

import java.io.Closeable
import java.io.IOException
import java.nio.charset.Charset
import okio.BufferedSink
import okio.BufferedSource
import okio.ByteString

/** Executes HTTP requests without exposing either transport library to the caller. */
internal fun interface HttpTransport {
  /** Creates a call without sending it, so callers can register cancellation before enqueuing. */
  fun newCall(request: HttpRequest, options: HttpOptions): HttpCall
}

internal data class HttpRequest(
    val url: String,
    val method: String,
    val headers: List<Pair<String, String>>,
    val body: HttpRequestBody?,
    val id: Int,
) {
  init {
    require(method.isNotEmpty()) { "method.isEmpty() == true" }
    when (method) {
      "GET",
      "HEAD" -> require(body == null) { "method $method must not have a request body." }
      "POST",
      "PUT",
      "PATCH",
      "PROPPATCH",
      "REPORT" -> require(body != null) { "method $method must have a request body." }
    }
  }
}

internal data class HttpOptions(
    val timeoutMillis: Int,
    val withCredentials: Boolean,
    val downloadProgress: ProgressListener?,
) {
  init {
    require(timeoutMillis >= 0) { "timeout < 0" }
  }
}

internal interface HttpRequestBody {
  val contentType: String?

  fun contentLength(): Long

  fun writeTo(sink: BufferedSink)

  val uploadProgress: ProgressListener?
    get() = null
}

internal interface HttpCall {
  /** Cancels the request, including while the response body is being read. */
  fun cancel()

  /**
   * Delivers failure or response headers. Body read failures are reported by the stream. The
   * receiver must close the response, including if it does not consume the entire body.
   */
  fun enqueue(callback: Callback)

  interface Callback {
    fun onFailure(error: IOException)

    fun onResponse(response: HttpResponse)
  }
}

internal class HttpResponse(
    val url: String,
    val method: String,
    val status: Int,
    val headers: List<Pair<String, String>>,
    val body: HttpResponseBody?,
) : Closeable {
  fun header(name: String): String? =
      headers.lastOrNull { it.first.equals(name, ignoreCase = true) }?.second

  override fun close() {
    body?.close()
  }
}

internal open class HttpResponseBody(
    val source: BufferedSource,
    val charset: Charset,
    val contentLength: Long,
    private val bytesRead: () -> Long = { -1 },
) : Closeable {
  fun totalBytesRead(): Long = bytesRead()

  open fun bytes(): ByteArray {
    if (contentLength > Int.MAX_VALUE) {
      throw IOException("Cannot buffer entire body for content length: $contentLength")
    }
    return source.readByteArray().also {
      if (contentLength != -1L && contentLength != it.size.toLong()) {
        throw IOException("Content-Length ($contentLength) and stream length (${it.size}) disagree")
      }
    }
  }

  open fun string(): String {
    for ((bom, encoding) in BYTE_ORDER_MARKS) {
      if (source.rangeEquals(0, bom)) {
        source.skip(bom.size().toLong())
        return source.readString(encoding)
      }
    }
    return source.readString(charset)
  }

  override fun close() = source.close()

  private companion object {
    val BYTE_ORDER_MARKS =
        listOf(
            ByteString.decodeHex("0000feff") to Charset.forName("UTF-32BE"),
            ByteString.decodeHex("fffe0000") to Charset.forName("UTF-32LE"),
            ByteString.decodeHex("efbbbf") to Charsets.UTF_8,
            ByteString.decodeHex("feff") to Charsets.UTF_16BE,
            ByteString.decodeHex("fffe") to Charsets.UTF_16LE,
        )
  }
}

internal fun List<Pair<String, String>>.toEventHeaders(): Map<String, String> {
  val result = mutableMapOf<String, String>()
  for ((name, value) in this) {
    result[name] = result[name]?.let { "$it, $value" } ?: value
  }
  return result
}

// Media type parameters are optional. Invalid or unsupported charsets fall back to UTF-8.
private val charsetParameter =
    Regex("""(?:^|;)\s*charset\s*=\s*(?:"([^"]*)"|'([^']*)'|([^;\s]+))""", RegexOption.IGNORE_CASE)

internal fun httpCharset(contentType: String?): Charset {
  val parameter = contentType?.let(charsetParameter::find) ?: return Charsets.UTF_8
  val name = parameter.groups[1]?.value ?: parameter.groups[2]?.value ?: parameter.groups[3]?.value
  return try {
    name?.let(Charset::forName) ?: Charsets.UTF_8
  } catch (_: IllegalArgumentException) {
    Charsets.UTF_8
  }
}
