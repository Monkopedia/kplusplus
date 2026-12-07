import org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest

plugins {
    kotlin("multiplatform")
    id("kplusplus.feature-matrix")
}

repositories {
    mavenCentral()
}

val cppSrcDir = layout.projectDirectory.dir("src/cppMain")
val cppBuildDir = layout.buildDirectory.dir("cpp")
val cppObjDir = cppBuildDir.map { it.dir("obj") }
val cppLibDir = cppBuildDir.map { it.dir("lib") }
val cppLib = cppLibDir.map { it.file("libfeature_tests.a") }

val compileFeatureTestsCpp by tasks.registering {
    group = "build"
    description = "Compile all feature-tests C++ rows into libfeature_tests.a"
    val sources = fileTree(cppSrcDir.dir("rows")) { include("**/*.cc") }
    val includeDir = cppSrcDir.dir("include").asFile
    inputs.files(sources)
    inputs.dir(includeDir)
    outputs.file(cppLib)
    doLast {
        val objDir = cppObjDir.get().asFile.also { it.mkdirs() }
        val libFile = cppLib.get().asFile.also { it.parentFile.mkdirs() }
        val objs =
            sources.files.map { src ->
                val obj = objDir.resolve(src.nameWithoutExtension + ".o")
                val cmd =
                    listOf(
                        "clang++",
                        "-std=c++17",
                        "-fPIC",
                        "-c",
                        "-I${includeDir.absolutePath}",
                        src.absolutePath,
                        "-o",
                        obj.absolutePath,
                    )
                val rc = ProcessBuilder(cmd).inheritIO().start().waitFor()
                if (rc != 0) throw GradleException("clang++ failed on $src (rc=$rc)")
                obj.absolutePath
            }
        // Recreate the archive each run so removed rows drop out.
        if (libFile.exists()) libFile.delete()
        val arCmd = listOf("ar", "rcs", libFile.absolutePath) + objs
        val rc = ProcessBuilder(arCmd).inheritIO().start().waitFor()
        if (rc != 0) throw GradleException("ar failed (rc=$rc)")
    }
}

kotlin {
    linuxX64("native") {
        compilations.getByName("main") {
            cinterops {
                create("feature_tests") {
                    defFile(project.file("src/nativeInterop/cinterop/feature_tests.def"))
                    includeDirs(cppSrcDir.dir("include"))
                }
            }
        }
        compilations.all {
            compileTaskProvider.configure {
                compilerOptions {
                    optIn.add("kotlinx.cinterop.ExperimentalForeignApi")
                }
            }
        }
        binaries {
            // No executable — tests only.
        }
    }
}

tasks.matching { it.name.startsWith("cinteropFeature_testsNative") }.configureEach {
    dependsOn(compileFeatureTestsCpp)
}

// matrixReport (build-logic's kplusplus.feature-matrix, #223/#299) writes each row's Status
// into docs/features.md from these tests and :featuregen's (the generator-backed rows), and fails
// on drift. Its stamper is unit-tested in build-logic first.
evaluationDependsOn(":featuregen")
tasks.matrixReport {
    harness(
        tasks.named<KotlinNativeTest>("nativeTest"),
        project(":featuregen").tasks.named<KotlinNativeTest>("nativeTest"),
    )
    dependsOn(gradle.includedBuild("build-logic").task(":test"))
}
tasks.named("check") { dependsOn(gradle.includedBuild("build-logic").task(":test")) }
