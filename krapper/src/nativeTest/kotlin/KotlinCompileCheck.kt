/*
 * Copyright 2026 Jason Monk
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.monkopedia.krapper.generator

import com.monkopedia.krapper.generator.codegen.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.cinterop.toKString
import platform.posix.getenv
import platform.posix.system

/** Set by krapper/build.gradle.kts to the Kotlin/Native distribution the build compiles with. */
private const val KONAN_HOME_ENV = "KRAPPER_TEST_KONAN_HOME"

/**
 * #424: compile the Kotlin a krapper run wrote to [out] as a consuming build does, the cinterop
 * of its `.def` and then its `src/` against that klib, failing with the compiler's errors. Only
 * the frontend runs (a metadata klib), which is what type-checks a facade or a supertype; the
 * run itself already compiled the C++ side.
 */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
fun assertKotlinCompiles(out: File, moduleName: String) {
    val konanHome = getenv(KONAN_HOME_ENV)?.toKString()
    // Never skip: a check that quietly does nothing when unconfigured is no check.
    assertTrue(
        konanHome != null && File("$konanHome/bin/kotlinc-native").exists(),
        "$KONAN_HOME_ENV ($konanHome) does not name a Kotlin/Native distribution"
    )
    val work = File(out, "kotlin-check").also { it.mkdirs() }
    val klib = File(work, "$moduleName.klib").path
    val sources = File(out, "src").listFiles().filter { it.name.endsWith(".kt") }
    assertTrue(sources.isNotEmpty(), "no generated Kotlin under $out/src")
    runStep(
        work,
        "cinterop",
        "'$konanHome/bin/cinterop' -def '${File(out, "$moduleName.def").path}' -o '$klib'"
    )
    runStep(
        work,
        "kotlinc-native",
        "'$konanHome/bin/kotlinc-native' -p library -Xmetadata-klib -nowarn " +
            "-opt-in=kotlinx.cinterop.ExperimentalForeignApi " +
            "-l '$klib' -o '${File(work, "check").path}' " +
            sources.joinToString(" ") { "'${it.path}'" }
    )
}

private fun runStep(work: File, step: String, command: String) {
    val log = File(work, "$step.log")
    val status = system("$command > '${log.path}' 2>&1")
    assertEquals(0, status, "$step failed on the generated Kotlin:\n$command\n${log.readText()}")
}
