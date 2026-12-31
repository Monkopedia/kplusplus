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
import com.monkopedia.krapper.ErrorPolicy
import com.monkopedia.krapper.IndexRequest
import com.monkopedia.krapper.KrapperConfig
import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.generator.codegen.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import platform.posix.system

/**
 * #497: the wrapper of a member function template specialization calls that specialization, or
 * the specialization is dropped with a true reason.
 */
class MemberSpecializationTest {

    /**
     * Binds `p::S` and `p::B` of [header], whose functions each return a number of their own (a
     * constructor sets `v`, the first field, to it). Checks that the wrappers of functions and
     * constructors are the ones [calls] calls, that each returns the number it names, and that the
     * reasons for the drops are [drops]. [check] can look further at the output.
     */
    private fun assertCalls(
        header: String,
        vararg calls: Pair<String, Int>,
        drops: List<String> = emptyList(),
        std: String = "c++17",
        check: (File) -> Unit = { }
    ) = runBlocking {
        val dir = File.createTempDir("krapper_member_specialization")
        try {
            val headerFile = File(dir, "p.h").also {
                it.writeText("#pragma once\nnamespace p { $header }\n")
            }
            val out = File(dir, "out")
            val service = KrapperServiceImpl()
            service.setConfig(
                KrapperConfig(
                    pkg = "p",
                    compiler = "clang++",
                    moduleName = "P",
                    errorPolicy = ErrorPolicy.LOG,
                    referencePolicy = ReferencePolicy.INCLUDE_MISSING,
                    debug = false,
                    cppStandard = std
                )
            )
            val indexed = service.index(IndexRequest(listOf(headerFile.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(listOf("p::S", "p::B")))
            indexed.writeTo(out.path)
            assertTrue(File(out, "libP.a").exists(), "the wrapper did not compile: $header")
            val wrapper = File(out, "P.cc").readText()
            val index = File(out, "binding-index.json").readText()
            val reasons = Regex(""""message": "(.*)"""").findAll(index).map { it.groupValues[1] }
                .filterNot { it.startsWith("template facade dropped") }.toList()
            assertEquals(drops.sorted(), reasons.sorted(), "$header\n$index")
            val defined = Regex("""^.*?(\w+)\(.*\) \{$""", RegexOption.MULTILINE)
                .findAll(wrapper).map { it.groupValues[1] }
                .filterNot { it.contains(Regex("_(size_of|align_of|get|set|as|dyncast)(_|$)")) }
            val called = calls.map { it.first.substringBefore("(") }
            assertEquals(called.sorted(), defined.toList().sorted(), wrapper)
            assertEquals(calls.toList(), run(out, calls.map { it.first }, std), wrapper)
            check(out)
        } finally {
            dir.rmR()
        }
    }

    /** What each of [calls] returns; `o` is storage for an object, `i` an `int *`. */
    private fun run(out: File, calls: List<String>, std: String): List<Pair<String, Int>> {
        File(out, "main.cc").writeText(
            "#include <cstdio>\n#include \"P.h\"\nalignas(16) char o[64]; int i[1];\n" +
                "int num(int n) { return n; }\nint num(void *made) { return *(int *)made; }\n" +
                "int main() {\n" +
                calls.joinToString("") { "std::printf(\"%d\\n\", num($it));\n" } + "}\n"
        )
        val log = File(out, "main.log")
        val status = system(
            "cd '${out.path}' && clang++ -std=$std main.cc libP.a -o main > main.log 2>&1 && " +
                "./main > main.log 2>&1"
        )
        assertEquals(0, status, log.readText())
        return calls.zip(log.readText().lines().filter { it.isNotBlank() }.map { it.toInt() })
    }

    private val new = "p_S_new(o)" to 0
    private val unnamed = "the wrapper's call of it picks another function or none, and has no " +
        "place to write its template arguments"

    private fun unpicked(written: String) = "no call can pick it: with its template arguments, " +
        "$written, one fits another template of its name as well or better, or cannot deduce the " +
        "rest"

    @Test
    fun a_specialization_whose_arguments_no_call_deduces_is_called() {
        for (kind in listOf("", "static ")) {
            val o = if (kind.isEmpty()) "o" else ""
            assertCalls(
                "struct S { int v; template <typename T> ${kind}int f() { return 1; }\n" +
                    "template <> ${kind}int f<int>() { return 2; }\n" +
                    "template <> ${kind}int f<char>() { return 3; } };",
                "p_S_f($o)" to 2,
                "_p_S_f($o)" to 3,
                new
            )
        }
    }

    @Test
    fun a_specialization_beside_a_better_fitting_member_is_called() {
        for (kind in listOf("", "static ")) {
            val o = if (kind.isEmpty()) "o, " else ""
            val generic = "template <typename T> ${kind}int f(T x) { return 1; }\n"
            assertCalls(
                "struct S { int v; $generic template <> ${kind}int f<int>(int x) { return 2; }\n" +
                    "${kind}int f(int x) { return 3; } };",
                "p_S_f(${o}7)" to 2,
                "p_S_f__int(${o}7)" to 3,
                new
            )
            assertCalls(
                "struct S { int v; $generic" +
                    "template <> ${kind}int f<int *>(int *x) { return 2; }\n" +
                    "template <typename T> ${kind}int f(T *x) { return 3; } };",
                "p_S_f(${o}i)" to 2,
                new
            )
        }
    }

    // The wrapper's object is an lvalue that is not const.
    @Test
    fun a_specialization_is_checked_with_the_object_its_wrapper_calls_it_on() {
        val generic = "template <typename T> int f(T x)"
        val special = "template <> int f<int>(int x)"
        assertCalls(
            "struct S { int v; $generic const { return 1; } $special const { return 2; }\n" +
                "int f(int x) { return 3; } };",
            "p_S_f(o, 7)" to 2,
            "p_S_f__int(o, 7)" to 3,
            new
        )
        assertCalls(
            "struct S { int v; $generic { return 1; } $special { return 2; }\n" +
                "$generic const { return 1; } $special const { return 3; } };",
            "p_S_f(o, 7)" to 2,
            new,
            drops = listOf(unpicked("<int>"))
        )
        assertCalls(
            "struct S { int v; $generic && { return 1; } $special && { return 2; } };",
            new,
            drops = listOf("it is `&&`-qualified, and the wrapper calls it on an lvalue")
        )
        assertCalls(
            "struct S { int v; template <typename T> int f(this S &self, T x) { return 1; }\n" +
                "template <> int f<int>(this S &self, int x) { return 2; } };",
            new,
            drops = listOf(
                "it declares its object as a parameter, which the wrapper passes as an argument"
            ),
            std = "c++23"
        )
    }

    // The derived class's `f` hides the base's from a call on it, but the binding's own `f` is
    // called on the base.
    @Test
    fun a_specialization_is_looked_up_in_its_own_class() {
        val members = "template <typename T> int f() { return 1; }\n" +
            "template <> int f<int>() { return 2; }"
        assertCalls(
            "struct B { int v; $members }; struct S : B { int f() { return 4; } };",
            "p_B_f(o)" to 2,
            "p_S_f(o)" to 4,
            "p_B_new(o)" to 0,
            new
        )
        assertCalls(
            "struct B { int v; int f(int x) { return 3; } };\nstruct S : B { using B::f;\n" +
                "template <typename T> int f(T x) { return 1; }\n" +
                "template <> int f<int>(int x) { return 2; } };",
            "p_B_f(o, 7)" to 3,
            "p_S_f(o, 7)" to 2,
            "p_B_new(o)" to 0,
            new
        )
    }

    @Test
    fun a_derived_binding_has_every_specialization_of_its_base() {
        assertCalls(
            "struct B { int v; template <typename T> int f() { return 1; }\n" +
                "template <> int f<int>() { return 2; }\n" +
                "template <> int f<char>() { return 3; } }; struct S : B { };",
            "p_B_f(o)" to 2,
            "_p_B_f(o)" to 3,
            "p_B_new(o)" to 0,
            new
        ) { out ->
            val derived = File(out, "src/p_S.kt").readText()
            assertTrue("return p_B_f(ptr)" in derived, derived)
            assertTrue("return _p_B_f(ptr)" in derived, derived)
            assertKotlinCompiles(out, "P")
        }
    }

    @Test
    fun a_constructor_specialization_binds_only_when_the_plain_call_picks_it() {
        val generic = "int v; template <typename T> S(T x) : v(1) { }"
        assertCalls(
            "struct S { $generic template <> S(int x) : v(2) { } };",
            "p_S_new(o, 7)" to 2
        )
        assertCalls(
            "struct S { $generic template <> S(int x) : v(2) { } S(int x) : v(3) { } };",
            "p_S_new(o, 7)" to 3,
            drops = listOf(unnamed)
        )
        assertCalls(
            "struct S { $generic template <> S(int *x) : v(2) { }\n" +
                "template <typename T> S(T *x) : v(3) { } S(int x) : v(4) { } };",
            "p_S_new(o, 7)" to 4,
            drops = listOf(unnamed)
        )
        // `new S(x, y)` picks it, but the wrapper leaves out `y`, which does not bind.
        assertCalls(
            "class C; struct S { int v;\n" +
                "template <typename T> S(T x, int C::*y = nullptr) : v(1) { }\n" +
                "template <> S(int x, int C::*y) : v(2) { } S(int x) : v(3) { } };",
            "p_S_new(o, 7)" to 3,
            drops = listOf(
                "the wrapper leaves out its arguments from `y` on, which do not bind, and that " +
                    "call is not known to pick it",
                "Missing type int p::C::*"
            )
        )
    }

    // The wrapper writes `*thiz + x`, which has no place for template arguments and which a free
    // function can answer too.
    @Test
    fun an_operator_specialization_binds_only_when_its_expression_picks_it() {
        val member = "int v; template <typename T> int operator+(T x) const { return 1; }\n" +
            "template <> int operator+(int x) const { return 2; }"
        assertCalls("struct S { $member };", "p_S_op_plus(o, 7)" to 2, new)
        assertCalls(
            "struct S { $member int operator+(int x) const { return 3; } };",
            "p_S_op_plus(o, 7)" to 3,
            new,
            drops = listOf(unnamed)
        )
        assertCalls(
            "struct S { $member }; inline int operator+(S &s, int x) { return 3; }",
            new,
            drops = listOf(unnamed)
        )
        assertCalls(
            "struct S { int v; template <typename T> int operator=(T x) { return 1; }\n" +
                "template <> int operator=(int x) { return 2; }\n" +
                "int operator=(int x) { return 3; }\n" +
                "template <typename T> int operator+=(T x) { return 1; }\n" +
                "template <> int operator+=(int x) { return 2; } };",
            "p_S_op_assign(o, 7)" to 3,
            "p_S_op_plus_equals(o, 7)" to 2,
            new,
            drops = listOf(unnamed)
        )
    }

    // `thiz->operator()<int>(x)`.
    @Test
    fun an_operator_its_wrapper_names_is_called_with_its_arguments() {
        assertCalls(
            "struct S { int v; template <typename T> int operator()(T x) { return 1; }\n" +
                "template <> int operator()(int x) { return 2; }\n" +
                "template <typename T> int operator[](T x) { return 1; }\n" +
                "template <> int operator[](int x) { return 3; }\n" +
                "int operator()(int x) { return 4; } int operator[](int x) { return 5; } };",
            "p_S_op_call(o, 7)" to 2,
            "p_S_op_call__int(o, 7)" to 4,
            "p_S_op_ind(o, 7)" to 3,
            "p_S_op_ind__int(o, 7)" to 5,
            new
        )
    }

    // Which function a call picks differs with the class template's arguments.
    @Test
    fun a_specialization_in_a_class_template_is_called_as_each_instantiation_needs() {
        val members = "int v; template <typename T> int f(T x) { return 1; }\n" +
            "template <> int f<int>(int x) { return 2; } int f(U x) { return 3; }\n" +
            "template <typename T> int g() { return 1; } template <> int g<U *>() { return 4; }\n" +
            "template <typename T> int operator+(T x) { return 1; }\n" +
            "template <> int operator+(int x) { return 5; } int operator+(U x) { return 6; }"
        for ((open, close) in listOf(
            "template <typename U> struct C { " to " };",
            "template <typename U> struct C;\ntemplate <typename U> struct C<U *> { " to " };"
        )) {
            val star = if ("<U *>" in open) " *" else ""
            val name = if (star.isEmpty()) "" else "_P"
            assertCalls(
                "$open$members$close struct S { int v; C<int$star> a; C<char$star> b; };",
                "p_C_int${name}_f(o, 7)" to 2,
                "p_C_int${name}_f__int(o, 7)" to 3,
                "p_C_int${name}_g(o)" to 4,
                "p_C_int${name}_op_plus(o, 7)" to 6,
                "p_C_int${name}_new(o)" to 0,
                "p_C_char${name}_f(o, 7)" to 2,
                "p_C_char${name}_f__char(o, 'a')" to 3,
                "p_C_char${name}_g(o)" to 4,
                "p_C_char${name}_op_plus(o, 7)" to 5,
                "p_C_char${name}_op_plus__char(o, 'a')" to 6,
                "p_C_char${name}_new(o)" to 0,
                new,
                drops = listOf(unnamed)
            )
        }
    }
}
