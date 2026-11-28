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
    private val URL_QUERY = Regex("""\b([a-zA-Z][a-zA-Z0-9+.\-]*://)(?:[^\s/?#@'"<>]*@)?([^\s?#'"<>]*)(?:[?#][^\s'"<>]*)?""")
    private val BEARER = Regex("""\bBearer\s+[A-Za-z0-9\-._~+/]+=*""", RegexOption.IGNORE_CASE)
    private val JWT = Regex("""\beyJ[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]*""")
    private val GT_KEY = Regex("""\bgt_[A-Za-z0-9_]+""")
    private val EMAIL = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val HOME_UNIX = Regex("""/(?:Users|home)/[^/\\'"<>:\r\n]+""")
    private val HOME_WINDOWS = Regex("""[A-Za-z]:[\\/](?:Users|Documents and Settings)[\\/][^/\\'"<>:\r\n]+""", RegexOption.IGNORE_CASE)
    private val IPV4 = Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b""")
    private val IPV6_FULL = Regex("""\b(?:[0-9a-fA-F]{1,4}:){7}[0-9a-fA-F]{1,4}\b""")
    private val IPV6_SHORT = Regex("""(?:\b[0-9a-fA-F]{1,4}(?::[0-9a-fA-F]{1,4}){0,6})?::(?:[0-9a-fA-F]{1,4}(?::[0-9a-fA-F]{1,4}){0,6}\b)?""")
    private val LONG_RUN = Regex("""[A-Za-z0-9+/=_-]{32,}""")
    private val DIGIT = Regex("""\d""")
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

    @JvmStatic
    fun scrub(text: String): String {
        if (text.isEmpty()) return text
        var out = URL_QUERY.replace(text) { it.groupValues[1] + it.groupValues[2] }
        out = BEARER.replace(out, "[token]")
        out = JWT.replace(out, "[token]")
        out = GT_KEY.replace(out, "[token]")
        out = EMAIL.replace(out, "[email]")
        out = HOME_WINDOWS.replace(out, "~")
        out = HOME_UNIX.replace(out, "~")
        out = IPV4.replace(out, "[ip]")
        out = IPV6_FULL.replace(out) { if (DIGIT.containsMatchIn(it.value)) "[ip]" else it.value }
        out = IPV6_SHORT.replace(out) { if (DIGIT.containsMatchIn(it.value)) "[ip]" else it.value }
        out = scrubLongRuns(out)
        return out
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
        .replace(Regex("""\b[a-zA-Z][a-zA-Z0-9+.\-]*://\S+"""), "<url>")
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
