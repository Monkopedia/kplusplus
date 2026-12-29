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

import com.monkopedia.krapper.AllowListFilter
import com.monkopedia.krapper.ErrorPolicy
import com.monkopedia.krapper.IndexRequest
import com.monkopedia.krapper.InstantiationRequest
import com.monkopedia.krapper.KrapperConfig
import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.generator.codegen.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * One binding per C++ free function and namespace (#474), calling a wrapper of its own (#469):
 * redeclarations bind once, and different functions of one `duplicateKey` each keep their own
 * C name.
 */
class FreeFunctionCNameTest {

    private class Output(val wrapper: String, val kotlin: String, val index: String) {
        val defined = Regex("""^\w+ (\w*_f(?:__\w+)?)\(.*\) \{$""", RegexOption.MULTILINE)
            .findAll(wrapper).map { it.groupValues[1] }.toList()
        val called = Regex("""return (\w+)\(""")
            .findAll(kotlin).map { it.groupValues[1] }.toList()
        val signatures = Regex("""fun (\w+\(.*\)): \w+ \{""")
            .findAll(kotlin).map { it.groupValues[1] }.toList()
    }

    /**
     * Binds `p::f`, `p::q::f` and `p::v1::f` of [header], then instantiates the class template [forced] for
     * `int`, and checks each binding calls its own wrapper.
     */
    private fun generate(header: String, forced: String? = null): Output = runBlocking {
        val dir = File.createTempDir("krapper_free_cname")
        try {
            val headerFile = File(dir, "p.h").also { it.writeText("#pragma once\n$header\n") }
            val out = File(dir, "out")
            val service = KrapperServiceImpl()
            service.setConfig(
                KrapperConfig(
                    pkg = "p",
                    compiler = "clang++",
                    moduleName = "P",
                    errorPolicy = ErrorPolicy.LOG,
                    referencePolicy = ReferencePolicy.IGNORE_MISSING,
                    debug = false
                )
            )
            val indexed = service.index(IndexRequest(listOf(headerFile.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(listOf("p::f", "p::q::f", "p::v1::f")))
            forced?.let { indexed.requestInstantiation(InstantiationRequest(it, listOf("int"))) }
            indexed.writeTo(out.path)
            assertTrue(File(out, "libP.a").exists(), "the wrapper did not compile")
            Output(
                File(out, "P.cc").readText(),
                File(out, "src").listFiles().filter { it.name.endsWith("_Functions.kt") }
                    .joinToString("\n") { it.readText() },
                File(out, "binding-index.json").readText()
            )
        } finally {
            dir.rmR()
        }
    }.also { assertEquals(it.defined.sorted(), it.called.sorted(), "${it.wrapper}\n${it.kotlin}") }

    /** Asserts that each header of [cases] binds the given signatures, and drops nothing. */
    private fun assertBinds(vararg cases: Pair<String, List<String>>) {
        val outs = cases.map { (header, _) -> generate(header) }
        assertEquals(cases.map { it.second.sorted() }, outs.map { it.signatures.sorted() })
        for (out in outs) assertTrue("\"drops\": []" in out.index, out.index)
    }

    @Test
    fun a_redeclared_function_binds_once() {
        val once = listOf("f(x: Int)")
        assertBinds(
            "namespace p { int f(int x); int f(int x); }" to once,
            "namespace p { int f(int x); }\nnamespace p { inline int f(int x) { return x; } }" to
                once,
            "namespace p { static int f(int x); static int f(int x) { return x; } }" to once
        )
    }

    @Test
    fun each_overload_binds_once() {
        assertBinds(
            "namespace p { int f(int x); int f(double x); int f(int x, int y); }\n" +
                "namespace p { int f(double x); int f(int x); }" to
                listOf("f(x: Int)", "_f(x: Double)", "__f(x: Int, y: Int)")
        )
    }

    // #469: `f(int)` and `f<int>(int)` have one duplicateKey but are two functions.
    @Test
    fun different_functions_of_one_key_each_call_their_own_wrapper() {
        assertBinds(
            "namespace p { template <typename T> int f(T x) { return 1; }\n" +
                "template <> inline int f<int>(int x) { return 2; }\nint f(int x); }" to
                listOf("f(x: Int)", "_f(x: Int)")
        )
    }

    @Test
    fun the_binding_has_the_defaults_and_names_of_every_declaration() {
        assertBinds(
            "namespace p { int f(int x, int y); int f(int, int y = 7); int f(int x = 3, int); }" to
                listOf("f(x: Int = 3, y: Int = 7)"),
            "namespace p { int f(int x = 3); int f(int); }" to listOf("f(x: Int = 3)"),
            // Position 0 may not take the name `x` that the last declaration gives position 1.
            "namespace p { int f(int x, int); int f(int, int x); }" to
                listOf("f(_arg_0: Int, x: Int)")
        )
    }

    // A function pointer binds only through its typedef, whichever declaration has it.
    @Test
    fun a_declaration_that_binds_wins_over_a_later_one_that_does_not() {
        val typed = "int f(int x, Cb cb);"
        val bare = "int f(int x, int (*cb)(int));"
        val signatures = listOf(typed + bare, bare + typed).map {
            generate("namespace p { typedef int (*Cb)(int); $it }").signatures.single()
        }
        assertEquals(listOf(true, true), signatures.map { it.startsWith("f(x: Int, cb: ") })
    }

    // Clang makes one function of an `extern "C"` one's declarations in every namespace, but
    // `p::f` and `p::q::f` are two names a caller uses. Each keeps its own declarations.
    @Test
    fun a_c_function_binds_in_each_namespace_that_declares_it() {
        val declared =
            "namespace p { namespace q { } }\nextern \"C\" { namespace p { int f(int x); " +
                "namespace q { int f(int); } } }"
        assertBinds(
            declared to listOf("f(x: Int)", "f(_arg_0: Int)"),
            "$declared\ninline int p::f(int y) { return y; }" to
                listOf("f(y: Int)", "f(_arg_0: Int)")
        )
    }

    // An instantiation re-resolves the functions already bound, and its copy is the one written.
    @Test
    fun an_instantiation_keeps_the_declaration_that_won() {
        val out = generate(
            "namespace p { template <typename T> struct Box { T v; };\n" +
                "int f(int x, int y); int f(int x, int y = 7); }",
            forced = "p::Box"
        )
        assertEquals(listOf("f(x: Int, y: Int = 7)"), out.signatures)
    }

    // A direct child of a linkage block does not bind. It may not cost the function a
    // declaration that does.
    @Test
    fun a_declaration_that_does_not_bind_hides_none_that_does() {
        val linkage = "extern \"C\" { int f(int x); }"
        assertBinds(
            "namespace p { $linkage int f(int x); }" to listOf("f(x: Int)"),
            "namespace p { $linkage }\ninline int p::f(int x) { return x; }\n" +
                "namespace p { int f(int x); }" to listOf("f(x: Int)")
        )
    }

    @Test
    fun an_out_of_line_definition_binds_in_the_function_s_own_namespace() {
        assertBinds(
            "namespace p { namespace q { int f(int x); }\n" +
                "inline int q::f(int y) { return y; } }" to listOf("f(y: Int)")
        )
    }

    // #483: a function first declared directly in a linkage block, or as a template, has no
    // element for its definition to join.
    @Test
    fun a_definition_whose_first_declaration_does_not_bind_binds_in_its_own_namespace() {
        val linkage = "namespace q { extern \"C\" { int f(int x); } }"
        val template = "namespace q { template <typename T> T f(T x) { return x; } }"
        for ((header, signature) in listOf(
            "namespace p { $linkage inline int q::f(int y) { return y; } }" to "f(y: Int)",
            "namespace p { $linkage }\ninline int p::q::f(int y) { return y; }" to "f(y: Int)",
            "namespace p { $template template <> inline int q::f<int>(int x) { return 2; } }" to
                "f(x: Int)",
            "namespace p { $template }\ntemplate <> inline int p::q::f<int>(int x) { return 2; }" to
                "f(x: Int)"
        )) {
            val out = generate(header)
            assertEquals(listOf(signature), out.signatures, header)
            assertTrue("p::q::f(" in out.wrapper, out.wrapper)
            assertTrue("\"drops\": []" in out.index, out.index)
        }
    }

    @Test
    fun a_definition_joins_only_the_c_function_of_its_own_namespace() {
        val declared = "extern \"C\" { namespace p { int f(int x); } }\n" +
            "namespace p { namespace q { extern \"C\" { int f(int x); } } }\n"
        assertBinds(
            "namespace p { }\n${declared}namespace p { inline int q::f(int y) { return y; } }" to
                listOf("f(x: Int)", "f(y: Int)"),
            "namespace p { }\n${declared}inline int p::q::f(int y) { return y; }" to
                listOf("f(x: Int)", "f(y: Int)")
        )
    }

    // An ordinary function of an inline namespace binds there, not in the enclosing one.
    @Test
    fun a_definition_binds_in_its_inline_namespace() {
        for (first in listOf("int f(int x);", "extern \"C\" { int f(int x); }")) {
            for (name in listOf("v1::f", "f")) {
                val header = "namespace p { inline namespace v1 { $first } }\n" +
                    "inline int p::$name(int y) { return y; }"
                val out = generate(header)
                assertEquals(listOf("f(y: Int)"), out.signatures, header)
                assertTrue("p::v1::f(" in out.wrapper, out.wrapper)
            }
        }
    }

    // `p::q::f` names each of these, but no q here is in the bindings.
    @Test
    fun a_definition_whose_namespace_does_not_bind_is_ledgered_once() {
        val definition = "inline int q::f(int y) { return y; }"
        val specialization = "template <> inline int q::f<int>(int x)"
        for ((header, symbol) in listOf(
            "namespace p { namespace { namespace q { int f(int x); } } $definition }" to
                "p::(anonymous namespace)::q::f",
            "namespace p { namespace { namespace q { int f(int x); } } }\n" +
                "inline int p::q::f(int y) { return y; }" to "p::(anonymous namespace)::q::f",
            "namespace p { extern \"C++\" { namespace q { extern \"C\" { int f(int x); } } }\n" +
                "$definition }" to "p::q::f",
            "namespace p { namespace { namespace q { template <typename T> T f(T x); } }\n" +
                "$specialization; $specialization { return 2; } }" to
                "p::(anonymous namespace)::q::f"
        )) {
            val out = generate(header)
            assertEquals(emptyList(), out.signatures, header)
            assertEquals(1, out.index.split("its namespace is not bound").size - 1, out.index)
            assertTrue("\"$symbol" in out.index, out.index)
        }
    }

    // Clang calls a specialization out of line when its primary template's definition is, though
    // it is written in its own scope. A global one has no namespace to be missing.
    @Test
    fun a_specialization_of_a_template_defined_out_of_line_is_not_ledgered() {
        val friend = "struct M { int v; template <typename T> friend T g(T x) { return x; } };"
        val qualified = "template <typename T> T g(T x);\n" +
            "extern \"C++\" { template <typename T> T (::g)(T x) { return x; } }"
        val specialization = "template <> inline int g<int>(int x) { return 2 * x; }"
        val bound = "namespace p { inline int f(int x) { return x; } }"
        assertBinds(
            "$friend\n$specialization\n$bound" to listOf("f(x: Int)"),
            "$qualified\n$specialization\n$bound" to listOf("f(x: Int)"),
            "namespace p { template <typename T> T f(T x);\n${friend.replace(" g(", " f(")}\n" +
                "${specialization.replace("g<", "f<")} }" to listOf("f(x: Int)")
        )
    }

    // The namespace may be attached only by a block after the definition.
    @Test
    fun a_definition_binds_in_a_namespace_that_a_later_block_attaches() {
        assertBinds(
            "extern \"C++\" { namespace p { extern \"C\" { int f(int x); } } }\n" +
                "inline int p::f(int y) { return y; }\nnamespace p { }" to listOf("f(y: Int)")
        )
    }
}
