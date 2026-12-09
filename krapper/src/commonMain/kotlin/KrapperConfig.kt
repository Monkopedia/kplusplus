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
package com.monkopedia.krapper

import kotlinx.serialization.Serializable

enum class ErrorPolicy {
    FAIL,
    LOG
}

enum class ReferencePolicy {
    IGNORE_MISSING,
    OPAQUE_MISSING,
    THROW_MISSING,
    INCLUDE_MISSING
}

@Serializable
data class KrapperConfig(
    val pkg: String,
    val compiler: String,
    val moduleName: String,
    val errorPolicy: ErrorPolicy,
    val referencePolicy: ReferencePolicy,
    val debug: Boolean,
    // C++ standard libclang parses headers under (e.g. "c++14", "c++17",
    // "c++20"). Becomes the `--std=<value>` parse arg. Defaults to c++14 to
    // preserve historical behavior; bump to reach C++17 types like
    // std::string_view or C++20 char8_t.
    val cppStandard: String = "c++14",
    // Root package for generated bindings. Null (default) preserves historical
    // behavior: top-level user types -> package `root`, C++ namespaces -> their
    // bare path (`std`, `geo`). When set (e.g. "com.acme.app"), every generated
    // binding's package becomes <rootPackage> + the C++ namespace path.
    val rootPackage: String? = null,
    // When true, a run that dropped ANY unmodelable symbol (skip-not-crash) fails
    // after emitting the drop-ledger report, instead of completing leniently. Opt-in
    // (default false) so existing green runs keep succeeding: drops are always logged
    // and ledgered, but only this flag turns a drop into a non-zero exit.
    val failOnDrop: Boolean = false,
    // When true, ANY `error:`-severity parse diagnostic aborts the whole run — appropriate
    // for curated, known-clean headers. Opt-in (default false): by default an error clang
    // could attribute to a single source position drops that position into the drop ledger
    // (PARSE phase) and binding continues over the rest of the header, so one un-parseable
    // declaration in a real-world library no longer takes the entire import down (and the
    // resulting drop makes [failOnDrop] fire). Translation-unit-level / fatal diagnostics (a
    // missing include, "too many errors", an error with no attributable position) abort
    // regardless, since the recovered AST can't be trusted past them. Read by
    // `KrapperRun.strictDiagnostics` -> `Parsing.parseTu` -> `applyParseDiagnostics`.
    val strictDiagnostics: Boolean = false,
    // When true, the target C++ library is built `-fno-rtti` (e.g. v8's monolith), so it
    // exports no `typeinfo` symbols. The generated generic `dynamic_cast<D*>` down-cast
    // helpers would reference a `typeinfo for D` the library doesn't provide and fail to
    // LINK; under this flag those generic down-casts are skipped (only the RTTI-free
    // LLVM-style `classof` down-casts survive). Opt-in (default false): an RTTI-on library
    // keeps emitting the generic checked down-casts.
    val noRtti: Boolean = false,
    // When true, the generated annotation classes (`CppBinding`, `CppTemplate`) are declared in
    // this module's own Kotlin package, so two bindings modules can link into one binary (#397).
    // False declares them in the shared package `krapper`, as every release up to 0.3.8 did: the
    // FIR plugin of those releases matches `krapper.CppBinding` exactly, and the repo's own
    // build drives this tool through such a plugin (it self-hosts one release behind), which
    // does not send this field. Drop the flag once the pinned plugin is one with #397 (#399).
    val moduleAnnotations: Boolean = false,
    // #362: how many specializations, each named by the members of the one before, the parse
    // reads through before it stops attaching. `growsFrom` already stops every such chain; this
    // is the backstop should it miss one, so a hole there is a ledgered drop rather than a hang.
    val maxSpecializationDepth: Int = DEFAULT_MAX_SPECIALIZATION_DEPTH
) {
    companion object {
        const val DEFAULT_MAX_SPECIALIZATION_DEPTH = 64
    }
}
