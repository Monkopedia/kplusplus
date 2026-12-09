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
package com.monkopedia.krapper.generator

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.enum
import com.monkopedia.krapper.AllowListFilter
import com.monkopedia.krapper.DefaultFilter
import com.monkopedia.krapper.ErrorPolicy.FAIL
import com.monkopedia.krapper.ErrorPolicy.LOG
import com.monkopedia.krapper.Fixup
import com.monkopedia.krapper.IndexRequest
import com.monkopedia.krapper.InstantiationRequest
import com.monkopedia.krapper.KrapperConfig
import com.monkopedia.krapper.KrapperService
import com.monkopedia.krapper.generator.builders.CodeGenerationPolicy
import com.monkopedia.krapper.generator.builders.LogPolicy
import com.monkopedia.krapper.generator.builders.ThrowPolicy
import com.monkopedia.krapper.generator.codegen.File
import com.monkopedia.krapper.generator.codegen.getcwd
import com.monkopedia.krapper.generator.resolvedmodel.resolvedSerializerModule
import com.monkopedia.krapper.parser.noncopyableDeterminismCheck
import com.monkopedia.ksrpc.ErrorListener
import com.monkopedia.ksrpc.channels.registerDefault
import com.monkopedia.ksrpc.ksrpcEnvironment
import com.monkopedia.ksrpc.sockets.asConnection
import com.monkopedia.ksrpc.sockets.posixFileReadChannel
import com.monkopedia.ksrpc.sockets.posixFileWriteChannel
import io.ktor.utils.io.copyTo
import io.ktor.utils.io.writer
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import platform.posix.STDIN_FILENO
import platform.posix.STDOUT_FILENO

val ErrorPolicy.policy: CodeGenerationPolicy
    get() = when (this) {
        FAIL -> ThrowPolicy
        LOG -> LogPolicy
    }

typealias ErrorPolicy = com.monkopedia.krapper.ErrorPolicy
typealias ReferencePolicy = com.monkopedia.krapper.ReferencePolicy

class Krapper : CliktCommand() {
    val header by option(
        "-h",
        "--header",
        help = "Specify a header of classes to import"
    ).multiple()
    val library by option(
        "-l",
        "--lib",
        help = "Specify a library to that contains the header specified"
    ).multiple()
    val pkg by option("-p", "--package", help = "Desired package for wrappers to be placed")
    val rootPackage by option(
        "--root-package",
        help = "Root package for generated bindings. When unset, top-level types go to " +
            "package `root` and C++ namespaces map to their bare path (e.g. `std`). When set " +
            "(e.g. com.acme.app), every binding's package becomes <root-package> + namespace path."
    )
    val compiler by option(
        "-c",
        "--compiler",
        help = "Compiler to use for creating wrapper module"
    ).default("clang++")
    val cppStandard by option(
        "--std",
        help = "C++ standard libclang parses headers under, e.g. c++14, c++17, " +
            "c++20. Needed for C++17+ types like std::string_view. Defaults to c++14."
    ).default("c++14")
    val moduleName by argument(help = "Name of the wrapper module created").optional()
    val output by option("-o", "--outdir", help = "Directory to place generated files")
    val errorPolicy by option("--policy", help = "How to handle errors")
        .enum<ErrorPolicy>()
        .default(ErrorPolicy.LOG)
    val debug by option(
        "-d",
        "--debugOutput",
        help = "Specify file to output debug dump of state"
    ).flag()

    val referencePolicy by option(
        "-r",
        "--referencePolicy",
        help = "Sets policy of how to handle non-included classes"
    )
        .enum<ReferencePolicy>()
        .default(ReferencePolicy.IGNORE_MISSING)
    val serviceMode by option(
        "-s",
        help = "Tells Krapper to host a ksrpc service on std in/out, and ignores all other options"
    ).flag()
    val instantiate by option(
        "--instantiate",
        help = "Generate bindings for a C++ template instantiation, e.g. std::vector<int>. " +
            "May be repeated. May be combined with --header/--lib (v2 fixup flow): headers " +
            "are parsed first, then each instantiation is synthesized on top of the resolved " +
            "model. When --header is omitted, only the requested instantiations are emitted."
    ).multiple()
    val only by option(
        "--only",
        help = "Scoped-import allowlist: a fully-qualified (namespaced) class name to " +
            "bind, e.g. clang::CXXRecordDecl. Repeatable. A single value may also be a " +
            "comma-separated list (split on TOP-LEVEL commas only, so a templated entry " +
            "like `std::map<int, int>` is kept whole). Only listed classes are fully " +
            "bound; types they reference but that aren't listed fall to --referencePolicy " +
            "(borrowed/opaque) rather than being recursively bound. May be combined with " +
            "--only-file. When neither is set, DefaultFilter binds every non-std class."
    ).multiple()
    val includeDir by option(
        "--include-dir",
        help = "Extra include directory (-I), from the module's " +
            "`kplusplus { headerDirectory(...) }`. Repeatable. Threaded to BOTH the header " +
            "parse and the generated C++ wrapper's compile (where it is folded in alongside " +
            "the header files' own parent dirs), so cross-directory quote-includes resolve " +
            "the same way on each side."
    ).multiple()
    val onlyFile by option(
        "--only-file",
        help = "Like --only, but reads the allowlist from a file (one fully-qualified " +
            "class name per line; blank lines and lines starting with # are ignored). " +
            "Merged with any --only entries."
    )
    val failOnDrop by option(
        "--fail-on-drop",
        help = "Fail the run (non-zero exit) if the generator dropped any unmodelable " +
            "symbol (skip-not-crash). Default: lenient — drops are logged + reported in " +
            "the drop ledger, but the run still succeeds."
    ).flag()
    val strictDiagnostics by option(
        "--strict-diagnostics",
        help = "Abort the whole run on ANY parse `error:` diagnostic (for curated, " +
            "known-clean headers). Default: lenient — an error clang could attribute to one " +
            "source position drops that position into the drop ledger (PARSE phase) and " +
            "binding continues over the rest of the header, so one un-parseable declaration " +
            "in a real library doesn't take the import down; the drop is reported and makes " +
            "--fail-on-drop fire. Fatal (missing include, `too many errors`) and " +
            "unattributable errors abort regardless of this flag — clang stopped there, so " +
            "the rest of the translation unit is absent from the recovered AST."
    ).flag()
    val noRtti by option(
        "--no-rtti",
        help = "The target C++ library is built -fno-rtti (e.g. v8's monolith) and exports " +
            "no typeinfo symbols. Skip the generic dynamic_cast<D*> down-cast helpers (they " +
            "would reference a missing `typeinfo for D` and fail to LINK); only RTTI-free " +
            "LLVM-style `classof` down-casts are emitted. Default: off (RTTI-on library)."
    ).flag()
    val dumpModel by option(
        "--dump-model",
        help = "Debug aid: write the parse-output model(s) this run consumed to <dir> as " +
            "ModelIo JSON — base_model.json for the header parse plus one KrapperForce_*.json " +
            "per --instantiate forcing parse. Off the hot path; the parse -> resolve handoff " +
            "is in-process."
    )
    val noncopyableDeterminism by option(
        "--noncopyable-determinism",
        help = "Run the #101 NonCopyable special-member determinism guard (parse a " +
            "self-contained v8::Persistent reduction repeatedly and assert the front-end's " +
            "special-member set never varies), then exit. Ignores all other options."
    ).flag()
    val fixupFile by option(
        "--fixup-file",
        help = "Path to a JSON file containing a list of Fixup directives (see Fixup.kt). " +
            "Each directive registers a narrow per-binding-spec correction (remove a method " +
            "by uniqueCName, strip a stale `const ` prefix from matching return types, etc.). " +
            "Applied during writeTo()."
    )
    val experimental by option(
        "-X",
        "--experimental",
        help = "Set an experimental / diagnostic flag as `name` (bool → on) or `name=value`. " +
            "Repeatable. Merges over (and overrides) the KRAPPER_X env var. Unknown names warn " +
            "to stderr. See --list-experimental for the declared flags."
    ).multiple()
    val listExperimental by option(
        "--list-experimental",
        help = "Print every declared experimental / diagnostic flag with its default and " +
            "description, then exit."
    ).flag()

    override fun run() {
        // Resolve experimental / diagnostic flags ONCE, before any work: CLI -X overrides the
        // KRAPPER_X env var overrides each flag's declared default. Inert when nothing is set.
        ExperimentalFlags.init(cli = experimental)
        // Name the site the first time run-scoped state is read outside any KrapperRun scope
        // (brick B4). The carriers live in :krapper_model, which cannot see this flag registry
        // or the logger, so the reporting is a hook installed here at the one process entry
        // point. Inert unless the flag is on.
        if (ExperimentalFlags.isEnabled(ExperimentalFlags.DIAG_DETACHED_READS)) {
            GenerationContext.onFirstDetachedRead = { site ->
                Utils.printerrln(
                    "krapper: WARNING — $site read run-scoped state with no KrapperRun " +
                        "installed; it got the detached fallback, which is SHARED. Reported " +
                        "once per process."
                )
            }
        }
        if (listExperimental) {
            print(ExperimentalFlags.listing())
            return
        }
        if (noncopyableDeterminism) {
            if (noncopyableDeterminismCheck() != 0) exitProcess(1)
            return
        }
        if (serviceMode) {
            return runService()
        }
        runBlocking {
            val service = KrapperServiceImpl()
            val resolvedModule = moduleName
                ?: header.firstOrNull()?.let { File(it).name }
                ?: error("A module name argument is required")
            service.setConfig(
                KrapperConfig(
                    pkg = pkg ?: "krapper.$resolvedModule",
                    compiler = compiler,
                    moduleName = resolvedModule,
                    errorPolicy = errorPolicy,
                    referencePolicy = referencePolicy,
                    debug = debug,
                    cppStandard = cppStandard,
                    rootPackage = rootPackage,
                    failOnDrop = failOnDrop,
                    strictDiagnostics = strictDiagnostics,
                    noRtti = noRtti,
                    moduleAnnotations = true
                )
            )
            // Augment the request's include dirs (default = header parents) with the module's
            // explicit `headerDirectory(...)` roots passed via --include-dir; these reach the
            // wrapper compile through CompileFlags so its quote-includes resolve.
            val baseRequest = IndexRequest(header, library)
            val indexService = service.index(
                baseRequest.copy(
                    headerDirectories = (baseRequest.headerDirectories + includeDir).distinct(),
                    // Arm the parse's own -I set + the optional ModelIo dump (#185): these
                    // ride on the request now, so the CLI and the service channel configure
                    // the front-end through one path.
                    includeDirs = includeDir,
                    dumpModelDir = dumpModel
                )
            )
            try {
                // v2 flow: when both --header and --instantiate are present, parse
                // the headers first (filterAndResolve) then layer the requested
                // template instantiations on top. This is what the v8 example
                // needs — a "wrap this whole header set" import combined with the
                // narrow fixups passed via --fixup-file.
                val hasHeaders = header.isNotEmpty()
                val hasInstantiations = instantiate.isNotEmpty()
                if (hasHeaders) {
                    // Scoped-import allowlist (T1.0a): when --only/--only-file name an
                    // explicit class set, bind ONLY those (referenced-but-unlisted types
                    // fall to --referencePolicy). Otherwise keep the DefaultFilter
                    // (bind-everything-non-std) behavior.
                    val allowList = loadAllowList()
                    val filter = if (allowList.isEmpty()) {
                        DefaultFilter
                    } else {
                        Log.i("Scoped import: binding only ${allowList.size} class(es): $allowList")
                        AllowListFilter(allowList)
                    }
                    indexService.filterAndResolve(filter)
                }
                if (hasInstantiations) {
                    for (spec in instantiate) {
                        indexService.requestInstantiation(parseInstantiation(spec))
                    }
                }
                // Apply declarative fixups from --fixup-file (v2 escape hatch).
                // Empty / missing file is a no-op.
                val fixups = loadFixups(fixupFile)
                if (fixups.isNotEmpty()) {
                    Log.i("Loaded ${fixups.size} fixup(s) from $fixupFile")
                    indexService.applyFixups(fixups)
                }
                if (hasInstantiations && !hasHeaders) {
                    // Pure-instantiation path: matches the original M11 sync flow.
                    // Skip the legacy hardcoded v8 mappings entirely (they have
                    // been migrated to the user-supplied --fixup-file).
                    indexService.writeTo(output ?: getcwd())
                    return@runBlocking
                }
                // Legacy / headers-only / headers+instantiations path: previous
                // releases also wired a hardcoded set of v8-specific mappings
                // here. Those have been migrated to the declarative Fixup
                // directives (see kplusplus { fixup { ... } } in the compiler
                // gradle subplugin). The block remains so the same code path
                // serves both the legacy CLI invocation and the new sync flow.
                indexService.writeTo(output ?: getcwd())
            } finally {
                // Always delete the run's throwaway temp dir, even when
                // resolution/writeTo throws — so forcing-header intermediates never
                // leak into $TMPDIR.
                indexService.close()
            }
        }
    }

    /**
     * Build the scoped-import allowlist from --only (comma lists, repeatable) and
     * --only-file (one name per line). Returns an empty list when neither is set,
     * which the caller maps to DefaultFilter (bind-everything-non-std).
     */
    private fun loadAllowList(): List<String> {
        val fromOption = only.flatMap { it.splitTopLevelCommas() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val fromFile = onlyFile?.let { path ->
            val file = File(path)
            if (!file.exists()) {
                println("kplusplus warn: --only-file=$path does not exist; ignoring.")
                emptyList()
            } else {
                file.readText().lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                    .toList()
            }
        } ?: emptyList()
        return (fromOption + fromFile).distinct()
    }

    /** Read the --fixup-file JSON (if provided) into the declarative list. */
    private fun loadFixups(path: String?): List<Fixup> {
        if (path == null) return emptyList()
        val file = File(path)
        if (!file.exists()) {
            // Not using Log.w because this helper is invoked synchronously
            // from run() and Log.w is suspend. The miss is recoverable.
            println("kplusplus warn: --fixup-file=$path does not exist; treating as no fixups.")
            return emptyList()
        }
        val text = file.readText().trim()
        if (text.isEmpty()) return emptyList()
        return Json { ignoreUnknownKeys = true }.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(Fixup.serializer()),
            text
        )
    }

    private fun runService() {
        val stdin = posixFileReadChannel(STDIN_FILENO)
        val output = posixFileWriteChannel(STDOUT_FILENO)
        withoutIcanon {
            runBlocking {
                // #329: the driver ends a session by closing its end of the pipe, so EOF on
                // stdin is the exit signal. `connection.onClose` cannot be: ksrpc runs it on a
                // LOCAL close only, and a peer's close just ends the receive loop, so the
                // process idled until the plugin killed it, after every session. Relaying
                // stdin is what lets this side see the EOF itself.
                val input = writer { stdin.copyTo(channel) }
                val env = ksrpcEnvironment(
                    Json {
                        serializersModule = resolvedSerializerModule
                    }
                ) {
                    errorListener = ErrorListener { t ->
                        println("Exception: " + t.message + "\n" + t.stackTraceToString())
                    }
                }
                val connection = (input.channel to output).asConnection(env)
                connection.registerDefault(KrapperServiceImpl())
                input.job.join()
                exitProcess(0)
            }
        }
    }
}

/**
 * Split a `--only` value on TOP-LEVEL commas only, leaving commas inside template
 * brackets intact. Supports the legacy convenience of a comma-joined list in one arg
 * (`A,B,C`) while keeping a templated entry (`std::map<int, int>`) whole — the gradle
 * plugin now passes each entry as its own `--only`, but a hand-written comma list (or a
 * future re-join) must still not tear a templated name (`<int, int>` -> `<int` + ` int>`).
 */
internal fun String.splitTopLevelCommas(): List<String> {
    val parts = mutableListOf<String>()
    val current = StringBuilder()
    var depth = 0
    for (ch in this) {
        when (ch) {
            '<' -> {
                depth++
                current.append(ch)
            }

            '>' -> {
                if (depth > 0) depth--
                current.append(ch)
            }

            ',' -> if (depth == 0) {
                parts += current.toString()
                current.clear()
            } else {
                current.append(ch)
            }

            else -> current.append(ch)
        }
    }
    parts += current.toString()
    return parts
}

private fun parseInstantiation(spec: String): InstantiationRequest {
    val lt = spec.indexOf('<')
    if (lt < 0) return InstantiationRequest(spec.trim(), emptyList())
    val base = spec.substring(0, lt).trim()
    val argStr = spec.substring(lt + 1, spec.lastIndexOf('>'))
    val args = argStr.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    return InstantiationRequest(base, args)
}
