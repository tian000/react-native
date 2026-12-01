/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

@file:Suppress("DEPRECATION_ERROR")

package com.facebook.react.modules.network

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Callback as OkHttpCallback
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSink

internal class OkHttpTransport(
    private val client: OkHttpClient,
    private val customClientBuilder: () -> CustomClientBuilder?,
) : HttpTransport {
  override fun newCall(request: HttpRequest, options: HttpOptions): HttpCall {
    val nativeRequest =
        Request.Builder()
            .url(request.url)
            .headers(
                Headers.Builder()
                    .apply { for ((name, value) in request.headers) addUnsafeNonAscii(name, value) }
                    .build()
            )
            .method(request.method, request.body?.toOkHttp())
            .apply { if (request.id != 0) tag(request.id) }
            .build()

    val builder = client.newBuilder()
    val customBuilder = customClientBuilder()
    customBuilder?.apply(builder)
    if (!options.withCredentials) builder.cookieJar(CookieJar.NO_COOKIES)

    val wrap: ((ResponseBody) -> ResponseBody)? =
        options.downloadProgress?.let { listener ->
          { body -> ProgressResponseBody(body, listener) }
        }
    if (wrap != null) {
      builder.addNetworkInterceptor { chain ->
        val response = chain.proceed(chain.request())
        response.newBuilder().body(wrap(checkNotNull(response.body()))).build()
      }
    }
    if (options.timeoutMillis != client.callTimeoutMillis()) {
      builder.callTimeout(options.timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
    }
    val call = builder.build().newCall(nativeRequest)
    return object : HttpCall {
      override fun cancel() = call.cancel()

      override fun enqueue(callback: HttpCall.Callback) {
        call.enqueue(
            object : OkHttpCallback {
              override fun onFailure(call: Call, e: IOException) = callback.onFailure(e)

              override fun onResponse(call: Call, response: Response) {
                callback.onResponse(
                    HttpResponse(
                        response.request().url().toString(),
                        response.request().method(),
                        response.code(),
                        response.headers().toHeaderPairs(),
                        response.body()?.let(::adaptResponseBody),
                    )
                )
              }
            }
        )
      }
    }
  }
}

internal fun Headers.toHeaderPairs(): List<Pair<String, String>> =
    List(size()) { name(it) to value(it) }

internal class OkHttpRequestBody(private val body: RequestBody) : HttpRequestBody {
  override val contentType: String?
    get() = body.contentType()?.toString()

  override fun contentLength(): Long = body.contentLength()

  override fun writeTo(sink: BufferedSink) =
      ((body as? ProgressRequestBody)?.innerBody() ?: body).writeTo(sink)

  override val uploadProgress: ProgressListener?
    get() =
        (body as? ProgressRequestBody)?.let { progress ->
          ProgressListener { bytes, length, _ -> progress.reportProgress(bytes, length) }
        }

  fun toOkHttp(): RequestBody = body
}

private fun HttpRequestBody.toOkHttp(): RequestBody =
    if (this is OkHttpRequestBody) toOkHttp()
    else
        object : RequestBody() {
          override fun contentType(): MediaType? = this@toOkHttp.contentType?.let(MediaType::parse)

          override fun contentLength(): Long = this@toOkHttp.contentLength()

          override fun writeTo(sink: BufferedSink) = this@toOkHttp.writeTo(sink)
        }

private fun adaptResponseBody(body: ResponseBody): HttpResponseBody =
    object :
        HttpResponseBody(
            body.source(),
            body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8,
            body.contentLength(),
            { (body as? ProgressResponseBody)?.totalBytesRead() ?: -1 },
        ) {
      override fun bytes(): ByteArray = body.bytes()

      override fun string(): String = body.string()

      override fun close() = body.close()
    }
