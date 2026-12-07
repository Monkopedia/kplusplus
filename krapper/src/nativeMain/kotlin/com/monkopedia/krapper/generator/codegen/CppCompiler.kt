/*
 * Copyright 2022 Jason Monk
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
package com.monkopedia.krapper.generator.codegen

import com.monkopedia.krapper.Diagnostic
import com.monkopedia.krapper.DiagnosticPhase
import com.monkopedia.krapper.Severity
import com.monkopedia.krapper.SourceLocation
import com.monkopedia.krapper.generator.Log
import com.monkopedia.krapper.parser.CppParser
import kppbridge.wrapperErrors
import platform.posix.remove
import platform.posix.system

class CppCompiler(
    private val outputFile: File,
    private val compiler: String,
    private val cppStandard: String = "c++14"
) {

    /** Compile [cppFile] into the output library; the [Failure] when it does not compile. */
    fun compile(
        cppFile: File,
        header: List<String>,
        library: List<String>,
        // Extra -I roots from the module's headerDirectory(...); see CompileFlags.
        extraIncludeDirs: List<String> = emptyList()
    ): Failure? {
        val flags = CompileFlags(
            header,
            library,
            linkStatics = true,
            extraIncludeDirs = extraIncludeDirs
        )
        // The wrapper compile must use the same standard as the libclang parse,
        // or C++17/20 types (std::string_view, char8_t) parse but fail to compile.
        val command = "$compiler -std=$cppStandard -c -fPIE -o ${outputFile.path} " +
            "${flags.includeDirs ?: ""} ${flags.linkerOpts ?: ""} ${cppFile.path}"
        val logFile = "${outputFile.path}.compile.log"
        val wrappedCommand = "$command >$logFile 2>&1"
        val result = system(wrappedCommand)
        val output = try {
            File(logFile).readText()
        } catch (_: Throwable) {
            ""
        }
        remove(logFile)
        if (result == 0) return null
        return Failure(command, result, output) {
            val args = CppParser.driverArgs(cppStandard, flags.includePaths) +
                flags.defines.joinToString("") { "\n-D$it" }
            decodeWrapperErrors(wrapperErrors(cppFile.path, args).orEmpty())
        }
    }

    /** A failed wrapper compile: its [command], [exit] status and [output]. */
    class Failure(
        val command: String,
        val exit: Int,
        val output: String,
        findErrors: () -> List<WrapperError>
    ) {
        /**
         * The errors clang gives compiling the wrapper, each with the wrapper function it is
         * reached from (#383, see `kppbridge::wrapperErrors`). Clang compiles it again, in
         * process, to find them.
         */
        val errors: List<WrapperError> by lazy(findErrors)

        /** Fail the run with this failure, and [why] it could not be recovered from. */
        suspend fun raise(why: String? = null): Nothing {
            // #185: the wrapper compile is where a binding gap actually BITES, and the
            // compiler already told us exactly where. Report the parsed positions as
            // diagnostics and keep the failure ITSELF short — the raw log drops to info, where
            // it is still one `--info` away (and still printed outright on the CLI, whose
            // logger is stdout).
            val diagnostics = parseCompilerOutput(output)
            Log.i("Wrapper compile failed. Command:\n$command\n\nOutput:\n$output")
            Log.diagnostics(diagnostics)
            val errors = diagnostics.count { it.severity == Severity.ERROR }
            error(
                "the generated C++ wrapper failed to compile (exit $exit, $errors error(s))" +
                    (why?.let { "; $it" } ?: "") +
                    "; the full compiler output is logged at info level"
            )
        }
    }

    internal companion object {
        // The `<file>:<line>:<col>: <severity>: <message>` line every C++ compiler emits for a
        // positioned diagnostic. Everything else in the log (caret art, "N errors generated")
        // is not a diagnostic and stays in the exception text.
        val DIAGNOSTIC_LINE =
            Regex("""^(.+?):(\d+):(\d+): (fatal error|error|warning|note): (.*)$""")

        fun parseCompilerOutput(output: String): List<Diagnostic> = output.lineSequence()
            .mapNotNull { DIAGNOSTIC_LINE.matchEntire(it) }
            .map { match ->
                val (file, line, column, severity, message) = match.destructured
                val isError = severity.endsWith("error")
                Diagnostic(
                    severity = when {
                        isError -> Severity.ERROR
                        severity == "warning" -> Severity.WARNING
                        else -> Severity.INFO
                    },
                    message = message,
                    location = SourceLocation(file, line.toInt(), column.toInt()),
                    phase = DiagnosticPhase.COMPILE,
                    // Only an error carries the "so what" — a warning or a `note:` here is
                    // context for one of them, not an independent problem.
                    hint = "the generated wrapper for this declaration cannot be compiled"
                        .takeIf { isError }
                )
            }.toList()
    }
}

/**
 * An error compiling the generated wrapper: its [message], where it is reported ([location], or
 * null), and the name of the wrapper [function] it is reached from (empty when none).
 */
data class WrapperError(val function: String, val location: SourceLocation?, val message: String) {
    override fun toString() = "${function.ifEmpty { "<no wrapper function>" }}: $location: $message"
}

/** Decodes `kppbridge::wrapperErrors`' records. */
internal fun decodeWrapperErrors(raw: String): List<WrapperError> =
    raw.lineSequence().filter { it.isNotBlank() }.map { line ->
        val (function, location, message) = line.split('\t', limit = 3)
        WrapperError(function, SourceLocation.parse(location), message)
    }.toList()
