package com.realityse.ravensight.core

/**
 * The on-device scrub for automatically captured error text (message,
 * stack, trail): the same rules as the server, applied before anything is
 * queued. Pure and idempotent: scrub(scrub(x)) == scrub(x).
 *
 * In order:
 *  1. A URL (`scheme://...`) loses any `user:password@`, its query and its fragment.
 *  2. `Bearer <token>`, a JWT-shaped string and a `gt_` key become `[token]`.
 *  3. An email address becomes `[email]`.
 *  4. `/Users/<name>`, `/home/<name>`, `C:\Users\<name>` and
 *     `C:\Documents and Settings\<name>` become `~`. The name is the whole
 *     segment up to the next slash, quote, `<`, `>`, `:` or end of line,
 *     spaces included (contract 5): a name can be `Jo Ann`.
 *  5. IPv4 addresses, and IPv6 addresses with a digit (so `Face::Add`
 *     stays), become `[ip]`.
 *  6. A run of 32 or more characters from `[A-Za-z0-9+/=_-]` becomes
 *     `[token]` unless it is a name or a path (contract version 7, ported
 *     from the server's errorScrub.js rule 6; scrubbing wins on doubt). A
 *     word part is lowercase, CamelCase or 1 to 6 capitals and digits,
 *     always under 32 characters; its digits are one run of at most 4 at
 *     its end, and a capitals part with a digit is at most 3 characters
 *     (`slot2`, `2026`, `UE5`; not `abc123def456` or `AB12`). Text is made
 *     of words when every `_` or `-` part is empty or a word part. A name
 *     has no digit and no `/`, is made of words and reads as code: followed
 *     by `(` or ` (` with no combining mark after the `(`, or right after
 *     `.` or `::`. A path has a `/`, every piece empty or under 32
 *     characters and made of words with no empty part, and starts with
 *     `/` or is followed by a real extension: `.` and 1 to 6 letters or
 *     digits, then the end or a character outside the run alphabet.
 *
 * Manual `trackError` text is not scrubbed here: the server scrubs it.
 */
object ErrorScrub {
    // Contract version 8 (revision 3). The JVM's and the device's `\b`, `\d`
    // and `\s` differ from the server's, so every boundary is an explicit
    // ASCII lookaround, every digit [0-9] and every whitespace the JS set
    // spelled out. Every pattern that starts with a repeated class has a
    // lookbehind for that class, so a match is tried only where a run
    // starts: linear time.
    private const val B = """(?<![A-Za-z0-9_])"""
    private const val E = """(?![A-Za-z0-9_])"""
    /** The JS whitespace set, for use inside a class. */
    private const val WS = """\t\n\u000B\f\r \u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000\uFEFF"""
    /** A word character of the last URL passes: ASCII letters and digits, `_ + . -`, and every code point outside ASCII that is not whitespace. */
    private const val WORD = """A-Za-z0-9_+.\-\u0080-\u009F\u00A1-\u167F\u1681-\u1FFF\u200B-\u2027\u202A-\u202E\u2030-\u205E\u2060-\u2FFF\u3001-\uFEFE\uFF00-\x{10FFFF}"""
    /** Version 7's URL rule, unchanged. */
    private val URL_QUERY = Regex("""(?<![a-zA-Z0-9+.-])([a-zA-Z][a-zA-Z0-9+.-]*://)(?:[^$WS/?#'"<>]*@)?([^$WS?#'"<>]*)(?:[?#][^$WS'"<>]*)?""")
    // No pattern takes IGNORE_CASE: on a device the regex engine folds case
    // the Unicode way (the long s and the Kelvin sign fold into ASCII
    // letters), so both ASCII cases are spelled out (contract version 8).
    private val BEARER = Regex("""${B}[Bb][Ee][Aa][Rr][Ee][Rr][$WS]+[A-Za-z0-9\-._~+/]+=*""")
    private val GT_KEY = Regex("""${B}gt_[A-Za-z0-9_]+""")
    private val EMAIL = Regex("""(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    // Contract version 8: an address glued to the end of the one before it
    // (`a@b.com_c@d.com`) starts inside a run, where the lookbehind hides it.
    // The email rule is version 7's; a pass after the long runs turns every
    // address that starts right after an `[email]` into `[email]` too, as
    // many times in a row as it finds one. It starts only at an `[email]`,
    // so it is linear.
    private val EMAIL_AT = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val HOME_UNIX = Regex("""/(?:Users|home)/[^/\\'"<>:\r\n]*""")
    private val HOME_WINDOWS = Regex("""[A-Za-z]:[\\/](?:[Uu][Ss][Ee][Rr][Ss]|[Dd][Oo][Cc][Uu][Mm][Ee][Nn][Tt][Ss] [Aa][Nn][Dd] [Ss][Ee][Tt][Tt][Ii][Nn][Gg][Ss])[\\/][^/\\'"<>:\r\n]*""")
    private val IPV4 = Regex("""$B(?:[0-9]{1,3}\.){3}[0-9]{1,3}$E""")
    private val IPV6_FULL = Regex("""$B(?:[0-9a-fA-F]{1,4}:){7}[0-9a-fA-F]{1,4}$E""")
    private val IPV6_SHORT = Regex("""(?:$B[0-9a-fA-F]{1,4}(?::[0-9a-fA-F]{1,4}){0,6})?::(?:[0-9a-fA-F]{1,4}(?::[0-9a-fA-F]{1,4}){0,6}$E)?""")
    // A short form that ends in an IPv4 address (`::ffff:1.2.3.4`, already
    // `::ffff:[ip]` here): hex digits and colons holding `::` right before
    // `:[ip]`. After the long runs, so it never starts inside one.
    private val IPV6_MAPPED = Regex("""(?<![0-9A-Fa-f:])[0-9A-Fa-f:]*:\[ip\]""")
    // The last URL passes, after the long runs, so they only remove more than
    // version 7: the scheme is the whole word before `://` (maybe empty) from
    // a word boundary. Userinfo after every `://` first (the path is not
    // consumed, so a nested URL loses it too), then the query and fragment,
    // which run through `(` and `)`.
    private val URL_USERINFO_LAST = Regex("""(?<![$WORD])([$WORD]*://)[^$WS/?#'"<>]*@""")
    private val URL_QUERY_LAST = Regex("""(?<![$WORD])([$WORD]*://)([^$WS?#'"<>]*)(?:[?#][^$WS'"<>]*)?""")
    private val LONG_RUN = Regex("""(?<![A-Za-z0-9+/=_-])[A-Za-z0-9+/=_-]{32,}""")
    private val DIGIT = Regex("""[0-9]""")
    private val CAPITAL = Regex("""[A-Z]""")
    private val WORD_PARTS = listOf(
        Regex("""^[a-z0-9]+$"""),
        Regex("""^[A-Z][a-z0-9]*(?:[A-Z][a-z0-9]+)*$"""),
        Regex("""^[A-Z0-9]{1,6}$"""),
    )
    private val ACRONYM = WORD_PARTS[2]
    private val TRAILING_NUMBER = Regex("""^[^0-9]*[0-9]{0,4}$""")
    private val EXTENSION = Regex("""^\.[A-Za-z0-9]{1,6}(?![A-Za-z0-9+/=_-])""")
    private const val MAX_WORD = 32

    private fun isWordPart(part: String): Boolean =
        part.length < MAX_WORD && WORD_PARTS.any { it.matches(part) } && TRAILING_NUMBER.matches(part) &&
            !(ACRONYM.matches(part) && CAPITAL.containsMatchIn(part) && DIGIT.containsMatchIn(part) && part.length > 3)

    private fun isWords(text: String): Boolean = text.split('_', '-').all { it.isEmpty() || isWordPart(it) }

    // A path piece has no empty part (no doubled, leading or trailing '_' or '-'), as in version 6.
    private fun isPathWords(text: String): Boolean = text.split('_', '-').all { it.isNotEmpty() && isWordPart(it) }

    private val COMBINING_MARK = Regex("""^[\u0300-\u036F\u1AB0-\u1AFF\u1DC0-\u1DFF\u20D0-\u20FF\uFE20-\uFE2F]""")

    // A '(' at [at] with no combining mark right after it: a mark fails closed.
    private fun callAt(after: String, at: Int): Boolean =
        at < after.length && after[at] == '(' && !COMBINING_MARK.containsMatchIn(after.substring(at + 1))

    // A name is kept only where code names sit; quotes are not enough.
    private fun isName(run: String, before: String, after: String): Boolean =
        !DIGIT.containsMatchIn(run) && !run.contains('/') && isWords(run) &&
            (callAt(after, 0) || (after.startsWith(" ") && callAt(after, 1)) || before.endsWith(".") || before == "::")

    // A path needs its shape AND evidence: a leading '/' or a real extension.
    private fun isPath(run: String, after: String): Boolean =
        run.contains('/') && (run.startsWith("/") || EXTENSION.containsMatchIn(after)) &&
            run.split('/').all { it.isEmpty() || (it.length < MAX_WORD && isPathWords(it)) }

    /** Each long run becomes [token] unless it is a name or a path: 2 characters of context before, 8 after. */
    private fun scrubLongRuns(text: String): String = LONG_RUN.replace(text) { match ->
        val start = match.range.first
        val end = match.range.last + 1
        val before = text.substring(maxOf(0, start - 2), start)
        val after = text.substring(end, minOf(text.length, end + 8))
        if (isName(match.value, before, after) || isPath(match.value, after)) match.value else "[token]"
    }

    private const val EMAIL_PLACEHOLDER = "[email]"

    private fun replaceGluedEmails(text: String): String {
        var out: StringBuilder? = null
        var copied = 0
        var at = text.indexOf(EMAIL_PLACEHOLDER)
        while (at >= 0) {
            var end = at + EMAIL_PLACEHOLDER.length
            var glued = 0
            while (true) {
                val next = EMAIL_AT.matchAt(text, end) ?: break
                glued++
                end = next.range.last + 1
            }
            if (glued > 0) {
                val builder = out ?: StringBuilder(text.length).also { out = it }
                builder.append(text, copied, at)
                repeat(glued + 1) { builder.append(EMAIL_PLACEHOLDER) }
                copied = end
            }
            at = if (end >= text.length) -1 else text.indexOf(EMAIL_PLACEHOLDER, end)
        }
        val builder = out ?: return text
        return builder.append(text, copied, text.length).toString()
    }

    private fun isJwtChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-'

    private fun jwtSegmentEnd(text: String, start: Int): Int {
        var at = start
        while (at < text.length && isJwtChar(text[at])) at++
        return at
    }

    /**
     * Version 7's JWT rule, `eyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]*`
     * after an ASCII word boundary, in linear time (contract version 8): when
     * the first start in a `[A-Za-z0-9_-]` segment fails, every later start
     * in it fails the same way, so the rest of the segment is skipped.
     */
    private fun replaceJwts(text: String): String {
        var out: StringBuilder? = null
        var copied = 0
        var at = 0
        while (at + 3 <= text.length) {
            val start = text.indexOf("eyJ", at)
            if (start < 0) break
            if (start > 0 && isJwtChar(text[start - 1]) && text[start - 1] != '-') { at = start + 1; continue }
            val first = jwtSegmentEnd(text, start + 3)
            var end = -1
            if (first > start + 3 && first < text.length && text[first] == '.') {
                val second = jwtSegmentEnd(text, first + 1)
                if (second > first + 1 && second < text.length && text[second] == '.') end = jwtSegmentEnd(text, second + 1)
            }
            if (end < 0) { at = jwtSegmentEnd(text, start); continue }
            val builder = out ?: StringBuilder(text.length).also { out = it }
            builder.append(text, copied, start).append("[token]")
            copied = end
            at = end
        }
        val builder = out ?: return text
        return builder.append(text, copied, text.length).toString()
    }

    /**
     * The server's order: URL, Bearer, JWT, gt_, email, Windows home, Unix
     * home, IPv4, IPv6 full, IPv6 short, long runs, glued emails, IPv4-mapped IPv6, then
     * the last URL passes (userinfo, query and fragment).
     */
    @JvmStatic
    fun scrub(text: String): String {
        if (text.isEmpty()) return text
        var out = URL_QUERY.replace(text) { it.groupValues[1] + it.groupValues[2] }
        out = BEARER.replace(out, "[token]")
        out = replaceJwts(out)
        out = GT_KEY.replace(out, "[token]")
        out = EMAIL.replace(out, "[email]")
        out = HOME_WINDOWS.replace(out, "~")
        out = HOME_UNIX.replace(out, "~")
        out = IPV4.replace(out, "[ip]")
        out = IPV6_FULL.replace(out, "[ip]")
        out = IPV6_SHORT.replace(out) { if (DIGIT.containsMatchIn(it.value)) "[ip]" else it.value }
        out = scrubLongRuns(out)
        out = replaceGluedEmails(out)
        out = IPV6_MAPPED.replace(out) { if (it.value.contains("::")) "[ip]" else it.value }
        out = URL_USERINFO_LAST.replace(out) { it.groupValues[1] }
        return URL_QUERY_LAST.replace(out) { it.groupValues[1] + it.groupValues[2] }
    }

    /**
     * Cut to 4 times [max], scrub, then cut to [max] code points. The first
     * cut bounds the regex work on a huge input.
     */
    @JvmStatic
    fun clean(text: String, max: Int): String = cut(scrub(cut(text, max * 4)), max)

    /** Cuts to at most [max] code points, never splitting a surrogate pair. */
    @JvmStatic
    fun cut(text: String, max: Int): String {
        if (text.length <= max) return text
        val end = text.offsetByCodePoints(0, minOf(max, text.codePointCount(0, text.length)))
        return text.substring(0, end)
    }

    /**
     * A message with its variable parts replaced, for the local dedupe key:
     * URLs, quoted text, UUIDs, hex runs of 8 or more and numbers become
     * placeholders, whitespace collapsed.
     */
    @JvmStatic
    fun messageTemplate(message: String): String = message
        .replace(Regex("""(?<![a-zA-Z0-9+.-])[a-zA-Z][a-zA-Z0-9+.-]*://\S+"""), "<url>")
        .replace(Regex(""""[^"\n]*"|'[^'\n]*'|`[^`\n]*`"""), "<str>")
        .replace(Regex("""\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b"""), "<id>")
        .replace(Regex("""\b(?:0x)?[0-9a-fA-F]{8,}\b"""), "<hex>")
        .replace(Regex("""\b\d+(?:\.\d+)*\b"""), "<n>")
        .replace(Regex("""\s+"""), " ")
        .trim()

    private val FRAME = Regex("""^\s*at\s+([\w$.<>-]+)\(([^:)]+)(?::\d+)?\)""")
    private val NOT_IN_APP = Regex("""^(?:java\.|javax\.|jdk\.|sun\.|kotlin\.|kotlinx\.|android\.|androidx\.|com\.android\.|dalvik\.|libcore\.|com\.realityse\.ravensight\.)""")

    /** The file of the first in-app JVM frame (`at a.b.C.m(File.kt:12)`), or "". */
    @JvmStatic
    fun firstFrame(stack: String?): String {
        if (stack.isNullOrEmpty()) return ""
        for (line in stack.lineSequence()) {
            val match = FRAME.find(line) ?: continue
            if (NOT_IN_APP.containsMatchIn(match.groupValues[1])) continue
            return match.groupValues[2]
        }
        return ""
    }
}
