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
import kotlin.text.RegexOption.MULTILINE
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
            val synthesized = Regex("_(size_of|align_of|get|set|as|dyncast|dispose)(_|$)")
            val defined = Regex("""^.*?(\w+)\(.*\) \{$""", MULTILINE)
                .findAll(wrapper).map { it.groupValues[1] }
                .filterNot { it.contains(synthesized) }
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

    /**
     * Checks that the Kotlin of [cls] compiles, and that its members which call a wrapper of a
     * function `f`, `h` or `in` are [names], each with its modifier and the wrapper it calls.
     */
    private fun assertKotlin(out: File, cls: String, vararg names: Pair<String, String>) {
        val kotlin = File(out, "src/$cls.kt").readText()
        val signature = """^ *(\w+ )(context\(.*?\) )?fun ([`\w]+)\(.*\{\n"""
        val call = """ *return (\w+_(?:f|h|in)(__\w+)?)\("""
        val members = Regex(signature + call, MULTILINE).findAll(kotlin)
            .map { it.groupValues[1] + it.groupValues[3] to it.groupValues[4] }
        assertEquals(names.sortedBy { it.first }, members.sortedBy { it.first }.toList(), kotlin)
        assertKotlinCompiles(out, "P")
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
            assertKotlin(out, "p_S", "inline f" to "p_B_f", "inline _f" to "_p_B_f")
        }
    }

    private val intF = "template <typename T> int f(T x) { return 1; }\n" +
        "template <> int f<int>(int x) { return 2; }\n"

    @Test
    fun a_specialization_gives_way_to_the_kotlin_name_of_a_plain_method() {
        val plain = "int f(int x) { return 3; }\n"
        val staticF = intF.replace("int f", "static int f")
        for ((members, args, c) in listOf(
            Triple(intF + plain, "(o, 7)", "p_S_f" to "p_S_f__int"),
            Triple(plain + intF, "(o, 7)", "p_S_f__int" to "p_S_f"),
            Triple("$staticF static $plain", "(7)", "p_S_f" to "p_S_f__int"),
            Triple("static $plain $staticF", "(7)", "p_S_f__int" to "p_S_f")
        )) {
            assertCalls(
                "struct S { int v; $members };",
                c.first + args to 2,
                c.second + args to 3,
                new
            ) { assertKotlin(it, "p_S", "inline f" to c.second, "inline _f" to c.first) }
        }
        // `in` is a Kotlin keyword, which `_in` is not.
        assertCalls(
            "struct S { int v; template <typename T> int in(T x) { return 1; }\n" +
                "template <> int in<int>(int x) { return 2; } int in(int x) { return 3; } };",
            "p_S_in(o, 7)" to 2,
            "p_S_in__int(o, 7)" to 3,
            new
        ) { assertKotlin(it, "p_S", "inline `in`" to "p_S_in__int", "inline _in" to "p_S_in") }
        // Whatever the arguments, and for each specialization.
        assertCalls(
            "struct S { int v; $intF template <> int f<char>(char x) { return 4; }\n" +
                "int f(long x) { return 3; } };",
            "p_S_f(o, 7)" to 2,
            "p_S_f__char(o, 7)" to 4,
            "p_S_f__long(o, 7)" to 3,
            new
        ) {
            assertKotlin(
                it,
                "p_S",
                "inline f" to "p_S_f__long",
                "inline f__int" to "p_S_f",
                "inline f__char" to "p_S_f__char"
            )
        }
    }

    // The iterator calls Kotlin's `get`, so its elements are of the type that returns.
    @Test
    fun a_specialization_does_not_make_the_kotlin_iterator() {
        assertCalls(
            "struct S { int v; unsigned long size() { return 1; }\n" +
                "template <typename T> char operator[](T x) { return 1; }\n" +
                "template <> char operator[](unsigned long x) { return 2; }\n" +
                "int operator[](unsigned long x) { return 3; } };",
            "p_S_size(o)" to 1,
            "p_S_op_ind(o, 7)" to 2,
            "p_S_op_ind__unsigned_long(o, 7)" to 3,
            new
        ) {
            val kotlin = File(it, "src/p_S.kt").readText()
            assertTrue("kotlin.collections.Iterable<kotlin.Int>" in kotlin, kotlin)
            assertKotlinCompiles(it, "P")
        }
    }

    /**
     * Checks that the iterator of `p::S` in Kotlin gets its size from the wrapper [size] and its
     * elements from [get], and that the Kotlin compiles.
     */
    private fun assertIterates(out: File, size: String, get: String) {
        assertKotlinCompiles(out, "P")
        val kotlin = File(out, "src/p_S.kt").readText()
        fun wrapperOf(use: String): String {
            val name = Regex(
                "$use(\\w+)\\((__i\\+\\+)?\\)$",
                MULTILINE
            ).find(kotlin)!!.groupValues[1]
            return Regex("""fun $name\(.*\{\n *return (\w+)\(""").find(kotlin)!!.groupValues[1]
        }
        assertEquals(size, wrapperOf("__i < "), kotlin)
        assertEquals(get, wrapperOf("next\\(\\): .* = "), kotlin)
    }

    // The names of the methods the iterator is made of may have given way. `p_S_get` is no call to
    // check, as it is named like a field's getter.
    private val specializedIndex = "int v; unsigned long size() { return 3; }\n" +
        "template <class T> int operator[](T x) { return 90; }\n" +
        "template <> int operator[](unsigned long x) { return 1; }\n"
    private val specializedSize = "int v; template <class T = int> int size() { return 90; }\n" +
        "template <> int size<int>() { return 3; } int get(int x) { return 5; }\n"

    @Test
    fun the_kotlin_iterator_calls_the_specialized_index_it_is_made_of() {
        assertCalls(
            "struct S { $specializedIndex int get(const char *x) { return 2; } };",
            "p_S_size(o)" to 3,
            "p_S_op_ind(o, 7)" to 1,
            new
        ) { assertIterates(it, "p_S_size", "p_S_op_ind") }
    }

    // It would compile with either.
    @Test
    fun the_kotlin_iterator_does_not_call_a_get_like_the_index_it_is_made_of() {
        assertCalls(
            "struct S { $specializedIndex int get(unsigned long x) { return 2; } };",
            "p_S_size(o)" to 3,
            "p_S_op_ind(o, 7)" to 1,
            new
        ) { assertIterates(it, "p_S_size", "p_S_op_ind") }
    }

    @Test
    fun the_kotlin_iterator_calls_the_specialized_size_it_is_made_of() {
        assertCalls(
            "struct S { $specializedSize };",
            "p_S_size(o)" to 3,
            new
        ) { assertIterates(it, "p_S_size", "p_S_get") }
    }

    @Test
    fun the_kotlin_iterator_does_not_call_another_size_than_it_is_made_of() {
        assertCalls(
            "struct S { $specializedSize int size(int x) { return 4; } };",
            "p_S_size(o)" to 3,
            "p_S_size__int(o, 7)" to 4,
            new
        ) { assertIterates(it, "p_S_size", "p_S_get") }
    }

    // The companion's `size` and `align` give way, as to any other method.
    @Test
    fun a_specialization_keeps_a_name_only_the_companion_has() {
        for (name in listOf("size", "align")) {
            val members = "template <class T> int $name(T x) { return 1; }\n" +
                "template <> int $name(int x) { return 2; }"
            for ((header, c) in listOf(
                "struct S { int v; $members };" to "p_S",
                "struct B { int v; $members }; struct S : B { };" to "p_B"
            )) {
                val made = if (c == "p_B") arrayOf("p_B_new(o)" to 0) else emptyArray()
                assertCalls(header, "${c}_$name(o, 7)" to 2, *made, new) {
                    assertKotlinCompiles(it, "P")
                    val kotlin = File(it, "src/p_S.kt").readText()
                    assertTrue(" fun $name(" in kotlin, kotlin)
                }
            }
        }
    }

    // It becomes Kotlin's `equals` or `compareTo`, a name that cannot give way.
    @Test
    fun a_specialized_comparison_keeps_its_kotlin_name() {
        for ((op, name, c) in listOf(
            Triple("==", "equals", "eq" to "equals"),
            Triple("<", "compareTo", "lt" to "compare_to")
        )) {
            assertCalls(
                "struct S { int v; template <class T> bool operator$op(const T &x) const\n" +
                    "{ return false; }\n" +
                    "template <> bool operator$op(const S &x) const { return true; }\n" +
                    "int $name(int x) { return 3; } };",
                "p_S_op_${c.first}(o, o)" to 1,
                "p_S_${c.second}(o, 7)" to 3,
                new
            ) {
                assertKotlinCompiles(it, "P")
                val kotlin = File(it, "src/p_S.kt").readText()
                assertTrue("fun $name(other: " in kotlin && "fun _$name(" in kotlin, kotlin)
            }
        }
    }

    @Test
    fun an_inherited_specialization_gives_way_to_the_kotlin_name_of_a_plain_method() {
        assertCalls(
            "struct B { int v; $intF }; struct S : B { int f(int x) { return 4; } };",
            "p_B_f(o, 7)" to 2,
            "p_S_f(o, 7)" to 4,
            "p_B_new(o)" to 0,
            new
        ) { assertKotlin(it, "p_S", "inline f" to "p_S_f", "inline _f" to "p_B_f") }
    }

    // `BApi.f` is the virtual `f`, which an `S` overrides.
    @Test
    fun a_specialization_does_not_override_a_virtual_method_in_kotlin() {
        for (body in listOf("{ return 3; }", "= 0;")) {
            val virtual = "virtual int f(int x) $body virtual ~B() { }\n"
            val made = if ("=" in body) emptyArray() else arrayOf("p_B_new(o) == nullptr" to 0)
            for ((members, c) in listOf(
                intF + virtual to ("p_B_f" to "p_B_f__int"),
                virtual + intF to ("p_B_f__int" to "p_B_f")
            )) {
                assertCalls(
                    "struct B { int v; $members };\n" +
                        "struct S : B { int f(int x) override { return 4; } };",
                    // The calls after it are on the `S` it makes.
                    "p_S_new(o) == nullptr" to 0,
                    "${c.first}(o, 7)" to 2,
                    "${c.second}(o, 7)" to 4,
                    "p_S_f(o, 7)" to 4,
                    *made
                ) {
                    assertKotlin(it, "p_B", "override f" to c.second, "inline _f" to c.first)
                    assertKotlin(it, "p_S", "override f" to "p_S_f", "inline _f" to c.first)
                }
            }
        }
    }

    // The interface `C` of a template at global scope has the methods all its instantiations have.
    @Test
    fun a_specialization_does_not_override_a_facade_method_in_kotlin() {
        val plain = "int f(int x) { return 3; }\n"
        for ((members, c) in listOf(
            intF + plain to ("C_int_f" to "C_int_f__int"),
            plain + intF to ("C_int_f__int" to "C_int_f")
        )) {
            assertCalls(
                // Out of the namespace that assertCalls opens, and back in.
                "}\ntemplate <class A> struct C { int v; $members\n" +
                    "template <typename T> int h() { return 1; }\n" +
                    "template <> int h<int>() { return 5; }\n" +
                    "template <> int h<A *>() { return 6; } };\nnamespace p { struct S { int v; C<int> a; };",
                "${c.first}(o, 7)" to 2,
                "${c.second}(o, 7)" to 3,
                "C_int_h(o)" to 5,
                "_C_int_h(o)" to 6,
                "C_int_new(o)" to 0,
                new
            ) {
                assertKotlin(
                    it,
                    "root_C__Int",
                    "override f" to c.second,
                    "inline _f" to c.first,
                    "inline h" to "C_int_h",
                    "inline _h" to "_C_int_h"
                )
            }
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

    // To tell whether `new S(x)` or `*thiz + x` picks it, clang would have to go deeper into `R`
    // than it may. As far as it goes, `*thiz + x` does; each has an `R` of its own, as clang goes
    // into one only once.
    @Test
    fun an_unnamed_specialization_is_dropped_when_what_picks_it_is_not_known() {
        val deep = "template <int N> struct R { typedef typename R<N - 1>::type type; };\n" +
            "template <> struct R<0> { typedef int type; };\n"
        val unknown = "whether a call can pick it is not known: a template needed to tell may " +
            "recurse deeper than 128"
        assertCalls(
            "${deep}struct S { int v; template <class T> S(T x) : v(1) { }\n" +
                "template <> S(int *x) : v(2) { } template <class T>\n" +
                "S(T *x, typename R<sizeof(T) * 60>::type y = 0) : v(3) { } };",
            drops = listOf(unknown)
        )
        assertCalls(
            "${deep}struct S { int v; template <class T> int operator+(T x) { return 1; }\n" +
                "template <> int operator+(int *x) { return 2; } template <class T>\n" +
                "typename R<sizeof(T) * 60>::type operator+(T *x) { return 3; } };",
            new,
            drops = listOf(unknown)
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
