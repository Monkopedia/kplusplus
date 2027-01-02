/*
 * Copyright 2027 Jason Monk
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

import com.monkopedia.krapper.DefaultFilter
import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.Severity
import com.monkopedia.krapper.generator.builders.ThrowPolicy
import com.monkopedia.krapper.generator.codegen.CppCompiler
import com.monkopedia.krapper.generator.codegen.File
import com.monkopedia.krapper.generator.codegen.generateBindings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * #520, #522: an upcast clang refuses, to an ambiguous base or an inaccessible one. It costs that
 * cast alone, or when it is the cast to the first base, that base: the class stays either way.
 */
class RefusedUpcastTest {

    private class Output(val drops: List<DropRecord>, val kotlin: Map<String, String>)

    // A policy that throws, as a refused cast is no failure to generate anything.
    private fun generate(header: String): Output = runBlocking {
        val run = KrapperRun(GenerationContext())
        val dir = File.createTempDir("krapper_refused_upcast")
        try {
            val headerFile = File(dir, "p.h").also { it.writeText("#pragma once\n$header\n") }
            val cppFile = File(dir, "P.cc")
            val srcDir = File(dir, "src")
            KrapperRun.using(run) {
                val resolver = parseHeader(headerFile.path, "c++14")
                val policy = ReferencePolicy.INCLUDE_MISSING
                val classes = resolver.findClasses(DefaultFilter.wrapperFilter())
                    .resolveAll(resolver, policy)
                generateBindings(
                    "P",
                    listOf(headerFile.path),
                    classes,
                    cppFile,
                    "p.internal",
                    srcDir,
                    ThrowPolicy,
                    policy
                ) { bindings ->
                    cppFile.writeText(bindings.wrapper)
                    CppCompiler(File(dir, "libP.a"), "clang++")
                        .compile(cppFile, listOf(headerFile.path), emptyList())
                }
                Output(
                    run.drops.drops.toList(),
                    srcDir.listFiles().associate { it.name to it.readText() }
                )
            }
        } finally {
            dir.rmR()
        }
    }

    private val t = "struct T { int t; };\n"

    /** [header]'s `N`, like [others], keeps its first base `P` and loses `asT()` only. */
    private fun assertLosesCast(header: String, vararg others: String) {
        val out = generate("struct P { int p; virtual int getP() { return p; } };\n$t$header")
        assertEquals(
            (listOf("N") + others).map { "$it::asT" to Severity.INFO }.toSet(),
            out.drops.map { it.symbol to it.severity }.toSet()
        )
        val n = out.kotlin.getValue("root_N.kt")
        for (kept in listOf(
            "P_p_get(ptr_as_P)",
            "P_get_p(ptr_as_P)",
            "N_n_get(ptr)",
            "fun asP()"
        )) {
            assertTrue(kept in n, "no `$kept` in:\n$n")
        }
        assertTrue("asT" !in n && "N_as_T" !in n, n)
    }

    /** [header]'s `N` keeps its own members and [cast], and loses its first base `T`. */
    private fun assertLosesBase(header: String, cast: String? = "fun asM()") {
        val out = generate(t + header + "\nstruct K : N { int k; };")
        // `K` is cast to `N`, whose row accounts for what it does not inherit either.
        val drop = out.drops.single { it.symbol == "N" }
        assertEquals(Severity.WARNING, drop.severity, drop.reason)
        assertTrue("Base class T dropped" in drop.reason, drop.reason)
        for (other in out.drops - drop) {
            assertEquals("K::asT" to Severity.INFO, other.symbol to other.severity)
        }
        val n = out.kotlin.getValue("root_N.kt")
        for (kept in listOfNotNull("N_n_get(ptr)", cast)) {
            assertTrue(kept in n, "no `$kept` in:\n$n")
        }
        val k = out.kotlin.getValue("root_K.kt")
        assertTrue("N_n_get(ptr_as_N)" in k && "fun asN()" in k, k)
        for (text in listOf(n, k)) {
            assertTrue("TApi" !in text && "T_t_" !in text && "asT" !in text, text)
        }
    }

    @Test
    fun a_later_virtual_base_repeated_by_another() = assertLosesCast(
        "struct X : T { int x; }; struct M : virtual X { int m; };\n" +
            "struct N : P, virtual T, M { int n; };"
    )

    @Test
    fun a_later_virtual_base_repeated_by_a_private_one() = assertLosesCast(
        "struct M : private T { int m; }; struct N : P, virtual T, M { int n; };"
    )

    @Test
    fun a_base_repeated_by_two_bases() = assertLosesCast(
        "struct L : T { int l; }; struct M : T { int m; }; struct N : P, L, M { int n; };"
    )

    @Test
    fun a_base_of_a_specialization_repeated_by_its_argument() = assertLosesCast(
        "template<class A> struct L : A, virtual T { int l; }; struct M : T { int m; };\n" +
            "struct N : P, L<M> { int n; };",
        "L<M>"
    )

    @Test
    fun a_first_base_repeated_by_a_private_base() = assertLosesBase(
        "struct M : T { int m; }; struct N : virtual T, private M { int n; };",
        null
    )

    @Test
    fun a_first_base_repeated_by_a_base_of_a_private_base() =
        assertLosesBase("struct M : private T { int m; }; struct N : virtual T, M { int n; };")

    @Test
    fun a_first_base_repeated_by_a_base_of_a_protected_base() =
        assertLosesBase("struct M : protected T { int m; }; struct N : virtual T, M { int n; };")

    @Test
    fun a_first_base_repeated_beyond_a_virtual_base() = assertLosesBase(
        "struct X : T { int x; }; struct M : virtual X { int m; };\n" +
            "struct N : virtual T, M { int n; };"
    )

    @Test
    fun an_ordinary_first_base_repeated_by_another() =
        assertLosesBase("struct M : T { int m; }; struct N : T, M { int n; };")
}
