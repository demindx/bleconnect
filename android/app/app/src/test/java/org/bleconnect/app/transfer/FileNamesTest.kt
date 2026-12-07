package org.bleconnect.app.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FileNamesTest {
    @Test
    fun keepsAPlainName() {
        assertEquals("photo.jpg", sanitizeFileName("photo.jpg"))
    }

    @Test
    fun keepsOnlyTheFinalPathComponent() {
        assertEquals("passwd", sanitizeFileName("../../etc/passwd"))
        assertEquals("passwd", sanitizeFileName("/etc/passwd"))
        assertEquals("c.txt", sanitizeFileName("a\\b\\c.txt"))
    }

    @Test
    fun rejectsEmptyAndDotNames() {
        for (name in listOf("", "   ", "..", ".", "/", "\\")) {
            assertThrows(IllegalArgumentException::class.java) {
                sanitizeFileName(name)
            }
        }
    }

    @Test
    fun rejectsNamesThatBecomeBlankAfterTrimming() {
        // Clarified 9.6: trim whitespace, trim dots, then reject the result
        // when only dots and whitespace remain - before the length limit.
        for (name in listOf("...", ". .", ". . .", ".. ..", "  ..  ")) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                sanitizeFileName(name)
            }
            assertEquals("file name is empty after sanitization", error.message)
        }
    }

    @Test
    fun keepsDotsAndSpacesInsideRealText() {
        // Dots or spaces between real characters stay valid (and stay
        // untouched: a single trim pass on each side, like the reference).
        assertEquals("a . b", sanitizeFileName("a . b"))
        assertEquals("a. . .b", sanitizeFileName("a. . .b"))
        assertEquals("my file.txt", sanitizeFileName("  my file.txt  "))
        assertEquals("archive .tar", sanitizeFileName("archive .tar"))
    }

    @Test
    fun followsTheClarifiedStepOrderExactly() {
        // 1. Final path component first, with both separators recognized.
        assertEquals("final.txt", sanitizeFileName("C:\\dir/sub\\final.txt"))
        assertEquals("b.txt", sanitizeFileName("/a//b.txt"))

        // 2. Control characters are removed BEFORE trimming: interior NULs
        //    vanish, and what remains can still become blank and be rejected.
        assertThrows(IllegalArgumentException::class.java) {
            sanitizeFileName("\u0000 .. \u0000")
        }
        assertEquals("ab", sanitizeFileName("a\u0000b"))

        // 3. Whitespace is trimmed BEFORE dots: " .. " must reduce to "..",
        //    then to "", and be rejected (trimming dots first would accept
        //    "..").
        assertThrows(IllegalArgumentException::class.java) {
            sanitizeFileName(" .. ")
        }

        // 4. The length limit applies only after trimming and rejection.
        assertThrows(IllegalArgumentException::class.java) {
            sanitizeFileName(".".repeat(300))
        }
        assertEquals(255, sanitizeFileName("x".repeat(300)).toByteArray(Charsets.UTF_8).size)
    }

    @Test
    fun leadingDotNameIsUnwrapped() {
        // Clarified 9.6: leading as well as trailing dots are trimmed.
        assertEquals("hidden", sanitizeFileName(".hidden"))
        assertEquals("config", sanitizeFileName("...config..."))
        assertEquals("archive.tar", sanitizeFileName(".archive.tar."))
    }

    @Test
    fun nameOverTheLengthLimitIsTruncatedLast() {
        // The 255 byte limit applies only after trimming and rejection.
        val longName = "x".repeat(300) + ".txt"
        val result = sanitizeFileName(longName)
        assertEquals(255, result.toByteArray(Charsets.UTF_8).size)
        assertTrue(result.endsWith(".txt"))
        // Trimming happens first: an over-long name that trims to blank is
        // rejected, not truncated.
        assertThrows(IllegalArgumentException::class.java) {
            sanitizeFileName(".".repeat(300))
        }
    }

    @Test
    fun stripsControlCharactersAndNul() {
        assertEquals("tabhere", sanitizeFileName("tab\there"))
        assertEquals("name", sanitizeFileName("na\u0000me"))
        // Non-printables are removed wherever they appear, like the Python
        // reference's isprintable() filter.
        assertEquals("linebreak", sanitizeFileName("line\nbreak"))
    }

    @Test
    fun trimsWhitespaceAndDots() {
        assertEquals("spaced.txt", sanitizeFileName("  spaced.txt  "))
        assertEquals("name", sanitizeFileName("name..."))
        // Mirrors the Python reference: strip('.') removes leading dots too.
        assertEquals("hidden", sanitizeFileName(".hidden"))
    }

    @Test
    fun truncatesLongNamesTo255Utf8BytesPreservingTheExtension() {
        val longStem = "x".repeat(300)
        val result = sanitizeFileName("$longStem.txt")
        assertTrue(result.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(result.endsWith(".txt"))
        assertEquals(255, result.toByteArray(Charsets.UTF_8).size)

        // Without a short extension the name is cut at the byte limit.
        val noExtension = sanitizeFileName("y".repeat(300))
        assertEquals(255, noExtension.toByteArray(Charsets.UTF_8).size)

        // A very long extension is not preserved.
        val longExtension = sanitizeFileName("z".repeat(30) + "." + "e".repeat(40))
        assertTrue(longExtension.toByteArray(Charsets.UTF_8).size <= 255)
        assertTrue(!longExtension.endsWith(".e".repeat(40)))
    }

    @Test
    fun truncatesOnUtf8Boundaries() {
        val name = "é".repeat(200) + ".txt" // 400 bytes + extension
        val result = sanitizeFileName(name)
        val bytes = result.toByteArray(Charsets.UTF_8)
        assertTrue(bytes.size <= 255)
        assertTrue(result.endsWith(".txt"))
        // No replacement characters: the result must be valid UTF-8.
        assertEquals(result, String(bytes, Charsets.UTF_8))
    }

    @Test
    fun stripsInvisibleCharactersThatPythonRemoves() {
        // Clarified 9.6: every non-printable character is removed - format
        // characters, separators, and controls - exactly as Python's
        // str.isprintable() defines it (pinned by file_names.json).
        assertEquals("emojifamily.txt", sanitizeFileName("emoji\u200dfamily.txt"))
        assertEquals("report.pdf", sanitizeFileName("\ufeffreport.pdf"))
        assertEquals("linesep.txt", sanitizeFileName("line\u2028sep.txt"))
        assertEquals("paragraph.txt", sanitizeFileName("para\u2029graph.txt"))
        assertEquals("zwsp.txt", sanitizeFileName("zw\u200bsp.txt"))
        // Interior NUL and tab vanish; the rest of the name survives.
        assertEquals("badname.txt", sanitizeFileName("bad\u0000name.txt"))
        assertEquals("tabname.txt", sanitizeFileName("tab\tname.txt"))
        // Astral characters are kept (Python keeps emoji printable).
        assertEquals("a\u2603b.txt", sanitizeFileName("a\u2603b.txt"))
        assertEquals("hi\u2764.txt", sanitizeFileName("hi\u2764.txt"))
    }

    @Test
    fun printabilityMatchesPythonReferenceExactly() {
        // Values generated with Python's str.isprintable() for each code
        // point; this is the contract the sanitizer's filter must satisfy.
        val probes = listOf(
            Triple("NUL", 0x0000, false),
            Triple("TAB", 0x0009, false),
            Triple("LF", 0x000A, false),
            Triple("VT", 0x000B, false),
            Triple("DEL", 0x007F, false),
            Triple("NEL_c1", 0x0085, false),
            Triple("SPACE", 0x0020, true),
            Triple("NBSP", 0x00A0, false),
            Triple("SHY", 0x00AD, false),
            Triple("ZWSP", 0x200B, false),
            Triple("ZWJ", 0x200D, false),
            Triple("BOM", 0xFEFF, false),
            Triple("LS", 0x2028, false),
            Triple("PS", 0x2029, false),
            Triple("COMBINING", 0x0301, true),
            Triple("ROMAN_NL", 0x2160, true),
            Triple("EMOJI", 0x1F600, true),
            Triple("E_ACUTE", 0x00E9, true),
            Triple("EURO", 0x20AC, true),
            Triple("CJK", 0x4E2D, true),
            Triple("LONE_SURROGATE", 0xD800, false),
        )
        for ((label, codePoint, python) in probes) {
            assertEquals(
                "isprintable(U+%04X) [$label]".format(codePoint),
                python,
                isPythonPrintable(codePoint),
            )
        }
    }

    @Test
    fun truncatesAtThe255ByteLimitPreservingShortExtensions() {
        // Short extension (1..20 chars): preserved, total exactly 255 bytes.
        val withShortExtension = sanitizeFileName("a".repeat(300) + ".txt")
        assertEquals(255, withShortExtension.toByteArray(Charsets.UTF_8).size)
        assertTrue(withShortExtension.endsWith(".txt"))

        // Extension of exactly twenty characters: preserved.
        val exactlyTwenty = sanitizeFileName("c".repeat(300) + "." + "e".repeat(20))
        assertEquals(255, exactlyTwenty.toByteArray(Charsets.UTF_8).size)
        assertTrue(exactlyTwenty.endsWith("." + "e".repeat(20)))

        // Extension of twenty-one characters: not preserved; the whole name
        // is cut at the byte limit.
        val twentyOne = sanitizeFileName("d".repeat(300) + "." + "f".repeat(21))
        assertEquals(255, twentyOne.toByteArray(Charsets.UTF_8).size)
        assertFalse(twentyOne.contains("."))

        // No extension: cut at the byte limit.
        val noExtension = sanitizeFileName("b".repeat(300))
        assertEquals(255, noExtension.toByteArray(Charsets.UTF_8).size)

        // The limit applies only after trimming and rejection.
        assertThrows(IllegalArgumentException::class.java) {
            sanitizeFileName(".".repeat(300))
        }
    }

    @Test
    fun truncationNeverCutsThroughAMultiByteCharacter() {
        // 300 Cyrillic letters are 600 bytes; the 255 byte limit yields
        // 127 whole characters (254 bytes) - the 128th would need 256.
        val cyrillic = sanitizeFileName("ф".repeat(300))
        assertEquals(127, cyrillic.length)
        assertEquals(254, cyrillic.toByteArray(Charsets.UTF_8).size)
        assertEquals("ф".repeat(127), cyrillic)

        // With an extension the stem is cut on a character boundary too:
        // no U+FFFD replacement characters may appear.
        val mixed = sanitizeFileName("é".repeat(300) + ".txt")
        assertFalse(mixed.contains("\uFFFD"))
        assertTrue(mixed.endsWith(".txt"))
        assertEquals(mixed, String(mixed.toByteArray(Charsets.UTF_8), Charsets.UTF_8))
        assertTrue(mixed.toByteArray(Charsets.UTF_8).size <= 255)
    }

    @Test
    fun senderValidationAcceptsAValidName() {
        // A name the peer would accept passes without raising.
        validateFileNameForSend("photo.jpg")
        validateFileNameForSend("naïve foto.txt")
        validateFileNameForSend("x".repeat(255))
    }

    @Test
    fun senderValidationRejectsNamesThePeerWouldRefuse() {
        // Names that reduce to nothing under specification 9.6.
        for (name in listOf("", ".", "..")) {
            val error = assertThrows(TransferError::class.java) {
                validateFileNameForSend(name)
            }
            assertEquals("invalid_name", error.code)
        }
        // Path separators, control characters, and the byte limit.
        for (name in listOf("dir/file.txt", "dir\\file.txt", "tab\tname", "x".repeat(256))) {
            val error = assertThrows(TransferError::class.java) {
                validateFileNameForSend(name)
            }
            assertEquals("invalid_name for ${name.take(20)}", "invalid_name", error.code)
        }
    }

    @Test
    fun uniqueNameAppendsSuffixesBeforeTheExtension() {
        assertEquals("photo.jpg", uniqueFileName(emptySet(), "photo.jpg"))
        assertEquals(
            "photo (1).jpg",
            uniqueFileName(setOf("photo.jpg", "photo.part"), "photo.jpg"),
        )
        assertEquals(
            "photo (2).jpg",
            uniqueFileName(setOf("photo.jpg", "photo (1).jpg"), "photo.jpg"),
        )
        assertEquals(
            "archive (1)",
            uniqueFileName(setOf("archive"), "archive"),
        )
        // A .part sibling counts as taken, like the Python reference.
        assertEquals(
            "report (1).pdf",
            uniqueFileName(setOf("report.pdf.part"), "report.pdf"),
        )
    }

    @Test
    fun uniqueNameGivesUpWhenExhausted() {
        val taken = (1 until 10_000).map { "name ($it)" }.toSet() + "name"
        assertNull(uniqueFileName(taken, "name"))
    }
}
