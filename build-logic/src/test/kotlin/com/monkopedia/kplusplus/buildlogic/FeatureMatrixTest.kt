package com.monkopedia.kplusplus.buildlogic

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

// matrixReport's verdicts, proven on the test-evidence gate's committed JUnit fixtures before
// matrixReport trusts them: a correct stamper and a broken one are indistinguishable while every
// row is green, which is how #223 survived.
class FeatureMatrixTest {
    private val fixtures = File(System.getProperty("fixtures"))

    private fun fixture(name: String) = countsOf(fixtures.resolve("$name.xml").readText())

    private val results by lazy {
        mapOf(
            "AaPassTest" to fixture("healthy"),
            "AaWorkaroundTest" to fixture("boundary"),
            "AaPinnedTest" to fixture("healthy"),
            "AaGapPinnedTest" to fixture("healthy"),
            "AaWorkaroundBareTest" to fixture("healthy"),
            "AaPinnedBareTest" to fixture("healthy"),
            "AaPinnedFailTest" to fixture("multi-suite-failure"),
            "AaFailTest" to fixture("multi-suite-failure"),
            "AaErrorTest" to fixture("errored"),
            "AaIgnoredTest" to fixture("all-skipped"),
            "SharedTest" to fixture("nested"),
            "AaHandCoverTest" to fixture("healthy"),
            "AaEscapedTest" to fixture("healthy"),
            "AaOrphanTest" to fixture("healthy"),
            "AaStrayPinnedTest" to fixture("healthy")
        )
    }

    private val matrix =
        """
        | ID | Feature | Test cases | Status | Notes |
        |---|---|---|---|---|
        | AA-pass | f | • c | ⚪ | |
        | AA-workaround | f | • c | 🟡 | `AaWorkaroundTest` `AaGapPinnedTest` |
        | AA-workaround-bare | f | • c | 🟡 | |
        | AA-pinned | f | • c | 🔴 pinned | |
        | AA-pinned-bare | f | • c | 🔴 pinned | |
        | AA-pin-flipped | f | • c | 🟢 | `AaPinnedTest` |
        | AA-pin-new | f | • c | ⚪ | `AaPinnedTest` |
        | AA-pinned-fail | f | • c | 🔴 pinned | |
        | AA-pinned-gone | f | • c | 🔴 pinned | |
        | AA-fail | f | • c | 🟢 | |
        | AA-error | f | • c | 🟢 | |
        | AA-ignored | f | • c | 🟢 | |
        | AA-deleted | f | • c | 🟢 | |
        | AA-todo | f | • c | ⚪ | |
        | AA-blocked | f | • c | 🔴 | |
        | AA-cited | f | • c | 🔴 | `SharedTest` |
        | AA-cited-gone | f | • c | ⚪ | `GoneTest` |
        | AA-escaped | `a \| b` | • c | ⚪ | |
        | ZZ-pipe | a | b | • c | ⚪ | |
        | zz-lower | f | • c | ⚪ | |

        | ID | Feature | Status | Notes |
        |---|---|---|---|
        | AA-hand | f | 🔴 | `AaHandCoverTest` |
        | ZZ-short | f | 🟢 |
        """.trimIndent()

    private val stamped by lazy { stampMatrix(matrix, results) }

    @Test
    fun counts_follow_the_evidence_gate_arithmetic() {
        assertEquals(Counts(9, 0), fixture("healthy"))
        assertEquals(Counts(0, 0), fixture("all-skipped"))
        assertEquals(Counts(1, 0), fixture("boundary"))
        assertEquals(Counts(6, 0), fixture("nested"))
        assertEquals(Counts(10, 1), fixture("multi-suite-failure"))
        assertEquals(Counts(6, 2), fixture("errored"))
        assertEquals(Counts(2, 0), fixture("decoy-system-out"))
    }

    @Test
    fun row_ids_derive_their_test_class() {
        assertEquals("PrIntRtTest", rowIdToClass("PR-int-rt"))
        assertEquals("StCstrInTest", rowIdToClass("ST-cstr-in"))
    }

    @Test
    fun every_row_is_stamped_from_its_tests() {
        val statuses =
            stamped.text.lines().filter { it.startsWith("| AA-") }.associate {
                val cells = it.split("|").map(String::trim)
                cells[1] to cells[cells.size - 3]
            }
        assertEquals(
            mapOf(
                "AA-pass" to "🟢",
                "AA-workaround" to "🟡",
                "AA-workaround-bare" to "🟡",
                "AA-pinned" to PINNED,
                "AA-pinned-bare" to PINNED,
                // A passing pin is stamped `🔴 pinned`: a hand-set 🟢 does not survive it.
                "AA-pin-flipped" to PINNED,
                "AA-pin-new" to PINNED,
                "AA-pinned-fail" to "🔴",
                "AA-pinned-gone" to "⚪",
                "AA-fail" to "🔴",
                "AA-error" to "🔴",
                "AA-ignored" to "🔴",
                "AA-deleted" to "⚪",
                "AA-todo" to "⚪",
                "AA-blocked" to "🔴",
                "AA-cited" to "🟢",
                "AA-cited-gone" to "⚪",
                "AA-escaped" to "🟢",
                // A table without `Test cases` is measured too: no hand-statused tables (#299).
                "AA-hand" to "🟢"
            ),
            statuses
        )
    }

    @Test
    fun disagreements_fail() {
        assertEquals(
            listOf(
                "AA-ignored",
                "AA-deleted",
                "AA-pinned-gone",
                // #386: a qualifier needs a pin, a passing pin refutes a 🟢, and a pin no row
                // cites (the qualifier and its citation dropped together) fails.
                "AA-workaround-bare",
                "AA-pinned-bare",
                "AA-pin-flipped",
                "AaStrayPinnedTest",
                "AA-cited-gone",
                "AaFailTest",
                "AaErrorTest",
                "AaPinnedFailTest",
                "line 21", // ZZ-pipe: an unescaped `|` in a cell
                "line 22", // zz-lower: an id that is not an id
                "line 27" // ZZ-short: a row of a table without `Test cases`, short a cell
            ).sorted(),
            stamped.problems.map { it.substringBefore(':') }.sorted()
        )
    }

    @Test
    fun unmeasured_and_orphaned_are_reported() {
        assertEquals(
            listOf("AA-todo", "AA-blocked"),
            stamped.unscaffolded.map {
                it.substringBefore(' ')
            }
        )
        assertEquals(listOf("AaOrphanTest", "AaStrayPinnedTest"), stamped.orphans)
        assertEquals(
            setOf(
                "AA-pass",
                "AA-workaround",
                "AA-workaround-bare",
                "AA-pinned",
                "AA-pinned-bare",
                "AA-pin-flipped",
                "AA-pin-new",
                "AA-pinned-fail",
                "AA-fail",
                "AA-error",
                "AA-ignored",
                "AA-cited",
                "AA-escaped",
                "AA-hand"
            ),
            stamped.measured
        )
    }

    // Vacuity: with no `Status` column nothing is statused, and that must say so.
    @Test
    fun a_matrix_that_measures_nothing_fails() {
        assertEquals(
            listOf("matrix: no row matched a test that ran"),
            stampMatrix(
                matrix.replace("| Status |", "| State |"),
                mapOf("AaPassTest" to fixture("healthy"))
            ).problems
        )
    }

    // The hand-table dodge (#299): renaming a table's Status column, dropping a citation or
    // deleting the row takes it out of measurement, and the baseline must catch each.
    @Test
    fun a_row_moved_out_of_measurement_fails_the_baseline() {
        val baseline = stamped.measured
        assertEquals(emptyList(), guardMeasured(baseline, stamped.measured).problems)
        for (dodge in listOf(
            matrix.replace("| ID | Feature | Status | Notes |", "| ID | Feature | State | Notes |"),
            matrix.replace("| 🔴 | `AaHandCoverTest` |", "| 🔴 | |"),
            matrix.lines().filterNot { it.startsWith("| AA-hand ") }.joinToString("\n")
        )) {
            assertEquals(
                listOf("AA-hand"),
                guardMeasured(baseline, stampMatrix(dodge, results).measured).problems.map {
                    it.substringBefore(':')
                },
                dodge
            )
        }
    }

    @Test
    fun the_baseline_grows_by_itself_and_shrinks_only_by_hand() {
        val guarded = guardMeasured(setOf("AA-b", "AA-gone"), setOf("AA-b", "AA-a"))
        assertEquals(listOf("AA-a", "AA-b", "AA-gone"), guarded.baseline)
        assertEquals(listOf("AA-gone"), guarded.problems.map { it.substringBefore(':') })
        val written = writeBaseline(guarded.baseline)
        assertEquals(setOf("AA-a", "AA-b", "AA-gone"), readBaseline(written))
    }
}
