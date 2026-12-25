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
import com.monkopedia.krapper.BindingIndex
import com.monkopedia.krapper.Diagnostic
import com.monkopedia.krapper.ErrorPolicy
import com.monkopedia.krapper.IndexRequest
import com.monkopedia.krapper.InstantiationRequest
import com.monkopedia.krapper.KrapperConfig
import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.generator.codegen.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

/**
 * #332: a forced class-template instantiation bound the PRIMARY template's members whatever
 * specialization clang picked, so `Tm<b::X>` under `template<> struct Tm<b::X> { long w; }`
 * emitted a getter for the primary's `v` and the wrapper failed to compile. An explicit
 * specialization now binds its own members and a partial specialization its pattern's. Each
 * case runs the real service path, which compiles the generated `.cc`.
 */
class SpecializationMembersTest {

    private class Output(val wrapper: String, val kotlin: Map<String, String>) {
        /** The Kotlin file binding [spec]. */
        fun bindingOf(spec: String): String = kotlin.values
            .singleOrNull { "@krapper.CppBinding(\"$spec\")" in it }
            ?: error("no single binding of $spec in ${kotlin.keys}")
    }

    private val header =
        "#pragma once\n" +
            "namespace b { struct X { int i; }; }\n" +
            "namespace p {\n" +
            "template<class T> struct Tm { int v; int get() const { return v; } };\n" +
            "template<> struct Tm<b::X> {\n" +
            "  long w; int get() const { return 1; } long twice() const { return w * 2; }\n" +
            "};\n" +
            "template<class T> struct Tm<T*> { T *q; short s; };\n" +
            "}\n" +
            // Un-namespaced, so it also gets the generated `interface Bx<T>` + facade.
            "template<class T> struct Bx { T get() const { return T(); } };\n" +
            "template<> struct Bx<long> {\n" +
            "  int get() const { return 1; } long twice() const { return 2; }\n" +
            "};\n"

    private fun generate(vararg args: String): Output =
        generate(args.map { InstantiationRequest("p::Tm", listOf(it)) })

    private fun generate(requests: List<InstantiationRequest>): Output = runBlocking {
        val dir = File.createTempDir("krapper_specialization")
        try {
            val headerFile = File(dir, "p.h").also { it.writeText(header) }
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
            indexed.filterAndResolve(AllowListFilter(listOf("b::X")))
            requests.forEach { indexed.requestInstantiation(it) }
            // Compiles P.cc: a member the specialization lacks fails the run here.
            indexed.writeTo(out.path)
            val src = File(out, "src").listFiles()
            Output(File(out, "P.cc").readText(), src.associate { it.name to it.readText() })
        } finally {
            dir.rmR()
        }
    }

    private fun assertExplicit(out: Output) {
        val tm = out.bindingOf("p::Tm<b::X>")
        assertTrue("var w: Long" in tm && "fun twice(): Long" in tm, tm)
        assertFalse("var v" in tm, tm)
        assertTrue("p_Tm_b_X_w_get" in out.wrapper, out.wrapper)
        assertFalse("p_Tm_b_X_v_" in out.wrapper, out.wrapper)
    }

    private fun assertPrimary(out: Output) {
        val tm = out.bindingOf("p::Tm<int>")
        assertTrue("var v: Int" in tm, tm)
        assertFalse("var w" in tm || "var s" in tm || "twice" in tm, tm)
    }

    @Test
    fun an_explicit_specialization_binds_its_own_members() = assertExplicit(generate("b::X"))

    @Test
    fun a_partial_specialization_binds_its_pattern_members() {
        val out = generate("int*")
        val tm = out.bindingOf("p::Tm<int*>")
        // `T *q` substituted with the partial's deduced `T = int`, not the written `int*`.
        assertTrue("var s: Short" in tm && "var q: CValuesRef<IntVar>?" in tm, tm)
        assertFalse("var v" in tm, tm)
        assertTrue("->q" in out.wrapper && "->v" !in out.wrapper, out.wrapper)
    }

    @Test
    fun the_primary_still_binds_where_no_specialization_matches() = assertPrimary(generate("int"))

    @Test
    fun a_specialization_and_a_primary_instantiation_bind_side_by_side() {
        val out = generate("b::X", "int")
        assertExplicit(out)
        assertPrimary(out)
    }

    @Test
    fun the_template_interface_offers_only_what_every_instantiation_binds() {
        val out = generate(listOf("int", "long").map { InstantiationRequest("Bx", listOf(it)) })
        val bxLong = out.bindingOf("Bx<long>")
        assertTrue(") : Bx<Long> {" in bxLong, bxLong)
        assertTrue("override fun get(): Int" in bxLong && "fun twice(): Long" in bxLong, bxLong)
        assertTrue("override fun get(): Int" in out.bindingOf("Bx<int>"))
        // `get` returns `int` on both, so the interface fixes it to Int (the primary alone
        // would have made it `T`); `twice` exists only on the specialization.
        val facade = out.kotlin.getValue("root_Bx_Facade.kt")
        assertTrue("interface Bx<T> {\n    fun get(): kotlin.Int\n" in facade, facade)
        assertFalse("twice" in facade, facade)
    }

    // #423: a member written against the template's pack (`Pk<Ts...> *m`) expands it element by
    // element, for a pack of two or none. A pattern around the pack (`Ts *...`, `Pr<int, Ts>...`)
    // expands too.
    @Test
    fun a_member_expanding_the_pack_binds_per_element() = runBlocking {
        val dir = File.createTempDir("krapper_pack_expansion")
        try {
            val headerFile = File(dir, "p.h").also {
                it.writeText(
                    "#pragma once\n" +
                        "namespace p {\n" +
                        "template<class... Ts> struct Pk { int k; };\n" +
                        "template<class A, class B> struct Pr { int r; };\n" +
                        "template<class... Ts> struct Wp {\n" +
                        "  Pk<Ts...> *m; Pk<Ts *...> *mp; Pk<Pr<int, Ts>...> *mr; };\n" +
                        "struct User { Wp<int, float> *two; Wp<> *none; };\n" +
                        "}\n"
                )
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
                    debug = false
                )
            )
            val indexed = service.index(IndexRequest(listOf(headerFile.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(listOf("p::User")))
            indexed.writeTo(out.path)
            assertKotlinCompiles(out, "P")
            val bound = Output(
                File(out, "P.cc").readText(),
                File(out, "src").listFiles().associate { it.name to it.readText() }
            )
            val index = File(out, BindingIndex.FILE_NAME).readText()
            val drops = Json.decodeFromString(BindingIndex.serializer(), index).drops
            assertTrue(drops.none { "Pk<" in "${it.symbol}" || "Wp<" in "${it.symbol}" }, "$drops")
            val two = bound.bindingOf("p::Wp<int, float>")
            assertTrue("var m: Pk__Int__Float?" in two, two)
            assertTrue("var mp: Pk__Int_P__Float_P?" in two, two)
            assertTrue("var mr: " in two, two)
            val none = bound.bindingOf("p::Wp<>")
            assertTrue("var m: Pk?" in none && "var mp: Pk?" in none && "var mr: Pk?" in none, none)
            val user = bound.bindingOf("p::User")
            assertTrue("var two: Wp__Int__Float?" in user && "var none: Wp?" in user, user)
            val specs = listOf(
                "p::Pk<int, float>",
                "p::Pk<int*, float*>",
                "p::Pk<p::Pr<int, int>, p::Pr<int, float>>",
                "p::Pk<>"
            )
            for (spec in specs) assertTrue("var k: Int" in bound.bindingOf(spec), spec)
        } finally {
            dir.rmR()
        }
    }

    // #453: a member taking the template's pack (`Ts... v`) takes one argument per element, for
    // a pack of two or none, and a pack of the member's own stays unbound.
    @Test
    fun a_parameter_pack_binds_one_argument_per_element() = runBlocking {
        val dir = File.createTempDir("krapper_parameter_pack")
        try {
            val headerFile = File(dir, "p.h").also {
                it.writeText(
                    "#pragma once\n" +
                        "namespace p {\n" +
                        "template<class... Ts> struct Wp {\n" +
                        "  Wp(Ts... v) {}\n" +
                        "  void set(Ts... v) {}\n" +
                        "  void setp(Ts *... v) {}\n" +
                        "  void mix(int a, Ts... v) {}\n" +
                        "  template<class... Us> void own(Us... u) {}\n" +
                        "};\n" +
                        "template<class... Us> void freeOwn(Us... u) {}\n" +
                        "struct User { Wp<int, float> *two; Wp<> *none; };\n" +
                        "}\n"
                )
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
                    debug = false
                )
            )
            val indexed = service.index(IndexRequest(listOf(headerFile.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(listOf("p::User", "p::freeOwn")))
            indexed.writeTo(out.path)
            assertKotlinCompiles(out, "P")
            val bound = Output(
                File(out, "P.cc").readText(),
                File(out, "src").listFiles().associate { it.name to it.readText() }
            )
            val index = File(out, BindingIndex.FILE_NAME).readText()
            val drops = Json.decodeFromString(BindingIndex.serializer(), index).drops
            assertTrue(drops.none { "Wp<" in "${it.symbol}" }, "$drops")
            val two = bound.bindingOf("p::Wp<int, float>")
            for (sig in listOf("set(v_0: Int, v_1: Float)", "mix(a: Int, v_0: Int, v_1: Float)")) {
                assertTrue("fun $sig" in two, two)
            }
            assertTrue("fun setp(v_0: CValuesRef<IntVar>?, v_1: CValuesRef<FloatVar>?)" in two, two)
            assertTrue("fun Wp__Int__Float(v_0: Int, v_1: Float)" in two, two)
            assertFalse("own" in two, two)
            val none = bound.bindingOf("p::Wp<>")
            assertTrue(
                "fun set()" in none && "fun setp()" in none && "fun mix(a: Int)" in none,
                none
            )
            assertTrue("fun Wp(): Wp" in none, none)
            val calls = listOf("p::Wp<int, float>(v_0, v_1)", "->set(v_0, v_1)", "->setp(v_0, v_1)")
            for (call in calls + "->mix(a, v_0, v_1)") {
                assertTrue(call in bound.wrapper, bound.wrapper)
            }
            assertFalse("freeOwn" in bound.wrapper || "own(" in bound.wrapper, bound.wrapper)
        } finally {
            dir.rmR()
        }
    }

    // #458: a base pack (`struct Ov : Bs...`) binds one base per element, and none over an empty
    // pack, rather than its first element alone.
    @Test
    fun a_base_pack_binds_one_base_per_element() = bindUser(
        "struct A { int getA() const { return 1; } };\n" +
            "struct B { int getB() const { return 2; } };\n" +
            "template<class... Bs> struct Ov : Bs... { int own() const { return 0; } };\n" +
            "struct User { Ov<A, B> *two; Ov<> *none; };\n"
    ) { out, drops ->
        assertKotlinCompiles(out, "P")
        val kotlin = File(out, "src").listFiles().associate { it.name to it.readText() }
        val bound = Output(File(out, "P.cc").readText(), kotlin)
        assertTrue(drops.none { "Ov<" in "${it.symbol}" }, "$drops")
        val two = bound.bindingOf("p::Ov<p::A, p::B>")
        // As for `struct Ov : A, B`: the primary base flattens, and each base upcasts.
        assertTrue("fun getA()" in two && "fun own()" in two, two)
        assertTrue("fun asA(): A" in two && "fun asB(): B" in two, two)
        val none = bound.bindingOf("p::Ov<>")
        assertTrue("fun own()" in none, none)
        assertFalse("getA" in none || "fun as" in none, none)
    }

    // #460: an argument expanded from a pack (here an unbindable `Ts &&...`) drops at its
    // parameter's location.
    @Test
    fun an_expanded_argument_drops_at_its_parameter() = bindUser(
        "template<class... Ts> struct Wq {\n" +
            "  void mv(Ts &&... v) {}\n" +
            "};\n" +
            "struct User { Wq<int> *w; };\n"
    ) { _, drops ->
        val row = drops.single { it.symbol == "p::Wq<int>::mv(v_0)" }
        assertEquals(4, row.location?.line, "$drops")
    }

    /** Binds `p::User` from [decls] in `namespace p` (from line 3 of `p.h`), pulling in the rest. */
    private fun bindUser(decls: String, check: (out: File, drops: List<Diagnostic>) -> Unit) =
        runBlocking {
            val dir = File.createTempDir("krapper_pack")
            try {
                val headerFile = File(dir, "p.h")
                headerFile.writeText("#pragma once\nnamespace p {\n$decls}\n")
                val out = File(dir, "out")
                val service = KrapperServiceImpl()
                service.setConfig(
                    KrapperConfig(
                        pkg = "p",
                        compiler = "clang++",
                        moduleName = "P",
                        errorPolicy = ErrorPolicy.LOG,
                        referencePolicy = ReferencePolicy.INCLUDE_MISSING,
                        debug = false
                    )
                )
                val indexed = service.index(IndexRequest(listOf(headerFile.path), emptyList()))
                indexed.filterAndResolve(AllowListFilter(listOf("p::User")))
                indexed.writeTo(out.path)
                val index = File(out, BindingIndex.FILE_NAME).readText()
                check(out, Json.decodeFromString(BindingIndex.serializer(), index).drops)
            } finally {
                dir.rmR()
            }
        }
}
