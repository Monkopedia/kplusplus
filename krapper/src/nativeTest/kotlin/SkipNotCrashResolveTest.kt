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
import com.monkopedia.krapper.BindingIndex
import com.monkopedia.krapper.DiagnosticPhase
import com.monkopedia.krapper.ErrorPolicy
import com.monkopedia.krapper.IndexRequest
import com.monkopedia.krapper.InstantiationRequest
import com.monkopedia.krapper.KrapperConfig
import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.Severity
import com.monkopedia.krapper.generator.codegen.File
import com.monkopedia.krapper.generator.model.MethodType
import com.monkopedia.krapper.generator.model.WrappedArgument
import com.monkopedia.krapper.generator.model.WrappedClass
import com.monkopedia.krapper.generator.model.WrappedConstructor
import com.monkopedia.krapper.generator.model.WrappedElement
import com.monkopedia.krapper.generator.model.WrappedField
import com.monkopedia.krapper.generator.model.WrappedMethod
import com.monkopedia.krapper.generator.model.WrappedNamespace
import com.monkopedia.krapper.generator.model.WrappedTU
import com.monkopedia.krapper.generator.model.WrappedTemplate
import com.monkopedia.krapper.generator.model.WrappedTemplateParam
import com.monkopedia.krapper.generator.model.WrappedTypedef
import com.monkopedia.krapper.generator.model.type.WrappedTemplateRef
import com.monkopedia.krapper.generator.model.type.WrappedTemplateType
import com.monkopedia.krapper.generator.model.type.WrappedType
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedClass
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

/**
 * Skip-not-crash at the SURVIVING boundary (issue #89).
 *
 * The original [SkipNotCrashTest] drove the core invariant — "an unmodelable shape is
 * DROPPED + logged, it does not crash the run" — by parsing an inline C++ header through
 * the in-process libclang reducer that the self-hosting flip (B5, #88) deleted. That parse
 * path is gone, so the test can't be ported as-is. The invariant itself is unchanged and
 * now lives on the self-hosted pipeline: a [WrappedElement] model (whatever produced it —
 * the Clang C++ AST front-end in production, a hand-built model here) flows through
 * resolve+codegen, and any element it can't model must be dropped through the central
 * [ResolveContext.notifyFailed] choke point into the [DropLedger] rather than throwing.
 *
 * These tests build the model directly (no parse) and exercise exactly that resolve-phase
 * skip-not-crash contract:
 *   - an unresolvable return type drops the offending method while its bindable siblings
 *     still resolve, and the drop is ledgered WITH A REASON (RESOLVE phase),
 *   - a fully-bindable class drops nothing (the ledger does not false-positive), and
 *   - a const/non-const accessor pair de-dups to the const half (DEDUP phase), ledgered.
 */
class SkipNotCrashResolveTest {

    private fun intType() = WrappedType("int")

    /** A namespaced class wired into a fresh [WrappedTU], ready for resolve. */
    private fun classInTu(
        name: String,
        type: WrappedType? = null,
        build: WrappedClass.() -> Unit
    ): Pair<WrappedTU, WrappedClass> {
        val tu = WrappedTU()
        val ns = WrappedNamespace("Skip").also {
            tu.addChild(it)
            it.parent = tu
        }
        val cls = WrappedClass(name, specifiedType = type).also {
            ns.addChild(it)
            it.parent = ns
            it.build()
        }
        return tu to cls
    }

    private fun method(name: String, returnType: WrappedType, isConst: Boolean = false) =
        WrappedMethod(name, returnType, MethodType.METHOD).also { it.isConst = isConst }

    // The run [resolve] last executed under. Its ledger is what the assertions below read:
    // since brick B4 the ledger is per-run state owned by the run, not a process global that
    // has to be reset first.
    private var testRun = KrapperRun(GenerationContext())

    /**
     * Install a fresh [KrapperRun] (as `IndexedServiceImpl` does for every service call),
     * then run the real `findClasses { defaultFilter() }.resolveAll(...)` path over [tu]
     * under [policy] — the exact resolve the self-hosted CLI runs, minus the parse front-end.
     */
    private fun resolve(
        tu: WrappedTU,
        policy: ReferencePolicy = ReferencePolicy.IGNORE_MISSING
    ): List<ResolvedClass> = runBlocking {
        testRun = KrapperRun(GenerationContext())
        KrapperRun.using(testRun) {
            val resolver = ParsedResolver(tu)
            resolver.findClasses { defaultFilter() }
                .resolveAll(resolver, policy)
                .filterIsInstance<ResolvedClass>()
        }
    }

    private fun ResolvedClass.methodNames() =
        children.filterIsInstance<ResolvedMethod>().map { it.name }

    // The core invariant: a method whose return type cannot be resolved (under
    // IGNORE_MISSING) is DROPPED, not fatal. The class still binds with its resolvable
    // members; the unmodelable method is gone; and the central notifyFailed choke point
    // ledgers it as a RESOLVE-phase drop with a non-blank reason — so a consumer can tell
    // "the generator dropped bad()" from "the model never had it".
    @Test
    fun unresolvable_return_type_drops_the_method_not_the_run() {
        val (tu, _) = classInTu("Widget") {
            addChild(method("value", intType(), isConst = true))
            // Skip::Missing is declared nowhere — its return type can't resolve.
            addChild(method("bad", WrappedType("Skip::Missing")))
        }
        val resolved = resolve(tu)

        val widget = resolved.single { it.name == "Widget" }
        assertTrue(
            "value" in widget.methodNames(),
            "the bindable method must still resolve: ${widget.methodNames()}"
        )
        assertFalse(
            "bad" in widget.methodNames(),
            "the unmodelable method must be dropped: ${widget.methodNames()}"
        )
        val drop = testRun.drops.drops.firstOrNull { it.symbol == "Skip::Widget::bad" }
        assertTrue(
            drop != null && drop.phase == DropPhase.RESOLVE,
            "the dropped method must be ledgered as a RESOLVE drop: ${testRun.drops.drops}"
        )
        assertTrue(
            drop.reason.isNotBlank(),
            "every drop must carry a reason: $drop"
        )
        // #196: a generic resolve failure is a real modeling gap, not a by-design drop —
        // it must stay at the default WARNING severity so it competes for (and wins) the
        // capped warning budget, unlike the structurally-expected DEDUP case below.
        assertEquals(
            Severity.WARNING,
            drop.severity,
            "a RESOLVE drop must default to WARNING: $drop"
        )
        // hasDrops() is exactly the predicate the opt-in --fail-on-drop gate reads
        // (IndexedServiceImpl.reportDrops): a dropped symbol makes it true.
        assertTrue(
            testRun.drops.hasDrops(),
            "a dropped symbol must make --fail-on-drop's hasDrops() gate fire"
        )
    }

    // #441: a member's RESOLVE row is named `$type::member` under its class, as DEDUP rows are,
    // so a row on a specialization says which one lost it; a parameter's row is named under its
    // method. The type that failed, once spelled in the member's own symbol, is in the reason.
    @Test
    fun member_resolve_rows_are_named_under_their_class_type() {
        val missing = WrappedType("Skip::Missing")
        resolveBoxOfInt {
            addChild(method("size", intType()))
            addChild(method("bad", missing))
            addChild(voidMethod("take", missing))
            addChild(WrappedField("held", missing))
        }

        assertEquals(
            listOf(
                "Skip::Box<int>::bad" to "Couldn't resolve return: Skip::Missing",
                "Skip::Box<int>::take(v)" to "Missing type Skip::Missing",
                "Skip::Box<int>::take" to "Method failed from argument v: Skip::Missing",
                "Skip::Box<int>::held" to "Field type: Skip::Missing"
            ),
            testRun.drops.drops.filter { it.phase == DropPhase.RESOLVE }
                .map { it.symbol to it.reason }
        )
    }

    // The ledger does not false-positive: a fully-bindable class drops nothing.
    @Test
    fun fully_bindable_class_records_no_drops() {
        val (tu, _) = classInTu("Clean") {
            addChild(method("value", intType(), isConst = true))
            addChild(
                method("scaled", intType()).also {
                    it.addChild(WrappedArgument("scale", intType()))
                }
            )
        }
        val resolved = resolve(tu)

        assertTrue(
            "value" in resolved.single { it.name == "Clean" }.methodNames(),
            "the bindable class must resolve its members"
        )
        assertEquals(
            emptyList(),
            testRun.drops.drops,
            "a fully-bindable class must drop nothing: ${testRun.drops.drops}"
        )
        assertFalse(
            testRun.drops.hasDrops(),
            "a clean run must leave --fail-on-drop's hasDrops() gate false"
        )
    }

    // The DEDUP skip path: a class declaring both a `const` and a non-`const` overload of
    // the same accessor (same name + params) is the read-only/mutable halves of ONE logical
    // accessor. The dedup keeps the const half and drops the non-const one, ledgering the
    // drop as a DEDUP-phase record — another skip-not-crash decision that must be visible.
    @Test
    fun const_overload_duplicate_is_deduped_and_ledgered() {
        val (tu, _) = classInTu("Accessor") {
            addChild(method("get", intType(), isConst = false))
            addChild(method("get", intType(), isConst = true))
        }
        val resolved = resolve(tu)

        val accessor = resolved.single { it.name == "Accessor" }
        assertEquals(
            listOf("get"),
            accessor.methodNames().filter { it == "get" || it == "_get" },
            "the const/non-const pair must collapse to ONE `get`: ${accessor.methodNames()}"
        )
        val dedup = testRun.drops.drops.firstOrNull { it.phase == DropPhase.DEDUP }
        assertTrue(
            dedup != null && "get" in dedup.symbol,
            "the deduped non-const overload must be ledgered as a DEDUP drop: ${testRun.drops.drops}"
        )
        // #196: DEDUP is structurally expected by construction — the const half is always
        // kept, so there is never a missing binding to act on. It is reported at INFO so it
        // does not crowd the capped WARNING budget out with by-design, non-actionable drops.
        assertEquals(
            Severity.INFO,
            dedup.severity,
            "a DEDUP drop must be demoted to INFO: $dedup"
        )
        // The full drop is still in the ledger (nothing hidden) and still turns into a
        // Diagnostic the service channel reports — only its severity changed.
        val diagnostic = testRun.drops.diagnostics().single { it.symbol == dedup.symbol }
        assertEquals(Severity.INFO, diagnostic.severity)
    }

    // #408: the DEDUP row names the class by its type. A specialization's own name is its
    // template's, so the row said `Box::get` for `Skip::Box<int>`, and a plain class's row
    // dropped its namespace.
    @Test
    fun const_overload_dedup_row_names_the_class_by_its_type() {
        val cases = listOf(
            Triple("Box", WrappedType("Skip::Box<int>"), "Skip::Box<int>::get"),
            Triple("Accessor", null, "Skip::Accessor::get")
        )
        for ((name, type, symbol) in cases) {
            val (tu, _) = classInTu(name, type) {
                addChild(method("get", intType(), isConst = false))
                addChild(method("get", intType(), isConst = true))
            }
            resolve(tu)
            assertEquals(
                listOf(symbol),
                testRun.drops.drops.filter { it.phase == DropPhase.DEDUP }.map { it.symbol }
            )
        }
    }

    // #428: the const half is kept only if it resolves. When it cannot, the non-const half
    // binds instead, and no DEDUP row claims a const half was kept. The resolvable case is the
    // control: the const half (returning `long`) binds, and the non-const one is ledgered.
    @Test
    fun const_half_that_fails_to_resolve_falls_back_to_the_non_const_half() {
        for ((constReturn, keptReturn) in listOf("long" to "long", "Skip::Missing" to "int")) {
            val (tu, _) = classInTu("Accessor") {
                addChild(method("get", intType()))
                addChild(method("get", WrappedType(constReturn), isConst = true))
            }
            val gets = resolve(tu).single { it.name == "Accessor" }.children
                .filterIsInstance<ResolvedMethod>().filter { it.name.trimStart('_') == "get" }

            assertEquals(
                listOf(keptReturn),
                gets.map { it.returnType.toString() },
                "const half returns $constReturn: ${testRun.drops.drops}"
            )
            assertEquals(
                if (constReturn == "long") listOf("Skip::Accessor::get") else emptyList(),
                dedupRows().map { it.symbol },
                "const half returns $constReturn: ${testRun.drops.drops}"
            )
        }
    }

    /** Resolve `Skip::Box<int>`, instantiated from a template `Box<T>` that [build] fills. */
    private fun resolveBoxOfInt(
        build: WrappedTemplate.(t: WrappedTemplateRef) -> Unit
    ): ResolvedClass {
        val param = WrappedTemplateParam("T", "T")
        val (tu, _) = classInTu("User") {
            val box = WrappedTemplateType(WrappedType("Skip::Box"), listOf(intType()))
            addChild(method("box", WrappedType.pointerTo(box)))
        }
        val ns = tu.children.single() as WrappedNamespace
        WrappedTemplate("Box").also { template ->
            ns.addChild(template)
            template.parent = ns
            template.addChild(param)
            template.build(WrappedTemplateRef(param.usr))
        }
        return resolve(tu, ReferencePolicy.INCLUDE_MISSING)
            .singleOrNull { it.type.typeString == "Skip::Box<int>" }
            ?: error("Skip::Box<int> did not resolve: ${testRun.drops.drops}")
    }

    private fun voidMethod(name: String, argType: WrappedType) =
        method(name, WrappedType.VOID).also { it.addChild(WrappedArgument("v", argType)) }

    private fun dedupRows() = testRun.drops.drops.filter { it.phase == DropPhase.DEDUP }

    // #421: instantiating a template de-duplicated its members on a signature blind to
    // `this`-constness, so a specialization kept whichever half of a const pair came first and
    // dropped the other with no row. The pair must reach the DEDUP step, in either order.
    @Test
    fun instantiated_const_overload_pair_keeps_the_const_half_and_is_ledgered() {
        for (constFirst in listOf(true, false)) {
            val box = resolveBoxOfInt { t ->
                for (isConst in listOf(constFirst, !constFirst)) {
                    addChild(method("get", t, isConst))
                }
            }

            assertEquals(
                listOf("get"),
                box.methodNames().filter { it == "get" || it == "_get" },
                "constFirst=$constFirst"
            )
            assertEquals(
                listOf("Skip::Box<int>::get"),
                dedupRows().map { it.symbol },
                "constFirst=$constFirst: ${testRun.drops.drops}"
            )
        }
    }

    // #427: the instantiation dedup also keyed on argument types with constness and reference
    // stripped, so `set(T&)` / `set(const T&)` collapsed to whichever came first, silently. The
    // pair are distinct overloads; a specialization binds both, as a plain class does.
    @Test
    fun instantiated_argument_constness_pair_binds_both() {
        val box = resolveBoxOfInt { t ->
            addChild(voidMethod("set", WrappedType.referenceTo(t)))
            addChild(voidMethod("set", WrappedType.referenceTo(WrappedType.const(t))))
        }

        assertEquals(2, box.methodNames().count { it == "set" }, "${box.methodNames()}")
        assertEquals(emptyList<DropRecord>(), testRun.drops.drops)
    }

    // #427: an exact duplicate the instantiation still removes is ledgered, named by the
    // specialization's type (#419), at INFO: the binding it duplicates is kept.
    @Test
    fun instantiated_exact_duplicate_is_ledgered() {
        val box = resolveBoxOfInt { t ->
            repeat(2) { addChild(voidMethod("put", t)) }
        }

        assertEquals(listOf("put"), box.methodNames().filter { it == "put" || it == "_put" })
        val row = dedupRows().single()
        assertEquals("Skip::Box<int>::put", row.symbol)
        assertEquals(Severity.INFO, row.severity)
    }

    // #428: the first exact copy is kept only if it resolves. When it cannot, the next copy
    // binds, and no DEDUP row claims the first was kept.
    @Test
    fun instantiated_exact_duplicate_that_fails_to_resolve_falls_back_to_the_next_copy() {
        val box = resolveBoxOfInt { t ->
            for (returnType in listOf(WrappedType("Skip::Missing"), WrappedType.VOID)) {
                addChild(method("put", returnType).also { it.addChild(WrappedArgument("v", t)) })
            }
        }

        assertEquals(listOf("put"), box.methodNames().filter { it == "put" || it == "_put" })
        assertEquals(emptyList<DropRecord>(), dedupRows())
        assertTrue(
            testRun.drops.drops.any { it.phase == DropPhase.RESOLVE && "put" in it.symbol },
            "the first copy must have been tried and failed: ${testRun.drops.drops}"
        )
    }

    // #427: two overloads the model cannot spell (`f(T&&)`, `f(initializer_list<T>)`) both read
    // `f(unresolveable)`, so they are grouped as duplicates (#428). Neither binds, so no DEDUP
    // row claims one was kept: each is tried and ledgered by its own RESOLVE row.
    @Test
    fun instantiated_unmodelable_overloads_are_not_deduped() {
        resolveBoxOfInt {
            addChild(method("size", intType()))
            repeat(2) { addChild(voidMethod("take", WrappedType.UNRESOLVABLE)) }
        }

        assertEquals(emptyList<DropRecord>(), dedupRows())
        assertEquals(
            2,
            testRun.drops.drops.count {
                it.phase == DropPhase.RESOLVE && it.symbol == "Skip::Box<int>::take"
            },
            "${testRun.drops.drops}"
        )
    }

    // #435: on a key->value map whose value_type libclang collapsed to a bare template
    // parameter, the initializer_list members are dropped before resolve. Each drop is
    // ledgered, named by the specialization's type, at WARNING: the real member is bindable.
    @Test
    fun mistyped_initializer_list_members_are_ledgered() {
        val (tu, _) = classInTu("User") {
            val map = WrappedTemplateType(WrappedType("Skip::Map"), listOf(intType(), intType()))
            addChild(method("map", WrappedType.pointerTo(map)))
        }
        val ns = tu.children.single() as WrappedNamespace
        WrappedTemplate("Map").also { template ->
            ns.addChild(template)
            template.parent = ns
            val (k, v) = listOf("K", "V").map { name ->
                WrappedTemplateParam(name, name).also { template.addChild(it) }
            }
            template.addChild(WrappedTypedef("key_type", WrappedTemplateRef(k.usr)))
            template.addChild(WrappedTypedef("mapped_type", WrappedTemplateRef(v.usr)))
            val list = WrappedTemplateType(
                WrappedType("std::initializer_list"),
                listOf(WrappedTemplateRef(v.usr))
            )
            template.addChild(
                WrappedConstructor("Map", WrappedType("Skip::Map"), false, false)
                    .also { it.addChild(WrappedArgument("l", list)) }
            )
            template.addChild(voidMethod("insert", list))
        }

        resolve(tu, ReferencePolicy.INCLUDE_MISSING)

        val memberRows = testRun.drops.drops.filter {
            it.symbol.endsWith("::Map") || it.symbol.endsWith("::insert")
        }
        assertEquals(
            listOf("Skip::Map<int, int>::Map", "Skip::Map<int, int>::insert"),
            memberRows.map { it.symbol },
            "${testRun.drops.drops}"
        )
        assertTrue(
            memberRows.all { it.severity == Severity.WARNING && "value_type" in it.reason },
            "$memberRows"
        )
    }

    // #442: a const half that fails in forcing pass 1, because it names the container the
    // request is about to force, is tried again in pass 3 and kept once it binds, under the C
    // name the non-const half held. It used to be removed as soon as the non-const half bound,
    // so pass 3 never saw it. The shape is `iterator begin()` / `const_iterator begin() const`.
    // #471: the RESOLVE rows the const half got before pass 3 recovered it are retracted, while
    // `last()`, over a `ConstIt<char>` nothing binds, keeps the one row pass 3 gave it.
    @Test
    fun const_half_that_fails_before_forcing_is_kept_once_its_container_binds() = runBlocking {
        val dir = File.createTempDir("krapper_const_half_forcing")
        try {
            val header = File(dir, "s.h").also {
                it.writeText(
                    "#pragma once\n" +
                        "namespace s {\n" +
                        "template<class T> struct ConstIt {\n" +
                        "  const T *p;\n" +
                        "  ConstIt(const T *p = nullptr) : p(p) {}\n" +
                        "};\n" +
                        "struct Holder {\n" +
                        "  int v;\n" +
                        "  int *first() { return &v; }\n" +
                        "  ConstIt<int> first() const { return &v; }\n" +
                        "  ConstIt<char> last() const { return nullptr; }\n" +
                        "};\n" +
                        "}\n"
                )
            }
            val out = File(dir, "out")
            val service = KrapperServiceImpl()
            service.setConfig(
                KrapperConfig(
                    pkg = "s",
                    compiler = "clang++",
                    moduleName = "S",
                    errorPolicy = ErrorPolicy.LOG,
                    referencePolicy = ReferencePolicy.IGNORE_MISSING,
                    debug = false
                )
            )
            val indexed = service.index(IndexRequest(listOf(header.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(listOf("s::Holder")))
            indexed.requestInstantiation(InstantiationRequest("s::ConstIt", listOf("int")))
            // Compiles S.cc.
            indexed.writeTo(out.path)
            val holder = File(out, "src/s_Holder.kt").readText()
            assertTrue("fun first(): ConstIt__Int" in holder, holder)
            assertTrue("s.internal.s_Holder_first\n" in holder, holder)
            val index = Json.decodeFromString(
                BindingIndex.serializer(),
                File(out, BindingIndex.FILE_NAME).readText()
            )
            val drops = index.drops.filter { it.symbol == "s::Holder::first" }
            assertTrue(
                drops.any { "kept the const half" in it.message && it.location?.line == 9 },
                "$drops"
            )
            assertTrue(drops.none { it.phase == DiagnosticPhase.RESOLVE }, "$drops")
            val last = index.drops.filter { it.symbol == "s::Holder::last" }
            assertEquals(listOf(DiagnosticPhase.RESOLVE), last.map { it.phase }, "$last")
        } finally {
            dir.rmR()
        }
    }

    // #476: rebuilding a consumer in pass 3 retracts its members' earlier rows, not those of a
    // class nested in it. The main resolve ledgers the requested `Inner` as an "Empty class".
    // Forcing no longer has `Inner` in scope, as it is not bound, so the rebuild of `Outer`
    // records only a vaguer row, and nothing would say why if the first one went.
    // `first()`, recovered with no row left, is the control: `Outer` was rebuilt and superseded.
    // #481: so are the rows of `Outer` itself, which had nothing bound until then.
    @Test
    fun nested_class_row_survives_its_enclosing_class_being_rebuilt() = runBlocking {
        val dir = File.createTempDir("krapper_nested_row_forcing")
        try {
            val header = File(dir, "s.h").also {
                it.writeText(
                    "#pragma once\n" +
                        "namespace s {\n" +
                        "template<class T> struct It { T *p; };\n" +
                        "struct Outer {\n" +
                        "  struct Inner {};\n" +
                        "  It<int> *first() { return nullptr; }\n" +
                        "};\n" +
                        "}\n"
                )
            }
            val out = File(dir, "out")
            val service = KrapperServiceImpl()
            service.setConfig(
                KrapperConfig(
                    pkg = "s",
                    compiler = "clang++",
                    moduleName = "S",
                    errorPolicy = ErrorPolicy.LOG,
                    referencePolicy = ReferencePolicy.IGNORE_MISSING,
                    debug = false
                )
            )
            val indexed = service.index(IndexRequest(listOf(header.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(listOf("s::Outer", "s::Outer::Inner")))
            indexed.requestInstantiation(InstantiationRequest("s::It", listOf("int")))
            indexed.writeTo(out.path)
            val index = Json.decodeFromString(
                BindingIndex.serializer(),
                File(out, BindingIndex.FILE_NAME).readText()
            )
            assertTrue("fun first(): It__Int" in File(out, "src/s_Outer.kt").readText())
            val first = index.drops.filter { it.symbol == "s::Outer::first" }
            assertEquals(emptyList(), first, "Outer must be rebuilt and first() superseded")
            assertTrue(index.bindings.any { it.spec == "s::Outer" }, "${index.bindings}")
            val outer = index.drops.filter { it.symbol == "s::Outer" }
            assertEquals(emptyList(), outer, "Outer is bound, so no row may say it was dropped")
            assertTrue(index.bindings.none { it.spec == "s::Outer::Inner" }, "${index.bindings}")
            val inner = index.drops.filter { it.symbol == "s::Outer::Inner" }
            assertTrue(
                inner.any { it.phase == DiagnosticPhase.RESOLVE && it.message == "Empty class" },
                "$inner"
            )
        } finally {
            dir.rmR()
        }
    }

    // #481: a class's own rows are retracted only once pass 3 rebuilt it with something bound.
    // `Based` was, but its base row is still true and stays, once. `Via` names no container: it
    // is rebuilt because `User` reaches it. `Failed` names one, and fails again: it is listed as
    // bound, with no members, and only its rows say that it did not resolve.
    @Test
    fun class_rows_are_retracted_only_for_a_class_forcing_recovered() {
        val listed = listOf("s::Based", "s::Failed", "s::Leaf", "s::Via", "s::User")
        val source = "struct Hidden { int v; };\n" +
            "struct Based : Hidden { It<int> *first() { return nullptr; } };\n" +
            "struct Failed { It<int> *first(Hidden *) { return nullptr; } };\n" +
            "struct Leaf { It<int> *first() { return nullptr; } };\n" +
            "struct Via { Leaf *leaf() { return nullptr; } };\n" +
            "struct User {\n" +
            "  It<int> *first() { return nullptr; }\n" +
            "  Via *via() { return nullptr; }\n" +
            "};\n"
        afterForcing(source, listed, listOf("int")) { out, index ->
            assertEquals(emptyList(), listed - index.bindings.map { it.spec }.toSet())
            assertTrue("fun leaf(): Leaf" in File(out, "src/s_Via.kt").readText())
            val rows = index.drops.filter { it.symbol in listed }.groupBy { it.symbol }
            assertEquals(setOf("s::Based", "s::Failed"), rows.keys, "$rows")
            val based = rows.getValue("s::Based").map { it.message }
            assertTrue("Base class s::Hidden did not resolve" in based.single(), "$based")
            val failed = rows.getValue("s::Failed").map { it.message }
            assertTrue("Filtered class did not resolve" in failed, "$failed")
        }
    }

    // #481: request 1 binds `Leafy`, which is not listed, by forcing `It<Leafy>`. Request 2 fails
    // `first()` in pass 1, then keeps request 1's copy, so that row goes. `get()` returns a class
    // that cannot be copied: request 1 dropped it from the copy kept, and its row stays.
    @Test
    fun rows_of_a_class_an_earlier_request_bound_are_that_requests() {
        val source = "struct NoCopy { NoCopy(); NoCopy(const NoCopy &) = delete; int v; };\n" +
            "struct Leafy {\n" +
            "  It<int> *first() { return nullptr; }\n" +
            "  NoCopy get();\n" +
            "};\n" +
            "struct User { It<Leafy> *a() { return nullptr; } int b() { return 1; } };\n"
        afterForcing(source, listOf("s::User"), listOf("s::Leafy", "int")) { out, index ->
            val leafy = File(out, "src/s_Leafy.kt").readText()
            assertTrue("fun first(): It__Int" in leafy && "fun get(" !in leafy, leafy)
            val rows = index.drops.filter {
                it.symbol.orEmpty().startsWith("s::Leafy") && it.phase == DiagnosticPhase.RESOLVE
            }
            assertEquals(listOf("s::Leafy::get"), rows.map { it.symbol }, "$rows")
        }
    }

    // #481: as above for the class's own row. `Only` has nothing else to bind in pass 1.
    @Test
    fun class_an_earlier_request_bound_is_not_reported_dropped_by_a_later_one() {
        val source = "struct Only { It<int> *first() { return nullptr; } };\n" +
            "struct User { It<Only> *a() { return nullptr; } int b() { return 1; } };\n"
        afterForcing(source, listOf("s::User"), listOf("s::Only", "int")) { out, index ->
            assertTrue("fun first(): It__Int" in File(out, "src/s_Only.kt").readText())
            assertTrue(index.bindings.any { it.spec == "s::Only" }, "${index.bindings}")
            val rows = index.drops.filter { it.symbol.orEmpty().startsWith("s::Only") }
            assertEquals(emptyList(), rows)
        }
    }

    /**
     * Binds [listed] from [source], in namespace `s` after a template `It`, then forces `It` over
     * each of [args], one request each, and hands [check] the output directory and its index.
     */
    private fun afterForcing(
        source: String,
        listed: List<String>,
        args: List<String>,
        check: (File, BindingIndex) -> Unit
    ) = runBlocking {
        val dir = File.createTempDir("krapper_row_forcing")
        try {
            val header = File(dir, "s.h").also {
                it.writeText(
                    "#pragma once\nnamespace s {\n" +
                        "template<class T> struct It { T *p; };\n$source}\n"
                )
            }
            val out = File(dir, "out")
            val service = KrapperServiceImpl()
            service.setConfig(
                KrapperConfig(
                    pkg = "s",
                    compiler = "clang++",
                    moduleName = "S",
                    errorPolicy = ErrorPolicy.LOG,
                    referencePolicy = ReferencePolicy.IGNORE_MISSING,
                    debug = false
                )
            )
            val indexed = service.index(IndexRequest(listOf(header.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(listed))
            args.forEach { indexed.requestInstantiation(InstantiationRequest("s::It", listOf(it))) }
            indexed.writeTo(out.path)
            val index = File(out, BindingIndex.FILE_NAME).readText()
            check(out, Json.decodeFromString(BindingIndex.serializer(), index))
        } finally {
            dir.rmR()
        }
    }

    // #481: a method may share its spelling with a class nested beside it (`struct stat` and
    // `stat()`). The class's rebuild says nothing about the method.
    @Test
    fun rebuilt_class_does_not_retract_the_row_of_a_member_spelled_like_it() {
        val ledger = DropLedger()
        ledger.record("s::A::stat", "Return type", DropPhase.RESOLVE, owner = "s::A")
        ledger.record("s::A::stat", "Filtered class did not resolve", DropPhase.RESOLVE)
        ledger.supersede(setOf("s::A::stat"), ledger.drops.indices)
        assertEquals(listOf("Return type"), ledger.drops.map { it.reason })
    }

    // #427 end to end: a specialization binds both halves of an argument-constness pair, as a
    // plain class does, and the generated wrapper (compiled by the run) and Kotlin both compile.
    @Test
    fun argument_constness_pair_binds_and_compiles_on_a_specialization() = runBlocking {
        val dir = File.createTempDir("krapper_arg_constness")
        try {
            val header = File(dir, "s.h").also {
                it.writeText(
                    "#pragma once\n" +
                        "namespace s {\n" +
                        "template<class T> struct Box {\n" +
                        "  T v;\n" +
                        "  void set(T &x) { v = x; }\n" +
                        "  void set(const T &x) { v = x; }\n" +
                        "};\n" +
                        "struct Plain {\n" +
                        "  int v;\n" +
                        "  void set(int &x) { v = x; }\n" +
                        "  void set(const int &x) { v = x; }\n" +
                        "};\n" +
                        "struct User { Box<int> *box; Plain *plain; };\n" +
                        "}\n"
                )
            }
            val out = File(dir, "out")
            val service = KrapperServiceImpl()
            service.setConfig(
                KrapperConfig(
                    pkg = "s",
                    compiler = "clang++",
                    moduleName = "S",
                    errorPolicy = ErrorPolicy.LOG,
                    referencePolicy = ReferencePolicy.INCLUDE_MISSING,
                    debug = false
                )
            )
            val indexed = service.index(IndexRequest(listOf(header.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(listOf("s::User")))
            indexed.writeTo(out.path)
            assertKotlinCompiles(out, "S")
            val wrapper = File(out, "S.cc").readText()
            for (cName in listOf("s_Box_int", "s_Plain")) {
                assertEquals(
                    2,
                    Regex("void ${cName}_set\\w*\\(").findAll(wrapper).count(),
                    "$cName must bind both set overloads:\n$wrapper"
                )
            }
        } finally {
            dir.rmR()
        }
    }
}
