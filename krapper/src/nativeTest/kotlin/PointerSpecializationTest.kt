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
import com.monkopedia.krapper.DefaultFilter
import com.monkopedia.krapper.Diagnostic
import com.monkopedia.krapper.DiagnosticPhase
import com.monkopedia.krapper.ErrorPolicy
import com.monkopedia.krapper.IndexRequest
import com.monkopedia.krapper.KrapperConfig
import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.RemoteLogger
import com.monkopedia.krapper.Severity
import com.monkopedia.krapper.generator.NO_BINDING_HINT
import com.monkopedia.krapper.generator.NO_FACADE_HINT
import com.monkopedia.krapper.generator.codegen.File
import com.monkopedia.krapper.generator.codegen.MAX_FAILED_COMPILES
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kppbridge.postParseTemplateDepth
import platform.posix.alarm

/**
 * #341: a specialization reached under INCLUDE_MISSING only through a pointer or reference
 * was never instantiated by clang, so it still named the primary template as its pattern and
 * `Tm<float*>` bound the primary's `v` — the wrapper failed with `no member named 'v'`. The
 * model builder now has clang instantiate it, so the partial specialization's members bind.
 * Each case expands `p::User` alone and runs the real service path, which compiles the
 * generated `.cc`.
 */
class PointerSpecializationTest {

    private class Output(
        val wrapper: String,
        val kotlin: Map<String, String>,
        val allDrops: List<Diagnostic>
    ) {
        // Every fixture template is namespaced, so each run ledgers a row per template it names
        // for having no facade (#438); the tests asserting a run's drops look past them.
        val drops = allDrops.filterNot { it.message.startsWith(NAMESPACED_FACADE) }

        /** The Kotlin file binding [spec]. */
        fun bindingOf(spec: String): String = kotlin.values
            .singleOrNull { "@krapper.CppBinding(\"$spec\")" in it }
            ?: error("no single binding of $spec in ${kotlin.keys}")
    }

    private fun header(user: String, decls: String, include: String) = "#pragma once\n" +
        include +
        "namespace b { struct X { int i; }; }\n" +
        "namespace p {\n" +
        "template<class T> struct Tm { int v; int get() const { return v; } };\n" +
        "template<> struct Tm<b::X> { long w; long twice() const { return w * 2; } };\n" +
        // #348: an explicit specialization declared but never defined.
        "template<> struct Tm<short>;\n" +
        "template<class T> struct Tm<T*> { T *q; short s; };\n" +
        "template<class T> struct Q;\n" +
        // No `int::nope`: clang cannot instantiate `Tm<int**>`.
        "template<class T> struct Tm<T**> { typename T::nope n; };\n" +
        // `Tm2<float**>` fails its static_assert; instantiating `O2<float*>` instantiates it.
        "template<class T> struct Tm2 { int v2; };\n" +
        "template<class T> struct Tm2<T**> { int ok; static_assert(sizeof(T) == 0, \"no\"); };\n" +
        "template<class T> struct O2 { int o; };\n" +
        "template<class T> struct O2<T*> { Tm2<T**> held; int k; };\n" +
        // `A<int*, int>` matches both partials and neither is more specialized.
        "template<class T, class U> struct A { int p; };\n" +
        "template<class T> struct A<T*, int> { int x; };\n" +
        "template<class U> struct A<int*, U> { int y; };\n" +
        // An undefined primary whose only partial does not match `U<int>`.
        "template<class T> struct U;\n" +
        "template<class T> struct U<T*> { int u; };\n" +
        // #345: partials that name their own template with growing arguments never stop
        // instantiating, through a base or through a by-value member.
        "template<class T> struct R { int r; };\n" +
        "template<class T> struct R<T*> : R<T**> { };\n" +
        "template<class T> struct H { int h; };\n" +
        "template<class T> struct H<T*> { H<T**> next; };\n" +
        // A partial that names its own template with SHRINKING arguments terminates.
        "template<class T> struct D { int d; };\n" +
        "template<class T> struct D<T*> : D<T> { int e; };\n" +
        // Two partials recursing into each other's templates; MB's is declared second.
        "template<class T> struct MA { int a; };\n" +
        "template<class T> struct MB { int b; };\n" +
        "template<class T> struct MA<T*> : MB<T**> { };\n" +
        "template<class T> struct MB<T*> : MA<T**> { };\n" +
        // `L<int*>` is instantiated from the primary before its partial is declared.
        "template<class T> struct L { int l; };\n" +
        "struct Early { L<int*> e; };\n" +
        "template<class T> struct L<T*> { int m; };\n" +
        "template<class T> struct W { int w; };\n" +
        "template<class T> struct W<T*> { L<int*> held; int k; };\n" +
        // #358: `M<int*>` is reached only as a member of another specialization's pattern.
        "template<class T> struct M { int m; };\n" +
        "template<class T> struct M<T*> { M<T> inner; int k; };\n" +
        "template<class T> struct N { M<T*> held; int n; };\n" +
        decls +
        "struct User { $user };\n" +
        "}\n"

    private fun generate(
        user: String,
        decls: String = "",
        include: String = "",
        maxSpecializationDepth: Int = KrapperConfig.DEFAULT_MAX_SPECIALIZATION_DEPTH,
        // #424: also compile the generated Kotlin. ~5s a run, so only where it is the point.
        compileKotlin: Boolean = false
    ) = runBlocking {
        val dir = File.createTempDir("krapper_pointer_specialization")
        try {
            val headerFile = File(dir, "p.h").also { it.writeText(header(user, decls, include)) }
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
                    maxSpecializationDepth = maxSpecializationDepth
                )
            )
            val indexed = service.index(IndexRequest(listOf(headerFile.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(listOf("p::User")))
            // Compiles P.cc: a member the specialization lacks fails the run here.
            indexed.writeTo(out.path)
            if (compileKotlin) assertKotlinCompiles(out, "P")
            val src = File(out, "src").listFiles()
            val index = File(out, BindingIndex.FILE_NAME).readText()
            Output(
                File(out, "P.cc").readText(),
                src.associate { it.name to it.readText() },
                Json.decodeFromString(BindingIndex.serializer(), index).drops
            )
        } finally {
            dir.rmR()
        }
    }

    private fun assertPartial(out: Output) {
        val tm = out.bindingOf("p::Tm<float*>")
        // `T *q` substituted with the partial's deduced `T = float`.
        assertTrue("var s: Short" in tm && "var q: CValuesRef<FloatVar>?" in tm, tm)
        assertFalse("var v" in tm || "fun get" in tm, tm)
        assertTrue("->q" in out.wrapper && "->v" !in out.wrapper, out.wrapper)
        assertFalse(out.drops.any { it.symbol == "p::Tm<float*>" }, "${out.drops}")
    }

    @Test
    fun a_partial_match_seen_through_a_pointer_binds_the_partial() {
        val out = generate("Tm<float*> *ptr;", compileKotlin = true)
        assertPartial(out)
        // The whole ledger, unfiltered, so [Output.drops] hides nothing but #438's row.
        assertEquals(
            listOf(
                "p::Tm" to "$NAMESPACED_FACADE (p::Tm<float*>); only a global template gets one"
            ),
            out.allDrops.map { it.symbol to it.message }
        )
    }

    @Test
    fun a_partial_match_seen_through_a_reference_binds_the_partial() =
        assertPartial(generate("void use(Tm<float*> &ref);"))

    @Test
    fun an_explicit_specialization_seen_through_a_pointer_binds_its_own_members() {
        val out = generate("Tm<b::X> *ptr;")
        val tm = out.bindingOf("p::Tm<b::X>")
        assertTrue("var w: Long" in tm && "fun twice(): Long" in tm, tm)
        assertFalse("var v" in tm, tm)
    }

    @Test
    fun the_primary_seen_through_a_pointer_still_binds_the_primary() {
        val out = generate("Tm<int> *ptr;")
        val tm = out.bindingOf("p::Tm<int>")
        assertTrue("var v: Int" in tm && "fun get(): Int" in tm, tm)
        assertFalse("var s" in tm || "var q" in tm || "var w" in tm, tm)
    }

    @Test
    fun an_undefined_template_seen_through_a_pointer_does_not_kill_the_run() {
        // Q has no definition, so there is nothing to instantiate: the run still completes
        // and binds the pointer member (#340 tracks dropping the unbindable type itself).
        val out = generate("Q<int> *q; Tm<float*> *ptr;")
        assertPartial(out)
        assertEquals(1, out.kotlin.values.count { "@krapper.CppBinding(\"p::User\")" in it })
    }

    @Test
    fun a_specialization_clang_cannot_instantiate_is_dropped_and_ledgered() {
        val out = generate("Tm<int**> *bad; Tm<float*> *ptr;")
        assertPartial(out)
        assertFalse(out.kotlin.values.any { "@krapper.CppBinding(\"p::Tm<int**>\")" in it })
        assertFalse("var bad" in out.bindingOf("p::User"), out.bindingOf("p::User"))
        assertEquals(
            listOf(DiagnosticPhase.PARSE),
            out.drops.filter { it.symbol == "p::Tm<int**>" }.map { it.phase },
            "${out.drops}"
        )
        assertReason(out, "p::Tm<int**>", "invalid type: ")
    }

    // Asserts [spec] is not bound, the User member [field] that names it is dropped, and
    // [spec] is ledgered once, at parse (with [reason] in its message, when given).
    private fun assertDropped(
        out: Output,
        spec: String,
        field: String,
        phase: DiagnosticPhase = DiagnosticPhase.PARSE,
        reason: String? = null
    ) {
        assertPartial(out)
        assertFalse(out.kotlin.values.any { "@krapper.CppBinding(\"$spec\")" in it })
        val user = out.bindingOf("p::User")
        assertFalse("var $field" in user, user)
        assertEquals(
            listOf(phase),
            out.drops.filter { it.symbol == spec }.map { it.phase },
            "${out.drops}"
        )
        reason?.let { assertReason(out, spec, it) }
    }

    // #351: the reason names the case clang hit, never a parse error the header does not have.
    private fun assertReason(out: Output, spec: String, expected: String) {
        val message = out.drops.single { it.symbol == spec }.message
        assertTrue(message.startsWith(expected), message)
        assertFalse("parse error" in message, message)
    }

    private fun ledger(out: Output) = out.drops.map { it.symbol to it.phase }.toSet()

    @Test
    fun a_specialization_an_earlier_one_left_invalid_is_dropped_in_either_order() {
        val outerFirst = generate("O2<float*> *outer; Tm2<float**> *bad; Tm<float*> *ptr;")
        val innerFirst = generate("Tm2<float**> *bad; O2<float*> *outer; Tm<float*> *ptr;")
        for (out in listOf(outerFirst, innerFirst)) {
            assertDropped(out, "p::Tm2<float**>", "bad")
            assertDropped(out, "p::O2<float*>", "outer")
        }
        assertEquals(ledger(innerFirst), ledger(outerFirst))
    }

    @Test
    fun a_specialization_with_ambiguous_partials_is_dropped_and_ledgered() = assertDropped(
        generate("A<int*, int> *amb; Tm<float*> *ptr;"),
        "p::A<int*, int>",
        "amb",
        reason = "ambiguous partial specializations: "
    )

    @Test
    fun an_undefined_primary_no_partial_matches_is_dropped_and_ledgered() =
        // Unlike `Q` (no partials, nothing asked of clang), `U` has a partial, so clang is
        // asked to complete `U<int>` and cannot: it has no members to bind.
        assertDropped(
            generate("U<int> *un; Tm<float*> *ptr;"),
            "p::U<int>",
            "un",
            reason = "incomplete type: clang cannot complete p::U<int>: its primary template " +
                "is not defined and no partial specialization matches it"
        )

    // #351: partial ordering picks the more specialized of two matching partials, so
    // `P2<int*, int>` is not ambiguous: it is incomplete, the partial it resolves to declared only.
    @Test
    fun a_declared_only_partial_partial_ordering_picks_is_not_ambiguous() {
        val decls = "template<class T, class U> struct P2 { int p; };\n" +
            "template<class T, class U> struct P2<T*, U> { int a; };\n" +
            "template<class T> struct P2<T*, int>;\n"
        assertDropped(
            generate("P2<int*, int> *pp; Tm<float*> *ptr;", decls),
            "p::P2<int*, int>",
            "pp",
            reason = "incomplete type: clang cannot complete p::P2<int*, int>: the partial " +
                "specialization it matches"
        )
    }

    // #351: a defined primary does not complete `P3<int*>`: the partial it matches is declared
    // only.
    @Test
    fun a_declared_only_partial_over_a_defined_primary_is_named() {
        val decls = "template<class T> struct P3 { int p; };\n" +
            "template<class T> struct P3<T*>;\n"
        assertDropped(
            generate("P3<int*> *pp; Tm<float*> *ptr;", decls),
            "p::P3<int*>",
            "pp",
            reason = "incomplete type: clang cannot complete p::P3<int*>: the partial " +
                "specialization it matches"
        )
    }

    // #348: a declared-only explicit specialization has no members to bind. It is dropped and
    // ledgered once, at parse, and the User member naming it goes with it, while the defined
    // explicit specialization and the partial beside it still bind.
    private fun assertDeclaredOnlyDropped(user: String, member: String) {
        val out = generate("$user Tm<b::X> *ok; Tm<float*> *ptr;")
        assertPartial(out)
        val explicit = out.bindingOf("p::Tm<b::X>")
        assertTrue("var w: Long" in explicit && "fun twice(): Long" in explicit, explicit)
        assertFalse(out.kotlin.values.any { "@krapper.CppBinding(\"p::Tm<short>\")" in it })
        val bound = out.bindingOf("p::User")
        assertTrue("var ok" in bound, bound)
        assertFalse(member in bound, bound)
        assertEquals(
            listOf(DiagnosticPhase.PARSE),
            out.drops.filter { it.symbol == "p::Tm<short>" }.map { it.phase },
            "${out.drops}"
        )
        assertReason(out, "p::Tm<short>", "declared only: ")
    }

    @Test
    fun a_declared_only_explicit_specialization_seen_through_a_pointer_is_dropped() =
        assertDeclaredOnlyDropped("Tm<short> *get();", "fun get")

    @Test
    fun a_declared_only_explicit_specialization_seen_through_a_reference_is_dropped() =
        assertDeclaredOnlyDropped("void use(Tm<short> &ref);", "fun use")

    // #345: a self-recursive partial specialization is complete and valid to clang once it has
    // given up at its recursion depth limit, but the wrapper's compile of it fails on that
    // limit and took the whole run down. It is dropped and ledgered once, at parse, with the
    // recursion as its reason, whichever of its chain the header names first.
    private fun assertRecursionDropped(
        out: Output,
        spec: String,
        field: String,
        template: String = spec.substringBefore('<') + " "
    ) {
        assertDropped(out, spec, field)
        val reason = out.drops.single { it.symbol == spec }.message
        val expected = "template recursion too deep: completing $spec instantiates $template"
        assertTrue(expected in reason, reason)
    }

    @Test
    fun a_partial_deriving_from_its_own_growing_template_is_dropped_and_ledgered() =
        assertRecursionDropped(generate("R<int*> *rec; Tm<float*> *ptr;"), "p::R<int*>", "rec")

    @Test
    fun a_partial_holding_its_own_growing_template_is_dropped_and_ledgered() =
        assertRecursionDropped(generate("H<int*> *rec; Tm<float*> *ptr;"), "p::H<int*>", "rec")

    @Test
    fun every_named_specialization_of_a_recursive_chain_is_dropped_in_either_order() {
        val shortFirst = generate("R<int*> *a; R<int***> *b; Tm<float*> *ptr;")
        val longFirst = generate("R<int***> *b; R<int*> *a; Tm<float*> *ptr;")
        for (out in listOf(shortFirst, longFirst)) {
            assertRecursionDropped(out, "p::R<int*>", "a")
            assertRecursionDropped(out, "p::R<int***>", "b")
        }
        assertEquals(ledger(longFirst), ledger(shortFirst))
    }

    // The cut is a specialization of either template, instantiated inside the other's partial;
    // its own template's partial-built specializations still reach it, whichever is named.
    @Test
    fun partials_recursing_into_each_other_are_dropped_whichever_is_named() {
        for ((spec, field) in listOf("p::MB<int*>" to "mb", "p::MA<int*>" to "ma")) {
            val out = generate("${spec.removePrefix("p::")} *$field; Tm<float*> *ptr;")
            assertRecursionDropped(out, spec, field, template = "p::M")
        }
    }

    // #371: [generate], ended by SIGALRM should it stall, so the test fails rather than hangs.
    private fun generateBounded(user: String, decls: String = "", include: String = ""): Output {
        alarm(STALL_BOUND_SECONDS)
        try {
            return generate(user, decls, include)
        } finally {
            alarm(0u)
        }
    }

    // #371: each level of `RB`'s chain re-derives the non-dependent `Plain`, which costs clang
    // about the cube of the chain's depth: minutes at its own limit of 1024, which the parse ran
    // to with diagnostics suppressed. The parse's lower limit cuts it in well under a second.
    @Test
    fun a_growing_chain_rederiving_a_plain_base_is_dropped_promptly() {
        val decls = "struct Plain { int q; };\n" +
            "template<class T> struct RB { int r; };\n" +
            "template<class T> struct RB<T*> : Plain, RB<T**> { };\n"
        assertRecursionDropped(
            generateBounded("RB<int*> *rec; Tm<float*> *ptr;", decls),
            "p::RB<int*>",
            "rec"
        )
    }

    // #371: a member held by value whose arguments grow never completes: past the parse's limit
    // it is incomplete, which leaves every specialization of the chain invalid. The reason says
    // the limit was reached, not that clang could not parse the header.
    // Whichever is named first, the completion that reached the limit leaves the other invalid
    // too, and both say so.
    @Test
    fun a_member_growing_by_value_without_end_is_dropped_as_too_deep_in_either_order() {
        val decls = "template<class T> struct PV { int c; PV<T*> next; };\n"
        for (user in listOf("PV<int> *a; PV<int*> *b;", "PV<int*> *b; PV<int> *a;")) {
            val out = generateBounded("$user Tm<float*> *ptr;", decls)
            for ((spec, field) in listOf("p::PV<int>" to "a", "p::PV<int*>" to "b")) {
                assertDropped(out, spec, field)
                val reason = out.drops.single { it.symbol == spec }.message
                val expected = "template recursion too deep: completing $spec reaches the " +
                    "parse's recursion depth limit of ${postParseTemplateDepth()}"
                assertTrue(expected in reason, "$user: $reason")
            }
        }
    }

    // #380: a specialization that needs such a chain complete only in an expression or an
    // attribute (`sizeof` in a member's type, a `static_assert`, a trait or function template
    // taking it by value, `alignas`), not through a base or a by-value member, is no more
    // bindable: the wrapper's compile completes the chain and fails on clang's limit. Clang leaves
    // it valid (a `static_assert` whose condition fails to instantiate is skipped, and `sizeof`
    // of the chain's already invalid head is not an error), so it drops with the limit as its
    // reason too, whichever of it and the chain is named first.
    private fun assertSizingDropped(sizer: String) {
        val decls = "template<class T> struct PV { int c; PV<T*> next; };\n" +
            "template<class T> struct Sz { int a[sizeof(PV<T>)]; int o; };\n" +
            "template<class T> struct Sa { static_assert(sizeof(PV<T>) > 0, \"x\"); int s; };\n" +
            "template<class T> struct Ya { Sa<T> s; int y; };\n" +
            "template<class T> struct Tt {\n" +
            "  static_assert(std::is_trivially_copyable<PV<T>>::value, \"x\"); int t; };\n" +
            // The parse is C++14: no `std::is_trivially_copyable_v`.
            "template<class U> constexpr bool triv_v = std::is_trivially_copyable<U>::value;\n" +
            "template<class T> struct Tv { static_assert(triv_v<PV<T>>, \"x\"); int t; };\n" +
            "template<class U> struct SizeOf { static constexpr int value = sizeof(U); };\n" +
            "template<class T> struct Zs { int a[SizeOf<PV<T>>::value]; int z; };\n" +
            "template<class U> constexpr int szf() { return sizeof(U); }\n" +
            "template<class T> struct Zf { int a[szf<PV<T>>()]; int z; };\n" +
            "template<class T> struct Am { alignas(PV<T>) char buf[4]; int m; };\n" +
            "template<class T> struct alignas(PV<T>) Ar { int r; };\n" +
            "template<class U> struct BoxV { U v; int q; };\n" +
            "template<class T> struct Tb {\n" +
            "  static_assert(std::is_trivially_copyable<BoxV<PV<T>>>::value, \"x\"); int t; };\n"
        for (user in listOf("$sizer<int> *o; PV<int> *a;", "PV<int> *a; $sizer<int> *o;")) {
            val out = generateBounded("$user Tm<float*> *ptr;", decls, "#include <type_traits>\n")
            for ((spec, field) in listOf("p::PV<int>" to "a", "p::$sizer<int>" to "o")) {
                assertDropped(out, spec, field)
                val reason = out.drops.single { it.symbol == spec }.message
                val expected = "template recursion too deep: completing $spec reaches the " +
                    "parse's recursion depth limit of ${postParseTemplateDepth()}"
                assertTrue(expected in reason, "$user: $reason")
            }
        }
    }

    @Test
    fun a_member_sized_by_a_chain_growing_without_end_is_dropped_in_either_order() =
        assertSizingDropped("Sz")

    @Test
    fun a_static_assert_on_a_chain_growing_without_end_is_dropped_in_either_order() =
        assertSizingDropped("Sa")

    // Its holder (`Ya<int>`'s by-value `Sa<int>`) drops with it.
    @Test
    fun a_holder_of_such_a_static_assert_is_dropped_in_either_order() = assertSizingDropped("Ya")

    // The trait, struct or function doing the `sizeof` is instantiated against the cut record
    // without error, so its argument is what says the chain is needed.
    @Test
    fun a_static_assert_on_a_trait_of_such_a_chain_is_dropped_in_either_order() =
        assertSizingDropped("Tt")

    @Test
    fun a_static_assert_on_a_variable_trait_of_such_a_chain_is_dropped_in_either_order() =
        assertSizingDropped("Tv")

    // #404: the trait's argument holds the chain by value, so instantiating the trait completes
    // it as surely as naming the chain itself.
    @Test
    fun a_static_assert_on_a_trait_of_a_box_holding_such_a_chain_is_dropped_in_either_order() =
        assertSizingDropped("Tb")

    @Test
    fun a_member_sized_by_a_trait_struct_of_such_a_chain_is_dropped_in_either_order() =
        assertSizingDropped("Zs")

    @Test
    fun a_member_sized_by_a_constexpr_function_of_such_a_chain_is_dropped_in_either_order() =
        assertSizingDropped("Zf")

    @Test
    fun a_member_aligned_as_such_a_chain_is_dropped_in_either_order() = assertSizingDropped("Am")

    @Test
    fun a_record_aligned_as_such_a_chain_is_dropped_in_either_order() = assertSizingDropped("Ar")

    // #384: a cut record as a template argument is a need only when the template's instantiation
    // needs it complete. A holder reaching `PV<int>` through a `Box` that only points at it, a
    // pointer to such a `Box`, a method taking one by reference, (#404) a trait of one, or the
    // unchosen branch of a `std::conditional_t`, binds whichever of it and the chain is named first.
    @Test
    fun a_holder_using_such_a_chain_only_indirectly_binds_in_either_order() {
        val decls = "template<class T> struct PV { int c; PV<T*> next; };\n" +
            "template<class U> struct Box { U *p; int q; };\n" +
            "template<class T> struct Bv { Box<PV<T>> b; int s; };\n" +
            "template<class T> struct Bp { Box<PV<T>> *b; int s; };\n" +
            "template<class T> struct Bm { int f(const Box<PV<T>> &b) { return 0; } int s; };\n" +
            "template<class T> struct Bc { std::conditional_t<false, PV<T>, int> m; int s; };\n" +
            "template<class T> struct Bt {\n" +
            "  static_assert(std::is_trivially_copyable<Box<PV<T>>>::value, \"x\"); int s; };\n"
        val holders = listOf("Bv", "Bp", "Bm", "Bc", "Bt")
        val all = holders.joinToString(" ") { "$it<int> *${it.lowercase()};" }
        for (user in listOf("PV<int> *a; $all", "$all PV<int> *a;")) {
            val out = generateBounded("$user Tm<float*> *ptr;", decls, "#include <type_traits>\n")
            assertDropped(out, "p::PV<int>", "a")
            for (holder in holders) {
                val spec = "p::$holder<int>"
                assertFalse(out.drops.any { it.symbol == spec }, "$user: ${out.drops}")
                assertTrue("var s: Int" in out.bindingOf(spec), "$user: $spec")
            }
        }
    }

    // #412: every holder of a trait of a box holding such a chain by value drops, not only the one
    // whose instantiation completed the box: a second finds the trait already instantiated and
    // keeps nothing of its `static_assert`. (#413) A holder pointing at that box binds, however
    // complete another holder left it, as does (#410) one asserting a trait of a pointer-only box.
    private val boxHolders = "template<class T> struct PV { int c; PV<T*> next; };\n" +
        "template<class U> struct BoxV { U v; int q; };\n" +
        "template<class U> struct Box { U *p; int q; };\n" +
        "template<class T> struct Tb {\n" +
        "  static_assert(std::is_trivially_copyable<BoxV<PV<T>>>::value, \"x\"); int t; };\n" +
        "template<class T> struct Tb2 {\n" +
        "  static_assert(std::is_trivially_copyable<BoxV<PV<T>>>::value, \"x\"); int s; };\n" +
        "template<class T> struct Pp { BoxV<PV<T>> *p; int s; };\n" +
        "template<class T> struct Bt {\n" +
        "  static_assert(std::is_trivially_copyable<Box<PV<T>>>::value, \"x\"); int s; };\n" +
        "template<bool... B> struct all { static constexpr bool value = (B && ...); };\n" +
        "template<class... Ts> struct Tpk {\n" +
        "  static_assert(all<std::is_trivially_copyable<BoxV<PV<Ts>>>::value...>::value,\n" +
        "    \"x\"); int s; };\n" +
        "template<class T> struct Mp { int BoxV<PV<T>>::*m; int s; };\n" +
        "template<class... Ts> struct Tf {\n" +
        "  static_assert((std::is_trivially_copyable<BoxV<PV<Ts>>>::value && ...), \"x\");\n" +
        "  int s; };\n"

    private fun assertBoxHolders(vararg orders: String) {
        val fields = mapOf(
            "PV" to "PV<int> *a;",
            "BoxV" to "BoxV<PV<int>> *bv;",
            "Tb" to "Tb<int> *tb;",
            "Tb2" to "Tb2<int> *tb2;",
            "Pp" to "Pp<int> *pp;",
            "Bt" to "Bt<int> *bt;",
            "Tpk" to "Tpk<int> *tpk;",
            "Mp" to "Mp<int> *mp;"
        )
        for (order in orders) {
            val named = order.split(' ')
            val user = named.joinToString(" ") { fields.getValue(it) }
            val out = generateBounded(
                "$user Tm<float*> *ptr;",
                boxHolders,
                "#include <type_traits>\n"
            )
            val dropped = listOf("PV" to "a", "Tb" to "tb", "Tb2" to "tb2", "Tpk" to "tpk")
            for ((holder, field) in dropped) {
                if (holder !in named) continue
                val spec = "p::$holder<int>"
                assertDropped(out, spec, field)
                val reason = out.drops.single { it.symbol == spec }.message
                val expected = "template recursion too deep: completing $spec reaches the " +
                    "parse's recursion depth limit of ${postParseTemplateDepth()}"
                assertTrue(expected in reason, "$order: $reason")
            }
            for (holder in listOf("Pp", "Bt", "Mp").filter { it in named }) {
                val spec = "p::$holder<int>"
                assertFalse(out.drops.any { it.symbol == spec }, "$order: ${out.drops}")
                assertTrue("var s: Int" in out.bindingOf(spec), "$order: $spec")
            }
        }
    }

    @Test
    fun every_static_assert_on_a_trait_of_a_box_holding_such_a_chain_is_dropped_in_any_order() =
        assertBoxHolders(
            "PV Tb Tb2",
            "Tb Tb2 PV",
            "Tb2 Tb PV",
            "PV Tb2 Tb",
            "BoxV Tb Tb2 PV"
        )

    @Test
    fun a_pointer_to_a_box_holding_such_a_chain_binds_whatever_completed_the_box() =
        assertBoxHolders(
            "PV Pp",
            "Pp PV",
            "PV Tb Pp Bt",
            "Tb Pp PV",
            "Pp Tb PV",
            "PV Tb2 Tb Pp Bt",
            "Tb Tb2 Pp PV",
            "Pp Tb2 Tb PV",
            "BoxV Pp Tb PV"
        )

    // #415: a `static_assert` expanding a pack over such a trait drops as one naming it does: the
    // condition's types are substituted for each element of the pack, not left holding it.
    @Test
    fun a_static_assert_expanding_a_pack_over_such_a_trait_is_dropped_in_any_order() =
        assertBoxHolders(
            "PV Tpk",
            "Tpk PV",
            "PV Tb Tpk",
            "Tb Tpk PV",
            "Tpk Tb PV",
            "PV Tpk Tb",
            "BoxV Tb Tpk PV"
        )

    // #418: a specialization whose only argument is an empty pack spells `Tpk<>`, not
    // `Tpk<unresolveable>`, and binds named before or after the chain: its `static_assert`
    // expands over no element, so it names no `PV`. An empty pack after a defaulted argument
    // (`Td<>`) leaves just that argument.
    @Test
    fun an_empty_pack_specialization_binds_in_either_order() {
        val decls = boxHolders + "template<class T = int, class... Ts> struct Td { int s; };\n"
        val empty = "Tpk<> *e; Tf<> *f; Td<> *d;"
        for (user in listOf("$empty PV<int> *a; Tb<int> *tb;", "PV<int> *a; Tb<int> *tb; $empty")) {
            val out = generateBounded("$user Tm<float*> *ptr;", decls, "#include <type_traits>\n")
            assertDropped(out, "p::Tb<int>", "tb")
            val holder = out.bindingOf("p::User")
            assertTrue("var e" in holder && "var f" in holder && "var d" in holder, holder)
            for (spec in listOf("p::Tpk<>", "p::Tf<>", "p::Td<int>")) {
                assertFalse(out.drops.any { it.symbol == spec }, "$user: ${out.drops}")
                assertTrue("var s: Int" in out.bindingOf(spec), "$user: $spec")
            }
        }
    }

    // #418: a global template's `G<>` gets no facade, which would declare `interface G_<>`, nor
    // a supertype; `G<int>` named with it still gets the one-parameter facade.
    @Test
    fun an_empty_pack_specialization_of_a_global_template_gets_no_facade() {
        val global = "template<class... Ts> struct G { int s; int get() const { return s; } };\n"
        for (user in listOf("::G<> *g0;", "::G<> *g0; ::G<int> *g1;", "::G<int> *g1; ::G<> *g0;")) {
            val out = generate("$user Tm<float*> *ptr;", include = global, compileKotlin = true)
            for ((file, text) in out.kotlin) {
                // Only the C++ spelling, in the binding's annotation and marker, may say `<>`.
                val code = text.lines().filterNot { "CppBinding(" in it || it.startsWith("//") }
                assertFalse(code.any { "<>" in it }, "$user: $file\n$text")
            }
            assertTrue("var s: Int" in out.bindingOf("G<>"), user)
            if ("G<int>" !in user) continue
            val facade = out.kotlin.values.single { "interface G_<T>" in it }
            assertTrue("fun <T> G_(): G_<T>" in facade, facade)
            assertTrue(": G_<Int>" in out.bindingOf("G<int>"), user)
        }
    }

    // #422: a global template named at two arities gets no facade, as no one-arity interface
    // fits both, nor a supertype or an `override` of one, so the generated Kotlin compiles; the
    // drop is ledgered. A pack is one way to two arities (alone or after a fixed parameter), a
    // default another.
    @Test
    fun a_global_template_at_two_arities_gets_no_facade_and_compiles() {
        val specs = listOf("G<int>", "G<int, float>")
        for (params in listOf("class... Ts", "class A, class... B", "class A, class B = int")) {
            val global = "template<$params> struct G { int s; int get() const { return s; } };\n"
            for (order in listOf(specs, specs.reversed())) {
                val user = order.withIndex().joinToString(" ") { (i, spec) -> "::$spec *g$i;" }
                val out = generate("$user Tm<float*> *ptr;", include = global, compileKotlin = true)
                assertFalse(out.kotlin.values.any { "interface G" in it }, "$global$user")
                val reason = "template facade dropped: named at arities [1, 2] (G<int, float>, " +
                    "G<int>); a Kotlin interface has one arity"
                val row = out.drops.single { it.symbol == "G" }
                assertEquals(reason, row.message, "$global$user")
                assertEquals(Severity.WARNING, row.severity)
                assertEquals(NO_FACADE_HINT, row.hint)
                for (spec in specs) {
                    val binding = out.bindingOf(spec)
                    assertTrue("fun get()" in binding && "override" !in binding, binding)
                }
            }
        }
    }

    // #422: a global template named at one arity keeps its facade, pack or not, however many
    // instantiations share that arity.
    @Test
    fun a_global_template_at_one_arity_keeps_its_facade() {
        val get = "int s; int get() const { return s; }"
        for ((global, specs) in listOf(
            "template<class... Ts> struct G { $get };\n" to listOf("G<int>"),
            "template<class... Ts> struct G { $get };\n" to listOf("G<int>", "G<float>"),
            "template<class T> struct G { $get };\n" to listOf("G<int>")
        )) {
            val user = specs.withIndex().joinToString(" ") { (i, spec) -> "::$spec *g$i;" }
            val out = generate("$user Tm<float*> *ptr;", include = global, compileKotlin = true)
            val facade = out.kotlin.values.single { "interface G<T>" in it }
            assertTrue("fun <T> G(): G<T>" in facade && "fun get()" in facade, facade)
            assertFalse(out.drops.any { "template facade" in it.message }, "${out.drops}")
            for (spec in specs) {
                val binding = out.bindingOf(spec)
                assertTrue(
                    ": G<" in binding && Regex("override .*fun get\\(\\)") in binding,
                    binding
                )
            }
        }
    }

    // #433: an instantiation over an argument with no Kotlin type implements no facade, and
    // ledgers the argument once, though `Hd<int>` failing to compile makes the wrapper take a
    // second round. It is INFO when every such argument is itself a drop, whose own row is the one
    // to act on. #440: the row names every such argument, so one run says all there is to fix.
    // `G<int>` keeps the facade and writes no row. #439: each row's binding is still generated.
    @Test
    fun an_instantiation_over_an_unbound_argument_gets_no_facade_and_is_ledgered() {
        val get = "int s; int get() const { return s; }"
        val global = "template<class T> struct G { $get };\n" +
            "template<class T, class U> struct G2 { $get };\n"
        val decls = "template<class T> struct Hd { ~Hd() { T::foo(); } int k; };\n"
        val user = "::G<int> *g0; ::G<bool> *g1; ::G<Hd<int>> *g2; ::G2<bool, char> *g3; " +
            "::G2<Hd<int>, bool> *g4; ::G2<Hd<int>, Hd<int>> *g5; ::G2<int, char> *g6; " +
            "Hd<int> *d; Tm<float*> *ptr;"
        val out = generate(user, decls, global, compileKotlin = true)
        assertTrue(out.drops.any { it.symbol == "p::Hd<int>" }, "${out.drops}")
        val rows = out.drops.filter { "template facade" in it.message }
        fun reason(arg: String) = "template facade dropped: argument $arg is neither a " +
            "supported primitive nor a generated binding"
        fun reasons(args: String) = "template facade dropped: arguments $args are neither " +
            "supported primitives nor generated bindings"
        assertEquals(
            listOf(
                Triple("G2<bool, char>", reasons("bool, char"), Severity.WARNING),
                Triple("G2<int, char>", reason("char"), Severity.WARNING),
                Triple("G2<p::Hd<int>, bool>", reasons("p::Hd<int>, bool"), Severity.WARNING),
                Triple(
                    "G2<p::Hd<int>, p::Hd<int>>",
                    reasons("p::Hd<int>, p::Hd<int>"),
                    Severity.INFO
                ),
                Triple("G<bool>", reason("bool"), Severity.WARNING),
                Triple("G<p::Hd<int>>", reason("p::Hd<int>"), Severity.INFO)
            ),
            rows.map { Triple(it.symbol, it.message, it.severity) }.sortedBy { it.first },
            "${out.drops}"
        )
        assertTrue(rows.all { it.phase == DiagnosticPhase.GENERATE }, "$rows")
        assertTrue(rows.all { it.hint == NO_FACADE_HINT }, "$rows")
        for (spec in rows.map { it.symbol!! }) {
            val binding = out.bindingOf(spec)
            assertTrue("fun get()" in binding && ": G<" !in binding && ": G2<" !in binding, binding)
        }
        assertTrue(": G<Int>" in out.bindingOf("G<int>"))
        // A drop that does leave its symbol unbound keeps the hint that says so.
        assertEquals(NO_BINDING_HINT, out.drops.single { it.symbol == "p::Hd<int>" }.hint)
    }

    // #438: a namespaced user template gets no facade, so its instantiation implements none; the
    // template is ledgered once, as INFO: no facade was ever generated for it for a caller to
    // lose. The std:: ones are no user's, and keep their hardcoded facades without a row; nor is
    // one in an implementation-reserved `__` namespace (`__gnu_cxx::`), which gets no row either.
    @Test
    fun a_namespaced_template_gets_no_facade_and_is_ledgered() {
        val get = "int s; int get() const { return s; }"
        val ns = "namespace ns { template<class T> struct G { $get }; }\n" +
            "namespace __impl { template<class T> struct H { $get }; }\n"
        val user = "::ns::G<int> *g0; ::ns::G<float> *g1; std::vector<int> *v; " +
            "::__impl::H<int> *h; Tm<float*> *ptr;"
        val out = generate(user, include = "#include <vector>\n$ns", compileKotlin = true)
        val rows = out.allDrops.filter { "template facade" in it.message && "ns::G" in it.message }
        assertEquals(
            listOf(
                Triple(
                    "ns::G",
                    "$NAMESPACED_FACADE (ns::G<float>, ns::G<int>); only a global template " +
                        "gets one",
                    Severity.INFO
                )
            ),
            rows.map { Triple(it.symbol, it.message, it.severity) },
            "${out.allDrops}"
        )
        assertEquals(DiagnosticPhase.GENERATE, rows.single().phase)
        assertEquals(NO_FACADE_HINT, rows.single().hint)
        val stdFacadeRows = out.allDrops.filter {
            it.symbol?.startsWith("std::") == true && "facade" in it.message
        }
        assertEquals(emptyList(), stdFacadeRows)
        val reservedRows = out.allDrops.filter { "__impl::H" in "${it.symbol} ${it.message}" }
        assertEquals(emptyList(), reservedRows)
        val h = out.bindingOf("__impl::H<int>")
        assertTrue("fun get()" in h && ": H<" !in h, h)
        assertFalse(out.kotlin.values.any { "interface G" in it })
        for (spec in listOf("ns::G<int>", "ns::G<float>")) {
            val binding = out.bindingOf(spec)
            assertTrue("fun get()" in binding && ": G<" !in binding, binding)
        }
    }

    // #415: a member pointer completes neither its class nor its pointee (Itanium ABI), so a
    // holder of one into that box binds as a holder of a pointer to it does.
    @Test
    fun a_member_pointer_into_a_box_holding_such_a_chain_binds_whatever_completed_the_box() =
        assertBoxHolders(
            "PV Mp",
            "Mp PV",
            "PV Tb Mp Bt",
            "Tb Mp PV",
            "Mp Tb PV",
            "PV Tb2 Tb Mp Bt",
            "Tb Tb2 Mp PV",
            "Mp Tb2 Tb PV",
            "BoxV Mp Tb PV"
        )

    // #403: a holder deriving from such a `Box`, as a template or not, is not bound: a
    // specialization with an unbound argument does not resolve, so neither does a base naming
    // one. Whichever of it and the chain is named first, it is ledgered under its own name, with
    // its base as the reason. A specialization's row named its template (`p::Hbp`).
    @Test
    fun a_holder_deriving_from_a_box_of_such_a_chain_is_dropped_in_either_order() {
        val decls = "template<class T> struct PV { int c; PV<T*> next; };\n" +
            "template<class U> struct Box { U *p; int q; };\n" +
            "template<class T> struct Hbp : Box<PV<T>> { int s; };\n" +
            "struct Hbn : Box<PV<int>> { int s; };\n"
        val holders = "Hbp<int> *hbp; Hbn *hbn;"
        for (user in listOf("PV<int> *a; $holders", "$holders PV<int> *a;")) {
            val out = generateBounded("$user Tm<float*> *ptr;", decls)
            assertDropped(out, "p::PV<int>", "a")
            for ((holder, field) in listOf("p::Hbp<int>" to "hbp", "p::Hbn" to "hbn")) {
                assertDropped(out, holder, field, DiagnosticPhase.RESOLVE)
                assertReason(out, holder, "Base class did not resolve")
            }
        }
    }

    // #383: clang instantiates a member function's body and exception specification, and the
    // default member initializers a constructor reads, only when one is used. The header uses
    // none of these, so it is valid, but each is ill-formed for `int` (or needs `PV<int>`, whose
    // chain never completes), and the wrapper's compile instantiates it. The member alone drops,
    // ledgered with clang's error, and the rest of the specialization binds, whichever is named
    // first.
    private val lazyMembers = "template<class T> struct PV { int c; PV<T*> next; };\n" +
        "template<class T> struct Mf { int f() { return BAD; } int g() { return 1; } int k; };\n" +
        "template<class T> struct Mc { Mc() { (void)BAD; } Mc(int) {} int k; };\n" +
        "template<class T> struct Mi { int s = BAD; int k; };\n" +
        "template<class T> struct Mn { void f() noexcept(BAD > 0) {} int g() { return 2; }\n" +
        "  int k; };\n"

    private fun assertMembersDropped(bad: String, vararg errors: String) {
        val decls = lazyMembers.replace("BAD", bad)
        val members = listOf("Mf" to "f", "Mc" to "Mc<T>", "Mi" to "new", "Mn" to "f")
        for (order in listOf("PV<int> *z; ALL", "ALL PV<int> *z;")) {
            val all = members.joinToString(" ") { (template, _) ->
                "$template<int> *${template.lowercase()};"
            }
            val user = order.replace("ALL", all)
            val out = generateBounded("$user Tm<float*> *ptr;", decls)
            assertPartial(out)
            for ((template, member) in members) {
                val symbol = "p::$template<int>::$member"
                val row =
                    out.drops.singleOrNull { it.symbol == symbol }
                        ?: error("$user: no $symbol in ${out.drops}")
                assertEquals(DiagnosticPhase.GENERATE, row.phase)
                assertTrue(
                    row.message.startsWith("does not compile in the wrapper: ") &&
                        errors.any { it in row.message },
                    "$user: ${row.message}"
                )
                assertTrue(row.location?.file?.endsWith("p.h") == true, "$user: $row")
                val binding = out.bindingOf("p::$template<int>")
                assertTrue("var k: Int" in binding, binding)
                assertTrue("var ${template.lowercase()}" in out.bindingOf("p::User"), user)
            }
            for (spec in listOf("p::Mf<int>", "p::Mn<int>")) {
                val binding = out.bindingOf(spec)
                assertTrue("fun g(" in binding && "fun f(" !in binding, binding)
            }
            // `Mc(int)` stays; `Mc()` and `Mi`'s implicit default constructor do not.
            assertTrue("p::Mc<int>(_arg_0)" in out.wrapper, out.wrapper)
            assertFalse("p::Mc<int>()" in out.wrapper || "p::Mi<int>()" in out.wrapper, out.wrapper)
        }
    }

    @Test
    fun a_member_ill_formed_for_its_arguments_drops_alone_in_either_order() =
        assertMembersDropped("T::foo()", "type 'int' cannot be used prior to '::'")

    // Clang reports `PV<int>`'s failure once, for the first use; the others are left ill-formed
    // by it, and drop with it.
    @Test
    fun a_member_needing_a_chain_growing_without_end_drops_alone_in_either_order() =
        assertMembersDropped(
            "sizeof(PV<T>)",
            "recursive template instantiation exceeded",
            "is left ill-formed by an error reported for another use"
        )

    // #383: a member needing another that is ill-formed drops too, whichever is instantiated
    // first: clang reports the error once, in the instantiation of `g` the first use started.
    @Test
    fun a_member_calling_an_ill_formed_one_drops_with_it_in_either_order() {
        val decls = "template<class T> struct Cf { int f() { return g(); }\n" +
            "  int g() { return T::foo(); } int k; };\n" +
            "template<class T> struct Cg { int g() { return T::foo(); }\n" +
            "  int f() { return g(); } int k; };\n"
        val out = generate("Cf<int> *cf; Cg<int> *cg; Tm<float*> *ptr;", decls)
        for (symbol in listOf("p::Cf<int>::f", "p::Cf<int>::g", "p::Cg<int>::f", "p::Cg<int>::g")) {
            assertTrue(out.drops.any { it.symbol == symbol }, "$symbol: ${out.drops}")
        }
        for (spec in listOf("p::Cf<int>", "p::Cg<int>")) {
            assertTrue("var k: Int" in out.bindingOf(spec), spec)
        }
    }

    // #383: every binding destroys what it allocates, so a destructor that does not compile drops
    // the specialization, in either order. A holder binds no destructor of its own (it is
    // implicit), but its implicit constructor destroys its member if it throws: clang
    // instantiates `~Hd` from where it defines it, which the wrapper's constructor uses, so that
    // constructor drops too.
    @Test
    fun an_ill_formed_destructor_drops_its_specialization_and_holder_in_either_order() {
        val decls = "template<class T> struct Hd { ~Hd() { T::foo(); } int k; };\n" +
            "template<class T> struct Hh { Hd<T> h; int k; };\n"
        val error = "does not compile in the wrapper: type 'int' cannot be used"
        for (user in listOf("Hd<int> *d; Hh<int> *h;", "Hh<int> *h; Hd<int> *d;")) {
            val out = generate("$user Tm<float*> *ptr;", decls)
            assertDropped(out, "p::Hd<int>", "d", DiagnosticPhase.GENERATE)
            val reason = out.drops.single { it.symbol == "p::Hd<int>" }.message
            assertTrue("~Hd<T>: $error" in reason, "$user: $reason")
            val constructor = out.drops.single { it.symbol == "p::Hh<int>::new" }.message
            assertTrue(error in constructor, "$user: $constructor")
            assertFalse("p::Hh<int>(" in out.wrapper, out.wrapper)
            assertTrue("var k: Int" in out.bindingOf("p::Hh<int>"))
        }
    }

    // #383: more members needing the failed `PV<int>` than the rounds a wrapper may fail: clang
    // reports the failure once, and every other use is left ill-formed by it, so all of them drop
    // in the same round. Members only pointing at it are well-formed, and bind.
    @Test
    fun every_member_needing_a_failed_specialization_drops_in_one_round() {
        val members = (0..MAX_FAILED_COMPILES).joinToString(" ") {
            "int f$it() { return sizeof(PV<T>); }"
        }
        val decls = "template<class T> struct PV { int c; PV<T*> next; };\n" +
            "template<class T> struct Dr { $members int k;\n" +
            "  int g() { PV<T>* q = nullptr; return q == nullptr; }\n" +
            "  int h() { return sizeof(PV<T>*); } };\n"
        val out = generateBounded("Dr<int> *d; Tm<float*> *ptr;", decls)
        for (i in 0..MAX_FAILED_COMPILES) {
            val row = out.drops.singleOrNull { it.symbol == "p::Dr<int>::f$i" }
                ?: error("no f$i in ${out.drops}")
            assertTrue(
                "recursive template instantiation exceeded" in row.message ||
                    "p::Dr<int>::f$i is left ill-formed by an error" in row.message,
                row.message
            )
        }
        val binding = out.bindingOf("p::Dr<int>")
        assertTrue("var k: Int" in binding && "fun g(" in binding && "fun h(" in binding, binding)
    }

    // #383: a chain too deep that branches (`BR<T>` holds two of the next level) is a tree of
    // 2^depth instantiations. The compile fails fast on the first, as clang makes it fatal; the
    // recovery must too, not explore the tree.
    @Test
    fun a_member_needing_a_branching_chain_drops_without_exploring_it() {
        val decls = "template<class T> struct W1 {}; template<class T> struct W2 {};\n" +
            "template<class T> struct BR { BR<W1<T>> a; BR<W2<T>> b; int c; };\n" +
            "template<class T> struct Ub { int f() { return sizeof(BR<T>); }\n" +
            "  int g() { return 1; } int k; };\n"
        val out = generateBounded("Ub<int> *u; Tm<float*> *ptr;", decls)
        val row = out.drops.singleOrNull { it.symbol == "p::Ub<int>::f" }
            ?: error("no f in ${out.drops}")
        assertTrue("recursive template instantiation exceeded" in row.message, row.message)
        val binding = out.bindingOf("p::Ub<int>")
        assertTrue("fun g(" in binding && "fun f(" !in binding, binding)
    }

    // #371: a chain that ends, but deeper than the parse's limit, is cut there too. Past the
    // limit clang falls back to the primary, so it drops with the limit as its reason rather
    // than binding the primary's members.
    @Test
    fun a_shrinking_chain_deeper_than_the_parse_limit_is_dropped_not_misbound() {
        val stars = "*".repeat(postParseTemplateDepth().toInt() + 8)
        val out = generateBounded("D<int$stars> *deep; Tm<float*> *ptr;")
        assertRecursionDropped(out, "p::D<int$stars>", "deep")
        val reason = out.drops.single { it.symbol == "p::D<int$stars>" }.message
        assertTrue("limit of ${postParseTemplateDepth()}" in reason, reason)
    }

    @Test
    fun a_partial_deriving_from_its_own_shrinking_template_still_binds() {
        val out = generate("D<int**> *dp; Tm<float*> *ptr;")
        assertPartial(out)
        assertTrue("var e: Int" in out.bindingOf("p::D<int**>"), out.bindingOf("p::D<int**>"))
        assertTrue("var dp" in out.bindingOf("p::User"), out.bindingOf("p::User"))
        assertFalse(out.drops.any { it.symbol?.startsWith("p::D<") == true }, "${out.drops}")
    }

    @Test
    fun a_specialization_used_before_its_partial_is_declared_still_binds_the_primary() {
        val out = generate("L<int*> *lp; W<int*> *wp; Tm<float*> *ptr;")
        assertPartial(out)
        val l = out.bindingOf("p::L<int*>")
        assertTrue("var l: Int" in l && "var m" !in l, l)
        val w = out.bindingOf("p::W<int*>")
        assertTrue("var k: Int" in w && "fun held(): L__Int_P?" in w, w)
        val user = out.bindingOf("p::User")
        assertTrue("var lp" in user && "var wp" in user, user)
        val bound = setOf("p::L<int*>", "p::W<int*>")
        assertFalse(out.drops.any { it.symbol in bound }, "${out.drops}")
    }

    // #359: `S<Inc>` is instantiated while `Inc` is incomplete, so the partial fails SFINAE
    // there and clang rightly picks the primary; deduction at the end of the TU would match
    // the partial. No recursion is involved, so `S<Inc>`, and `Y<int*>` holding it, bind,
    // whichever of `Y<int*>`'s fields comes first.
    @Test
    fun a_partial_that_failed_sfinae_at_the_point_of_instantiation_is_not_a_recursion() {
        for (fields in listOf("S<int> a; S<Inc> b;", "S<Inc> b; S<int> a;")) {
            val decls = "template<class T, class = void> struct S { int s; };\n" +
                "template<class T> struct S<T, decltype(void(sizeof(T)))> { int t; };\n" +
                "struct Inc;\n" +
                "struct Before { S<Inc> e; };\n" +
                "struct Inc { int i; };\n" +
                "template<class T> struct Y { int y; };\n" +
                "template<class T> struct Y<T*> { $fields int k; };\n"
            val out = generate("S<Inc> *sp; Y<int*> *yp; Tm<float*> *ptr;", decls)
            assertPartial(out)
            val s = out.bindingOf("p::S<p::Inc>")
            assertTrue("var s: Int" in s && "var t" !in s, s)
            assertTrue("var k: Int" in out.bindingOf("p::Y<int*>"), out.bindingOf("p::Y<int*>"))
            val user = out.bindingOf("p::User")
            assertTrue("var sp" in user && "var yp" in user, user)
            val bound = setOf("p::S<p::Inc>", "p::Y<int*>")
            assertFalse(out.drops.any { it.symbol in bound }, "${out.drops}")
        }
    }

    // #366: a valid partial-built specialization holding a SFINAE-at-POI instance is no chain
    // link either: `SL<int>`'s partial names `SL<Inc>` literally, `S<Holder>`'s and
    // `SB<AdlHolder>`'s hold it through a plain struct. All of them bind, and so do the types
    // holding them, whether the header instantiates the holder (`Uses`) or only points at it.
    @Test
    fun a_partial_holding_a_sfinae_at_poi_instance_is_not_a_recursion() {
        val decls = "struct Inc;\n" +
            "template<class T, class = void> struct S { T *p; };\n" +
            "template<class T> struct S<T, decltype(void(sizeof(T)))> { T held; int t; };\n" +
            "template<class T, class = void> struct SL { int l; };\n" +
            "template<class T> struct SL<T, decltype(void(sizeof(T)))> { SL<Inc> lit; };\n" +
            "template<class T, class = void> struct SB { int b; };\n" +
            "template<class T> struct SB<T, decltype(void(f(T())))> { T held; };\n" +
            "struct Adl { int a; };\n" +
            "struct Before { S<Inc> e; SB<Adl> ae; };\n" +
            "struct Inc { int i; };\n" +
            "void f(Adl);\n" +
            "struct Holder { S<Inc> h; };\n" +
            "struct AdlHolder { SB<Adl> h; };\n" +
            "void f(AdlHolder);\n" +
            "struct Uses { S<Holder> u; SB<AdlHolder> au; };\n"
        val users = listOf(
            "S<Holder> *hp; SB<AdlHolder> *ap; SL<int> *lp; Before *bp;",
            "Uses *up; SL<int> *lp; Before *bp;"
        )
        for (user in users) {
            val out = generate("$user Tm<float*> *ptr;", decls)
            assertPartial(out)
            val bound = listOf(
                "p::S<p::Inc>", "p::S<p::Holder>", "p::Holder", "p::SB<p::Adl>",
                "p::SB<p::AdlHolder>", "p::AdlHolder", "p::SL<int>", "p::SL<p::Inc>", "p::Before"
            ) + if ("Uses" in user) listOf("p::Uses") else emptyList()
            bound.forEach(out::bindingOf)
            assertTrue("var t: Int" in out.bindingOf("p::S<p::Holder>"))
            assertTrue("var l: Int" in out.bindingOf("p::SL<p::Inc>"))
            assertFalse(out.drops.any { it.symbol in bound }, "${out.drops}")
        }
    }

    // #358: `M<int*>` matches `M<T*>`, but it is named only by `M<int**>`'s field `inner`, a
    // dependent `M<T>` in the partial the walk read, so it bound the primary's `m`.
    @Test
    fun a_specialization_named_only_inside_another_specialization_binds_its_partial() {
        val out = generate("M<int**> *mp; Tm<float*> *ptr;")
        assertPartial(out)
        for (spec in listOf("p::M<int**>", "p::M<int*>")) {
            val m = out.bindingOf(spec)
            assertTrue("var k: Int" in m && "var m" !in m, m)
        }
        assertTrue("var m: Int" in out.bindingOf("p::M<int>"), out.bindingOf("p::M<int>"))
        assertTrue("var mp" in out.bindingOf("p::User"), out.bindingOf("p::User"))
        assertFalse(out.drops.any { it.symbol?.startsWith("p::M<") == true }, "${out.drops}")
    }

    // The primary's pattern is as dependent: `N<int>`'s `held` names `M<int*>` only once
    // substituted.
    @Test
    fun a_specialization_named_only_inside_a_primary_instantiation_binds_its_partial() {
        val out = generate("N<int> nv; Tm<float*> *ptr;")
        assertPartial(out)
        val m = out.bindingOf("p::M<int*>")
        assertTrue("var k: Int" in m && "var m" !in m, m)
        assertTrue("var n: Int" in out.bindingOf("p::N<int>"), out.bindingOf("p::N<int>"))
    }

    // #362: `N<int>` is reached only through a pointer, and `N` has no partials, so clang never
    // instantiated it and its `held` never named `M<int*>`, which bound the primary's `m`.
    @Test
    fun a_specialization_named_inside_a_pointer_only_instantiation_binds_its_partial() {
        val out = generate("N<int> *np; Tm<float*> *ptr;")
        assertPartial(out)
        val m = out.bindingOf("p::M<int*>")
        assertTrue("var k: Int" in m && "inner" in m && "var m" !in m, m)
        assertTrue("var n: Int" in out.bindingOf("p::N<int>"), out.bindingOf("p::N<int>"))
    }

    // #362: clang never completes `X<int*>` when the partial names it only in a signature or a
    // member typedef, yet the resolver binds it from either.
    @Test
    fun a_specialization_named_in_a_signature_or_typedef_of_another_binds_its_partial() {
        for (member in listOf("X<T> *get();", "typedef X<T> inner_t;", "void set(X<T> &x);")) {
            val decls = "template<class T> struct X { int m; };\n" +
                "template<class T> struct X<T*> { $member int k; };\n"
            val out = generate("X<int**> *xp; Tm<float*> *ptr;", decls)
            assertPartial(out)
            for (spec in listOf("p::X<int**>", "p::X<int*>")) {
                val x = out.bindingOf(spec)
                assertTrue("var k: Int" in x && "var m" !in x, x)
            }
        }
    }

    // Completing `V<NP>` after the parse passes a non-POD `NP` to a C variadic, so clang declares
    // `__builtin_trap` for the call it turns into a trap, on the translation unit's scope, which
    // the finished parse had freed.
    @Test
    fun an_instantiation_declaring_a_builtin_after_the_parse_completes() {
        val decls = "struct NP { NP(const NP &); ~NP(); int i; };\n" +
            "template<class T> struct V {\n" +
            "  static char f(...); typedef decltype(f(*(T *)0)) t; int z;\n" +
            "};\n"
        val out = generate("V<NP> *np; Tm<float*> *ptr;", decls)
        assertPartial(out)
        assertTrue("var z: Int" in out.bindingOf("p::V<p::NP>"), out.bindingOf("p::V<p::NP>"))
    }

    // Reading an instantiation's signatures meets each parameter of an expanded pack, all under
    // the pack's one name.
    @Test
    fun an_instantiation_with_an_expanded_parameter_pack_is_read() {
        val decls = "template<class... Ts> struct Pk {\n" +
            "  Pk(Ts &&...ts); void set(Ts... ts); int z;\n" +
            "};\n"
        val out = generate("Pk<int, long> *pk; Tm<float*> *ptr;", decls)
        assertPartial(out)
        assertTrue("var pk" in out.bindingOf("p::User"), out.bindingOf("p::User"))
    }

    // Completing a specialization an instantiation's members name need not terminate:
    // `G<int>`'s `next` names `G<int*>`, whose `next` names `G<int**>`, and so on. Attaching
    // stops expanding where a specialization grows from one it was reached through. (`G<int>`
    // is reached outside the allow-list; the resolver's own bound on the same chain is #363's,
    // below.)
    @Test
    fun a_template_whose_members_name_its_own_growing_specialization_terminates() {
        val members = listOf(
            "G<T*> *next();",
            "G<T*> next();",
            "G<T*> *next;",
            "void take(G<T*> &g);",
            "typedef G<T*> next_t;"
        )
        for (next in members) {
            val decls = "template<class T> struct G { $next int g; };\n" +
                "template<class T> struct G<T&> { int r; };\n" +
                "struct Other { G<int> *gp; int x; };\n"
            val out = generate("Tm<float*> *ptr;", decls)
            assertPartial(out)
            assertStoppedByGrowth(out.drops)
        }
    }

    // The chain stopped where it grew, not at the depth backstop.
    private fun assertStoppedByGrowth(drops: List<Diagnostic>) {
        val deep = drops.filter { "chain too deep" in it.message }
        assertTrue(deep.isEmpty(), "$deep")
    }

    // #363: binding `G<int>` binds its `next`, which names `G<int*>`, whose `next` names
    // `G<int**>`, and so on without end. INCLUDE_MISSING stops where `G` re-enters from the same
    // pattern with arguments grown from an outer `G`'s: `G<int*>` is ledgered and the members
    // naming it drop, while `G<int>` keeps the rest.
    private fun assertGrowthCut(out: Output, cut: String, grownFrom: String) {
        assertPartial(out)
        assertFalse(out.kotlin.values.any { "@krapper.CppBinding(\"$cut\")" in it })
        val reason = out.drops.single { it.symbol == cut }.message
        assertTrue("arguments grow from $grownFrom" in reason, reason)
        assertTrue("instantiate $cut explicitly" in reason, reason)
    }

    @Test
    fun a_member_naming_its_own_growing_template_is_cut_and_ledgered() {
        for (next in listOf("G<T*> *next();", "G<T*> next();", "G<T*> *next;")) {
            val decls = "template<class T> struct G { $next int g; };\n" +
                "template<class T> struct G<T&> { int r; };\n"
            val out = generate("G<int> *gp; Tm<float*> *ptr;", decls)
            assertGrowthCut(out, "p::G<int*>", "p::G<int>")
            val g = out.bindingOf("p::G<int>")
            assertTrue("var g: Int" in g && "next" !in g, g)
            assertTrue("var gp" in out.bindingOf("p::User"), out.bindingOf("p::User"))
        }
    }

    // The cut holds only on the path it was met on: named directly as well, `G<int*>` binds
    // and `G<int>` keeps `next`, whichever of the two the header names first. The chain stops
    // one further on, at `G<int**>`.
    @Test
    fun a_cut_specialization_named_directly_too_binds_in_either_order() {
        val decls = "template<class T> struct G { G<T*> *next(); int g; };\n"
        val outputs = listOf("G<int> *gp; G<int*> *gp2;", "G<int*> *gp2; G<int> *gp;")
            .map { generate("$it Tm<float*> *ptr;", decls) }
        for (out in outputs) {
            assertGrowthCut(out, "p::G<int**>", "p::G<int*>")
            assertTrue("fun next(" in out.bindingOf("p::G<int>"), out.bindingOf("p::G<int>"))
            assertFalse("fun next(" in out.bindingOf("p::G<int*>"), out.bindingOf("p::G<int*>"))
            assertFalse(out.drops.any { it.symbol == "p::G<int*>" }, "${out.drops}")
        }
        assertSameBindings(outputs, "p::G<int>", "p::G<int*>")
    }

    // #367: two paths meet below the requested class. Reached through `G<int>` first, `J<int>`'s
    // `G<int*>` grows from `G<int>` on that path; but `b` reaches `J<int>` directly, and from
    // there `G<int*>` grows from nothing. So `G<int*>` binds, whichever member comes first, and
    // the cuts are where every path grows: `J<int*>` and `G<int**>`.
    @Test
    fun paths_meeting_below_the_requested_class_bind_the_same_in_either_order() {
        val decls = "template<class T> struct J;\n" +
            "template<class T> struct G { J<T> *h(); G<T*> *next(); int g; };\n" +
            "template<class T> struct J { G<T*> *gg(); int hh; };\n"
        val outputs = listOf("G<int> *a; J<int> *b;", "J<int> *b; G<int> *a;")
            .map { generate("$it Tm<float*> *ptr;", decls) }
        for (out in outputs) {
            assertGrowthCut(out, "p::G<int**>", "p::G<int*>")
            assertGrowthCut(out, "p::J<int*>", "p::J<int>")
            assertTrue("fun next(" in out.bindingOf("p::G<int>"), out.bindingOf("p::G<int>"))
            assertTrue("fun gg(" in out.bindingOf("p::J<int>"), out.bindingOf("p::J<int>"))
        }
        assertSameBindings(outputs, "p::G<int>", "p::J<int>", "p::G<int*>")
    }

    // #367: the same over a cycle through three templates, named at four depths. Each order
    // here gave a different output when each class was expanded on its first path only.
    @Test
    fun a_cycle_named_at_several_depths_binds_the_same_in_any_order() {
        val decls = "template<class T> struct CB; template<class T> struct CD;\n" +
            "template<class T> struct CA { CB<T*> *b(); int a; };\n" +
            "template<class T> struct CB { CD<T*> *d(); int bb; };\n" +
            "template<class T> struct CD { CA<T*> *a(); CB<T**> *b2(); int dd; };\n"
        val (r1, r2, r3, r4) =
            listOf("CA<int> *r1;", "CB<int*> *r2;", "CD<int**> *r3;", "CA<int***> *r4;")
        val outputs = listOf("$r1 $r4 $r2 $r3", "$r3 $r1 $r4 $r2", "$r2 $r1 $r4 $r3")
            .map { generate("$it Tm<float*> *ptr;", decls) }
        for (out in outputs) {
            assertGrowthCut(out, "p::CA<int******>", "p::CA<int***>")
            assertGrowthCut(out, "p::CB<int*******>", "p::CB<int****>")
        }
        assertSameBindings(
            outputs,
            "p::CA<int>",
            "p::CB<int*>",
            "p::CD<int**>",
            "p::CA<int***>",
            "p::CB<int****>",
            "p::CD<int*****>"
        )
    }

    // #367: `K` names `G<int*>` on a path free of `G`, but only past `Inc`, which drops the member
    // before `G<int*>` is reached. That path binds nothing, so the cut stands, and the search for
    // another one finishes.
    @Test
    fun a_member_that_drops_before_naming_a_cut_does_not_bind_it() {
        val decls = "struct Inc;\n" +
            "template<class A, class B> struct Pr { int z; };\n" +
            "template<class T> struct G { G<T*> *next(); int g; };\n" +
            "struct K { Pr<Inc, G<int*> > *both(); int k; };\n"
        val out = generate("G<int> *a; K *b; Tm<float*> *ptr;", decls)
        assertGrowthCut(out, "p::G<int*>", "p::G<int>")
        assertTrue("fun both(" !in out.bindingOf("p::K"), out.bindingOf("p::K"))
    }

    // #367: a chain of 20 diamonds. Each `Dn` reaches the next through a growing `Ds<int>` or a
    // plain `Dp`, so a search carrying every `Ds<int>` it passed meets each `Dn` under 2^i sets of
    // them. Nothing past a `Dn` grows from an earlier `Ds` without passing that `Ds` again, so none
    // of them matters there, and the search is linear, with the chain's end naming its start or not.
    @Test
    fun a_chain_of_diamonds_through_growing_templates_resolves_promptly() {
        assertDiamondChain(end = "int end;")
    }

    @Test
    fun a_cyclic_chain_of_diamonds_through_growing_templates_resolves_promptly() {
        assertDiamondChain(end = "Dn1 *first(); int end;")
    }

    private fun assertDiamondChain(end: String, links: Int = 20) {
        val out = diamondChain(end, links)
        for (i in 1..links) {
            assertGrowthCut(out, "p::Ds$i<int*>", "p::Ds$i<int>")
            assertTrue("fun n(" in out.bindingOf("p::Dp$i"), out.bindingOf("p::Dp$i"))
        }
    }

    // #373: a chain of diamonds whose end names each grown `A<int*>` directly, so every `A<int>`
    // above it can still stop a path there. Searched through `A` before `B`, the end is met under
    // all 2^n sets of them. Past its budget the run fails naming the cuts it left undecided,
    // instead of hanging or binding them by guess. (#376) The cuts are named once, in the
    // diagnostic, not again in the failure.
    @Test
    fun a_growth_search_past_its_budget_fails_naming_the_undecided_cuts() {
        val links = 16
        val decls = (1..links + 1).joinToString("") { "struct N$it; struct B$it; " } + "\n" +
            (1..links).joinToString("") { i ->
                "template<class T> struct A$i { N${i + 1} *n(); A$i<T*> *g(); int s; };\n" +
                    "struct N$i { A$i<int> *a(); B$i *b(); int n; };\n" +
                    "struct B$i { N${i + 1} *n(); int p; };\n"
            } + "struct N${links + 1} { " +
            (1..links).joinToString(" ") { "A$it<int*> *x$it();" } + " };\n" +
            "struct User { N1 *chain; int k; };\n"
        val logged = CapturingLogger()
        val failure = assertFails { runAlone(decls, write = false, logger = logged) }
        val error = logged.diagnostics.single { it.severity == Severity.ERROR }
        assertEquals(DiagnosticPhase.RESOLVE, error.phase)
        assertEquals("p::A1<int*>", error.symbol)
        assertTrue("budget of 1000000 steps" in error.message, error.message)
        assertTrue("could not decide whether p::A1<int*>, " in error.message, error.message)
        val message = failure.message.orEmpty()
        assertTrue("budget of 1000000 steps" in message, message)
        assertFalse("p::A1<int*>" in message, message)
    }

    private class CapturingLogger : RemoteLogger {
        val diagnostics = mutableListOf<Diagnostic>()
        override suspend fun e(message: String) = Unit
        override suspend fun i(message: String) = Unit
        override suspend fun w(message: String) = Unit
        override suspend fun diagnostics(batch: List<Diagnostic>) {
            diagnostics += batch
        }
    }

    private fun diamondChain(end: String, links: Int): Output {
        val decls = (1..links + 1).joinToString("") { "struct Dn$it; struct Dp$it; " } + "\n" +
            (1..links).joinToString("") { i ->
                "template<class T> struct Ds$i { Dn${i + 1} *n(); Ds$i<T*> *g(); int s; };\n" +
                    "struct Dn$i { Ds$i<int> *a(); Dp$i *b(); int n; };\n" +
                    "struct Dp$i { Dn${i + 1} *n(); int p; };\n"
            } + "struct Dn${links + 1} { $end };\n"
        return generate("Dn1 *chain; Tm<float*> *ptr;", decls)
    }

    private fun assertSameBindings(outputs: List<Output>, vararg specs: String) {
        val first = outputs.first()
        for (out in outputs.drop(1)) {
            for (spec in specs) assertEquals(first.bindingOf(spec), out.bindingOf(spec), spec)
            assertEquals(
                first.drops.map { it.symbol to it.message }.toSet(),
                out.drops.map { it.symbol to it.message }.toSet()
            )
        }
    }

    @Test
    fun templates_naming_each_other_with_growing_arguments_are_cut_and_ledgered() {
        val decls = "template<class T> struct GB;\n" +
            "template<class T> struct GA { GB<T*> *b(); int a; };\n" +
            "template<class T> struct GB { GA<T*> *a(); int bb; };\n"
        val out = generate("GA<int> *ga; Tm<float*> *ptr;", decls)
        assertGrowthCut(out, "p::GA<int**>", "p::GA<int>")
        assertTrue("fun b(" in out.bindingOf("p::GA<int>"), out.bindingOf("p::GA<int>"))
        val gb = out.bindingOf("p::GB<int*>")
        assertTrue("var bb: Int" in gb && "fun a(" !in gb, gb)
    }

    // The same closure through a by-value field: `P<int>`'s `next` names `P<int*>`, and so on.
    // Resolving now finishes, and clang cannot complete `P<int>` within the parse's depth limit,
    // so (#368) it drops at parse with the limit as its reason, `User::x` with it, before the
    // wrapper's compile could fail on it.
    @Test
    fun a_field_holding_its_own_growing_template_by_value_is_dropped_as_too_deep() {
        val drops = runAlone(
            "template<class T> struct C { int c; };\n" +
                "template<class T> struct C<T*> { int d; };\n" +
                "template<class T> struct P { C<T*> c; P<T*> next; };\n" +
                "struct User { P<int> *x; int k; };\n"
        )
        val spec = drops.single { it.symbol == "p::P<int>" }
        assertEquals(DiagnosticPhase.PARSE, spec.phase)
        val expected = "template recursion too deep: completing p::P<int> reaches the parse's " +
            "recursion depth limit of ${postParseTemplateDepth()}"
        assertTrue(expected in spec.message, spec.message)
        assertTrue(drops.any { it.symbol == "x: p::P<int>*" }, "$drops")
    }

    // Runs [decls] alone (the fixture's deliberately broken templates left out) under
    // [policy]: INCLUDE_MISSING expands `p::User`, any other policy binds everything. Returns
    // the drop ledger when [write] generates.
    private fun runAlone(
        decls: String,
        policy: ReferencePolicy = ReferencePolicy.INCLUDE_MISSING,
        write: Boolean = true,
        logger: RemoteLogger = StdOutLogger
    ): List<Diagnostic> = runBlocking {
        val dir = File.createTempDir("krapper_pointer_specialization")
        Log.loggerImpl = logger
        try {
            val headerFile = File(dir, "p.h").also {
                it.writeText("#pragma once\nnamespace p {\n$decls}\n")
            }
            val service = KrapperServiceImpl()
            service.setConfig(
                KrapperConfig(
                    pkg = "p",
                    compiler = "clang++",
                    moduleName = "P",
                    errorPolicy = ErrorPolicy.LOG,
                    referencePolicy = policy,
                    debug = false
                )
            )
            val indexed = service.index(IndexRequest(listOf(headerFile.path), emptyList()))
            indexed.filterAndResolve(
                if (policy == ReferencePolicy.INCLUDE_MISSING) {
                    AllowListFilter(listOf("p::User"))
                } else {
                    DefaultFilter
                }
            )
            if (!write) return@runBlocking emptyList()
            val out = File(dir, "out")
            indexed.writeTo(out.path)
            val index = File(out, BindingIndex.FILE_NAME).readText()
            Json.decodeFromString(BindingIndex.serializer(), index).drops
        } finally {
            Log.loggerImpl = StdOutLogger
            dir.rmR()
        }
    }

    // #362: growth `growsFrom` must see however the arguments grow: a pack gaining an argument,
    // or a function pointer nesting the last one. Each finishes in the default policy as well as
    // INCLUDE_MISSING.
    @Test
    fun a_template_growing_its_arity_or_a_function_pointer_terminates() {
        val growing = listOf(
            "template<class... Ts> struct G { G<int, Ts...> *next(); int g; };\n" +
                "struct User { G<int> *gp; int x; };\n",
            "template<class T> struct F { F<void(*)(T)> *next(); int f; };\n" +
                "struct User { F<int> *fp; int x; };\n"
        )
        val policies = listOf(ReferencePolicy.IGNORE_MISSING, ReferencePolicy.INCLUDE_MISSING)
        for (decls in growing) {
            for (policy in policies) assertStoppedByGrowth(runAlone(decls, policy))
        }
    }

    // #362: the backstop should `growsFrom` miss a chain. Past the depth limit a specialization
    // is dropped and ledgered at parse instead of read; `Q2<int*>` is two below `Q2<int***>`.
    @Test
    fun a_specialization_past_the_depth_limit_is_dropped_and_ledgered() {
        val decls = "template<class T> struct Q2 { int q; };\n" +
            "template<class T> struct Q2<T*> { Q2<T> *down(); int k; };\n"
        val out = generate("Q2<int***> *qp; Tm<float*> *ptr;", decls, maxSpecializationDepth = 2)
        assertPartial(out)
        val row = out.drops.single { it.symbol == "p::Q2<int*>" }
        assertEquals(DiagnosticPhase.PARSE, row.phase)
        assertTrue("specialization chain too deep" in row.message, row.message)
        assertTrue("var k: Int" in out.bindingOf("p::Q2<int**>"), out.bindingOf("p::Q2<int**>"))
    }

    // #362: the expansion stops at `GP<int**>`, but still attaches it to the partial it is
    // built from, so the resolver sees it grow from `GP<int*>` in the same pattern and cuts it,
    // rather than binding the primary's `g`.
    @Test
    fun a_growing_partial_chain_is_cut_in_its_own_pattern() {
        val decls = "template<class T> struct GP { int g; };\n" +
            "template<class T> struct GP<T*> { GP<T**> *next(); int k; };\n"
        val out = generate("GP<int*> *gp; Tm<float*> *ptr;", decls)
        assertGrowthCut(out, "p::GP<int**>", "p::GP<int*>")
        assertStoppedByGrowth(out.drops)
        val gp = out.bindingOf("p::GP<int*>")
        assertTrue("var k: Int" in gp && "next" !in gp, gp)
    }

    // `F<int*>` is named by `F<int>`'s `up` with a grown argument, but it binds the partial, not
    // the primary `F<int>` is bound from: the chain ends there and binds whole.
    @Test
    fun a_growing_chain_that_ends_in_another_pattern_binds_fully() {
        val decls = "template<class T> struct F { F<T*> *up(); int f; };\n" +
            "template<class T> struct F<T*> { int fp; };\n"
        val out = generate("F<int> *fp; F<int*> held; Tm<float*> *ptr;", decls)
        assertPartial(out)
        assertTrue("fun up(" in out.bindingOf("p::F<int>"), out.bindingOf("p::F<int>"))
        val partial = out.bindingOf("p::F<int*>")
        assertTrue("var fp: Int" in partial && "var f:" !in partial, partial)
        assertFalse(out.drops.any { it.symbol?.startsWith("p::F<") == true }, "${out.drops}")
    }

    // `D<int*>` is `D<int**>`'s base, so clang completed it from `D<T*>`.
    @Test
    fun a_shrinking_partial_base_binds_its_partial() {
        val d = generate("D<int**> *dp; Tm<float*> *ptr;").bindingOf("p::D<int*>")
        assertTrue("var e: Int" in d, d)
    }
}

/** #371: how long the parse of a growing chain may take before the test process is ended. */
private const val STALL_BOUND_SECONDS = 60u

// How a namespaced template's row for having no facade begins (#438).
private const val NAMESPACED_FACADE = "template facade dropped: namespaced"
