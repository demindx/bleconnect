package org.bleconnect.app.transfer

/*
Pattern: Pure name sanitizer (Ports and Adapters)
Where: transfer/FileNames.kt (this file); applied by
       data/MediaStoreFileStore.kt
Why: specification 9.6 name rules are shared logic with no platform API in
     them; keeping them pure lets the Kotlin side be unit tested without
     MediaStore and keeps path-traversal handling in one place.
Rejected alternative: sanitizing inside the MediaStore adapter - the rules
     would be untestable without a device and could drift from the Python
     reference.
*/

private const val MAX_NAME_BYTES = 255
private const val MAX_EXTENSION_CHARS = 20
private const val MAX_SUFFIX_ATTEMPTS = 10_000

/**
 * Sender-side validation of a file name before it is offered (specification
 * 9.6). Mirrors Python's `validate_file_name`: the name must already be a
 * single safe component - it is rejected, not reduced, so the phone never
 * offers a name the Linux side would refuse. Raises [TransferError] with the
 * `invalid_name` code of specification 14.
 */
fun validateFileNameForSend(name: String) {
    if (name.isEmpty()) {
        throw TransferError("invalid_name", "file name must be a non-empty string")
    }
    if (name == "." || name == "..") {
        throw TransferError("invalid_name", "file name must not be . or ..")
    }
    if ('/' in name || '\\' in name) {
        throw TransferError("invalid_name", "file name must not contain path separators")
    }
    if (name.any { it.code < 0x20 || it.code == 0x7F }) {
        throw TransferError("invalid_name", "file name must not contain control characters")
    }
    if (name.toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES) {
        throw TransferError("invalid_name", "file name exceeds 255 UTF-8 bytes")
    }
}

/**
 * Reduce a peer-supplied name to one safe path component.
 *
 * Mirrors the clarified specification 9.6 order and Python's
 * `sanitize_file_name` in adapters/filesystem/file_sink.py: final path
 * component only, non-printable characters removed, then trim leading and
 * trailing whitespace, then trim leading and trailing dots (so `.hidden`
 * becomes `hidden`), reject the name when nothing but whitespace remains,
 * and only then apply the 255 UTF-8 byte limit.
 *
 * Throws [IllegalArgumentException] when nothing safe remains.
 */
fun sanitizeFileName(name: String): String {
    val base = name.replace('\\', '/').substringAfterLast('/')
    val printable = buildString {
        // Iterate code points so astral characters (for example emoji) are
        // kept exactly as Python keeps them, while lone surrogates are not.
        var index = 0
        while (index < base.length) {
            val codePoint = base.codePointAt(index)
            if (isPythonPrintable(codePoint)) appendCodePoint(codePoint)
            index += Character.charCount(codePoint)
        }
    }.trim().trim('.')
    // A remainder consisting only of dots and whitespace (empty, "...",
    // ". .", ". . .") is rejected rather than stored as a blank name. Dots
    // or spaces inside real text stay valid ("a . b").
    if (printable.all { it == '.' || it.isWhitespace() }) {
        throw IllegalArgumentException("file name is empty after sanitization")
    }
    return truncateName(printable)
}

/**
 * First free name in [existing], appending ` (1)`, ` (2)` and so on before the
 * extension, or null when no free name was found. Also treats a `.part`
 * sibling as taken, mirroring the Python `_unique_name` helper.
 */fun uniqueFileName(existing: Set<String>, name: String): String? {
    fun available(candidate: String): Boolean =
        candidate !in existing && "$candidate.part" !in existing

    if (available(name)) return name

    val dot = name.lastIndexOf('.')
    val stem: String
    val suffix: String
    if (dot >= 0) {
        stem = name.substring(0, dot)
        val extension = name.substring(dot + 1)
        suffix = if (extension.isNotEmpty()) ".$extension" else ""
    } else {
        stem = name
        suffix = ""
    }
    for (index in 1 until MAX_SUFFIX_ATTEMPTS) {
        val candidate = "$stem ($index)$suffix"
        if (available(candidate)) return candidate
    }
    return null
}

/**
 * Python's `str.isprintable()` for one Unicode code point: true only for
 * characters outside the Unicode `Other` (Cc, Cf, Cs, Co, Cn) and `Separator`
 * (Zs, Zl, Zp) categories, with ASCII space as the single exception.
 *
 * This removes control characters (NUL, tab, newline), format characters
 * (zero-width joiner U+200D, byte order mark U+FEFF), line and paragraph
 * separators (U+2028, U+2029), unassigned, surrogate, and private-use
 * characters - exactly the set Python's reference removes - while keeping
 * letters, marks, numbers, punctuation, symbols, and astral characters.
 *
 * Internal so the parity test can probe it directly.
 */
internal fun isPythonPrintable(codePoint: Int): Boolean {
    if (codePoint == ' '.code) return true
    if (Character.isISOControl(codePoint)) return false
    return when (Character.getType(codePoint)) {
        Character.FORMAT.toInt(),
        Character.SURROGATE.toInt(),
        Character.PRIVATE_USE.toInt(),
        Character.UNASSIGNED.toInt(),
        Character.SPACE_SEPARATOR.toInt(),
        Character.LINE_SEPARATOR.toInt(),
        Character.PARAGRAPH_SEPARATOR.toInt(),
        -> false
        else -> true
    }
}

private fun truncateName(name: String, limit: Int = MAX_NAME_BYTES): String {
    if (name.toByteArray(Charsets.UTF_8).size <= limit) return name

    val dot = name.lastIndexOf('.')
    val extension = if (dot >= 0) name.substring(dot + 1) else ""
    if (dot >= 0 && extension.isNotEmpty() && extension.length <= MAX_EXTENSION_CHARS) {
        val suffix = ".$extension"
        val room = limit - suffix.toByteArray(Charsets.UTF_8).size
        return takeUtf8(name.substring(0, dot), room) + suffix
    }
    return takeUtf8(name, limit)
}

/** Longest prefix of [text] that fits into [limit] UTF-8 bytes on a code point boundary. */
private fun takeUtf8(text: String, limit: Int): String {
    if (limit <= 0) return ""
    val builder = StringBuilder()
    var used = 0
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        val charCount = Character.charCount(codePoint)
        val size = when {
            codePoint < 0x80 -> 1
            codePoint < 0x800 -> 2
            codePoint < 0x10000 -> 3
            else -> 4
        }
        if (used + size > limit) break
        builder.appendCodePoint(codePoint)
        used += size
        index += charCount
    }
    return builder.toString()
}
