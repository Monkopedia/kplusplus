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

/** #517: a field of const class type is read by copying it out, and is never written. */
class ConstFieldTest {

    /**
     * Binds `p::C` of [header] and checks that the wrapper compiles, that `p::C` and the classes
     * `p::Tm<...>` have exactly the [setters] (named without the `p_`) in C and in Kotlin, that
     * the generated Kotlin compiles, and that the fields and methods dropped are [drops]. Then
     * runs [reads] on a `p::C c`, where `READ(T, getter, object)` is the `T` the wrapper of
     * `getter` copies out, and expects it to print [values].
     */
    private fun assertReads(
        header: String,
        setters: List<String>,
        reads: String,
        values: String,
        drops: List<String> = emptyList()
    ) = runBlocking {
        val dir = File.createTempDir("krapper_const_field")
        try {
            val headerFile = File(dir, "p.h").also {
                it.writeText("#pragma once\n#include <string>\nnamespace p {\n$header\n}\n")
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
                    cppStandard = "c++17"
                )
            )
            val indexed = service.index(IndexRequest(listOf(headerFile.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(listOf("p::C")))
            indexed.writeTo(out.path)
            assertTrue(File(out, "libP.a").exists(), "the wrapper did not compile: $header")

            val setter = Regex("""\bp_((?:C|Tm)_\w+_set)\(""")
            val declared = File(out, "P.h").readText()
            val kotlin = File(out, "src").listFiles().joinToString("\n") { it.readText() }
            for (text in listOf(declared, kotlin)) {
                val found = setter.findAll(text).map { it.groupValues[1] }.toList()
                assertEquals(setters.sorted(), found.sorted(), text)
            }
            val index = File(out, "binding-index.json").readText()
            val dropped = Regex(""""message": "(.*)",\s+"symbol": "p::(\w+(?:<.*>)?::\w+)"""")
                .findAll(index).map { "${it.groupValues[2]}: ${it.groupValues[1]}" }.toList()
            assertEquals(drops.sorted(), dropped.sorted(), index)
            assertKotlinCompiles(out, "P")
            assertEquals(values, run(out, reads))
        } finally {
            dir.rmR()
        }
    }

    private fun run(out: File, reads: String): String {
        File(out, "main.cc").writeText(
            """
            #include <iostream>
            #include <new>
            #include "../p.h"
            #include "P.h"
            template <class T> T read(void (*get)(void *, void *), void *object) {
                alignas(T) unsigned char slot[sizeof(T)];
                get(object, slot);
                return *std::launder(reinterpret_cast<T *>(slot));
            }
            #define READ(T, getter, object) read<T>(getter, &object)
            int main() {
                p::C c;
                $reads
            }
            """.trimIndent()
        )
        val log = File(out, "main.log")
        val status = system(
            "cd '${out.path}' && clang++ -std=c++17 main.cc libP.a -o main > main.log 2>&1 && " +
                "./main > main.log 2>&1"
        )
        assertEquals(0, status, log.readText())
        return log.readText().trim()
    }

    private val classes =
        "struct D { int v; D(int i = 7) : v(i) {} };\n" +
            "struct N { int v; N() : v(1) {} N(const N &) = delete; };\n"

    @Test
    fun a_const_class_field_is_read_only() {
        assertReads(
            classes +
                "typedef const D CD;\n" +
                "template <class T> struct Box { T t; Box() : t(5) {} };\n" +
                "struct C { const D r; const D w{1}; const D &ref = w; CD alias{2};\n" +
                "  const std::string s{\"hi\"}; const Box<int> box; };",
            setters = emptyList(),
            reads = "std::cout << READ(p::D, p_C_r_get, c).v << READ(p::D, p_C_w_get, c).v " +
                "<< READ(p::D, p_C_ref_get, c).v << READ(p::D, p_C_alias_get, c).v " +
                "<< READ(std::string, p_C_s_get, c) << READ(p::Box<int>, p_C_box_get, c).t;",
            values = "7112hi5"
        )
    }

    // `holder` is not const, but its const field deletes its copy assignment.
    @Test
    fun a_field_that_is_not_const_keeps_its_setter() {
        assertReads(
            classes +
                "struct Holder { const D d{3}; };\n" +
                "struct C { const D r; D n; mutable D m; Holder holder; };",
            setters = listOf("C_n_set", "C_m_set"),
            reads = "p::D d(4); p_C_n_set(&c, &d); p_C_m_set(&c, &d);\n" +
                "std::cout << READ(p::D, p_C_r_get, c).v << READ(p::D, p_C_n_get, c).v " +
                "<< READ(p::D, p_C_m_get, c).v << READ(p::Holder, p_C_holder_get, c).d.v;",
            values = "7443"
        )
    }

    @Test
    fun a_const_class_field_of_a_base_is_read_through_the_base() {
        assertReads(
            classes + "struct B { const D r; };\nstruct C : B { const D own{8}; };",
            setters = emptyList(),
            reads = "std::cout << read<p::D>(p_B_r_get, p_C_as_p_B(&c)).v " +
                "<< READ(p::D, p_C_own_get, c).v;",
            values = "78"
        )
    }

    // `const T` with `T = const D` is const twice in the model.
    @Test
    fun a_const_template_argument_makes_a_const_field_or_return() {
        assertReads(
            classes +
                "template <class T> struct Tm { T t; const T ct{}; const T &rt = t;\n" +
                "  const T m() { return T(); } };\n" +
                "struct C { Tm<const D> *a = new Tm<const D>(); };",
            setters = listOf("C_a_set"),
            reads = "std::cout << READ(p::D, p_Tm_const_p_D_t_get, *c.a).v " +
                "<< READ(p::D, p_Tm_const_p_D_ct_get, *c.a).v " +
                "<< READ(p::D, p_Tm_const_p_D_rt_get, *c.a).v " +
                "<< READ(p::D, p_Tm_const_p_D_m, *c.a).v;",
            values = "7777"
        )
    }

    @Test
    fun a_const_class_field_that_cannot_be_copied_is_dropped() {
        val noCopy = "By-value field getter of a non-copy-constructible type (deleted copy ctor)"
        assertReads(
            classes +
                "class P { P(const P &) {} public: int v; P() {} };\n" +
                "struct Undying { int v = 9; ~Undying() = delete; };\n" +
                "template <class T> struct Tm { const T t{};\n" +
                "  const T m() { return T(); } int g() { return 1; } };\n" +
                "struct C { const N n; const N &nr = n; const P p; const D array[2]; D ok;\n" +
                "  const Undying &undying = *new Undying(); Tm<const N> *a = nullptr; };",
            setters = listOf("C_ok_set", "C_a_set"),
            reads = "alignas(p::Undying) unsigned char slot[sizeof(p::Undying)];\n" +
                "p_C_undying_get(&c, slot);\n" +
                "std::cout << reinterpret_cast<p::Undying *>(slot)->v;",
            values = "9",
            drops = listOf(
                "C::n: $noCopy: const p::N",
                "C::nr: $noCopy: const p::N",
                "C::p: $noCopy: const p::P",
                "C::array: Field type: const p::D[2]",
                "Tm<const p::N>::t: $noCopy: const const p::N",
                "Tm<const p::N>::m: By-value return of a non-copy-constructible type " +
                    "(deleted copy ctor): const const p::N"
            )
        )
    }
}
