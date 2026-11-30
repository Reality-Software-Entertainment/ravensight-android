package com.realityse.ravensight.core

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The upload host check, version 1, against the shared cases
 * (upload-host-vectors.json, a byte-identical copy of the platform's file). Plain JVM. */
class UploadHostTest {
    private val json = javaClass.classLoader!!.getResource("upload-host-vectors.json")!!.readText()

    private fun strings(key: String): List<String> {
        val array = Regex(""""$key"\s*:\s*\[([^\]]*)\]""").find(json)!!.groupValues[1]
        return Regex(""""(?:[^"\\]|\\.)*"""").findAll(array).map { unquote(it.value) }.toList()
    }

    private fun string(key: String): String =
        unquote(Regex(""""$key"\s*:\s*("(?:[^"\\]|\\.)*")""").find(json)!!.groupValues[1])

    private fun number(key: String): Int = Regex(""""$key"\s*:\s*(\d+)""").find(json)!!.groupValues[1].toInt()

    private data class Case(val name: String, val url: String, val ok: Boolean)

    private fun cases(): List<Case> =
        Regex(""""name"\s*:\s*("(?:[^"\\]|\\.)*")\s*,\s*"url"\s*:\s*("(?:[^"\\]|\\.)*")\s*,\s*"ok"\s*:\s*(true|false)""")
            .findAll(json).map { Case(unquote(it.groupValues[1]), unquote(it.groupValues[2]), it.groupValues[3] == "true") }.toList()

    /** A JSON string literal's value: enough of JSON for the fixture. */
    private fun unquote(literal: String): String {
        val body = literal.substring(1, literal.length - 1)
        val out = StringBuilder()
        var i = 0
        while (i < body.length) {
            val ch = body[i]
            if (ch != '\\') { out.append(ch); i++; continue }
            when (val esc = body[i + 1]) {
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                'b' -> out.append('\b')
                'f' -> out.append('\u000c')
                'u' -> { out.append(body.substring(i + 2, i + 6).toInt(16).toChar()); i += 4 }
                else -> out.append(esc)
            }
            i += 2
        }
        return out.toString()
    }

    @Test
    fun `every shared case matches`() {
        assertEquals(1, number("version"))
        val cases = cases()
        assertTrue(cases.size >= 40)
        val legacy = listOf(string("testLegacyHostSha256"))
        val allowed = strings("allowedHosts")
        val wrong = cases.filter { UploadHost.allowed(it.url, allowed, legacy) != it.ok }.map { "${it.name}: want ${it.ok}" }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
        // The parser read the escapes the cases depend on.
        assertTrue(cases.any { it.url.contains('\t') } && cases.any { it.url.contains("\r\n") } && cases.any { it.url.contains('\\') })
        assertTrue(cases.any { it.url.contains('\u007f') } && cases.any { it.url.contains('і') })
    }

    @Test
    fun `the test legacy digest is the host's SHA-256`() {
        val digest = MessageDigest.getInstance("SHA-256").digest(string("testLegacyHost").toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals(string("testLegacyHostSha256"), digest)
    }

    @Test
    fun `the length limit`() {
        val max = number("maxLength")
        assertEquals(max, UploadHost.MAX_LENGTH)
        val prefix = "https://files.ravensight.io/"
        val exact = prefix + "a".repeat(max - prefix.length)
        assertEquals(max, exact.length)
        assertTrue("exactly the limit is accepted", UploadHost.allowed(exact))
        assertFalse("one over the limit is refused", UploadHost.allowed(exact + "a"))
    }

    @Test
    fun `the built-in lists match the shared file`() {
        assertEquals(strings("allowedHosts"), UploadHost.ALLOWED_HOSTS)
        assertEquals(strings("legacyHostSha256"), UploadHost.LEGACY_HOST_SHA256)
        assertTrue(UploadHost.allowed("https://files.ravensight.io/reports/"))
        assertFalse("the test host is not built in", UploadHost.allowed("https://" + string("testLegacyHost") + "/"))
    }
}
