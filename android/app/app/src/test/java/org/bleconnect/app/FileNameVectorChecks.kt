package org.bleconnect.app

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.bleconnect.app.transfer.sanitizeFileName

/*
Pattern: Golden Contract Vectors (file-name rules)
Where: test sources FileNameVectorChecks.kt (this file), driven by
       FileNameVectorsTest.kt against <repo>/protocol/vectors/file_names.json
Why: specification 9.6 makes the sanitizing of the file_offer name part of
     the shared wire contract; checking both implementations against one
     probe/expected list keeps them from drifting (the Python reference once
     accepted a whitespace-only name where Kotlin rejected it).
Rejected alternative: restating the rules as Kotlin-only assertions - each
     side would then define its own expectations and a rule change could be
     "applied" to one implementation only.
*/

/**
 * Loading and assertion logic for `file_names.json`, kept independent of the
 * file so the behaviour can be covered by a synthetic document even when the
 * shared file is temporarily absent.
 *
 * Shape per case (as documented in protocol/vectors/README.md): `name`,
 * `inputs` carrying the probe under `name`, and `expected` carrying either
 * `{"outcome": "accepted", "name": "<sanitized>"}` or
 * `{"outcome": "rejected"}`. The older marker shapes (`sanitized`, `error`,
 * `rejected`, a null `name`) are still understood so an earlier or extended
 * generator cannot silently weaken the check.
 */
internal object FileNameVectorChecks {

    fun parseDocument(text: String): JsonObject {
        val document = try {
            JsonParser.parseString(text).asJsonObject
        } catch (error: Exception) {
            throw AssertionError("file_names.json is malformed: ${error.message}", error)
        }
        if (document.get("format_version")?.asInt != 1) {
            throw AssertionError("file_names.json: unsupported format_version")
        }
        if (!document.has("cases") || !document.get("cases").isJsonArray) {
            throw AssertionError("file_names.json: missing the cases array")
        }
        if (document.getAsJsonArray("cases").size() == 0) {
            throw AssertionError("file_names.json: cases must not be empty")
        }
        return document
    }

    /** Check every case in the document; any problem names the offending case. */
    fun runAll(document: JsonObject) {
        val seen = mutableSetOf<String>()
        for (element in document.getAsJsonArray("cases")) {
            val case = element.asJsonObject
            for (key in listOf("name", "inputs", "expected")) {
                if (!case.has(key)) {
                    throw AssertionError("file_names.json: case without a '$key' key: $case")
                }
            }
            val caseName = case.get("name").asString
            if (!seen.add(caseName)) {
                throw AssertionError("file_names.json: duplicate case name: $caseName")
            }
            if (!applies(case)) {
                throw AssertionError(
                    "file_names.json: case '$caseName' has an unrecognized shape: " +
                        "inputs.name must be a string and expected must carry the " +
                        "sanitized name or a rejection marker",
                )
            }
            check(case)
        }
    }

    /** True when the case carries a probe input and an expected outcome. */
    fun applies(case: JsonObject): Boolean {
        val inputs = case.get("inputs")
        if (inputs == null || !inputs.isJsonObject) return false
        val probe = inputs.asJsonObject.get("name")
        if (probe == null || !probe.isJsonPrimitive || !probe.asJsonPrimitive.isString) {
            return false
        }
        val expected = case.get("expected")
        return expected != null && expected.isJsonObject && hasOutcome(expected.asJsonObject)
    }

    /** Check one probe case; throws [AssertionError] naming the case on mismatch. */
    fun check(case: JsonObject) {
        val caseName = case.get("name").asString
        val probe = case.getAsJsonObject("inputs").get("name").asString
        val expected = case.getAsJsonObject("expected")

        val actual = try {
            sanitizeFileName(probe)
        } catch (error: IllegalArgumentException) {
            null
        }

        when {
            expectsRejection(expected) -> {
                if (actual != null) {
                    throw AssertionError(
                        "file name vector case '$caseName': expected rejection for " +
                            "${quote(probe)}, but it was accepted as ${quote(actual)}",
                    )
                }
            }
            else -> {
                val wanted = expectedString(expected)
                if (wanted == null) {
                    throw AssertionError(
                        "file name vector case '$caseName': unrecognized expected " +
                            "shape: $expected",
                    )
                }
                if (actual == null) {
                    throw AssertionError(
                        "file name vector case '$caseName': expected ${quote(wanted)} " +
                            "but the name was rejected",
                    )
                }
                if (actual != wanted) {
                    throw AssertionError(
                        "file name vector case '$caseName': expected ${quote(wanted)} " +
                            "but was ${quote(actual)}",
                    )
                }
            }
        }
    }

    private fun hasOutcome(expected: JsonObject): Boolean =
        expected.has("outcome") ||
            expected.has("name") ||
            expected.has("sanitized") ||
            expected.has("error") ||
            expected.has("rejected")

    private fun expectsRejection(expected: JsonObject): Boolean {
        val outcome = outcomeValue(expected)
        if (outcome != null) {
            return outcome == "rejected"
        }
        return when {
            expected.has("error") -> true
            expected.has("rejected") && expected.get("rejected").isJsonPrimitive &&
                expected.getAsJsonPrimitive("rejected").isBoolean ->
                expected.getAsJsonPrimitive("rejected").asBoolean
            expected.has("name") -> expected.get("name").isJsonNull
            expected.has("sanitized") -> expected.get("sanitized").isJsonNull
            else -> false
        }
    }

    /** The `outcome` discriminator when the case uses it, else null. */
    private fun outcomeValue(expected: JsonObject): String? {
        if (!expected.has("outcome")) return null
        val value = expected.get("outcome")
        if (value == null || !value.isJsonPrimitive || !value.asJsonPrimitive.isString) {
            throw AssertionError(
                "file_names.json: expected.outcome must be a string: $expected",
            )
        }
        val outcome = value.asString
        if (outcome != "accepted" && outcome != "rejected") {
            throw AssertionError(
                "file_names.json: unknown expected.outcome '$outcome': $expected",
            )
        }
        return outcome
    }

    private fun expectedString(expected: JsonObject): String? {
        for (key in listOf("name", "sanitized")) {
            val value = expected.get(key)
            if (value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString) {
                return value.asString
            }
        }
        return null
    }

    private fun quote(value: String): String = "\"$value\""
}
