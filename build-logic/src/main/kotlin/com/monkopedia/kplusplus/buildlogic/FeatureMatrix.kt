package com.monkopedia.kplusplus.buildlogic

// The pure half of matrixReport (#223, #299): read JUnit XML counts and stamp each row's
// Status in docs/features.md from them. No Gradle types here, so FeatureMatrixTest drives it
// directly; MatrixReport is the task around it.
//
// Every table with an `ID` and a `Status` column is harness-statused. A row's tests are the
// `FooTest` classes its cells cite in backticks, else the class derived from its id
// (PR-int-rt -> PrIntRtTest).
//
// Verdicts:
//   * every test passed            -> 🟢, unless the row cites a `…PinnedTest`: a class whose
//                                     tests assert a limitation and fail once it is lifted.
//                                     Then -> `🔴 pinned`, or a hand-set 🟡 ("documented
//                                     workaround") is kept. A 🟢 over a passing pin FAILS, and so
//                                     does a 🟡 or `🔴 pinned` that cites no pin, and a pin that
//                                     no row cites (#386): neither qualifier, nor dropping it, is
//                                     taken on trust;
//   * any failure/error            -> 🔴, and the task FAILS: for ANY failing class, row or
//                                     not, since the harness tests run with ignoreFailures
//                                     under matrixReport so 🔴 can be stamped;
//   * the tests executed nothing    -> 🔴, FAILS (an all-@Ignore'd class measured nothing);
//   * no results for a cited class, or for a row that claims more than ⚪/🔴 -> ⚪, FAILS;
//   * no results and the row is ⚪ or a plain 🔴 -> left alone: neither claims a measurement,
//     so this is the legitimate "not built yet" state, reported but not failed;
//   * no row measured at all        -> FAILS (vacuity: a moved header must not pass).
// A test class with no row is reported, not failed: many classes are krapper regression tests
// (TsSkipTest, TdDefArgTest, ...) that have no feature row by design.

const val PINNED = "🔴 pinned"

// A JUnit XML file's counts, summed over EVERY `<testsuite ` start tag: the arithmetic of
// .github/test-evidence-gate/gate.sh. `tests=` counts skipped testcases, so executed is
// `tests - skipped`. Reading only start tags keeps attribute-like <system-out> text out, and
// the space after `testsuite` keeps a `<testsuites>` root's totals from counting twice.
data class Counts(val executed: Int, val failed: Int) {
    operator fun plus(other: Counts) = Counts(executed + other.executed, failed + other.failed)
}

fun countsOf(xml: String): Counts = Regex("<testsuite [^>]*>")
    .findAll(xml)
    .map { tag ->
        fun attr(name: String) = Regex(" $name=\"(\\d+)\"")
            .find(tag.value)
            ?.groupValues
            ?.get(1)
            ?.toInt() ?: 0
        Counts(attr("tests") - attr("skipped"), attr("failures") + attr("errors"))
    }.fold(Counts(0, 0), Counts::plus)

// PR-int-rt -> PrIntRtTest, ST-cstr-in -> StCstrInTest: the category code Title-cased, the
// rest PascalCased, then `Test`.
fun rowIdToClass(id: String): String =
    id.split("-").joinToString("") { it.lowercase().replaceFirstChar(Char::uppercaseChar) } + "Test"

class Stamped(
    val text: String,
    val problems: List<String>,
    val unscaffolded: List<String>,
    val orphans: List<String>,
    // The rows whose tests produced results: what [guardMeasured] holds to the baseline.
    val measured: Set<String>
)

fun stampMatrix(matrix: String, results: Map<String, Counts>): Stamped {
    val problems = mutableListOf<String>()
    val unscaffolded = mutableListOf<String>()
    val measured = mutableSetOf<String>()
    val claimed = mutableSetOf("SmokeTest")
    var statusIdx = -1 // the current table's Status column; -1 outside a table
    var width = 0
    val text =
        matrix.lines().withIndex().joinToString("\n") { (index, line) ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("|") || !trimmed.endsWith("|")) {
                statusIdx = -1
                width = 0
                return@joinToString line
            }
            // A Markdown cell may hold an escaped `\|`; only an unescaped `|` separates cells.
            val cells =
                trimmed
                    .removePrefix("|")
                    .removeSuffix("|")
                    .split(Regex("""(?<!\\)\|"""))
                    .map { it.trim() }
            if ("ID" in cells && "Status" in cells) {
                statusIdx = cells.indexOf("Status")
                width = cells.size
                return@joinToString line
            }
            if (statusIdx == -1) return@joinToString line
            val id = cells.first()
            if (cells.size != width || !Regex("^[A-Z]{2,}-").containsMatchIn(id)) {
                // Every line past a table's header is a row or the separator: one that cannot
                // be read must not drop out of the matrix unmeasured.
                if (!cells.all { Regex("^:?-+:?$").matches(it) }) {
                    problems +=
                        "line ${index + 1}: cannot read this row of a matrix table: $trimmed"
                }
                return@joinToString line
            }
            val cited =
                cells.flatMap { cell ->
                    Regex("`([A-Z][A-Za-z0-9]*Test)`").findAll(cell).map { it.groupValues[1] }
                }
            val classes = cited.ifEmpty { listOf(rowIdToClass(id)) }
            claimed += classes

            val current = cells[statusIdx]
            val missing = classes.filter { it !in results }
            val counts = classes.mapNotNull(results::get).fold(Counts(0, 0), Counts::plus)
            val claimsMeasured = current != "⚪" && current != "🔴"
            val status =
                if (missing.isNotEmpty()) {
                    if (cited.isEmpty() && !claimsMeasured) {
                        unscaffolded += "$id ($current, expected $classes)"
                        return@joinToString line
                    }
                    problems += "$id: is $current, but no test results for $missing"
                    "⚪"
                } else {
                    measured += id
                    val ranNothing = counts.executed == 0
                    if (ranNothing) problems += "$id: $classes executed zero tests"
                    // A failing class fails the task below, whether or not a row owns it.
                    val pinned = classes.any { it.endsWith("PinnedTest") }
                    when {
                        counts.failed > 0 || ranNothing -> "🔴"

                        pinned && current == "🟢" -> {
                            problems += "$id: is 🟢, but its pin $classes passes: the limitation " +
                                "it asserts is still there"
                            PINNED
                        }

                        pinned -> if ("🟡" in current) current else PINNED

                        "🟡" in current || current == PINNED -> {
                            problems += "$id: is $current, but cites no `…PinnedTest` asserting " +
                                "the limitation"
                            current
                        }

                        else -> "🟢"
                    }
                }
            "| " + cells.toMutableList().also { it[statusIdx] = status }.joinToString(" | ") + " |"
        }
    problems +=
        results.filterValues { it.failed > 0 }.map { (cls, c) ->
            "$cls: ${c.failed} failing test(s)"
        }
    if (measured.isEmpty()) problems += "matrix: no row matched a test that ran"
    val orphans = (results.keys - claimed).sorted()
    // A pin no row cites asserts a limitation no row admits to: dropping a qualifier together
    // with its citation must not pass (#386).
    problems +=
        orphans.filter { it.endsWith("PinnedTest") }.map {
            "$it: pins a limitation, but no row cites it"
        }
    return Stamped(text, problems, unscaffolded, orphans, measured)
}

// The hand-table dodge (#299): a row that stops being measured — its citation dropped, its
// table's Status column renamed, the row deleted — must not leave the matrix quietly. The
// baseline lists every measured row; a run that no longer measures one FAILS until the line is
// deleted from the baseline by hand, so the set of measured rows only shrinks with a visible
// edit. Newly measured rows are added (CI fails if that addition is not committed).
class Guarded(val baseline: List<String>, val problems: List<String>)

fun guardMeasured(baseline: Set<String>, measured: Set<String>): Guarded = Guarded(
    (baseline + measured).sorted(),
    (baseline - measured).sorted().map {
        "$it: was measured and is not any more; if that is intended, delete it from the " +
            "baseline"
    }
)
