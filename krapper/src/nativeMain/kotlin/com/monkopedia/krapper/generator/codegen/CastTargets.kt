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
package com.monkopedia.krapper.generator.codegen

import com.monkopedia.krapper.generator.GenerationContext
import com.monkopedia.krapper.generator.resolvedmodel.MethodType
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedClass
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedElement
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedField
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedMethod
import com.monkopedia.krapper.generator.resolvedmodel.recursiveSequence
import com.monkopedia.krapper.generator.resolvedmodel.type.ResolvedCType
import com.monkopedia.krapper.generator.resolvedmodel.type.plainDeclaredName

// The opaque-pointer C type the upcast helpers take and return (`void* D_as_B(void*)`).
// Shared by CppWriter (definition) and HeaderWriter (declaration).
internal val VOID_PTR = ResolvedCType("void*")

// One generated upcast: derived class [cls] -> a (transitive) public base [base].
// Backs `D.asB()` in Kotlin and the `D_as_B` static_cast helper in C.
data class CastTarget(val cls: ResolvedClass, val base: ResolvedClass) {
    // The base's plain declared Kotlin name (no nullable suffix), e.g. "Drawable2": not the
    // alias a file importing another class of that name gives it, which outlives the file.
    val baseKotlinName: String
        get() = base.type.kotlinType.plainDeclaredName

    // The Kotlin upcast member name, e.g. `asDrawable2`.
    val kotlinMethodName: String
        get() = "as$baseKotlinName"

    val isRefused: Boolean
        get() = base.type.toString() in cls.refusedUpcasts
}

/**
 * The names of the C cast helpers of a model of [elements], e.g. `Widget2_as_Drawable2`. Built
 * from the same model in CppWriter (emits the body), HeaderWriter (emits the declaration) and
 * KotlinWriter (calls it), so each gives a helper the same name.
 */
internal class CastHelperNames(elements: List<ResolvedElement>) {
    // A class `D` with a method `as_b` already has a `D_as_b`.
    private val taken = elements.recursiveSequence().flatMapTo(mutableSetOf()) {
        when (it) {
            is ResolvedMethod -> listOfNotNull(it.uniqueCName)
            is ResolvedField -> listOfNotNull(it.getter.uniqueCName, it.setter.uniqueCName)
            else -> emptyList()
        }
    }

    operator fun get(target: CastTarget) = name(target.cls, "as", target.base)

    // `_dyncast_` rather than `_as_`, so a bidirectionally-cast B/D pair can't collide.
    operator fun get(target: DownCastTarget) = name(target.base, "dyncast", target.derived)

    private fun name(from: ResolvedClass, cast: String, to: ResolvedClass): String {
        val (fromName, toName) = from.type.toString().exactName() to to.type.toString().exactName()
        // A name of either class may spell the separator itself (`X::as`).
        val distinct = listOf(fromName, toName).none { "_${cast}_" in "_${it}_" }
        var name = fromName + (if (distinct) "_${cast}_" else "_0${cast}_") + toName
        // No other helper's name starts so: `exactName` follows a leading `_` with a digit.
        while (name in taken) name = "_$name"
        return name
    }
}

private const val ESCAPED = "_<>, *&"

/**
 * This C++ type as an identifier no other type has (`a::B` is `a_B`, `a_B` is `a_1B`), unlike
 * [cleanupName]. It depends on the type alone, so that separately generated modules agree on it
 * (#520). `::` is `_`, which no digit can follow in C++, so `_` and a digit stands for any other
 * character an identifier cannot have, and for `_`.
 */
internal fun String.exactName(): String = split("::").joinToString("_") { part ->
    part.map { c ->
        val code = ESCAPED.indexOf(c) + 1
        when {
            code > 0 -> "_$code"
            c in '0'..'9' || c in 'a'..'z' || c in 'A'..'Z' -> "$c"
            else -> "_0" + c.code.toString(16).padStart(4, '0')
        }
    }.joinToString("")
}

// Every (D, B) upcast helper to generate for [cls]: [nonVirtualCastTargets], then each direct
// virtual base (#520), whose offset the static_cast reads from the object. What lies beyond a
// virtual base is reached by casting again from it: a cast past it may be ambiguous where no
// one-step cast is. None clang refuses ([ResolvedClass.refusedUpcasts]).
fun castTargetsFor(cls: ResolvedClass, lookup: (String) -> ResolvedClass?): List<CastTarget> {
    val targets = nonVirtualCastTargets(cls, lookup)
    val virtual = cls.allBaseClasses.filter { it.isVirtualBase && it.isPublic }
        .mapNotNull { lookup(it.type.toString()) }
        .filter { base -> targets.none { it.base === base } }
        .map { CastTarget(cls, it) }
        .filterNot { it.isRefused }
    return targets + virtual
}

// Each public, non-virtual base in the FULL transitive superclass set (primary + secondary):
// the bases a down-cast can start from, as none can from a virtual base. A base whose binding
// wasn't generated is skipped (no wrapper type to return). [lookup] resolves a base's C++ type
// string to its binding.
private fun nonVirtualCastTargets(
    cls: ResolvedClass,
    lookup: (String) -> ResolvedClass?
): List<CastTarget> {
    val result = mutableListOf<CastTarget>()
    val seen = mutableSetOf<String>()
    // BFS over direct bases, then their bases, etc. A virtual base on this path is
    // skipped; we stop exploring that path's sub-tree. If those same ancestors are
    // reachable via another non-virtual path, `seen` lets them through normally.
    val queue = ArrayDeque(cls.allBaseClasses)
    while (queue.isNotEmpty()) {
        val multiBase = queue.removeFirst()
        if (multiBase.isVirtualBase || !multiBase.isPublic) continue
        val baseTypeStr = multiBase.type.toString()
        if (!seen.add(baseTypeStr)) continue
        val baseCls = lookup(baseTypeStr) ?: continue
        result.add(CastTarget(cls, baseCls))
        queue.addAll(baseCls.allBaseClasses)
    }
    return result.filterNot { it.isRefused }
}

// One generated DOWN-cast: base class [base] -> a (transitive) bound derived [derived].
// Backs the nullable `B.asD(): D?` in Kotlin and the `B_dyncast_D` C helper, a checked
// cast that returns the `D*` only when the runtime object really is a `D` (else null).
//
// [useLlvmDynCast] picks the runtime-check MECHANISM (see downCastTargetsFor): true ->
// LLVM-style `llvm::dyn_cast_or_null<D>` via the derived's static `classof` (the only
// thing that works when the library is compiled `-fno-rtti`, e.g. Clang/LLVM); false ->
// the generic `dynamic_cast<D*>` (standard C++ with RTTI on).
data class DownCastTarget(
    val base: ResolvedClass,
    val derived: ResolvedClass,
    val useLlvmDynCast: Boolean
) {
    // The derived's plain Kotlin name (no nullable suffix), e.g. "Derived1".
    val derivedKotlinName: String
        get() = derived.type.kotlinType.plainDeclaredName

    // The Kotlin down-cast member name, e.g. `asDerived1` (returns a nullable `Derived1?`).
    val kotlinMethodName: String
        get() = "as$derivedKotlinName"
}

// The static `classof` member(s) of [cls] — the LLVM-style-RTTI signal. LLVM's
// `dyn_cast<T>` routes the runtime check through `T::classof(const Root *)` (a discriminator
// /Kind-enum check), so such a type is castable WITHOUT C++ RTTI and, being compiled
// `-fno-rtti`, can NOT use `dynamic_cast`. `classof` survives resolution as a STATIC method
// (confirmed against the real Clang AST: `clang::TypeDecl::classof` et al. bind cleanly).
private fun classofMethods(cls: ResolvedClass): List<ResolvedMethod> =
    cls.children.filterIsInstance<ResolvedMethod>()
        .filter { it.methodType == MethodType.STATIC && it.name == "classof" }

// True when [cls] declares a static `classof` — i.e. it participates in LLVM-style RTTI.
private fun hasLlvmClassof(cls: ResolvedClass): Boolean = classofMethods(cls).isNotEmpty()

// The LLVM-RTTI ROOT type-string(s) that [derived]'s `classof` accepts, e.g. for
// `InheritableAttr::classof(const Attr *)` -> "clang::Attr". `dyn_cast<derived>(b)` lowers
// to `derived::classof(const Root *)`, so the operand pointer must convert to `Root *`. We
// read those Root types straight off the bound `classof` signature(s) (the first parameter,
// stripped of `const`/`&`/`*`/whitespace) rather than guessing them, so the convertibility
// gate below is exact for whatever hierarchy the model actually carries.
private fun classofRootTypeStrings(derived: ResolvedClass): Set<String> =
    classofMethods(derived).mapNotNullTo(mutableSetOf()) {
        it.args.firstOrNull()?.type?.typeString?.stripToTypeName()
    }

// Strip a parameter type spelling (`const clang::Attr *`) down to the bare class type name
// (`clang::Attr`) so it can be compared to a ResolvedClass's `type.toString()`.
private fun String.stripToTypeName(): String =
    replace("const", " ").replace("*", " ").replace("&", " ").replace(Regex("\\s+"), "").trim()

// True when `llvm::dyn_cast<derived>(base *)` is well-formed. LLVM's cast machinery accepts
// the operand in two ways, and we admit exactly those:
//
//  1. [base] is (or transitively derives from) a `classof` Root of [derived] — the plain
//     case: `base *` up-converts to the `classof(const Root *)` parameter. This is what
//     lets `dyn_cast<InheritableAttr>(Attr *)` work even though `Attr` itself declares no
//     `classof` (its subclasses' `classof` takes `const Attr *`, so `Attr` IS the Root).
//
//  2. [base] itself declares a `classof` — it is an LLVM-RTTI node in its own right, so
//     LLVM provides the cross-hierarchy bridge (e.g. `Decl`<->`DeclContext` via
//     `castFromDeclContext`). This lets `dyn_cast<TagDecl>(DeclContext *)` work even though
//     `DeclContext` is a PARALLEL base of `TagDecl`, not on the `Decl` Root chain.
//
// A mixin/utility ancestor satisfies NEITHER and is correctly rejected: `AttributeCommonInfo`
// (a base OF the Root `Attr`, with no `classof` of its own), the intrusive
// `llvm::FoldingSetBase::Node`, the CRTP `Redeclarable<T>`/`Mergeable<T>` bases of `Decl`.
// Feeding one to `classof(const Root *)` is the "cannot initialize a parameter of type
// 'const Root *' with an rvalue of type 'const Base *'" broad-surface compile error.
private fun dynCastFromBaseIsWellFormed(
    base: ResolvedClass,
    derived: ResolvedClass,
    lookup: (String) -> ResolvedClass?
): Boolean {
    if (hasLlvmClassof(base)) return true
    val roots = classofRootTypeStrings(derived)
    if (roots.isEmpty()) return false
    if (base.type.toString() in roots) return true
    // `base *` -> `Root *` is valid when Root is a (transitive, public) base of base.
    return nonVirtualCastTargets(base, lookup).any { it.base.type.toString() in roots }
}

// True when [cls] itself declares a virtual member (method or destructor) — i.e. it has
// its own vtable. `dynamic_cast<D*>(b)` requires the OPERAND type (the base) to be
// polymorphic; a non-polymorphic base has no RTTI to check, so no checked down-cast from
// it is possible (the only safe view would be an unchecked reinterpret, which defeats the
// "null when not a D" contract). We therefore skip the generic-RTTI down-cast for such a
// base. NOTE (backlog): this checks the class's OWN virtuals, not virtuals inherited from
// a polymorphic base; a class made polymorphic only by an unbound/transitive base would be
// missed. Good enough for the demo + featuregen shapes (a polymorphic base declares — or,
// via its dtor, inherits a declared — virtual directly); revisit if a real case needs the
// transitive walk.
private fun declaresVirtual(cls: ResolvedClass): Boolean =
    cls.children.any { (it as? ResolvedMethod)?.isVirtual == true }

// Every (B, D) DOWN-cast helper to generate for base [base]: the inverse of
// nonVirtualCastTargets. We scan ALL bound classes [allClasses] and, for each, ask it "which
// (transitive, non-virtual, public) bases does it reach"; whenever that set contains [base],
// `base.as<Derived>()` is a valid down-cast. Mechanism per pair: LLVM `dyn_cast` if the
// derived has a static `classof`, else generic `dynamic_cast`. [lookup] resolves a base's
// C++ type string to its binding (shared with nonVirtualCastTargets' BFS).
fun downCastTargetsFor(
    base: ResolvedClass,
    allClasses: List<ResolvedClass>,
    lookup: (String) -> ResolvedClass?
): List<DownCastTarget> {
    val baseTypeStr = base.type.toString()
    val basePolymorphic = declaresVirtual(base)
    val result = mutableListOf<DownCastTarget>()
    for (derived in allClasses) {
        if (derived.type.toString() == baseTypeStr) continue
        val reachesBase = nonVirtualCastTargets(derived, lookup).any {
            it.base.type.toString() == baseTypeStr
        }
        if (!reachesBase) continue
        // Use the LLVM `classof` down-cast only when the derived declares a `classof` (the
        // Kind-check to run) AND `llvm::dyn_cast<derived>(base *)` is actually well-formed —
        // see `dynCastFromBaseIsWellFormed`. That guards the broad-surface break where a
        // mixin/utility ancestor (e.g. `AttributeCommonInfo` above the Root `Attr`, the
        // intrusive `FoldingSetBase::Node`, the CRTP `Redeclarable<T>`/`Mergeable<T>` bases
        // of `Decl`) was fed to a `classof(const Root *)` it can't convert to. A valid base
        // (the Root, a node between Root and derived, or an LLVM-RTTI node with its own
        // `classof` such as `DeclContext`) still takes this RTTI-free path unchanged.
        val useLlvmDynCast = hasLlvmClassof(derived) &&
            dynCastFromBaseIsWellFormed(base, derived, lookup)
        // A `-fno-rtti` target library (config.noRtti) exports no `typeinfo` symbols, so the
        // generic `dynamic_cast<D*>` path below would reference a `typeinfo for D` the library
        // doesn't provide and fail to LINK (e.g. v8's TracingController / ExternalStringResource
        // against the -fno-rtti monolith). The LLVM `classof` path needs no RTTI, so keep it;
        // drop only the generic-dynamic_cast pairs.
        if (GenerationContext.current.noRtti && !useLlvmDynCast) continue
        // The generic `dynamic_cast` path needs a POLYMORPHIC base (RTTI to check). A
        // non-polymorphic base with no LLVM `classof` on the derived has no safe checked
        // down-cast at all — skip it (drop, don't emit non-compiling C). The LLVM path
        // does not need a polymorphic base (it's a Kind-enum check), so it's exempt.
        if (!useLlvmDynCast && !basePolymorphic) continue
        result.add(DownCastTarget(base, derived, useLlvmDynCast))
    }
    return result
}
