/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

@file:Suppress("DEPRECATION_ERROR")

package com.facebook.react.modules.network

import java.io.IOException
import okio.BufferedSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class PlatformHttpEngineTest {
  private val get = HttpRequest("https://example.com/", "GET", emptyList(), null, 1)

  @Test
  fun acceptsHttpsUploadsAndRangeRequests() {
    assertEquals(
        "https",
        PlatformHttpEngine.validateRequest(
                get.copy(
                    method = "POST",
                    body = payload(),
                    headers = listOf("Authorization" to "Bearer test", "Cookie" to "sid=test"),
                )
            ) {
              false
            }
            .scheme,
    )
    assertEquals(
        "https",
        PlatformHttpEngine.validateRequest(get.copy(headers = listOf("Range" to "bytes=0-10"))) {
              false
            }
            .scheme,
    )
  }

  @Test
  fun checksCleartextPolicyForTheRequestHost() {
    val request = get.copy(url = "http://example.com/")
    assertEquals("http", PlatformHttpEngine.validateRequest(request) { it == "example.com" }.scheme)
    assertThrows(IOException::class.java) { PlatformHttpEngine.validateRequest(request) { false } }
  }

  @Test
  fun rejectsRequestsWhoseCredentialsOrHeadersCannotBePreserved() {
    val unsupported =
        listOf(
            get.copy(url = "https://user:pass@example.com/"),
            get.copy(headers = listOf("Host" to "other.example.com")),
            get.copy(headers = listOf("Accept-Encoding" to "identity")),
            get.copy(headers = listOf("Accept" to "text/*", "accept" to "image/*")),
        )
    for (request in unsupported) {
      assertThrows(IOException::class.java) { PlatformHttpEngine.validateRequest(request) { true } }
    }
  }

  @Test
  fun redirectToDifferentOriginStripsCredentialsAndDropsPostBodyOn303() {
    val body = payload()
    val request =
        get.copy(
            method = "POST",
            body = body,
            headers =
                listOf(
                    "Authorization" to "Bearer test",
                    "Cookie" to "sid=test",
                    "Content-Type" to "text/plain",
                ),
        )
    val redirected =
        checkNotNull(
            PlatformHttpEngine.redirectRequest(request, 303, "https://example.com:444/result")
        )
    assertEquals("GET", redirected.method)
    assertEquals("https://example.com:444/result", redirected.url)
    assertNull(redirected.body)
    assertEquals(emptyList<Pair<String, String>>(), redirected.headers)
  }

  @Test
  fun sameOrigin307PreservesMethodAndBody() {
    val request =
        get.copy(
            method = "POST",
            body = payload(),
            headers = listOf("Authorization" to "Bearer test"),
        )
    val redirected = checkNotNull(PlatformHttpEngine.redirectRequest(request, 307, "/again"))
    assertEquals("POST", redirected.method)
    assertEquals("https://example.com/again", redirected.url)
    assertEquals(listOf("Authorization" to "Bearer test"), redirected.headers)
    assertEquals(request.body, redirected.body)
  }

  private fun payload(): HttpRequestBody =
      object : HttpRequestBody {
        override val contentType = "text/plain"

        override fun contentLength() = 7L

        override fun writeTo(sink: BufferedSink) {
          sink.writeUtf8("payload")
        }
      }
}
