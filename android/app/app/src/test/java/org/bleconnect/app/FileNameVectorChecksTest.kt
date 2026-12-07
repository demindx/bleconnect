package org.bleconnect.app

import com.google.gson.JsonObject
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * A test for the test itself: synthetic documents in exactly the shape
 * `protocol/vectors/file_names.json` uses (`outcome` accepted/rejected), so
 * loading and assertion logic stay covered even while the shared file is
 * temporarily absent.
 */
class FileNameVectorChecksTest {
    private fun document(cases: String): JsonObject =
        FileNameVectorChecks.parseDocument(
            """{"format_version":1,"transport":"file_names","spec_section":"docs/spec.md section 9.6","cases":[$cases]}""",
        )

    private fun escape(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun accepted(name: String, probe: String, sanitized: String): String =
        """{"name":"${escape(name)}","description":"d","kind":"sanitize_file_name","inputs":{"name":"${escape(probe)}"},"expected":{"outcome":"accepted","name":"${escape(sanitized)}"}}"""

    private fun rejected(name: String, probe: String): String =
        """{"name":"${escape(name)}","description":"d","kind":"sanitize_file_name","inputs":{"name":"${escape(probe)}"},"expected":{"outcome":"rejected"}}"""

    @Test
    fun acceptsAWellFormedDocumentCoveringAllOutcomeShapes() {
        val doc = document(
            listOf(
                accepted("file_name_normal", "photo.jpg", "photo.jpg"),
                accepted("file_name_leading_dot", ".hidden", "hidden"),
                accepted("file_name_path_traversal", "../../etc/passwd", "passwd"),
                accepted("file_name_backslash", "dir\\file.txt", "file.txt"),
                rejected("file_name_only_dots", "..."),
                rejected("file_name_whitespace_only_after_dots_trimmed", ". ."),
                rejected("file_name_empty", ".."),
                // Legacy marker shapes stay understood.
                """{"name":"legacy_reject","description":"d","inputs":{"name":".."},"expected":{"error":"rejected"}}""",
            ).joinToString(","),
        )
        // Must not throw: every case matches its expectation.
        FileNameVectorChecks.runAll(doc)
    }

    @Test
    fun appliesOnlyToCasesWithProbeAndOutcome() {
        assertTrue(
            FileNameVectorChecks.applies(
                document(accepted("ok", "a.txt", "a.txt")).getAsJsonArray("cases").get(0).asJsonObject,
            ),
        )
        assertTrue(
            FileNameVectorChecks.applies(
                document(rejected("bad", "...")).getAsJsonArray("cases").get(0).asJsonObject,
            ),
        )

        val missingProbe = document(
            """{"name":"no_probe","description":"d","inputs":{},"expected":{"outcome":"accepted","name":"x"}}""",
        )
        val error = assertThrows(AssertionError::class.java) {
            FileNameVectorChecks.runAll(missingProbe)
        }
        assertTrue(error.message!!.contains("no_probe"))
    }

    @Test
    fun mismatchFailsWithTheCaseName() {
        val doc = document(accepted("renamed_case", ".hidden", "wrong"))
        val error = assertThrows(AssertionError::class.java) {
            FileNameVectorChecks.runAll(doc)
        }
        assertTrue(error.message!!.contains("renamed_case"))
        assertTrue(error.message!!.contains("expected \"wrong\""))
        assertTrue(error.message!!.contains("\"hidden\""))
    }

    @Test
    fun acceptedNameThatShouldBeRejectedFailsWithTheCaseName() {
        // The probe is rejected by the sanitizer while the vector claims an
        // accepted result: the harness must fail naming the case.
        val doc = document(accepted("should_reject", "...", "..."))
        val error = assertThrows(AssertionError::class.java) {
            FileNameVectorChecks.runAll(doc)
        }
        assertTrue(error.message!!.contains("should_reject"))
        assertTrue(error.message!!.contains("but the name was rejected"))
    }

    @Test
    fun rejectedNameThatShouldBeAcceptedFailsWithTheCaseName() {
        // The vector demands rejection while the sanitizer accepts the probe.
        val doc = document(rejected("should_accept", "photo.jpg"))
        val error = assertThrows(AssertionError::class.java) {
            FileNameVectorChecks.runAll(doc)
        }
        assertTrue(error.message!!.contains("should_accept"))
        assertTrue(error.message!!.contains("expected rejection"))
        assertTrue(error.message!!.contains("was accepted"))
    }

    @Test
    fun unknownOutcomeValueFailsExplicitly() {
        val doc = document(
            """{"name":"bad_outcome","description":"d","inputs":{"name":"a"},"expected":{"outcome":"maybe","name":"a"}}""",
        )
        val error = assertThrows(AssertionError::class.java) {
            FileNameVectorChecks.runAll(doc)
        }
        assertTrue(error.message!!.contains("bad_outcome") || error.message!!.contains("maybe"))
        assertTrue(error.message!!.contains("outcome"))
    }

    @Test
    fun malformedDocumentsAreRejectedExplicitly() {
        val badVersion = assertThrows(AssertionError::class.java) {
            FileNameVectorChecks.parseDocument("""{"format_version":9,"cases":[{}]}""")
        }
        assertTrue(badVersion.message!!.contains("format_version"))

        val emptyCases = assertThrows(AssertionError::class.java) {
            FileNameVectorChecks.parseDocument("""{"format_version":1,"cases":[]}""")
        }
        assertTrue(emptyCases.message!!.contains("must not be empty"))

        val noCases = assertThrows(AssertionError::class.java) {
            FileNameVectorChecks.parseDocument("""{"format_version":1}""")
        }
        assertTrue(noCases.message!!.contains("cases"))

        val badJson = assertThrows(AssertionError::class.java) {
            FileNameVectorChecks.parseDocument("not json")
        }
        assertTrue(badJson.message!!.contains("malformed"))
    }
}
