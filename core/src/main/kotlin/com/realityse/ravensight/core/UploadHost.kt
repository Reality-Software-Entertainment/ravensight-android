package com.realityse.ravensight.core

import java.security.MessageDigest

/**
 * The upload host check, version 1: whether a screenshot may be uploaded to
 * the address the API granted. Pure, no network. The shared cases are the
 * platform's upload-host-vectors.json, copied into this module's tests.
 *
 *  1. 1 to 8192 characters, 2. each printable ASCII (0x21 to 0x7E),
 *  3. no `@`, `\` or `#` anywhere, 4. starts with exactly `https://`,
 *  5. the host runs to the first `/` or the end, 6. the host is not empty
 *  and holds only `A-Z a-z 0-9 . -`, 7. it is lower-cased, 8. it is allowed
 *  when it is exactly one of [ALLOWED_HOSTS], or the lower-case hex SHA-256
 *  of its bytes is one of [LEGACY_HOST_SHA256].
 */
object UploadHost {
    const val MAX_LENGTH = 8192

    /** Our own file host. */
    @JvmField val ALLOWED_HOSTS: List<String> = listOf("files.ravensight.io")

    /** SHA-256 of the storage hosts the API signs for today, kept until our own
     * files host is switched on; see the platform's files domain plan. Listed
     * by digest so this public source names no host. */
    @JvmField val LEGACY_HOST_SHA256: List<String> = listOf(
        "122a74a5f5c4b2117d5164b9ee95b65acdcf84a07cd7f61f9c7866e77dce5d3b",
        "06c38eaa529f42579c9f1c736ab9dedcb576ed537a927fc107ba49db7ba6e5b6",
        "d6659f726f4a58691c4004f477056bc8ea49bbc3a2e5215b7fea69cb0224a649",
    )

    @JvmStatic @JvmOverloads
    fun allowed(url: String, allowedHosts: List<String> = ALLOWED_HOSTS, legacyHostSha256: List<String> = LEGACY_HOST_SHA256): Boolean {
        if (url.isEmpty() || url.length > MAX_LENGTH) return false
        if (url.any { it < '!' || it > '~' }) return false
        if (url.any { it == '@' || it == '\\' || it == '#' }) return false
        if (!url.startsWith("https://")) return false
        val rest = url.substring("https://".length)
        val slash = rest.indexOf('/')
        val host = if (slash < 0) rest else rest.substring(0, slash)
        if (host.isEmpty() || !host.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' }) return false
        val name = host.map { if (it in 'A'..'Z') it + 32 else it }.joinToString("")
        if (name in allowedHosts) return true
        val digest = MessageDigest.getInstance("SHA-256").digest(name.toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return digest in legacyHostSha256
    }
}
