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

import com.monkopedia.krapper.AllowListFilter
import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.generator.builders.LogPolicy
import com.monkopedia.krapper.generator.codegen.CppCompiler
import com.monkopedia.krapper.generator.codegen.File
import com.monkopedia.krapper.generator.codegen.GeneratedBindings
import com.monkopedia.krapper.generator.codegen.WrapperError
import com.monkopedia.krapper.generator.codegen.decodeWrapperErrors
import com.monkopedia.krapper.generator.codegen.generateBindings
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedClass
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedMethod
import com.monkopedia.krapper.parser.CppParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kppbridge.wrapperErrors

/**
 * #383: recovering from a wrapper that does not compile. Only an error clang raises while
 * instantiating a declaration of the headers is dropped; anything else is a defect of the
 * generated code and fails the run.
 */
class WrapperCompileRecoveryTest {

    private val header = "#pragma once\nnamespace p {\n" +
        "template<class T> struct Bad { int f() { return T::foo(); } int k; };\n" +
        "template<class T> struct PV { int c; PV<T*> next; };\n" +
        "struct Gb { int a() { return 1; } int b() { return 2; } int c() { return 3; }\n" +
        "  int k; };\n" +
        "}\n"

    private class Output(val drops: List<DropRecord>, val bindings: GeneratedBindings)

    /**
     * Generate `p::Gb`'s bindings, compiling each pass with [compile] (given the pass's bindings
     * and where to write the wrapper), recovering from at most [maxFailedCompiles] failures.
     */
    private fun generate(
        maxFailedCompiles: Int = 8,
        compile: (GeneratedBindings, File) -> CppCompiler.Failure?
    ): Output = runBlocking {
        val run = KrapperRun(GenerationContext())
        val dir = File.createTempDir("krapper_wrapper_compile")
        try {
            val headerFile = File(dir, "p.h").also { it.writeText(header) }
            KrapperRun.using(run) {
                val resolver = parseHeader(headerFile.path, "c++14")
                val policy = ReferencePolicy.INCLUDE_MISSING
                val classes = resolver.findClasses(AllowListFilter(listOf("p::Gb")).wrapperFilter())
                    .resolveAll(resolver, policy)
                val cppFile = File(dir, "P.cc")
                val bindings = generateBindings(
                    "P",
                    listOf(headerFile.path),
                    classes,
                    cppFile,
                    "p.internal",
                    File(dir, "src"),
                    LogPolicy,
                    policy,
                    maxFailedCompiles
                ) { compile(it, cppFile) }
                Output(run.drops.drops.toList(), bindings)
            }
        } finally {
            dir.rmR()
        }
    }

    /** Compile [wrapper] as [cppFile] next to the header, with the real compiler. */
    private fun compileReally(cppFile: File, wrapper: String, compiler: String = "clang++") =
        cppFile.writeText(wrapper).let {
            CppCompiler(File(cppFile.parent, "libP.a"), compiler).compile(
                cppFile,
                listOf(File(cppFile.parent, "p.h").path),
                emptyList()
            )
        }

    /** The wrapper function of `p::Gb`'s method [name] in [bindings]. */
    private fun functionOf(bindings: GeneratedBindings, name: String): String? =
        bindings.emitted.filterIsInstance<ResolvedClass>().single().children
            .filterIsInstance<ResolvedMethod>().singleOrNull { it.name == name }?.uniqueCName

    /** A failure whose in-process compile reports one error, in [function]. */
    private fun failingIn(function: String) = CppCompiler.Failure("cc", 1, "") {
        listOf(WrapperError(function, null, "boom in $function"))
    }

    // An error in the wrapper's own text is no template's arguments' fault: nothing explains it
    // but a defect of the generator, so it must fail the run rather than become a drop.
    @Test
    fun an_error_outside_any_instantiation_fails_the_run() {
        val message = assertFails {
            generate { bindings, cppFile ->
                val a = functionOf(bindings, "a")!!
                val broken = Regex("""(\b$a\([^)]*\) \{)""")
                    .replace(bindings.wrapper, "$1 kpp_undeclared_symbol;")
                assertTrue(broken != bindings.wrapper, bindings.wrapper)
                compileReally(cppFile, broken)
            }
        }.message.orEmpty()
        assertTrue("no bound element to drop" in message, message)
        assertTrue("kpp_undeclared_symbol" in message, message)
    }

    // The bridge itself: of four errors, only those raised instantiating a header's template are
    // reached from a wrapper function. One in the wrapper's text, and one instantiating a
    // template of the wrapper's own, are reached from none. The first, a chain too deep, is fatal
    // to clang by default, which would hide every error after it.
    @Test
    fun only_an_error_instantiating_a_header_reaches_a_wrapper_function() {
        val dir = File.createTempDir("krapper_wrapper_errors")
        try {
            File(dir, "p.h").writeText(header)
            val cc = File(dir, "w.cc").also {
                it.writeText(
                    "#include \"p.h\"\n" +
                        "template<class T> int own(T t) { return t.nope; }\n" +
                        "extern \"C\" {\n" +
                        "int in_depth(void* t) { return sizeof(p::PV<int>); }\n" +
                        "int in_header(void* t) { return ((p::Bad<int>*)t)->f(); }\n" +
                        "int in_text(void* t) { return kpp_undeclared_symbol; }\n" +
                        "int in_own(void* t) { return own(1); }\n" +
                        "}\n"
                )
            }
            val errors = decodeWrapperErrors(
                wrapperErrors(cc.path, CppParser.driverArgs("c++14", listOf(dir.path))).orEmpty()
            )
            assertEquals(4, errors.size, "$errors")
            assertEquals(
                listOf("in_depth", "in_header"),
                errors.map { it.function }.filter { it.isNotEmpty() },
                "$errors"
            )
            assertTrue(
                errors.any {
                    it.function.isEmpty() && "kpp_undeclared_symbol" in it.message
                }
            )
            assertTrue(
                errors.any {
                    it.function.isEmpty() &&
                        "member reference base type" in it.message
                },
                "$errors"
            )
        } finally {
            dir.rmR()
        }
    }

    // What a failed chain leaves invalid drops only the members needing it complete: a value of
    // it, or its size. A pointer to it, its pointer's size, or a reference to it do not.
    @Test
    fun a_failed_chain_drops_only_the_uses_needing_it_complete() {
        val dir = File.createTempDir("krapper_wrapper_errors")
        try {
            File(dir, "p.h").writeText(
                "#pragma once\nnamespace p {\n" +
                    "template<class T> struct PV { int c; PV<T*> next; };\n" +
                    "template<class T> struct Dp { int f() { return sizeof(PV<T>); }\n" +
                    "  int g() { PV<T>* q = nullptr; return q == nullptr; }\n" +
                    "  int h() { return sizeof(PV<T>*); }\n" +
                    "  int r(PV<T>& x) { return 1; }\n" +
                    "  int s() { PV<T>* q = nullptr; return sizeof(*q); } };\n" +
                    "}\n"
            )
            val call = { name: String, args: String ->
                "int w_$name(void* t) { return ((p::Dp<int>*)t)->$name($args); }\n"
            }
            val cc = File(dir, "w.cc").also {
                it.writeText(
                    "#include \"p.h\"\nextern \"C\" {\n" + call("f", "") + call("g", "") +
                        call("h", "") + call("r", "*(p::PV<int>*)t") + call("s", "") + "}\n"
                )
            }
            val errors = decodeWrapperErrors(
                wrapperErrors(cc.path, CppParser.driverArgs("c++14", listOf(dir.path))).orEmpty()
            )
            assertEquals(listOf("w_f", "w_s"), errors.map { it.function }, "$errors")
        } finally {
            dir.rmR()
        }
    }

    // A wrapper the compiler rejects but clang compiles cleanly has nothing to drop.
    @Test
    fun a_failure_clang_finds_no_error_in_fails_the_run() {
        val message = assertFails {
            generate { bindings, cppFile ->
                compileReally(cppFile, bindings.wrapper, "false")
            }
        }.message.orEmpty()
        assertTrue("clang finds no error in it" in message, message)
    }

    // Each round drops what its compile reports, then compiles again: `a` fails in the first
    // round and `b` in the second, and both drop while `c` binds.
    @Test
    fun members_failing_in_different_rounds_both_drop() {
        val out = generate { bindings, _ ->
            (functionOf(bindings, "a") ?: functionOf(bindings, "b"))?.let(::failingIn)
        }
        assertEquals(
            listOf("p::Gb::a", "p::Gb::b"),
            out.drops.map { it.symbol },
            "${out.drops}"
        )
        assertTrue(out.drops.all { "does not compile in the wrapper: boom" in it.reason })
        assertTrue(functionOf(out.bindings, "c") != null)
    }

    // A wrapper still failing after the last round it may recover from fails the run, naming
    // what still fails.
    @Test
    fun a_wrapper_still_failing_after_the_last_round_fails_the_run() {
        val message = assertFails {
            generate(maxFailedCompiles = 2) { bindings, _ ->
                listOf("a", "b", "c").firstNotNullOf { functionOf(bindings, it) }.let(::failingIn)
            }
        }.message.orEmpty()
        assertTrue("still failing after dropping what failed 2 times" in message, message)
        assertTrue("boom in" in message && "_c" in message, message)
    }
}
