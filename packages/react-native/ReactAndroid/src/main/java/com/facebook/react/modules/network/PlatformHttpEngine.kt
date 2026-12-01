/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

@file:Suppress("DEPRECATION_ERROR")

package com.facebook.react.modules.network

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.http.HttpEngine
import android.net.http.HttpException
import android.net.http.UploadDataProvider
import android.net.http.UploadDataSink
import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import android.os.Build
import android.os.ext.SdkExtensions
import android.security.NetworkSecurityPolicy
import androidx.annotation.RequiresExtension
import com.facebook.common.logging.FLog
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.net.CookieHandler
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import okio.Buffer
import okio.ForwardingSink
import okio.ForwardingSource
import okio.Okio
import okio.Source
import okio.Timeout

/** Experimental transport for Android networking on devices with the platform HTTP stack. */
internal object PlatformHttpEngine {
  private const val TAG = "ReactNativeHttpEngine"
  private const val ENABLED_METADATA = "com.facebook.react.networking.experimentalHttpEngine"
  private const val MAX_REDIRECTS = 20
  private val unsupportedHeaders = setOf("accept-encoding", "host", "proxy-authorization")

  @Throws(IOException::class)
  fun validateRequest(request: HttpRequest, isCleartextPermitted: (String) -> Boolean): URI {
    val uri = parseUri(request.url) ?: throw IOException("Invalid HttpEngine URL")
    val host = uri.host ?: throw IOException("Invalid HttpEngine host")
    if (uri.rawUserInfo != null)
        throw IOException("HttpEngine does not support credentials in URLs")
    when (uri.scheme?.lowercase()) {
      "http" ->
          if (!isCleartextPermitted(host))
              throw IOException("Cleartext traffic to $host not permitted")
      "https" -> Unit
      else -> throw IOException("Unsupported HttpEngine URL scheme")
    }
    val names = mutableSetOf<String>()
    for ((name, _) in request.headers) {
      val normalized = name.lowercase()
      if (normalized in unsupportedHeaders) {
        throw IOException("HttpEngine does not support the $name request header")
      }
      if (!names.add(normalized)) {
        throw IOException("HttpEngine does not support repeated $name request headers")
      }
    }
    return uri
  }

  fun redirectRequest(
      request: HttpRequest,
      status: Int,
      location: String,
  ): HttpRequest? {
    val original = parseUri(request.url) ?: return null
    val target =
        try {
          original.resolve(location)
        } catch (_: IllegalArgumentException) {
          return null
        }
    if (
        (!target.scheme.equals("http", true) && !target.scheme.equals("https", true)) ||
            target.rawAuthority == null
    )
        return null

    val sameOrigin =
        original.scheme.equals(target.scheme, true) &&
            original.host != null &&
            original.host.equals(target.host, true) &&
            effectivePort(original) == effectivePort(target)
    val keepMethod = request.method in setOf("GET", "HEAD", "PROPFIND") || status in setOf(307, 308)
    return request.copy(
        url = target.toString(),
        method = if (keepMethod) request.method else "GET",
        body = if (keepMethod) request.body else null,
        headers =
            request.headers.filterNot { (name, _) ->
              when (name.lowercase()) {
                "authorization",
                "cookie" -> !sameOrigin
                "transfer-encoding",
                "content-length",
                "content-type" -> !keepMethod
                else -> false
              }
            },
    )
  }

  private fun parseUri(url: String): URI? =
      try {
        URI.create(url)
      } catch (_: IllegalArgumentException) {
        null
      }

  private fun effectivePort(uri: URI): Int =
      if (uri.port != -1) uri.port else if (uri.scheme.equals("https", true)) 443 else 80

  private var engine: Engine? = null

  fun createIfEnabled(
      context: Context,
      cookies: CookieHandler,
  ): HttpTransport? {
    if (
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) < 7
    ) {
      return null
    }

    val appContext = context.applicationContext ?: context
    @Suppress("DEPRECATION")
    val info =
        try {
          appContext.packageManager.getApplicationInfo(
              appContext.packageName,
              PackageManager.GET_META_DATA,
          )
        } catch (_: PackageManager.NameNotFoundException) {
          return null
        }
    if (info.metaData?.getBoolean(ENABLED_METADATA, true) == false) return null
    // Some platform releases query connectivity state on a background initialization thread.
    if (
        appContext.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE) !=
            PackageManager.PERMISSION_GRANTED
    ) {
      return null
    }

    val engine =
        synchronized(this) {
          engine
              ?: try {
                Engine(appContext).also { engine = it }
              } catch (e: IllegalStateException) {
                FLog.w(TAG, "Unable to initialize HttpEngine", e)
                null
              } catch (e: SecurityException) {
                FLog.w(TAG, "Unable to initialize HttpEngine", e)
                null
              } catch (e: LinkageError) {
                FLog.w(TAG, "HttpEngine is unavailable", e)
                null
              }
        }
    return engine?.let {
      HttpTransport { request, options -> it.newCall(request, options, cookies) }
    }
  }

  @RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
  private class Engine(private val context: Context) {
    private val engine = HttpEngine.Builder(context).setEnableQuic(true).build()
    private val callbackExecutor =
        Executors.newSingleThreadExecutor { runnable ->
          Thread(runnable, TAG).apply { isDaemon = true }
        }
    // Body sources wait for Android callbacks while streaming. They need a separate executor.
    private val workers =
        ThreadPoolExecutor(64, 64, 60L, TimeUnit.SECONDS, LinkedBlockingQueue()) { runnable ->
              Thread(runnable, "$TAG-worker").apply { isDaemon = true }
            }
            .apply { allowCoreThreadTimeOut(true) }

    fun newCall(
        request: HttpRequest,
        options: HttpOptions,
        cookies: CookieHandler,
    ): HttpCall = EngineCall(request, options, cookies)

    private inner class EngineCall(
        private val request: HttpRequest,
        private val options: HttpOptions,
        private val cookies: CookieHandler,
    ) : HttpCall {
      @Volatile private var canceled = false
      private var cancelExchange: (() -> Unit)? = null

      override fun cancel() {
        val action =
            synchronized(this) {
              canceled = true
              cancelExchange.also { cancelExchange = null }
            }
        action?.invoke()
      }

      @Synchronized
      private fun attach(cancelAction: () -> Unit) {
        if (canceled) throw IOException("Canceled")
        cancelExchange = cancelAction
      }

      override fun enqueue(callback: HttpCall.Callback) {
        workers.execute {
          val deadline = Deadline(options.timeoutMillis) { canceled }
          val response =
              try {
                execute(deadline)
              } catch (e: IOException) {
                callback.onFailure(e)
                return@execute
              } catch (e: IllegalArgumentException) {
                callback.onFailure(IOException("HttpEngine rejected the request", e))
                return@execute
              }
          callback.onResponse(response)
        }
      }

      private fun execute(deadline: Deadline): HttpResponse {
        var next = request
        var upload: StagedUpload? = null
        try {
          for (hop in 0..MAX_REDIRECTS) {
            deadline.checkActive()
            val uri =
                validateRequest(next) { host ->
                  NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host)
                }
            val exchange = Exchange(deadline)
            // Reopen the same staged file for redirects that preserve the method and body.
            val result =
                executeHop(next, uri, exchange) { body ->
                  val staged =
                      upload
                          ?: StagedUpload.stage(context.cacheDir, body, deadline).also {
                            upload = it
                          }
                  staged.open(body.uploadProgress)
                }
            when (result) {
              is FinalResponse -> return result.response
              is Redirect -> next = result.target
            }
          }
          throw IOException("Too many HttpEngine redirects")
        } finally {
          upload?.delete()
        }
      }

      private fun executeHop(
          request: HttpRequest,
          uri: URI,
          exchange: Exchange,
          openUpload: (HttpRequestBody) -> FileUpload,
      ): Hop {
        val body = request.body
        val cookieHeader =
            if (options.withCredentials) {
              cookies
                  .get(uri, emptyMap())
                  .entries
                  .filter { it.key.equals("Cookie", true) }
                  .flatMap { it.value }
                  .joinToString("; ")
            } else ""
        val builder =
            engine.newUrlRequestBuilder(request.url, callbackExecutor, exchange).apply {
              setHttpMethod(request.method)
              for ((name, value) in request.headers) {
                when (name.lowercase()) {
                  "cookie" -> if (cookieHeader.isEmpty()) addHeader(name, value)
                  "content-type" -> if (body == null) addHeader(name, value)
                  "content-length",
                  "transfer-encoding" -> Unit
                  else -> addHeader(name, value)
                }
              }
              if (cookieHeader.isNotEmpty()) addHeader("Cookie", cookieHeader)
              if (body != null) {
                addHeader(
                    "Content-Type",
                    body.contentType
                        ?: request.headers
                            .lastOrNull { it.first.equals("Content-Type", true) }
                            ?.second
                        ?: "application/octet-stream",
                )
              }
            }

        var upload: FileUpload? = null
        var platformRequest: UrlRequest? = null
        var started = false
        var handedOff = false
        try {
          if (body != null) {
            upload = openUpload(body)
            builder.setUploadDataProvider(upload, callbackExecutor)
          }
          val nativeRequest = builder.build()
          platformRequest = nativeRequest
          attach(nativeRequest::cancel)
          exchange.checkActive()
          nativeRequest.start()
          started = true
          val event =
              exchange.awaitEvent() as? HeadersReady
                  ?: throw IOException("Missing response headers")
          val info = event.info
          val headers = info.headers.asList.map { it.key to it.value }
          if (options.withCredentials) {
            cookies.put(uri, headers.groupBy({ it.first }, { it.second }))
          }

          val redirect = event.redirectUrl
          if (redirect != null) {
            val target = redirectRequest(request, info.httpStatusCode, redirect)
            if (target != null) return Redirect(target)
          }

          // Android decodes compressed bodies before delivering bytes.
          val responseHeaders =
              if (
                  request.method != "HEAD" &&
                      headers.any { it.first.equals("Content-Encoding", true) }
              ) {
                headers.filterNot { (name, _) ->
                  name.equals("Content-Encoding", true) || name.equals("Content-Length", true)
                }
              } else headers
          val length =
              if (request.method == "HEAD" || redirect != null) 0L
              else
                  responseHeaders
                      .lastOrNull { it.first.equals("Content-Length", true) }
                      ?.second
                      ?.toLongOrNull() ?: -1L
          val contentType =
              responseHeaders.lastOrNull { it.first.equals("Content-Type", true) }?.second
          val bodySource = if (redirect == null) BodySource(nativeRequest, exchange) else null
          val responseBody =
              if (bodySource == null) HttpResponseBody(Buffer(), httpCharset(contentType), length)
              else
                  responseBody(
                      bodySource,
                      httpCharset(contentType),
                      length,
                      options.downloadProgress,
                  )
          handedOff = bodySource != null
          return FinalResponse(
              HttpResponse(
                  request.url,
                  request.method,
                  info.httpStatusCode,
                  responseHeaders,
                  responseBody,
              )
          )
        } finally {
          if (!handedOff) platformRequest?.cancel()
          if (!started) upload?.close()
        }
      }
    }
  }

  private sealed interface Hop

  private class Redirect(val target: HttpRequest) : Hop

  private class FinalResponse(val response: HttpResponse) : Hop

  private fun responseBody(
      source: Source,
      charset: Charset,
      length: Long,
      listener: ProgressListener?,
  ): HttpResponseBody {
    if (listener == null) return HttpResponseBody(Okio.buffer(source), charset, length)
    var received = 0L
    val progressSource =
        object : ForwardingSource(source) {
          override fun read(sink: Buffer, byteCount: Long): Long {
            val read = super.read(sink, byteCount)
            if (read != -1L) received += read
            listener.onProgress(received, length, read == -1L)
            return read
          }
        }
    return HttpResponseBody(Okio.buffer(progressSource), charset, length) { received }
  }

  /**
   * HttpEngine pulls bytes asynchronously and can ask to replay them. Stage React Native bodies,
   * including one-shot file and multipart streams, in the cache instead of holding them in RAM.
   */
  @RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
  private class FileUpload(
      private val reader: RandomAccessFile,
      private val progress: ProgressListener?,
  ) : UploadDataProvider() {
    private val size = reader.length()
    private val channel = reader.channel

    override fun getLength(): Long = size

    override fun read(sink: UploadDataSink, buffer: ByteBuffer) {
      channel.read(buffer)
      val offset = channel.position()
      progress?.onProgress(offset, size, offset == size)
      sink.onReadSucceeded(false)
    }

    override fun rewind(sink: UploadDataSink) {
      channel.position(0)
      sink.onRewindSucceeded()
    }

    override fun close() = reader.close()
  }

  @RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
  private class StagedUpload(private val file: File) {
    fun open(progress: ProgressListener?): FileUpload =
        FileUpload(RandomAccessFile(file, "r"), progress)

    fun delete() {
      file.delete()
    }

    companion object {
      fun stage(cache: File, body: HttpRequestBody, deadline: Deadline): StagedUpload {
        deadline.checkActive()
        val file = File.createTempFile("rn-http-upload-", ".tmp", cache)
        var staged = false
        try {
          Okio.buffer(
                  object : ForwardingSink(Okio.sink(file)) {
                    override fun write(source: Buffer, byteCount: Long) {
                      deadline.checkActive()
                      super.write(source, byteCount)
                    }
                  }
              )
              .use { body.writeTo(it) }
          return StagedUpload(file).also { staged = true }
        } finally {
          if (!staged) file.delete()
        }
      }
    }
  }

  private sealed interface Event

  @RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
  private class HeadersReady(val info: UrlResponseInfo, val redirectUrl: String? = null) : Event

  private class DataReady(val buffer: ByteBuffer) : Event

  private class Failed(val error: IOException) : Event

  private object Done : Event

  private class Deadline(timeoutMillis: Int, private val isCanceled: () -> Boolean) {
    private val started = System.nanoTime()
    private val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMillis.toLong())

    fun checkActive() {
      if (timeoutNanos != 0L && System.nanoTime() - started >= timeoutNanos) {
        throw SocketTimeoutException("timeout")
      }
      if (isCanceled()) throw IOException("Canceled")
    }

    fun pollNanos(max: Long): Long =
        if (timeoutNanos == 0L) max
        else minOf(max, (timeoutNanos - (System.nanoTime() - started)).coerceAtLeast(1L))
  }

  @RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
  private class Exchange(private val deadline: Deadline) : UrlRequest.Callback {
    private val events = LinkedBlockingQueue<Event>()

    fun checkActive() = deadline.checkActive()

    fun awaitEvent(): Event {
      try {
        while (true) {
          checkActive()
          val event =
              events.poll(deadline.pollNanos(CANCEL_POLL_NANOS), TimeUnit.NANOSECONDS) ?: continue
          checkActive()
          if (event is Failed) throw event.error
          return event
        }
      } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw InterruptedIOException("Interrupted while waiting for HttpEngine").apply {
          initCause(e)
        }
      }
    }

    override fun onRedirectReceived(
        request: UrlRequest,
        info: UrlResponseInfo,
        newLocationUrl: String,
    ) {
      events.add(HeadersReady(info, newLocationUrl))
    }

    override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) {
      events.add(HeadersReady(info))
    }

    override fun onReadCompleted(
        request: UrlRequest,
        info: UrlResponseInfo,
        byteBuffer: ByteBuffer,
    ) {
      byteBuffer.flip()
      events.add(DataReady(byteBuffer))
    }

    override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) {
      events.add(Done)
    }

    override fun onFailed(request: UrlRequest, info: UrlResponseInfo?, error: HttpException) {
      events.add(Failed(error))
    }

    override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) {
      events.add(Failed(IOException("Canceled")))
    }

    companion object {
      private val CANCEL_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(50)
    }
  }

  @RequiresExtension(extension = Build.VERSION_CODES.S, version = 7)
  private class BodySource(private val request: UrlRequest, private val exchange: Exchange) :
      Source {
    private val buffer = ByteBuffer.allocateDirect(32 * 1024).apply { limit(0) }
    private var done = false

    override fun read(sink: Buffer, byteCount: Long): Long {
      if (byteCount == 0L) return 0L
      if (done) return -1L
      exchange.checkActive()
      while (!buffer.hasRemaining()) {
        buffer.clear()
        request.read(buffer)
        when (val event = exchange.awaitEvent()) {
          is DataReady -> check(event.buffer === buffer)
          Done -> {
            done = true
            return -1L
          }
          else -> throw IOException("Unexpected HttpEngine response")
        }
      }
      val limit = buffer.limit()
      buffer.limit(buffer.position() + minOf(buffer.remaining().toLong(), byteCount).toInt())
      return try {
        sink.write(buffer).toLong()
      } finally {
        buffer.limit(limit)
      }
    }

    override fun timeout(): Timeout = Timeout.NONE

    override fun close() {
      if (!done) {
        done = true
        request.cancel()
      }
    }
  }
}
