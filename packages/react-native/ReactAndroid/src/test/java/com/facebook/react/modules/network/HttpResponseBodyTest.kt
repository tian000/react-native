/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.facebook.react.modules.network

import java.io.IOException
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Test

class HttpResponseBodyTest {
  @Test
  fun bomTakesPriorityOverDeclaredCharset() {
    val buffer = Buffer().writeByte(0xFF).writeByte(0xFE).writeString("hé", Charsets.UTF_16LE)
    HttpResponseBody(buffer, Charsets.UTF_8, 6).use { assertEquals("hé", it.string()) }
  }

  @Test
  fun decodesTextUsingTheDeclaredCharset() {
    val charset = httpCharset("text/plain; charset=\"ISO-8859-1\"")
    val buffer = Buffer().write(byteArrayOf(0xE9.toByte()))
    HttpResponseBody(buffer, charset, 1).use { assertEquals("é", it.string()) }
  }

  @Test(expected = IOException::class)
  fun rejectsATruncatedBinaryResponse() {
    HttpResponseBody(Buffer().writeUtf8("a"), Charsets.UTF_8, 2).use { it.bytes() }
  }
}
