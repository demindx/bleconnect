package org.bleconnect.app

import org.junit.Test

/**
 * Runs every file-name vector case in `file_names.json` against
 * [sanitizeFileName].
 *
 * The whole `cases` array is iterated - never a hardcoded list - and a case
 * whose outcome differs fails with a message naming that case. A missing
 * vector file fails with an explicit "not generated yet" message; nothing is
 * skipped silently. The loading and assertion logic itself is covered by
 * [FileNameVectorChecksTest] with a synthetic document, so it stays tested
 * even while the shared file is absent.
 */
class FileNameVectorsTest {
    @Test
    fun fileNameVectors() {
        val stream = javaClass.classLoader?.getResourceAsStream(FILE_NAMES_VECTORS)
            ?: throw AssertionError(
                "shared file-name vectors are not generated yet: $FILE_NAMES_VECTORS is " +
                    "missing from the unit-test classpath (expected at " +
                    "<repo>/protocol/vectors/$FILE_NAMES_VECTORS); run: " +
                    "uv run python protocol/generate_vectors.py",
            )
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        FileNameVectorChecks.runAll(FileNameVectorChecks.parseDocument(text))
    }

    private companion object {
        const val FILE_NAMES_VECTORS = "file_names.json"
    }
}
