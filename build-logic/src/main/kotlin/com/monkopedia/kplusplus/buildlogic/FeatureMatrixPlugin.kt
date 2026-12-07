package com.monkopedia.kplusplus.buildlogic

import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project

// Registers `matrixReport` (a MatrixReport) on the project that owns the feature matrix. The
// project names the harness with `tasks.matrixReport { harness(...) }`.
class FeatureMatrixPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val report =
            project.tasks.register("matrixReport", MatrixReport::class.java) {
                group = "verification"
                description =
                    "Run the feature tests, write per-row status into docs/features.md, fail on drift"
                matrix.convention(
                    project.rootProject.layout.projectDirectory.file("docs/features.md")
                )
                measuredRows.convention(project.layout.projectDirectory.file("measured-rows.txt"))
            }

        // Under matrixReport the harness tests always RUN: an UP-TO-DATE test task does not
        // clear its JUnit XML directory, so a report no run of this build wrote would be read,
        // and excluding one (`-x`) would leave its last run's reports. A failing test must
        // reach the matrix as 🔴 rather than stop the build first; matrixReport then fails on
        // it itself.
        project.gradle.taskGraph.whenReady {
            if (!hasTask(report.get())) return@whenReady
            for (test in report.get().harnessTests.map { it.get() }) {
                val excluded = !hasTask(test)
                if (excluded) throw GradleException("${report.get().path} must run ${test.path}")
                test.outputs.upToDateWhen { false }
                test.ignoreFailures = true
                // An up-to-date input, so the run that ignored a failure is never reused as a
                // pass by a later plain run; outside matrixReport the property is absent, so a
                // plain run stays cacheable.
                test.inputs.property("ignoreFailuresUnderMatrixReport", true)
            }
        }
    }
}
