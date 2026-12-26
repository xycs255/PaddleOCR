package com.xycs.vmbench

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LogZipTest {
  @Test fun theWholeLogComesBackAndTheStreamStaysOpen() {
    val text = (1..20000).joinToString("\n") { "12-26 19:57:0${it % 10}.123 I/System: 第 $it 行" }.toByteArray()
    var closed = false
    val out = object : ByteArrayOutputStream() {
      override fun close() { closed = true }
    }
    zipOne(out, "vm-日志-1.txt") { o -> text.toList().chunked(70000).forEach { o.write(it.toByteArray()) } }
    assertTrue("外面那层归调用的人关", !closed)
    assertTrue("${out.size()} / ${text.size}", out.size() < text.size / 5)
    val z = ZipInputStream(ByteArrayInputStream(out.toByteArray()))
    assertEquals("vm-日志-1.txt", z.nextEntry!!.name)
    assertArrayEquals(text, z.readBytes())
    assertNull(z.nextEntry)
  }
}
