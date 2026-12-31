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

import com.monkopedia.krapper.Diagnostic
import com.monkopedia.krapper.DiagnosticPhase
import com.monkopedia.krapper.Severity
import com.monkopedia.krapper.generator.codegen.BasicAssignmentOperator
import com.monkopedia.krapper.generator.codegen.NameHandler
import com.monkopedia.krapper.generator.codegen.Namer
import com.monkopedia.krapper.generator.codegen.Operator
import com.monkopedia.krapper.generator.codegen.canonicalPath
import com.monkopedia.krapper.generator.model.EnumKotlinType
import com.monkopedia.krapper.generator.model.NullableKotlinType
import com.monkopedia.krapper.generator.model.TemplatedKotlinType
import com.monkopedia.krapper.generator.model.WrappedArgument
import com.monkopedia.krapper.generator.model.WrappedClass
import com.monkopedia.krapper.generator.model.WrappedElement
import com.monkopedia.krapper.generator.model.WrappedField
import com.monkopedia.krapper.generator.model.WrappedKotlinType
import com.monkopedia.krapper.generator.model.WrappedMethod
import com.monkopedia.krapper.generator.model.WrappedNamespace
import com.monkopedia.krapper.generator.model.WrappedTemplate
import com.monkopedia.krapper.generator.model.kotlinType
import com.monkopedia.krapper.generator.model.parentClass
import com.monkopedia.krapper.generator.model.qualified
import com.monkopedia.krapper.generator.model.type.WrappedFunctionPointer
import com.monkopedia.krapper.generator.model.type.WrappedModifiedType
import com.monkopedia.krapper.generator.model.type.WrappedOpaqueType
import com.monkopedia.krapper.generator.model.type.WrappedPrefixedType
import com.monkopedia.krapper.generator.model.type.WrappedTemplateType
import com.monkopedia.krapper.generator.model.type.WrappedType
import com.monkopedia.krapper.generator.model.type.WrappedType.Companion.LONG_DOUBLE
import com.monkopedia.krapper.generator.model.type.WrappedType.Companion.arrayOf
import com.monkopedia.krapper.generator.model.type.WrappedType.Companion.pointerTo
import com.monkopedia.krapper.generator.model.type.WrappedType.Companion.referenceTo
import com.monkopedia.krapper.generator.model.type.WrappedTypeReference
import com.monkopedia.krapper.generator.model.type.growsFrom
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedClass
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedElement
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedMethod
import com.monkopedia.krapper.generator.resolvedmodel.type.CastMethod.CAST
import com.monkopedia.krapper.generator.resolvedmodel.type.CastMethod.NATIVE
import com.monkopedia.krapper.generator.resolvedmodel.type.CastMethod.POINTED_STRING_CAST
import com.monkopedia.krapper.generator.resolvedmodel.type.CastMethod.STRING_CAST
import com.monkopedia.krapper.generator.resolvedmodel.type.ResolvedCType
import com.monkopedia.krapper.generator.resolvedmodel.type.ResolvedCppType
import com.monkopedia.krapper.generator.resolvedmodel.type.ResolvedEnumEntry
import com.monkopedia.krapper.generator.resolvedmodel.type.ResolvedFunctionPointer
import com.monkopedia.krapper.generator.resolvedmodel.type.ResolvedKotlinType
import com.monkopedia.krapper.generator.resolvedmodel.type.nullable
import kotlin.time.TimeSource

interface Resolver {
    suspend fun resolve(
        type: WrappedType,
        context: ResolveContext
    ): Pair<ResolvedClass, WrappedClass>?

    fun resolveTemplate(type: WrappedType, context: ResolveContext): WrappedTemplate
    suspend fun findClasses(filter: ElementFilter): List<WrappedElement>
}

class ResolveTracker(val classes: MutableMap<String, WrappedClass>) {
    val resolvedClasses = mutableMapOf<String, ResolvedClass>()
    suspend fun canResolve(type: WrappedType, context: ResolveContext): Boolean {
        if (type.isArray) return false
        if (type == WrappedType.UNRESOLVABLE) return false
        if (otherResolved.contains(type.toString())) return true
        if (type is WrappedModifiedType) {
            return canResolve(type.baseType, context)
        }
        // Covers function-pointer typedefs too (WrappedFunctionPointer.isNative == true):
        // they cross the boundary as an opaque native pointer named by their typedef.
        if (type.isNative || type.isVoid || type == LONG_DOUBLE) return true
        // Enums reduce to their underlying integer at the boundary, so they always
        // resolve (no model element / tracker entry needed).
        if (type.isEnum) return true
        if (type !is WrappedTypeReference) {
            return canResolve(type.toString(), context)
        }
        return canResolve(type.unconst.name, context)
    }

    private suspend fun canResolve(str: String, context: ResolveContext): Boolean {
        resolvedClasses[str]?.let {
            return if (it.isNotEmpty()) {
                true
            } else {
                context.notifyFailed<Any>(null, null, "Empty resolve for $str")
                false
            }
        }
        if (otherResolved.contains(str)) return true
        val cls = classes[str] ?: return false
        if (cls.isNotEmpty()) {
            try {
                otherResolved.add(str)
                resolvedClasses[str] = classes[str]?.resolve(context) ?: return false
                return resolvedClasses[str]?.isNotEmpty() == true
            } finally {
                otherResolved.remove(str)
            }
        } else {
            context.notifyFailed<Any>(cls, cls.type, "Empty class")
            return false
        }
    }

    val otherResolved = mutableSetOf<String>()

    // #363/#367: the classes requested; the classes being resolved, outermost first; the last
    // resolve of each class, by spelling; and the specializations INCLUDE_MISSING stopped at for
    // growing from one being resolved, with those settled as not bound.
    val requested = classes.keys.toSet()
    val resolving = mutableListOf<Expansion>()
    val expansions = mutableMapOf<String, Expansion>()
    val growthCuts = mutableMapOf<String, WrappedTemplateType>()
    val settledCuts = mutableSetOf<String>()
}

/** #367: one resolve of [cls] under [context], and every type it mapped: what [cls] names. */
class Expansion(val cls: WrappedClass, val context: ResolveContext) {
    val named = mutableListOf<WrappedType>()
}

suspend fun List<WrappedElement>.resolveAll(
    resolver: Resolver,
    policy: ReferencePolicy
): List<ResolvedElement> {
    val classes = filterIsInstance<WrappedClass>()
    val resolveContext = ResolveContext.Empty
        .copy(
            resolver = resolver,
            // Surface dropped/failed resolutions when KRAPPER_DEBUG_RESOLVE is set.
            // Previously this filter was hardcoded to a single ("CreateParams") case,
            // which silently hid all other resolution failures (e.g. dropped member
            // methods whose return type couldn't be resolved).
            debugFilter = { _, _, _ ->
                platform.posix.getenv("KRAPPER_DEBUG_RESOLVE") != null
            }
        )
        .withClasses(classes)
        .withPolicy(policy)
    baseBindProfiler.begin(classes.size)
    classes.forEach {
        if (resolveContext.resolve(it.type) == null) {
            dropLedger.record(
                it.type.toString(),
                "Filtered class did not resolve",
                DropPhase.RESOLVE,
                it.sourceLocation
            )
            Log.w("Warning: can't resolve filtered class ${it.type}")
        }
    }
    resolveContext.settleGrowthCuts()
    baseBindProfiler.report()
    KrapperRun.current.boundFunctions.clear()
    val methods = resolveFunctions(resolveContext, forcing = false)
    return resolveContext.tracker.resolvedClasses.values.toList() + methods
}

/**
 * Resolves the namespace-scoped free functions of [this], each C++ function once per
 * namespace that declares it (#474, [WrappedMethod.usr]).
 *
 * Of a function's redeclarations the LAST that binds every parameter wins: C++ gives it the
 * default arguments of all those before it, and the parser the names it leaves out. Failing one,
 * a declaration that binds without its unresolvable defaulted parameters is still a binding.
 *
 * #484: the declaration that wins is the outcome, so the drop rows of the others are retracted.
 * A [forcing] resolve's copy is emitted only when it is the binding the main resolve made. So for
 * a function that one bound its rows are the outcome, and all of this one's are retracted.
 */
private suspend fun List<WrappedElement>.resolveFunctions(
    context: ResolveContext,
    forcing: Boolean
): List<ResolvedMethod> = filterIsInstance<WrappedMethod>()
    .filter { it.parent is WrappedNamespace }
    .groupBy { it.usr ?: it }
    .values
    .mapNotNull { redeclarations ->
        val start = dropLedger.drops.size
        var winner: ResolvedMethod? = null
        var outcome = start until start
        for (function in redeclarations.asReversed()) {
            val from = dropLedger.drops.size
            val bound = function.resolve(context + function.parent as WrappedNamespace) ?: continue
            val whole = bound.args.size == function.args.size
            if (whole || winner == null) {
                winner = bound
                outcome = from until dropLedger.drops.size
            }
            if (whole) break
        }
        val mainBound = KrapperRun.current.boundFunctions
        val declarations = redeclarations.map { it.declarationKey }
        val superseded = forcing && declarations.any { it in mainBound }
        if (superseded) outcome = start until start
        if (!forcing && winner != null) mainBound += declarations
        if (superseded || winner != null) {
            val owner = setOfNotNull(redeclarations.first().usr)
            // The later rows first: retracting the earlier ones moves them.
            dropLedger.supersede(owner, outcome.last + 1 until dropLedger.drops.size)
            dropLedger.supersede(owner, start until outcome.first)
        }
        winner
    }

// Names one declaration of a free function alike in every parse of a run. [WrappedMethod.usr]
// does not: it holds a clang ID, which shifts with what a parse has before the declaration.
private val WrappedMethod.declarationKey: String
    get() = "$qualified $this ${sourceLocation?.let { it.copy(file = canonicalPath(it.file)) }}"

/**
 * Scoped resolution for a forced template instantiation (`--instantiate "Base<Args>"`).
 *
 * The forcing path re-parses a synthetic header that `#include`s the consumer's own
 * headers, so a blanket `findClasses { defaultFilter() }.resolveAll(...)` resolves EVERY
 * class in that TU — against a large library (e.g. Clang) that is the whole transitive
 * surface (~1269 classes), not just the container specialization we asked for. [this]
 * is therefore scoped by the caller to the `KrapperForce_*` forcing struct (whose `value`
 * member's type IS the specialization — resolving it materializes it as a side effect)
 * PLUS the classes that were ALREADY bound by `filterAndResolve` (re-parsed here so they
 * can be re-resolved now that the specialization exists: a method whose return type is the
 * just-forced container — e.g. `RangeHolder::items() -> std::vector<Thing*>` — was dropped
 * the first time round because the container wasn't bound yet, and is recovered here). The
 * UNRELATED TU classes (the ~1269) are NOT in [this], so they are neither re-resolved nor,
 * being referenced by nothing in the scoped set, pulled in under INCLUDE_MISSING.
 *
 * Resolution runs in THREE passes over ONE shared tracker (see the inline comments at
 * each pass for the full reasoning). In short: pass 1 binds the already-bound classes
 * under the main policy; pass 2 forces the container under INCLUDE_MISSING (the std spec
 * is excluded by `defaultFilter` and so is never in the tracker's class map — only
 * INCLUDE materializes it on-demand from the parsed TU); pass 3 re-resolves the bound
 * classes (fresh `mappingCache`) to recover methods that were dropped in pass 1 because
 * their return type was the then-unbound container. The shared tracker is what keeps
 * pass 2 bounded: classes resolved in pass 1 are already in `resolvedClasses`, so
 * INCLUDE will not re-expand them (re-expanding them is exactly the ~1269 explosion).
 *
 * [alreadyBoundKeys] is the type-string set of the pre-existing bindings, used only to
 * report the genuinely-NEW class count (the forcing struct and re-resolved-but-unchanged
 * bound classes are excluded from the count; the writer's last-wins dedup still picks up
 * the re-resolved bound classes, which is how `items()` is restored). The full
 * resolved set (minus the transient forcing struct) is returned for appending.
 *
 * [forcedContainerKeys] is a CUMULATIVE, in/out set of the container specs forced by every
 * EARLIER instantiation request, shared across the whole run. It exists because each request
 * gets its OWN `resolveForcing` with a FRESH tracker holding only THAT request's container,
 * yet a single owning class can have SEVERAL range accessors over DIFFERENT containers (e.g.
 * Clang's `CXXRecordDecl` with `methods() -> vector<CXXMethodDecl*>`, `bases() ->
 * vector<CXXBaseSpecifier*>` and `decls() -> vector<Decl*>`). With only the current request's
 * container in the tracker, pass 3 recovers THAT one range method and re-drops the others
 * (their containers aren't visible), and the writer's last-wins dedup keeps whichever request
 * ran last — silently losing the rest (`decls()` survived only by sorting last). Seeding the
 * prior containers here (IGNORE_MISSING only — see pass 3) makes `canResolve` true for ALL of
 * them, so pass 3 recovers EVERY range accessor of the re-resolved class regardless of the
 * order requests are processed in (the set is cumulative, so whichever request runs last sees
 * every container). This function also ADDS the container(s) it forces to the set, for the
 * next request.
 */
suspend fun List<WrappedElement>.resolveForcing(
    resolver: Resolver,
    policy: ReferencePolicy,
    alreadyBoundKeys: Set<String>,
    forcedContainerKeys: MutableSet<String> = mutableSetOf(),
    forcingTargets: Set<String> = emptySet()
): List<ResolvedElement> {
    // Gated wall-clock for the whole 3-pass forcing of THIS instantiation request; the mark is
    // only read when `diag.timing` is on (see the total emitted before the return). Feeds the
    // upcoming cross-request memoization experiment — the per-pass lines below split it up.
    val requestMark = if (Diag.timingEnabled) TimeSource.Monotonic.markNow() else null
    val requestStart = dropLedger.drops.size
    val classes = filterIsInstance<WrappedClass>()
    // The `KrapperForce_*` struct's `value` member type IS the forced container
    // specialization (e.g. `std::vector<clang::Decl*>`); resolving it is what
    // materializes the container. Everything else in the scoped set is a class that
    // was ALREADY bound by filterAndResolve, re-parsed here so it can be re-resolved
    // once the container exists.
    val forcingStructs = classes.filter { it.type.toString().contains("KrapperForce_") }
    val boundClasses = classes.filter { it.type.toString().contains("KrapperForce_").not() }

    // The container specialization(s) whose materialization pass 3 exists to propagate into
    // the bound set. Three robust sources, all in the SAME rendered type-string form a member
    // return/arg type carries (so a plain substring scan matches):
    //   * the forcing struct's `value` member type — the EXACT container this request forces
    //     (e.g. `std::vector<clang::Decl*>`), taken from the model rather than the raw spec so
    //     it matches the render form of a range accessor's rewritten `std::vector<Elem*>`
    //     return byte-for-byte;
    //   * `forcingTargets` — the raw requested spec(s) (belt-and-suspenders);
    //   * `forcedContainerKeys` — the resolved container renders forced by PRIOR requests,
    //     whose range accessors pass 3 also recovers cumulatively (see the doc on this param).
    val containerMatchKeys: Set<String> =
        forcingStructs
            .flatMap { it.children.filterIsInstance<WrappedField>() }
            .map { it.type.toString() }
            .toSet() + forcingTargets + forcedContainerKeys

    // ONE context, ONE tracker, shared across all passes. `withClasses` seeds the
    // tracker's class map with every scoped class (incl. the forcing struct) and is
    // called EXACTLY ONCE so the namer (reset by both withClasses and withPolicy) is
    // established once and stays stable — re-running withClasses/withPolicy would
    // reset the NameHandler mid-stream and risk inconsistent generated names. We then
    // only swap `typeMapping` (the policy) between passes via `withPolicyKeepingNamer`,
    // which preserves the namer + tracker and changes nothing else but the policy.
    //
    // The SHARED tracker is the load-bearing invariant: once pass 1 puts `clang::Decl`
    // (etc.) into `tracker.resolvedClasses`, every later pass — including the
    // INCLUDE_MISSING pass — sees `canResolve == true` for it and will NOT re-expand
    // it. Re-expanding already-bound library classes under INCLUDE_MISSING is exactly
    // what produced the ~1269-class explosion; sharing the tracker prevents it.
    val baseContext = ResolveContext.Empty
        .copy(
            resolver = resolver,
            debugFilter = { _, _, _ ->
                platform.posix.getenv("KRAPPER_DEBUG_RESOLVE") != null
            },
            forcingTargetKeys = forcingTargets
        )
        .withClasses(classes)

    // ---- Pass 1: incoming `policy` — bind the already-bound library classes. ----
    // Uses the MAIN policy (NOT a hardcoded one) so this pass reproduces exactly what
    // the original single-pass forcing did to the bound set:
    //   * Under the real-Clang IGNORE_MISSING run: no on-demand expansion, so no
    //     ~1269-class explosion. Methods whose return type is the (still unbound)
    //     container are DROPPED here and recovered in pass 3.
    //   * Under featuregen's INCLUDE_MISSING run: types referenced by a bound class but
    //     bound by a DIFFERENT instantiation request (e.g. `StringFeature::produce()`
    //     returning `std::string`, where `std::string` is bound by a separate
    //     std::vector<string> request, not present in THIS forcing tracker) are
    //     materialized on-demand and survive — matching baseline. Hardcoding IGNORE
    //     here instead would silently drop those cross-instantiation methods.
    // The shared-tracker invariant still prevents the explosion: see pass 2.
    val pass1 = baseContext.withPolicyKeepingNamer(policy)
    val unresolved = mutableListOf<WrappedClass>()
    Diag.timed("forcing pass 1 (bind ${boundClasses.size} bound class(es))") {
        boundClasses.forEach {
            if (pass1.resolve(it.type) == null) {
                unresolved += it
                dropLedger.record(
                    it.type.toString(),
                    "Filtered class did not resolve",
                    DropPhase.RESOLVE,
                    it.sourceLocation
                )
                Log.w("Warning: can't resolve filtered class ${it.type}")
            }
        }
    }

    // ---- Pass 2: INCLUDE_MISSING — bind the forcing struct (the container). ----
    // Same tracker. The struct's `value` member (`std::vector<clang::Decl*>`) is
    // materialized ON-DEMAND from the parsed TU (this is the semantics IGNORE_MISSING
    // lacks: under IGNORE the std spec, which is excluded by defaultFilter and so
    // never collected into tracker.classes, would simply be dropped). Because
    // `clang::Decl` is ALREADY in tracker.resolvedClasses from pass 1, INCLUDE sees it
    // as resolved and does NOT re-expand it — only the std container machinery is
    // pulled in. Result: the container specialization is now bound, bounded.
    val pass2 = baseContext.withPolicyKeepingNamer(ReferencePolicy.INCLUDE_MISSING)
    Diag.timed("forcing pass 2 (force ${forcingStructs.size} container(s))") {
        forcingStructs.forEach {
            if (pass2.resolve(it.type) == null) {
                dropLedger.record(
                    it.type.toString(),
                    "Forcing struct did not resolve",
                    DropPhase.RESOLVE,
                    it.sourceLocation
                )
                Log.w("Warning: can't resolve forcing struct ${it.type}")
            }
        }
    }

    // ---- Pass 3: incoming `policy` (FRESH mappingCache) — recover dropped methods. ----
    // Re-resolve the already-bound classes now that the container exists. A method
    // dropped in pass 1 because its return type was the then-unbound container (e.g.
    // `RangeHolder::items() -> std::vector<Thing*>`, the featuregen analog of
    // `TranslationUnitDecl::decls()`) is recovered here. A FRESH mappingCache is
    // mandatory: `ResolveContext.map` memoizes per-type results in mappingCache, so a
    // type that mapped to RemoveElement in pass 1 (container then unbound) would return
    // that STALE drop from the cache and the method would stay dropped. Wiping the cache
    // forces re-evaluation against the now-populated tracker. Uses the incoming `policy`
    // (same reasoning as pass 1: preserve cross-instantiation methods under
    // INCLUDE_MISSING; don't expand the world under IGNORE_MISSING — the container is
    // already in the tracker from pass 2, so it resolves regardless of policy here). The
    // writer's last-wins dedup adopts these improved versions.
    // EVICT the bound classes from the tracker's resolved cache first. Without this,
    // `resolve(it.type)` sees the class is already in `tracker.resolvedClasses` (from
    // pass 1) and short-circuits to that STALE version — the one whose container-returning
    // method (e.g. `DeclContext::decls() -> std::vector<clang::Decl*>`) was dropped because
    // the container wasn't bound yet. Removing the cache entry forces a genuine rebuild
    // against the now-populated tracker, so the dropped range method is recovered. (Under
    // INCLUDE_MISSING the method never dropped in pass 1 — it materialized on-demand — so
    // this path is exercised mainly by the IGNORE_MISSING real-Clang run; the fresh
    // mappingCache alone is not enough because the per-CLASS resolvedClasses cache also
    // memoizes.) The container spec resolved in pass 2 is NOT a bound class, so it stays.
    // Evict the bound classes from `resolvedClasses` so pass-3's `resolve(it.type)` rebuilds
    // them (against the now-bound container) instead of short-circuiting to the stale pass-1
    // version whose container-returning range method was dropped.
    //
    // The eviction BREADTH is policy-gated, because the two runs need different things:
    //
    //  * IGNORE_MISSING (real-Clang): a method WAS dropped in pass 1, and at a large header
    //    set the bound class can sit in `resolvedClasses` under a DIFFERENT spelling than its
    //    forcing-parse key (the forcing re-parses into a fresh TU; canonical/include-order
    //    drift makes the MAIN-parse resolved key — in `alreadyBoundKeys` — diverge from the
    //    forcing key). So evict the UNION of both key forms or pass-3 finds the stale entry
    //    under the un-evicted spelling and never recovers (the entry-point-header harness
    //    exposed this; small slices key-matched and worked with the forcing key alone).
    //    Library std types (`std::string`) are filtered out under IGNORE, so evicting them is
    //    harmless — they are never re-pulled or emitted.
    //
    //  * INCLUDE_MISSING (featuregen): NOTHING dropped in pass 1 (methods materialized
    //    on-demand), so the wide union-evict buys no recovery — but it DOES evict still-needed
    //    library classes like `std::string` that a sibling instantiation request bound. Pass-3's
    //    boundClass re-resolution then re-pulls the evicted `std::string` as a fresh
    //    INCLUDE_MISSING reference the tracker no longer recognizes, emitting a DUPLICATE,
    //    degraded copy (param casts lose their `<char>` template arg → uncompilable C++). Evict
    //    only the forcing keys here; leaving the sibling-bound std types in place keeps them
    //    recognized, so they are neither re-pulled nor degraded. (This is what featuregen ran
    //    green on before the union-evict landed.)
    val evictKeys = if (policy == ReferencePolicy.IGNORE_MISSING) {
        alreadyBoundKeys + boundClasses.map { it.type.toString() }
    } else {
        boundClasses.map { it.type.toString() }.toSet()
    }
    evictKeys.forEach { baseContext.tracker.resolvedClasses.remove(it) }
    // CUMULATIVE forcing recovery: make every PRIOR request's container visible to this
    // pass-3 re-resolve, not just the one this request forced. `otherResolved` is the set
    // `canResolve` short-circuits on (it returns true before reaching any on-demand class
    // resolution), so seeding it keeps a range method whose return container was forced by an
    // EARLIER request — e.g. when this request forced `vector<Decl*>`, the owning
    // `CXXRecordDecl`'s `methods()`/`bases()` (forced by sibling requests) are recovered here
    // too instead of being re-dropped and overwriting the earlier recovery via last-wins.
    // Seeds are query-only: they don't enter `resolvedClasses`, so they're neither emitted nor
    // returned (the container is emitted by the request that actually forced it). IGNORE_MISSING
    // only: under INCLUDE_MISSING nothing dropped in pass 1 (methods materialize on-demand), so
    // there's nothing to recover and seeding would needlessly perturb the featuregen-stable path.
    if (policy == ReferencePolicy.IGNORE_MISSING) {
        baseContext.tracker.otherResolved.addAll(forcedContainerKeys)
        // #481: pass 3 does not rebuild a seeded class, so the copy an earlier request bound is
        // the one emitted. That request's rows stand; this one's, of the copy evicted, go.
        dropLedger.supersede(forcedContainerKeys, requestStart until dropLedger.drops.size)
    }
    val pass3 = baseContext
        .withPolicyKeepingNamer(policy)
        .copy(mappingCache = mutableMapOf())
    // Pass 3's ONLY output effect is recovering a member (range accessor / direct return / arg)
    // whose type IS a just-forced container and so was dropped in pass 1 when the container was
    // still unbound. A bound class with NO member referencing any forced container re-resolves
    // to the SAME bytes pass 1 already produced (same policy, same tracker; the newly-bound
    // container it never mentions can't change it), which the writer's last-wins dedup discards
    // — so re-walking it is pure cost with zero output effect. Restrict the evict+fresh-cache
    // rebuild to the container-CONSUMER set (structural type-string scan, no resolution). At
    // featuregen scale this is the same handful of classes the loop already recovered
    // (`RangeHolder`, `DeclContext`, …), so output is unchanged by construction; at broad Clang
    // scale it is a few dozen classes instead of thousands. A non-consumer that a consumer's
    // re-resolution references is still rebuilt on-demand via the tracker under this SAME pass-3
    // policy (`canResolve`), so consumers see identical inputs; a non-consumer referenced by
    // nobody is simply absent from this request's returned set, but its main-resolve copy (the
    // bytes this pass would have reproduced) survives the caller's last-wins dedup unchanged.
    // This restriction is applied ONLY to pass 3, never pass 1: pass 1's eager resolution under
    // the BASE policy is what attributes each bound class its correct (IGNORE- vs INCLUDE-)policy
    // shape and seeds the shared tracker so pass 2's container force stays bounded — skipping a
    // class there could shift its first resolution into pass 2's INCLUDE_MISSING and change output.
    val containerConsumers = boundClasses.filter { it.referencesAnyContainer(containerMatchKeys) }
    // #471: a consumer pass 3 rebuilt is emitted as rebuilt, so the rows it and its members got
    // from earlier resolves (the main one, pass 1, an earlier request) are retracted for this
    // pass's. What it recovered keeps no row; what is still dropped keeps the row pass 3 recorded.
    // #481: likewise a class that did not resolve in pass 1 and was rebuilt because a consumer
    // reached it. Every bound class was evicted above, so one resolved now is pass 3's; one left
    // empty did not resolve, and keeps its rows.
    val round = dropLedger.drops.size
    Diag.timed("forcing pass 3 (recover ${containerConsumers.size} consumer(s))") {
        containerConsumers.forEach { pass3.resolve(it.type) }
        val rebuilt = (containerConsumers + unresolved).map { it.type.toString() }
            .filter { baseContext.tracker.resolvedClasses[it]?.isNotEmpty() == true }
        dropLedger.supersede(rebuilt.toSet(), 0 until round)
    }

    baseContext.settleGrowthCuts()

    // Re-resolve any namespace-scoped static methods in the scoped set (parity with
    // resolveAll, which resolves these after the classes). Use the fresh-cache pass.
    val methods = resolveFunctions(pass3, forcing = true)

    // The tracker accumulated every resolved class across all three passes. Drop the
    // transient forcing struct (it's scaffolding, never emitted) and return the rest.
    val resolved = baseContext.tracker.resolvedClasses.values.toList()
        .filter { it.type.toString().contains("KrapperForce_").not() } + methods
    // Record the container(s) THIS request forced (the genuinely-new resolved classes pass 2
    // materialized — i.e. those not already bound) so the NEXT request's pass 3 can see them.
    // This is the cumulative half of the order-independent recovery seeded above. Captured for
    // every policy (cheap, and never read back under INCLUDE_MISSING where seeding is gated off).
    val newClassKeys = resolved.mapNotNull { element ->
        (element as? ResolvedClass)?.type?.toString()?.takeIf { it !in alreadyBoundKeys }
    }
    forcedContainerKeys.addAll(newClassKeys)
    requestMark?.let {
        Diag.line(
            "forcing request total: ${it.elapsedNow().inWholeMicroseconds / 1000.0} ms " +
                "(${boundClasses.size} bound, ${containerConsumers.size} consumer(s), " +
                "${newClassKeys.size} new, ${resolved.size} resolved)"
        )
    }
    Log.i(
        "Forcing introduced ${newClassKeys.size} new class(es) " +
            "(re-resolved ${resolved.size} total)"
    )
    return resolved
}

/**
 * True when any member of this bound class references one of the just-forced [containerKeys] in
 * its return type, an argument type, or a field type — i.e. it is a "container consumer" whose
 * pass-3 re-resolution can actually recover a member that pass 1 dropped while the container was
 * unbound (a rewritten range accessor's `std::vector<Elem*>` return, a direct container return,
 * or a container argument). The match is a purely structural substring scan of the rendered
 * member type-strings (no resolution, order-independent): a container spec like
 * `std::vector<clang::Decl*>` appears verbatim inside the rendered member type, so a class whose
 * members never mention any forced container cannot gain anything from pass 3 and is skipped. An
 * empty [containerKeys] set (no container to propagate) yields no consumers.
 */
private fun WrappedClass.referencesAnyContainer(containerKeys: Set<String>): Boolean {
    if (containerKeys.isEmpty()) return false
    fun WrappedType.mentionsContainer(): Boolean {
        val rendered = toString()
        return containerKeys.any { rendered.contains(it) }
    }
    return children.any { child ->
        when (child) {
            is WrappedMethod ->
                child.returnType.mentionsContainer() ||
                    child.args.any { it.type.mentionsContainer() }

            is WrappedField -> child.type.mentionsContainer()

            else -> false
        }
    }
}

/**
 * Collapse the per-instantiation copies of each accumulating top-level element to ONE entry
 * (#60 classes, #62 namespace free functions).
 *
 * Each `requestInstantiation` appends a re-resolved copy of every already-bound class AND
 * every already-bound namespace free function (that's how pass-3 recovery upgrades them), so
 * after featuregen's header parse + 17 instantiation requests the element list carries 18
 * copies of each main-bound class and each main-bound free function. KotlinWriter already
 * collapses CLASSES via `associateBy { it.type.toString() }` — last copy wins — but
 * HeaderWriter/CppWriter iterated the raw list, emitting a full wrapper section per copy: 18
 * identical declarations per symbol in the .h (legal redeclarations) and 18 definitions in
 * the .cc that only compiled because the builder's `Scope.allocateName` `_`-uniquified the
 * colliding names into dead `_timespec_new`/`__timespec_new`/... variants. Free functions
 * escaped #60's class-only dedup entirely: the KotlinWriter's free-function path (one
 * `<ns>_Functions.kt` per namespace) emits EVERY copy too, so a single `hh::default_handler`
 * surfaced as `default_handler`, `_default_handler`, `__default_handler`, ... 18 deep.
 *
 * Mirror the KotlinWriter class semantics exactly: LAST copy wins (the most recent pass-3
 * re-resolution is the most completely resolved one — cumulative forcing guarantees the final
 * copy carries every recovered range accessor regardless of request order), kept at the key's
 * FIRST position (matching `associateBy`'s LinkedHashMap order, so the class Kotlin output is
 * unchanged). Classes are keyed by type-string; free functions by their full
 * [forcingIdentity] (qualified name + simple name + C++ argument-type signature + uniqueCName)
 * so genuine OVERLOADS — same name, different parameters — stay distinct and survive as
 * separate sections. Any other top-level element passes through untouched.
 */
fun List<ResolvedElement>.dedupClassesLastWins(): List<ResolvedElement> {
    fun ResolvedElement.dedupKey(): String? = when (this) {
        is ResolvedClass -> "class:$type"
        is ResolvedMethod -> "fn:$forcingIdentity"
        else -> null
    }
    val lastByKey = mapNotNull { e -> e.dedupKey()?.let { it to e } }.toMap()
    val seen = mutableSetOf<String>()
    return mapNotNull { element ->
        val key = element.dedupKey() ?: return@mapNotNull element
        if (seen.add(key)) lastByKey.getValue(key) else null
    }
}

data class ResolveContext(
    val tracker: ResolveTracker,
    val resolver: Resolver,
    val typeMapping: TypeMapping,
    val namer: NameHandler,
    val currentNamer: Namer,
    val mappingCache: MutableMap<WrappedType, MapResult> = mutableMapOf(),
    var debugFilter: ((WrappedElement?, WrappedType?, String) -> Boolean)? = null,
    // T1.0b: when a class's PRIMARY base can't resolve, a top-level (listed/found)
    // class drops it to a borrowed/non-modeled base and still binds (don't require
    // the full base-closure in every allowlist). But a class pulled ONLY as an
    // INCLUDE_MISSING *reference* keeps the legacy hard-fail: resurrecting such a
    // transitively-referenced subclass would also drag in its incomplete-at-emit
    // bases/members (e.g. `std::ctype<char>` → `std::ctype_base`), emitting broken
    // C++. False only while expanding an INCLUDE_MISSING reference. See
    // `WrappedClass.resolve`.
    val dropUnresolvablePrimaryBase: Boolean = true,
    // The type-string keys of the instantiation targets being FORCED this resolve (the
    // `--instantiate`/forcing-struct specializations). An INCLUDE_MISSING expansion of a
    // class whose key is in this set is an EXPLICITLY REQUESTED binding, not an incidental
    // transitive reference, so it gets the listed/found-class treatment — drop an
    // unresolvable PRIMARY base rather than hard-failing the whole class. This is what lets
    // `std::pair<int, int>` bind on the cpp front-end: its faithful model carries the
    // private `__pair_base<_T1, _T2>` base (libclang's lossy walk omits it) with
    // unsubstituted dependent params that can't resolve; dropping that empty constraint
    // base keeps pair's own `first`/`second`/`swap`, matching the libclang binding. Empty
    // off the forcing path, so the main resolve is unaffected. See `typeMapper`'s
    // INCLUDE_MISSING branch and `resolveForcing`.
    val forcingTargetKeys: Set<String> = emptySet()
) {

    // The type is checked again once mapped: `T` may have become a type that is refused.
    suspend fun map(type: WrappedType): WrappedType? = if (type.namesArrayPointer) {
        null
    } else {
        mapTemplateArgument(type)?.takeUnless { it.namesArrayPointer }
    }

    /**
     * [type] mapped as what a template's parameter stands for. That alone emits nothing, so a
     * type [map] refuses is refused only in the members that use the parameter (#498).
     */
    suspend fun mapTemplateArgument(type: WrappedType): WrappedType? {
        if (type.isArray) return null
        tracker.resolving.lastOrNull()?.named?.add(type)
        return when (
            val mapResult = mappingCache.getOrPut(type) {
                typeMapping(type, this)
            }
        ) {
            RemoveElement -> return null
            ElementUnchanged -> type
            is ReplaceWith -> mapResult.replacement
        }
    }

    suspend fun mapAndResolve(type: WrappedType): Pair<WrappedType, ResolvedCppType>? {
        val type = map(type) ?: return null
        return type to (claimKotlinName(type) ?: return null)
    }

    suspend fun resolve(type: WrappedType): ResolvedCppType? = map(type)?.let(::claimKotlinName)

    /**
     * [type] resolved, unless its Kotlin binding or enum class has a name another C++ type
     * already holds (#323). Naming flattens a template argument to its last scope, so
     * `p::Tm<a::X>::E` and `p::Tm<b::X>::E` are both `p.tm__X.E`. Sharing the name, the second
     * would read as the first: same entries, and a value of its own that `fromValue` maps to
     * the first entry, with no error. The first C++ type to resolve keeps the name, and every
     * use of another one is dropped and ledgered here, where the C++ spelling is still known.
     */
    private fun claimKotlinName(type: WrappedType): ResolvedCppType? {
        val resolved = toResolvedCppType(type)
        val kotlin = resolved.kotlinType
        if (!kotlin.isWrapper && !kotlin.isEnum) return resolved
        var cpp = type
        while (true) {
            cpp = when {
                cpp.isPointer -> cpp.pointed
                cpp.isReference -> cpp.unreferenced
                cpp.isConst -> cpp.unconst
                else -> break
            }
        }
        val name = kotlin.identity()
        val owner = KrapperRun.current.kotlinNameOwners.getOrPut(name) { cpp.toString() }
        if (owner == cpp.toString()) return resolved
        dropLedger.record(
            cpp.toString(),
            "Kotlin name `$name` is already bound to `$owner`",
            DropPhase.RESOLVE
        )
        return null
    }

    suspend fun findBases(cls: WrappedClass): List<WrappedClass> {
        // Walk EVERY direct base (primary + secondary), each up its own primary chain,
        // so callers (e.g. constructor synthesis) account for ALL inherited members.
        // For a single-inheritance class this is exactly the old single chain.
        val list = mutableListOf<WrappedClass>()
        val seen = mutableSetOf<String>()
        for (base in cls.baseClasses) {
            val baseType = base.type ?: continue
            resolve(baseType)
            var baseCls = tracker.classes[baseType.toString()]
            while (baseCls != null && seen.add(baseCls.type.toString())) {
                list.add(baseCls)
                baseCls = tracker.classes[baseCls.baseClass?.toString()]
            }
        }
        return list
    }

    operator fun plus(wrappedClass: WrappedClass): ResolveContext =
        copy(currentNamer = namer.namerFor(wrappedClass), mappingCache = mappingCache)

    operator fun plus(wrappedClass: WrappedNamespace): ResolveContext =
        copy(currentNamer = namer.namerFor(wrappedClass), mappingCache = mappingCache)

    fun withClasses(classes: List<WrappedClass>) = copy(
        tracker = ResolveTracker(classes.associateBy { it.type.toString() }.toMutableMap()),
        namer = NameHandler()
    )

    fun withPolicy(policy: ReferencePolicy) =
        copy(typeMapping = typeMapper(policy), namer = NameHandler())

    // Swap ONLY the policy (typeMapping), preserving the namer, tracker and
    // mappingCache. Used by the multi-pass forcing resolve, which switches policy
    // across passes (main policy -> INCLUDE_MISSING for the container -> main policy)
    // while accumulating into a single shared tracker. Unlike `withPolicy`, it must
    // NOT reset the NameHandler:
    // resetting it mid-stream (as withPolicy does, since it normally pairs with a
    // fresh withClasses) would re-number already-established classes and risk
    // inconsistent generated names across the passes.
    fun withPolicyKeepingNamer(policy: ReferencePolicy) = copy(typeMapping = typeMapper(policy))

    suspend fun canAssign(type: WrappedType): Boolean {
        resolve(type) ?: return true
        if (type.isConst) {
            return false
        }
        if (type.isReturnable) {
            return true
        }
        val resolvedClass = tracker.classes[type.toString()] ?: return true
        if (resolvedClass.metadata.hasPrivateConstField) {
            return false
        }
        // A `= delete`d/non-public copy assignment is filtered out before it becomes a
        // child, but it was recorded in metadata at parse time: the field's `field = *value`
        // setter won't compile, so the type is unassignable (T-skip drops the setter).
        if (resolvedClass.metadata.hasDeletedCopyAssignment) {
            return false
        }
        resolvedClass.children.filterIsInstance<WrappedMethod>()
            .find { Operator.from(it) == BasicAssignmentOperator.ASSIGN }
            ?.let {
                return true
            }
        return resolvedClass.children.filterIsInstance<WrappedField>().all { f ->
            canAssign(f.type)
        }
    }

    // True unless [type] resolves to a class whose copy constructor is `= delete`d or
    // non-public. A by-value return/field is materialized by copy-constructing into a
    // Holder buffer (placement-new), so a non-copy-constructible element type is
    // unmodelable and the method/field must be dropped (T-skip). Reads the metadata flag
    // recorded at parse time: the offending constructor cursor is filtered out (non-public/
    // NotAvailable) before it ever becomes a resolved child, so it can't be re-derived from
    // children here. Conservative: any type we can't find, or one with no deleted-copy
    // record, is treated as copyable so ordinary implicitly-copyable classes (which declare
    // no copy ctor at all) are unaffected.
    suspend fun canCopyConstruct(type: WrappedType): Boolean {
        resolve(type) ?: return true
        val key = if (type.isConst) type.unconst else type
        val resolvedClass = tracker.classes[key.toString()]
            ?: tracker.classes[type.toString()] ?: return true
        return !resolvedClass.metadata.hasDeletedCopyConstructor
    }

    suspend fun <T> notifyFailed(
        element: WrappedElement?,
        type: WrappedType?,
        message: String,
        // (#470) True when [message] already spells [type], so a member's reason does not
        // name it twice. Said per call site: a substring test is fooled by a short type
        // (`int` inside "pointed").
        messageNamesType: Boolean = false
    ): T? {
        // Ledger every resolve-phase drop so the end-of-run report can diff it against
        // the requested allowlist. This is the central choke point: every model element
        // that fails to resolve returns through here, so recording once covers the
        // method/field/class drop sites uniformly. The (debug-gated) log line stays for
        // the live KRAPPER_DEBUG_RESOLVE trace.
        // (#403) A class is named by its type: a specialization's own name is its template's
        // (`p::Hbp` for `p::Hbp<int>`), so its row would not name what was dropped. (#441) A
        // member is named `$type::member` under its class, as DEDUP and GENERATE rows are: its
        // own spelling (`fun begin(): …`) does not say which instantiation lost it. A parameter
        // is named under its method, `$type::method(param)`. The type that failed, which the
        // member's own spelling used to carry, moves into the reason.
        val member = when (element) {
            is WrappedMethod -> element.name

            is WrappedField -> element.name

            is WrappedArgument -> (element.parent as? WrappedMethod)?.let {
                "${it.name}(${element.name})"
            }

            else -> null
        }
        val owner = element?.parentClass?.type
        val function = element as? WrappedMethod ?: element?.parent as? WrappedMethod
        val (symbol, reason) = when {
            element is WrappedClass -> element.type to message

            member != null && owner != null ->
                "$owner::$member" to
                    if (type == null || messageNamesType) message else "$message: $type"

            else -> (element ?: type) to message
        }
        dropLedger.record(
            symbol = symbol?.toString() ?: "<unknown>",
            reason = reason,
            phase = DropPhase.RESOLVE,
            location = element?.sourceLocation,
            owner = owner?.takeIf { member != null }?.toString() ?: function?.usr
        )
        if (debugFilter?.invoke(element, type, message) == true) {
            Log.w("$element failed resolving $type: $message")
        }
        return null
    }

    companion object {
        val Empty: ResolveContext
            get() = ResolveContext(
                ResolveTracker(mutableMapOf()),
                object : Resolver {
                    override suspend fun resolve(
                        type: WrappedType,
                        context: ResolveContext
                    ): Pair<ResolvedClass, WrappedClass>? = null

                    override fun resolveTemplate(
                        type: WrappedType,
                        context: ResolveContext
                    ): WrappedTemplate = error("Not found")

                    override suspend fun findClasses(filter: ElementFilter): List<WrappedClass> =
                        emptyList()
                },
                { _, _ -> RemoveElement },
                NameHandler(),
                NameHandler.Empty
            )
    }
}

// #498: true when using this type emits a pointer or reference to an array, at any depth. It would
// be spelled `int[3]*`, which neither C++ nor the C header can parse. An array that is itself a
// template argument (`Box<int[3]>`) is spelled correctly.
private val WrappedType.namesArrayPointer: Boolean
    get() = when (this) {
        is WrappedModifiedType ->
            ((isPointer || isReference) && baseType.isArray) || baseType.namesArrayPointer

        is WrappedPrefixedType -> baseType.namesArrayPointer

        // A callback typedef is only named here (`Box<Cb>`), so its signature is not emitted.
        is WrappedTemplateType -> templateArgs.any { !it.isCallback && it.namesArrayPointer }

        // The C header redeclares the typedef, signature and all.
        is WrappedFunctionPointer -> (argTypes + returnType).any { it.namesArrayPointer }

        // An array is one leaf, element and all: `int (*[2])[3]` is `int[3]*[2]`.
        is WrappedTypeReference -> "]*" in name || "]&" in name

        else -> false
    }

// A function-pointer typedef, or a pointer or reference to one.
private val WrappedType.isCallback: Boolean
    get() = when (this) {
        is WrappedModifiedType -> baseType.isCallback
        is WrappedPrefixedType -> baseType.isCallback
        else -> this is WrappedFunctionPointer
    }

private fun typeMapper(policy: ReferencePolicy): TypeMapping {
    val mapper: TypeMapping = when (policy) {
        ReferencePolicy.IGNORE_MISSING -> { t, context ->
            t.operateOn {
                if (context.tracker.canResolve(it, context)) {
                    ElementUnchanged
                } else {
                    RemoveElement
                }
            }
        }

        // Keep the C++ spelling (the wrapper casts its `void*` back to it) but give the
        // unresolvable class no binding; a by-value use is dropped where it is resolved
        // (#268). Replacing the class with `void*` made `T*` a `void**` the wrapper could
        // not pass to `T*`.
        ReferencePolicy.OPAQUE_MISSING -> { t, context ->
            t.operateOn {
                if (it is WrappedOpaqueType || context.tracker.canResolve(it, context)) {
                    ElementUnchanged
                } else {
                    ReplaceWith(WrappedOpaqueType(it))
                }
            }
        }

        ReferencePolicy.THROW_MISSING -> { t, context ->
            t.operateOn {
                if (context.tracker.canResolve(it, context)) {
                    ElementUnchanged
                } else {
                    throw IllegalStateException("Cannot resolve $it")
                }
            }
        }

        ReferencePolicy.INCLUDE_MISSING -> { t, context ->
            t.operateOn {
                if (it.isArray) return@operateOn RemoveElement
                if (!context.tracker.canResolve(it, context)) {
                    try {
                        if (context.tracker.resolvedClasses[it.toString()] != null) {
                            return@operateOn RemoveElement
                        }
                        // Cycle guard: an outer frame may already be expanding this very
                        // leaf (Clang's AST is densely cyclic — mutual Decl refs, CRTP
                        // bases, pointer/ref members back into the hierarchy). If so, don't
                        // recurse; the outer frame will store it. Key on the leaf `it` —
                        // exactly what canResolve queries — NOT the wrapped carrier `t`
                        // (e.g. `const clang::X &`). When a class is reached only through a
                        // wrapped carrier, a `t`-keyed marker never matches the leaf the
                        // guard checks, so a base/member edge re-entering the in-flight
                        // class isn't deduped and resolution descends until the native
                        // stack overflows.
                        if (context.tracker.otherResolved.contains(it.toString())) {
                            baseBindProfiler.recordInclude(reentry = true)
                            return@operateOn ElementUnchanged
                        }
                        context.growthCut(it)?.let { return@operateOn it }
                        baseBindProfiler.recordInclude(reentry = false)
                        context.tracker.otherResolved.add(it.toString())
                        try {
                            // Reference expansion: keep the legacy hard-fail when a
                            // pulled class's primary base can't resolve (don't
                            // resurrect transitively-referenced subclasses + their
                            // incomplete-at-emit bases). Listed/found classes still
                            // drop-to-borrowed via their own resolve context — as does an
                            // EXPLICITLY-FORCED instantiation target (in forcingTargetKeys),
                            // which is a requested binding, not an incidental reference.
                            val dropBase = it.toString() in context.forcingTargetKeys
                            val (resolved, wrapper) =
                                context.resolver.resolve(
                                    it,
                                    context.copy(dropUnresolvablePrimaryBase = dropBase)
                                ) ?: error("Couldn't include $it, resolve failed")
                            if (!resolved.isNotEmpty()) {
                                return@operateOn RemoveElement
                            }
                            context.tracker.resolvedClasses[resolved.type.toString()] = resolved
                            context.tracker.classes[wrapper.type.toString()] = wrapper
                        } finally {
                            context.tracker.otherResolved.remove(it.toString())
                        }
                    } catch (original: Throwable) {
                        try {
                            // Its ok to not have a class if this reference points at a template.
                            context.resolver.resolveTemplate(it, context)
                            context.tracker.otherResolved.add(it.toString())
                        } catch (template: Throwable) {
                            return@operateOn RemoveElement
                        }
                    }
                }
                ElementUnchanged
            }
        }
    }
    // INCLUDE_MISSING binds the basic_string class itself (so std::string returns surface
    // as the wrapped Basic_string__Char) — leave it untouched so its output stays
    // byte-identical. Under the missing-tolerant policies, first normalize an unbound
    // canonical `basic_string<char>` to `std::string` so it survives as a STRING boundary
    // instead of being dropped/opaqued. See [normalizeMissingCharString].
    if (policy == ReferencePolicy.INCLUDE_MISSING) return mapper
    return { t, context ->
        val normalized = t.normalizeMissingCharString(context)
        val result = mapper(normalized, context)
        // When normalization rewrote `t` (basic_string<char> -> std::string) but the mapper
        // then left the result unchanged (std::string resolves cleanly), `map()` would read
        // ElementUnchanged as "keep the ORIGINAL `t`" and discard the rewrite. Surface the
        // normalized type as a ReplaceWith so the std::string actually flows through.
        if (normalized.toString() == t.toString()) {
            result
        } else {
            when (result) {
                ElementUnchanged -> ReplaceWith(normalized)
                else -> result
            }
        }
    }
}

/**
 * #363: what INCLUDE_MISSING maps [type] to when it grows from a class still being resolved
 * from the same pattern, or null when it does not. Binding it would name a larger one in turn
 * (`template<class T> struct G { G<T*> *next(); }`), without end: [growsFrom] is what makes
 * stopping there certain to terminate. Comparing patterns keeps a chain that grows into another
 * partial or explicit specialization (`G<T*>`'s own body) binding whole.
 *
 * The cut holds only on this path, so the member naming [type] is kept until
 * [settleGrowthCuts] decides it over every path.
 */
private fun ResolveContext.growthCut(type: WrappedType): MapResult? {
    if (type !is WrappedTemplateType) return null
    val key = type.toString()
    if (key in tracker.settledCuts) return RemoveElement
    if (tracker.resolving.none { growsFromSamePattern(type, it.cls.type) }) return null
    tracker.growthCuts[key] = type
    return ElementUnchanged
}

// Whether [type] grows from [earlier] and binds from the same pattern: where a growth cut stops.
private fun ResolveContext.growsFromSamePattern(type: WrappedType, earlier: WrappedType) =
    type is WrappedTemplateType && earlier is WrappedTemplateType &&
        type.baseType.toString() == earlier.baseType.toString() && type.growsFrom(earlier) &&
        patternOf(type).let { it != null && it === patternOf(earlier) }

/**
 * #363/#367: settle the pending growth cuts. The resolve expanded each class once, on the first
 * path that reached it, so a cut met below it reflects that path alone. A specialization binds
 * iff some path from a requested class reaches it with nothing on it growing from an earlier
 * class of the same pattern, which depends on the classes requested and not on the order they
 * were met in. So each pending cut such a path reaches is bound, by resolving its holder again
 * under that path, and the search repeats over what that expanded. The cuts no path reaches are
 * handed to the run's ledger, and the classes naming them resolved again, dropping those members.
 */
suspend fun ResolveContext.settleGrowthCuts() {
    // A holder whose resolve never reaches the cut it names (an earlier template argument drops
    // the member first): no path binds the cut through it.
    val dead = mutableSetOf<Pair<String, String>>()
    while (true) {
        val pending = tracker.growthCuts.filterKeys {
            it !in tracker.settledCuts && it !in tracker.resolvedClasses
        }
        if (pending.isEmpty()) return
        val grows = growthPairs(pending.values)
        val reached = tracker.pathsTo(pending.keys, grows, dead)
        for ((cut, path) in reached) {
            if (cut in tracker.resolvedClasses) continue
            tracker.resolveAgain(path.last(), path.dropLast(1))
            if (cut !in tracker.resolvedClasses) dead += path.last().key to cut
        }
        if (reached.isNotEmpty()) continue
        for (key in pending.keys.sorted()) {
            // The largest class it grows from among those expanded: one is on every path to it.
            val from = grows.getValue(key).filter { it in tracker.expansions }
            val outer = from.filter { a -> from.none { a in grows[it].orEmpty() } }.min()
            KrapperRun.current.growthCutRows.getOrPut(key) {
                DropRecord(
                    key,
                    "INCLUDE_MISSING stopped here: it is bound from the same pattern as $outer " +
                        "and its arguments grow from $outer's, and every path that names it " +
                        "passes a specialization it grows from this way, so each such " +
                        "specialization would name a larger one without end. The members " +
                        "naming it are not bound; instantiate $key explicitly to bind it",
                    DropPhase.RESOLVE,
                    patternOf(pending.getValue(key))?.sourceLocation
                )
            }
        }
        tracker.settledCuts += pending.keys
        tracker.resolvedClasses.keys.mapNotNull { tracker.expansions[it] }
            .filter { holder -> holder.leafKeys().any { it in pending } }
            .forEach { tracker.resolveAgain(it) }
    }
}

// For each template class resolved and each [pending] cut, the others it grows from in the same
// pattern, when there are any.
private fun ResolveContext.growthPairs(
    pending: Collection<WrappedTemplateType>
): Map<String, Set<String>> = (tracker.expansions.values.map { it.cls.type } + pending)
    .filterIsInstance<WrappedTemplateType>()
    .groupBy { it.baseType.toString() }.values
    .flatMap { group ->
        group.map { type ->
            type.toString() to group.filter { growsFromSamePattern(type, it) }
                .mapTo(mutableSetOf()) { it.toString() }
        }
    }
    .filter { it.second.isNotEmpty() }
    .toMap()

/**
 * #367: for each of [cuts] some path reaches, the resolves along one such path, from a requested
 * class to the one naming the cut. A path continues through bound classes only, and stops where
 * a class grows from an earlier one on it ([grows]).
 *
 * The state a class is searched under is the set of classes on the path that can still stop it
 * further on: those something reachable from it grows from, reachable without passing that class
 * again. Passing it again puts it back on the path anyway, so dropping the others changes no
 * decision. A class is searched again only under a state holding none of the ones it was searched
 * under before. Deciding whether a non-growing path exists is NP-complete in general (paths
 * avoiding forbidden pairs, Gabow, Maheshwari and Osterweil 1976), and this search is too: it can
 * take up to 2^n states at a class below which n distinct classes can each still stop a path
 * without being passed again, such as a class below a chain of n diamonds, one branch of each
 * through a growing specialization, that names each grown one directly.
 *
 * #373: so the search runs over sorted roots and edges and stops after [GROWTH_SEARCH_BUDGET]
 * steps, a state entered plus each earlier state of its class it is compared with. Exhausting the
 * budget fails the run with a diagnostic naming the cuts left undecided: binding them, or not, by
 * whatever the search had met so far would depend on the order it met classes in. The steps are a
 * function of the round's graph, so the same header trips at the same place; the round-1 graph is
 * itself the first-path expansion, so near the limit member order can still move the trip. The
 * budget is per call, and [settleGrowthCuts] calls this once a round, so a run may search up to
 * its rounds times the budget.
 */
private suspend fun ResolveTracker.pathsTo(
    cuts: Set<String>,
    grows: Map<String, Set<String>>,
    dead: Set<Pair<String, String>>
): Map<String, List<Expansion>> {
    val edges = resolvedClasses.keys.mapNotNull { expansions[it] }.associate { expansion ->
        expansion.key to
            expansion.leafKeys().filter { it in cuts || it in resolvedClasses }.sorted()
    }
    val namedBy = mutableMapOf<String, MutableList<String>>()
    edges.forEach { (key, names) ->
        names.forEach { namedBy.getOrPut(it) { mutableListOf() } += key }
    }
    // For each class, the classes that can still stop a path from it: something reachable from it
    // grows from them, without passing them again.
    val relevant = mutableMapOf<String, MutableSet<String>>()
    for ((grower, from) in grows) {
        for (stopper in from) {
            val reaching = namedBy[grower].orEmpty().toMutableSet()
            val queue = ArrayDeque(reaching)
            while (queue.isNotEmpty()) {
                val key = queue.removeFirst()
                relevant.getOrPut(key) { mutableSetOf() } += stopper
                if (key == stopper) continue
                namedBy[key].orEmpty().filter { reaching.add(it) }.forEach { queue += it }
            }
        }
    }
    val searched = mutableMapOf<String, MutableList<Set<String>>>()
    val found = mutableMapOf<String, List<Expansion>>()
    var steps = 0L
    fun search(prefix: List<Expansion>, key: String, above: Set<String>) {
        val names = edges[key] ?: return
        if (found.size == cuts.size) return
        val onPath = (above + key).intersect(relevant[key].orEmpty())
        val before = searched.getOrPut(key) { mutableListOf() }
        steps += before.size + 1
        if (steps > GROWTH_SEARCH_BUDGET) throw SearchExhausted()
        if (before.any { onPath.containsAll(it) }) return
        before += onPath
        val path = prefix + expansions.getValue(key)
        for (next in names) {
            if (grows[next].orEmpty().any { it in onPath } || key to next in dead) continue
            if (next in cuts) found.getOrPut(next) { path } else search(path, next, onPath)
        }
    }
    try {
        requested.sorted().forEach { search(emptyList(), it, emptySet()) }
    } catch (_: SearchExhausted) {
        val undecided = (cuts - found.keys).sorted()
        val budget = "budget of $GROWTH_SEARCH_BUDGET steps"
        Log.diagnostic(
            Diagnostic(
                Severity.ERROR,
                "INCLUDE_MISSING could not decide whether ${undecided.joinToString()} should " +
                    "bind: the search for a path from a requested class that reaches it without " +
                    "growing ran out of its $budget (#373). Deciding by what the search had met " +
                    "so far would depend on the order it met classes in, so the run stops. " +
                    "Narrow the classes requested",
                symbol = undecided.first(),
                phase = DiagnosticPhase.RESOLVE
            )
        )
        // #376: the diagnostic names the cuts; the failure only points at it, as a failed
        // wrapper compile's does, so the CLI does not print the whole text twice.
        error(
            "INCLUDE_MISSING's growth search ran out of its $budget; the error diagnostic " +
                "names the cuts it left undecided"
        )
    }
    return found
}

// #373: the steps [pathsTo] may take in one round before it gives up: a few seconds' search,
// against about a thousand for a 16-link diamond chain searched in the order it is linear in.
private const val GROWTH_SEARCH_BUDGET = 1_000_000L

private class SearchExhausted : RuntimeException()

// Resolve [expansion]'s class again, under [path] (the classes it is named from, outermost
// first) and a fresh mapping cache.
private suspend fun ResolveTracker.resolveAgain(
    expansion: Expansion,
    path: List<Expansion> = emptyList()
) {
    val key = expansion.key
    if (key !in resolvedClasses) return
    resolving += path
    val resolved = try {
        expansion.cls.resolve(expansion.context.copy(mappingCache = mutableMapOf()))
    } finally {
        repeat(path.size) { resolving.removeLast() }
    }
    if (resolved == null) resolvedClasses.remove(key) else resolvedClasses[key] = resolved
}

private val Expansion.key get() = cls.type.toString()

// The spellings of the classes [Expansion.named] names, as INCLUDE_MISSING meets them.
private suspend fun Expansion.leafKeys(): List<String> = buildList {
    named.forEach { type ->
        type.operateOn {
            add(it.toString())
            ElementUnchanged
        }
    }
}

// The pattern [type] binds the members of: its primary template's, unless the parse recorded
// another for it (#332).
private fun ResolveContext.patternOf(type: WrappedTemplateType): WrappedTemplate? {
    val template = runCatching { resolver.resolveTemplate(type.baseType, this) }.getOrNull()
    return template?.specializations?.get(type.toString())?.pattern ?: template
}

// libstdc++ spells std::string's canonical type as the ABI-tagged template
// `std::__cxx11::basic_string<char,...>` (or the plain `std::basic_string<char,...>`),
// NOT the literal `std::string`. A method returning one by value (e.g. Clang's
// `QualType::getAsString` / `NamedDecl::getNameAsString`) thus carries a template type
// that — under a scoped (`only(...)`) import whose allowlist doesn't bind basic_string —
// matches neither the STRING fast-path nor any tracked class, so a missing-tolerant
// policy silently DROPS the whole method (self-bootstrap GAP B).
private val CHAR_BASIC_STRING_BASES = setOf("std::basic_string", "std::__cxx11::basic_string")

/**
 * Normalize an unbound canonical `basic_string<char,...>` anywhere in [this] to the
 * always-available `std::string`, so it rides the existing STRING -> `const char*` ->
 * Kotlin String marshalling (the same destination [Parsing.rewriteViewReturns] routes
 * `llvm::StringRef` to) instead of being dropped/opaqued as a missing reference. char-only:
 * `wstring`/`u16string`/`u32string` (`basic_string<wchar_t>`/`<char16_t>`/`<char32_t>`) are
 * NOT `char*` strings, so they are left untouched and follow the normal policy behavior.
 *
 * Descends only carriers the STRING boundary can actually marshal: by-value, `const`, and
 * reference (`&`), re-wrapping the basic_string node through them. A POINTER (`*`) or array
 * (`[]`) carrier is a HARD STOP — a `std::string*` out-param (e.g. `clang::Decl::getAvailability(
 * std::string*)`) can't ride the `const char*` boundary: the cast-var is declared with the
 * pointer-typed `targetType`, so normalizing it would emit `std::string* x = std::string(arg)`,
 * which does not compile and aborts the whole wrapper build. Leaving such a type unbound makes
 * the arg/method DROP cleanly (the pre-GAP-B behavior) instead of producing broken codegen.
 * Matches the basic_string node even for the multi-arg `<char, char_traits<char>,
 * allocator<char>>` spelling. Gated on the basic_string class being UNRESOLVABLE: when it IS
 * bound (an explicit allowlist entry) the type is left as the wrapped class.
 */
private suspend fun WrappedType.normalizeMissingCharString(context: ResolveContext): WrappedType =
    when {
        // Pointer / array carrier: cannot marshal through the const char* boundary — stop.
        this is WrappedModifiedType && (modifier == "*" || modifier == "[]") -> this

        this is WrappedModifiedType ->
            WrappedModifiedType(baseType.normalizeMissingCharString(context), modifier)

        this is WrappedPrefixedType ->
            WrappedPrefixedType(baseType.normalizeMissingCharString(context), modifier)

        this is WrappedTemplateType &&
            baseType.toString() in CHAR_BASIC_STRING_BASES &&
            templateArgs.firstOrNull()?.toString() == "char" &&
            !context.tracker.canResolve(this, context) ->
            WrappedType("std::string")

        // A non-string template still carries value-position args (e.g. a by-value
        // `pair<std::string,int>`); descend into them so a nested marshallable string survives.
        this is WrappedTemplateType ->
            WrappedTemplateType(
                baseType,
                templateArgs.map {
                    it.normalizeMissingCharString(context)
                }
            )

        else -> this
    }

suspend fun WrappedType.operateOn(typeHandler: suspend (WrappedType) -> MapResult): MapResult {
    when {
        this is WrappedModifiedType -> {
            return (baseType.operateOn(typeHandler)).wrapOnReplace {
                WrappedModifiedType(it, modifier)
            }
        }

        this is WrappedPrefixedType -> {
            return (baseType.operateOn(typeHandler)).wrapOnReplace {
                WrappedPrefixedType(it, modifier)
            }
        }

        this is WrappedTypeReference && this.isArray -> {
            return (arrayType.operateOn(typeHandler)).wrapOnReplace {
                arrayOf(it)
            }
        }

        this is WrappedTemplateType -> return handleTemplate(typeHandler)

        this.isPointer -> return (pointed.operateOn(typeHandler)).wrapOnReplace {
            pointerTo(it)
        }

        this.isReference -> return (unreferenced.operateOn(typeHandler)).wrapOnReplace {
            referenceTo(it)
        }

        else -> return typeHandler(this)
    }
}

private suspend fun WrappedTemplateType.handleTemplate(
    typeHandler: suspend (WrappedType) -> MapResult
): MapResult {
    val templates = templateArgs.map {
        when (val result = it.operateOn(typeHandler)) {
            RemoveElement -> return RemoveElement
            ElementUnchanged -> it
            is ReplaceWith -> result.replacement
        }
    }
    val mappedTemplates = WrappedTemplateType(baseType, templates)
    return when (val result = typeHandler(mappedTemplates)) {
        RemoveElement -> RemoveElement
        ElementUnchanged -> ReplaceWith(mappedTemplates)
        is ReplaceWith -> result
    }
}

inline fun MapResult.wrapOnReplace(typeWrapping: (WrappedType) -> WrappedType): MapResult =
    when (this) {
        is ReplaceWith -> ReplaceWith(typeWrapping(replacement))
        RemoveElement -> this
        ElementUnchanged -> this
    }

fun toResolvedCppType(type: WrappedType) = ResolvedCppType(
    type.toString(),
    if (type.isPointer) {
        nullable(toResolvedKotlinType(type.kotlinType))
    } else {
        toResolvedKotlinType(type.kotlinType)
    },
    toResolvedCType(type.cType),
    when {
        type.isString -> STRING_CAST
        type.isPointer && type.pointed.isString -> POINTED_STRING_CAST
        type.isNative || (type.isPointer && type.pointed.isNative) -> NATIVE
        else -> CAST
    },
    funcPointer = (type as? WrappedFunctionPointer)?.let {
        // Use the original C++ element types (not their reduced cType forms) so the
        // re-declared typedef is identical to the one in the user's header. A
        // typedef redefinition with the same type is legal C++; a reduced form
        // (e.g. an enum arg collapsed to `unsigned int`, or a reference to `void*`)
        // would instead be a conflicting redefinition and fail to compile.
        ResolvedFunctionPointer(
            it.cName,
            it.returnType.toString(),
            it.argTypes.map { arg -> arg.toString() },
            it.cppName
        )
    }
)

// A Kotlin type's name with its type arguments: `std.Vector<kotlin.Int>`.
private fun ResolvedKotlinType.identity(): String = fullyQualified +
    if (templates.isEmpty()) "" else templates.joinToString(", ", "<", ">") { it.identity() }

fun toResolvedCType(type: WrappedType) = ResolvedCType(
    type.toString(),
    type.isVoid,
    cppName = (type as? WrappedFunctionPointer)?.cppName?.takeIf { it != type.cName }
)

fun toResolvedKotlinType(kotlinType: WrappedKotlinType): ResolvedKotlinType {
    if (kotlinType is EnumKotlinType) {
        // A generated `enum class`: not a `.ptr`-backed wrapper, so isWrapper=false.
        // The entries drive the enum-class declaration + boundary conversions; see
        // KotlinWriter.
        return ResolvedKotlinType(
            qualifyList = kotlinType.fullyQualified.first().trimEnd('?').split('.'),
            isWrapper = false,
            enumEntries = kotlinType.constants.map { ResolvedEnumEntry(it.name, it.value) },
            enumUnderlying = toResolvedKotlinType(kotlinType.underlying)
        )
    }
    if (kotlinType is NullableKotlinType) {
        return toResolvedKotlinType(kotlinType.base).copy(
            isWrapper = kotlinType.isWrapper,
            isNullable = true
        )
    }
    if (kotlinType is TemplatedKotlinType) {
        return toResolvedKotlinType(kotlinType.baseType).copy(
            isWrapper = kotlinType.isWrapper,
            templates = kotlinType.templateTypes.map {
                toResolvedKotlinType(it)
            }
        )
    }
    return ResolvedKotlinType(
        kotlinType.fullyQualified.first().trimEnd('?'),
        kotlinType.isWrapper,
        kotlinType.name.endsWith('?')
    )
}
