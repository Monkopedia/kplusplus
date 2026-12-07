package com.monkopedia.kplusplus.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.testing.AbstractTestTask

// Writes each row's Status into docs/features.md from THIS run's test results and FAILS
// whenever the matrix and the tests disagree (#223), or a measured row stops being measured
// (#299). The verdicts are in FeatureMatrix.kt.
//
// Stale results: a test task clears its JUnit XML directory when it runs, and under this task
// the harness tests always run (FeatureMatrixPlugin), so the results read here are exactly the
// ones this build produced. A deleted test class leaves no XML behind, and its row goes ⚪ and
// fails.
//
// Not cached: no outputs are declared, so it always re-reads its files. CI runs it in
// root-build.yml's generator-suite job and fails if it changed either committed file.
abstract class MatrixReport : DefaultTask() {
    @get:InputFiles
    abstract val testResults: ConfigurableFileCollection

    @get:InputFile
    abstract val matrix: RegularFileProperty

    @get:InputFile
    abstract val measuredRows: RegularFileProperty

    // Read at configuration: a task action must not reach for `project`.
    private val root = project.rootDir

    @get:Internal
    val harnessTests = mutableListOf<TaskProvider<out AbstractTestTask>>()

    // The test tasks whose results this reads. They run under ignoreFailures, so a failing
    // test reaches the matrix as 🔴 and this task fails on it.
    fun harness(vararg tests: TaskProvider<out AbstractTestTask>) {
        harnessTests += tests
        dependsOn(tests)
        // `map`, not `flatMap`: the report location is not itself a task output Gradle tracks.
        for (test in tests) testResults.from(test.map { it.reports.junitXml.outputLocation.get() })
    }

    @TaskAction
    fun stamp() {
        val results =
            testResults.asFileTree
                .matching { include("TEST-*.xml") }
                .groupBy { it.name.removePrefix("TEST-nativeTest.").removeSuffix(".xml") }
                .mapValues { (_, xml) -> xml.map { countsOf(it.readText()) }.reduce(Counts::plus) }
        val matrixFile = matrix.get().asFile
        val old = matrixFile.readText()
        val stamped = stampMatrix(old, results)
        val baselineFile = measuredRows.get().asFile
        val guarded = guardMeasured(readBaseline(baselineFile.readText()), stamped.measured)

        fun write(file: java.io.File, text: String) {
            val changed = text != file.readText()
            if (changed) file.writeText(text)
            val where = file.relativeTo(root)
            logger.lifecycle("matrixReport: ${if (changed) "updated" else "no change to"} $where")
        }
        write(matrixFile, stamped.text)
        write(baselineFile, writeBaseline(guarded.baseline))
        if (stamped.unscaffolded.isNotEmpty()) {
            logger.lifecycle(
                "  ⚪/🔴 rows with no tests yet: ${stamped.unscaffolded.joinToString(", ")}"
            )
        }
        if (stamped.orphans.isNotEmpty()) {
            logger.lifecycle(
                "  test classes with no matrix row: ${stamped.orphans.joinToString(", ")}"
            )
        }
        val problems =
            stamped.problems + guarded.problems.map { "$it (${baselineFile.relativeTo(root)})" }
        if (problems.isNotEmpty()) {
            throw GradleException(
                "${matrixFile.relativeTo(root)} disagrees with the tests:\n  " +
                    problems.joinToString("\n  ")
            )
        }
    }
}

private const val BASELINE_HEADER =
    """# Every docs/features.md row the matrixReport harness measures (#299). matrixReport adds
# newly measured rows and FAILS when a listed row is no longer measured: to retire a row on
# purpose, delete its line here in the same change.
"""

fun readBaseline(text: String): Set<String> =
    text.lines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }.toSet()

fun writeBaseline(rows: List<String>): String = BASELINE_HEADER + rows.joinToString("") { "$it\n" }
