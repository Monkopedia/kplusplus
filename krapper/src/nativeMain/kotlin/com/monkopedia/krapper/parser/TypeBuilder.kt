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
package com.monkopedia.krapper.parser

import clang.AccessSpecifier
import clang.CXXBaseSpecifier
import clang.CXXRecordDecl
import clang.ClassTemplateSpecializationDecl
import clang.Decl
import clang.DeclContext
import clang.EnumDecl
import clang.NamedDecl
import clang.QualType
import clang.TagDecl
import clang.TemplateDecl
import clang.TemplateParameterList
import clang.Type
import clang.TypedefNameDecl
import clang.TypedefType
import clang.decl.Kind
import com.monkopedia.krapper.generator.model.type.WrappedEnumConstant
import com.monkopedia.krapper.generator.model.type.WrappedEnumType
import com.monkopedia.krapper.generator.model.type.WrappedFunctionPointer
import com.monkopedia.krapper.generator.model.type.WrappedTemplateRef
import com.monkopedia.krapper.generator.model.type.WrappedTemplateType
import com.monkopedia.krapper.generator.model.type.WrappedType
import com.monkopedia.krapper.generator.model.type.WrappedType.Companion.UNRESOLVABLE
import com.monkopedia.krapper.generator.model.type.WrappedType.Companion.const
import com.monkopedia.krapper.generator.model.type.WrappedType.Companion.packExpansionOf
import com.monkopedia.krapper.generator.model.type.WrappedType.Companion.pointerTo
import com.monkopedia.krapper.generator.model.type.WrappedType.Companion.referenceTo
import com.monkopedia.krapper.generator.model.type.WrappedTypeReference
import com.monkopedia.krapper.generator.model.type.WrappedTypename
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.memScoped
import kppbridge.numTemplateArgs
import kppbridge.packExpansionPattern
import kppbridge.qualifiedName
import kppbridge.templateArgAsType
import kppbridge.templateBaseName

// STRUCTURAL type construction (#44 brick 4): decode a clang::QualType's type tree into the
// same WrappedType shapes the libclang-C front-end produces, rule-for-rule against
// krapper_gen's TypeFactories.kt (`WrappedType.Companion.invoke(CValue<CXType>)` +
// `createForType`). Each branch cites the TypeFactories rule it mirrors; every deliberate
// divergence is documented in place as a Phase C normalizer entry.

// QualType::getTypePtrOrNull() is declared to return the TypeApi *interface* (the generated
// related-object-getter convention); re-wrap to the concrete Type so the shape predicates
// (which live on the concrete class) resolve. Same pattern as the type-decode probe.
internal fun QualType.typePtr(): Type? = getTypePtrOrNull()?.let { Type(it.ptr) }

// Type::getAsCXXRecordDecl() likewise returns the Api interface; re-wrap so the
// dyn-cast helpers + NamedDecl upcasts resolve.
internal fun Type.asRecord(): CXXRecordDecl? = getAsCXXRecordDecl()?.let { CXXRecordDecl(it.ptr) }

// #336: `decls()` and `bases()` return a std::vector by value, and its destructor is deferred
// on the MemScope it was allocated in. Kotlin/Native runs a scope's defers as a CHAIN (each
// one calls the one registered before it), so a scope holding N of them unwinds N frames deep
// when it closes. The parse used to keep every vector the walk asked for in its one scope
// until the walk ended, and on clang_slice.h that chain outgrew the 8 MB stack in a debug
// build. These copy the elements, which are pointers into the AST, and free the vector at once.
internal fun DeclContext.declList(): List<Decl> = memScoped { decls().filterNotNull() }

internal fun CXXRecordDecl.baseList(): List<CXXBaseSpecifier> =
    memScoped { bases().filterNotNull() }

// BRIDGE: the generated down-cast helper `Type.asTypedefType()` is missing — TypedefType's
// base list doesn't survive resolution (TypeBase.h: `class TypedefType final : public
// TypeWithKeyword, private llvm::TrailingObjects<...>`; the chain is TypedefType ->
// TypeWithKeyword -> KeywordWrapper<Type> -> Type), so CastTargets never records Type as a
// base and emits neither TypedefType.asType() nor the inverse dyn-cast (binding gap to fix
// in krapper_gen). Bridge with the exact mechanism the generated `B_dyncast_D` helper uses:
// TypedefType's static llvm `classof` (bound on its companion), then re-view the SAME
// pointer as the derived class — safe because Type is the address-identical primary base
// through that whole chain (KeywordHelpers contributes no state, so EBO applies) —
// precisely what the generated llvm::dyn_cast helper compiles to.
private fun Type.asTypedefTypeOrNull(): TypedefType? = with(TypedefType.Companion) {
    if (classof(this@asTypedefTypeOrNull)) TypedefType(ptr) else null
}

// TypeFactories.maybeConst: every shape gets the type's OWN const qualifier re-applied
// after construction (a pointee's qualifier instead nests inside, via the recursion).
private fun WrappedType.maybeConst(isConst: Boolean): WrappedType =
    if (isConst) const(this) else this

/**
 * #332: told of each class-template specialization a CONCRETE type decodes to — clang's decl
 * for it and the [WrappedTemplateType] that spells it — so the model builder can attach the
 * members clang specialized it with ([ModelBuilder] sets it for the length of one walk). The
 * decoded type is the same either way.
 */
internal var onSpecialization: ((ClassTemplateSpecializationDecl, WrappedTemplateType) -> Unit)? =
    null

private fun WrappedTemplateType.reportedFor(type: QualType): WrappedTemplateType = also {
    type.typePtr()?.asRecord()?.asClassTemplateSpecializationDecl()
        ?.let { spec -> onSpecialization?.invoke(spec, it) }
}

// cAliasTypedefElement's alias set (TypeFactories.C_ALIAS_TYPEDEFS): C typedefs whose
// Kotlin form is the platform-correct `platform.posix.<name>`, preserved by NAME instead
// of being collapsed to their underlying integer.
private val C_ALIAS_TYPEDEFS = setOf("size_t", "ssize_t", "ptrdiff_t", "intptr_t", "wchar_t")

// #123: a nested tag type (enum/record) declared `protected`/`private` cannot be NAMED
// from the wrapper's free-function context, so any signature that references it — e.g.
// `clang::ASTContext::getPredefinedSugarType(clang::Type::PredefinedSugarKind)`, whose
// param is the protected enum `clang::Type::PredefinedSugarKind` — would emit a cast to
// that inaccessible type and fail to compile. Treat such a leaf as UNRESOLVABLE so the
// resolver drops the whole method through its existing "couldn't resolve type" path
// (ModelResolution's notifyFailed, DropPhase.RESOLVE), the same as any other unbindable
// type — rather than requiring a manual per-symbol removeMethod fixup on every LLVM bump.
// AS_none (top-level, non-member tags) and AS_public members stay bindable; the check
// mirrors ModelBuilder's private/protected member filter (Decl::getAccess()).
private fun Decl.isAccessibleTagType(): Boolean =
    getAccess() != AccessSpecifier.AS_private && getAccess() != AccessSpecifier.AS_protected

/**
 * Decode [type]'s structure into a WrappedType, mirroring the libclang front-end's
 * TypeFactories dispatch (`WrappedType(CValue<CXType>, resolverBuilder)`):
 * pointer/reference recursion, template-specialization detection, the typedef reducers
 * and canonical collapse, then the record/builtin leaf — with const re-applied per level.
 */
context(scope: MemScope)
fun buildWrappedType(type: QualType): WrappedType {
    // invoke: CXType_Invalid throws; the model-construction call sites all use
    // throwOnError=false, so an unmodelable type lands as UNRESOLVABLE (skip-not-crash).
    val ty = type.typePtr() ?: return UNRESOLVABLE
    val isConst = type.isConstQualified()

    // Alias sugar detection must come FIRST: clang's shape predicates (isPointerType & co)
    // classify the CANONICAL type, while TypeFactories' pointer/reference dispatch keys on
    // the SUGARED spelling (`endsWith("*")`/`endsWith("&")`) — and an alias spells its own
    // name, never taking those branches. TypedefType covers both `typedef` and `using`
    // (both are TypedefNameDecls).
    val typedef = ty.asTypedefTypeOrNull()?.getDecl()
    if (typedef == null) {
        // invoke: CXType_RValueReference throws "RValues unsupported" -> UNRESOLVABLE
        // under the call sites' throwOnError=false.
        if (ty.isRValueReferenceType()) return UNRESOLVABLE
        if (ty.isFunctionPointerType()) {
            // A BARE function-pointer (`int (*)(int)`) spells with a trailing ')' on the
            // libclang path, so it falls through every special case to createForType's
            // `else -> WrappedType(spelling)` — an opaque named leaf. Mirror that shape.
            // The rich WrappedFunctionPointer only exists for a `typedef` over a
            // fn-pointer — functionPointerTypedef below (brick 6), reached through the
            // alias branch; a `using` fn-ptr alias collapses to THIS leaf. The same
            // PrintingPolicy bridge as spellingOf applies (a `bool` anywhere in the proto
            // prints as C's `_Bool` under the default policy; `_Bool` is not otherwise a
            // valid token in a C++ type spelling, so the blanket replace is safe).
            val spelling = type.getAsString()?.trim()?.replace("_Bool", "bool")
                ?: return UNRESOLVABLE
            return WrappedTypeReference(spelling).maybeConst(isConst)
        }
        if (ty.isPointerType()) {
            // invoke: spelling.endsWith("*") -> pointerTo(invoke(pointeeType)).maybeConst.
            // A `const Shape*`'s const belongs to the POINTEE QualType, so it nests inside
            // through the recursion — `isConst` here is only a `T* const` top-level const,
            // exactly libclang's clang_isConstQualifiedType semantics.
            return pointerTo(buildWrappedType(ty.getPointeeType())).maybeConst(isConst)
        }
        if (ty.isReferenceType()) {
            // invoke: spelling.endsWith("&") -> referenceTo(invoke(pointeeType)).maybeConst.
            // Only lvalue refs reach here (rvalue refs returned UNRESOLVABLE above), so a
            // `const Shape&` decodes as &(const(Shape)) — const INSIDE the reference.
            return referenceTo(buildWrappedType(ty.getPointeeType())).maybeConst(isConst)
        }
    }

    // #407: an alias template's specialization names the type it aliases, not a class template
    // of its own, so it decodes as that type. #411: unless that is a dependent type naming no
    // class (`__type_identity_t<_Alloc>` aliases `typename __type_identity<_Alloc>::type`), which
    // keeps the alias's written spelling, arguments included, for the rows that drop it.
    aliasedTemplateType(type)?.let { aliased ->
        val decoded = buildWrappedType(aliased)
        val namesNoClass = aliased.typePtr()?.isDependentType() == true &&
            (decoded is WrappedTypename || decoded == UNRESOLVABLE)
        val written = type.getUnqualifiedType().getAsString()?.trim()?.takeIf { namesNoClass }
        return (written?.let(::WrappedTypename) ?: decoded).maybeConst(isConst)
    }

    // invoke lines 80-104: template arguments detected on the type itself OR its canonical
    // form (alias/elaborated sugar hides them) -> WrappedTemplateType(baseRef, args).
    // #45 brick 3: decoded through the CIndex GetTemplateArguments MIRROR (kppbridge):
    // the sugared TemplateSpecializationType's WRITTEN args are preferred — exactly what
    // clang_Type_getNumTemplateArguments reads, so `std::vector<Item*>` carries ONE arg
    // (the defaulted allocator is NOT part of the libclang type, and the forcing key /
    // tracker key depends on that spelling) — with the canonical specialization decl's
    // full list as the fallback. The TST half also catches DEPENDENT specializations
    // (`vector<_Tp, _Alloc>`, `allocator<_Tp>` inside a template's own member
    // signatures), which have no canonical record and previously fell through to a
    // canonical-spelling leaf ("vector<type-parameter-0-0,...>"). Checked BEFORE the
    // typedef handling for the same reason invoke checks it before createForType: an
    // alias over a template type still collapses to the template shape. A NON-TYPE
    // argument decodes to a null QualType and becomes the UNRESOLVABLE leaf — probed on
    // the live libclang oracle (featuregen's `Mask<4>`/`Flags<true>` T-defarg rows):
    // clang_Type_getTemplateArgumentAsType yields a type WrappedType() can't model, so
    // the libclang arg lands UNRESOLVABLE (NOT filterNotNull-dropped) and the
    // specialization spells `Flags<unresolveable>`, failing resolution so the member
    // referencing it drops. Dropping the arg instead materialized a broken zero-arg
    // `Flags<>` binding that the wrapper compile rejects (#46 Phase D finding).
    val canonical = type.getCanonicalType()
    val canonTy = canonical.typePtr()
    val templateArgCount = numTemplateArgs(type)
    if (templateArgCount > 0) {
        val baseName = templateBaseName(type)
            ?.takeIf { it.isNotEmpty() } ?: return UNRESOLVABLE
        // std::initializer_list (D1a/D1b, #46): a CONCRETE use (`initializer_list<int>`
        // — featuregen's DefaultArgs::sumIlist) is an ordinary template specialization
        // on the libclang path — the member survives and INCLUDE_MISSING materializes
        // the std_Initializer_list__Int binding — so it decodes faithfully here too.
        // D1b: a DEPENDENT element that is a bare reference to one of the ENCLOSING
        // template's own params — written directly (`initializer_list<_CharT>`,
        // basic_string's ctor/op=/op+=/append/assign) or through a plain
        // typedef-to-param (`initializer_list<value_type>` over vector's
        // `typedef _Tp value_type`) — ALSO decodes faithfully: libclang's survivor
        // spells exactly the NAME tref this front-end's in-template convention
        // produces (`std::initializer_list<template<_CharT>>`, proven by the live
        // oracle's --dumpParsedModel), so the member sets + uniqueCNames converge
        // deterministically (the args fall through to the normal decode below). Every
        // OTHER dependent element stays UNRESOLVABLE by construction:
        //  - an ASSOC-REDUCED member alias (set/unordered_set's key-only `value_type`,
        //    [assocTypedef]) is keyed by the param's USR on the libclang side
        //    (`template_c_stl_set_h_3743` — assocTypedefElement), a spelling this
        //    front-end deliberately does not synthesize (the D1c decision brick in
        //    parity-expectations.txt);
        //  - non-tref dependent shapes (map's `value_type` = `pair<const _Key, _Tp>`,
        //    unordered_map's `typename _Hashtable::value_type`) drop here where
        //    libclang drops them at resolution / the shared
        //    dropMistypedInitializerListMembers pass — same final output either way.
        if (baseName == "std::initializer_list") {
            val element = templateArgAsType(type, 0u)
            val elementTy = element.typePtr() ?: return UNRESOLVABLE
            if (elementTy.isDependentType() && !isEnclosingParamIlistElement(elementTy)) {
                return UNRESOLVABLE
            }
        }
        val args = (0u until templateArgCount.toUInt()).map { i ->
            val arg = templateArgAsType(type, i)
            if (arg.typePtr() == null) return@map UNRESOLVABLE
            // #423: a pack expansion (`Pk<Ts *...>` in a template's own members) keeps its
            // pattern, for the instantiation to repeat per element.
            val pattern = packExpansionPattern(arg)
            if (pattern.typePtr() != null) {
                packExpansionOf(buildWrappedType(pattern))
            } else {
                buildWrappedType(arg)
            }
        }
        return WrappedTemplateType(WrappedTypeReference(baseName), args).reportedFor(type)
            .maybeConst(isConst)
    }

    if (typedef != null) {
        return buildTypedefTargetType(typedef).maybeConst(isConst)
    }

    // Dependent template-parameter reference -> WrappedTemplateRef keyed by the param's
    // NAME. #45 brick 3 revision (was cpp:<id> identity): on the libclang path, every
    // dependent use inside a ClassTemplate's member signatures hits TypeFactories'
    // CXType_Unexposed/NoDeclFound fallback — WrappedTemplateRef(spelling), i.e. the
    // BARE NAME ("_Tp") — because libclang does not resolve the dependent decl (the
    // USR-keyed CXCursor_TemplateTypeParameter branch effectively never fires there).
    // The name key is LOAD-BEARING for output parity: a member's pre-substitution
    // spelling is baked into its uniqueCName (`...new__size_t_const_template__Tp_and`),
    // so an identity key would leak a nondeterministic cpp:<id> into generated symbol
    // names. Substitution accepts either key (Parsing.typedAs maps each param's name AND
    // usr), so resolution is unaffected. Read off the SUGARED type: the canonical
    // TemplateTypeParmType carries no decl (TypeBase.h: `assert(!TTPDecl == Canon.isNull())`).
    // #407: an alias template's parameter substituted with one of the enclosing template's
    // (`Al<T>` aliasing `Box<U>`) is that parameter.
    val parmTy = if (ty.getTypeClassName() == "SubstTemplateTypeParm") {
        ty.getLocallyUnqualifiedSingleStepDesugaredType().typePtr()
    } else {
        ty
    }
    parmTy?.asTemplateTypeParmType()?.let { parm ->
        val decl = parm.getDecl() ?: return UNRESOLVABLE
        val name = decl.asNamedDecl().getNameAsString() ?: return UNRESOLVABLE
        return WrappedTemplateRef(name).maybeConst(isConst)
    }

    // Dependent member alias clang leaves unresolved (`typename _Hashtable::hasher`,
    // a DependentNameType): TypeFactories' `else -> WrappedType(spelling)` wraps the
    // WRITTEN spelling, and the WrappedType string factory peels the `typename ` prefix
    // into a WrappedTypename leaf — read off the SUGARED type, since visit() returns a
    // NoDeclFound type unchanged and canonicalization would leak `type-parameter-N-M`.
    // DETERMINISTIC-RULE divergence (D3, parity-expectations.txt): the libclang path
    // only produces this shape when its order-dependent visit() cache hasn't already
    // remapped the alias's spelling to an earlier-seen type — PROVEN context-dependent
    // (the same unordered_set<int> ctor spells `const hasher&` three different ways
    // across parse contexts: `typename _Hashtable::hasher` under featuregen's header,
    // `_Equal`/`allocator_type` leaks in minimal parses). This front-end always emits
    // the typename leaf — the stable spelling, matching libclang's uncached case.
    // One createForType string step is load-bearing here: the spelling is TRUNCATED at
    // the first '<' before wrapping, so a template-id qualifier collapses to its bare
    // name (`typename HashTraits<H>::hash_fn` -> `typename!<HashTraits>`) while the
    // bare-typedef qualifier of the unordered containers survives whole
    // (`typename _Hashtable::hasher` -> `typename!<_Hashtable::hasher>`) — both pinned
    // against the live oracle by goldenCompare's MiniHash shapes.
    // #411: a dependent name written without `typename` (a base `Traits<T>::Base`) is the same
    // leaf.
    if (ty.isDependentType()) {
        val written = type.getUnqualifiedType().getAsString()?.trim()
        if (written != null &&
            (written.startsWith("typename ") || ty.getTypeClassName() == "DependentName")
        ) {
            val name = written.removePrefix("typename ").substringBefore('<')
            return WrappedTypename(name).maybeConst(isConst)
        }
    }

    // ---- createForType leaf dispatch (post-visit, i.e. against the canonical type) ----

    if (canonTy != null && canonTy.isConstantArrayType()) {
        // A constant array falls through createForType to `else -> WrappedType(spelling)`,
        // and LLVM-22's TypePrinter spells it "elem[N]" with NO space — proven by the
        // golden compare against the live libclang dump ("int[4]"; the krapper_gen
        // TestData golden "int [5]" predates the printer change). WrappedTypeReference's
        // array parsing (indexOf('[') + trim) accepts either spelling.
        // Reconstruct the same spelling structurally from element + extent.
        val array = canonTy.asConstantArrayType() ?: return UNRESOLVABLE
        val element = buildWrappedType(array.getElementType())
        return WrappedTypeReference("$element[${array.getZExtSize()}]").maybeConst(isConst)
    }
    canonTy?.asRecord()?.let { record ->
        // Record leaf: createForType's CXCursor_ClassDecl/StructDecl branches ->
        // WrappedType(referencedDecl.fullyQualified) — the "::"-joined semantic-parent
        // chain INCLUDING inline namespaces (kppbridge::qualifiedName; plain
        // getQualifiedNameAsString suppresses `__cxx11`, breaking the std::string
        // template-element match — see clang_slice.h).
        val qualified = qualifiedName(record.asNamedDecl())
            ?.takeIf { it.isNotEmpty() && !it.spellsUnnamedDecl() } ?: return UNRESOLVABLE
        // #123: an inaccessible nested record can't be named from the wrapper — drop it.
        if (!record.asDecl().isAccessibleTagType()) return UNRESOLVABLE
        // FULLY-DEFAULTED template specialization (#10): a use written with an EMPTY
        // argument list (`BumpPtrAllocatorImpl<>`, or `TimePoint<>` = the alias
        // `time_point<system_clock, D>` whose sole non-defaulted arg is itself defaulted)
        // carries ZERO *written* args, so the sugared-TST branch above (guarded on the
        // written count) never fires and the type reaches this record leaf. Spelling it as
        // the bare template NAME (`llvm::BumpPtrAllocatorImpl`) is not a valid type — C++
        // rejects the naked template-name ("requires template arguments; argument deduction
        // not allowed here") wherever the binding names it by value (a field getter's
        // `reinterpret_cast<T*>`, a return placement-`new T(...)`). The CANONICAL record IS
        // a ClassTemplateSpecializationDecl carrying the FULL, resolved argument list, so
        // recover it here and emit a real `WrappedTemplateType` (`BumpPtrAllocatorImpl<...>`).
        // Only fully-defaulted specializations reach this point — any with ≥1 written arg
        // took the sugared branch — so the `vector<Item*>` written-arg preference is intact.
        // #418: a specialization whose only argument is an empty pack (`Tpk<>`) has none, and
        // spells `Tpk<>`.
        val canonArgCount = numTemplateArgs(canonical)
        if (canonArgCount >= 0) {
            val args = (0u until canonArgCount.toUInt()).map { i ->
                val arg = templateArgAsType(canonical, i)
                if (arg.typePtr() == null) UNRESOLVABLE else buildWrappedType(arg)
            }
            // A `void` TYPE argument marks a TRANSPARENT / incomplete-friendly specialization
            // (`std::less<void>` & the other `<void>` transparent comparators): the member
            // signatures then take dependent params that resolve to a bare `void` BY VALUE
            // (`operator()(const void, const void)`), which is ill-formed C++ ("'void' must be
            // the first and only parameter"). Such a type never legitimately binds by value, so
            // KEEP the prior bare-name leaf here — on which the resolver never materialized a
            // usable binding anyway (the naked name is inert, not named by value) — rather than
            // expanding it into a specialization whose newly-resolved members emit `void`
            // value params. `time_point`/`BumpPtrAllocatorImpl` carry no `void` arg and expand.
            if (args.none { it.isVoid }) {
                return WrappedTemplateType(WrappedTypeReference(qualified), args)
                    .reportedFor(canonical).maybeConst(isConst)
            }
        }
        return WrappedTypeReference(qualified).maybeConst(isConst)
    }
    if (canonTy != null && canonTy.isEnumeralType()) {
        // Enum leaf: createForType's CXCursor_EnumDecl branch (TypeFactories) — the
        // dual-identity WrappedEnumType: cppName = the decl's fullyQualified (the
        // "::"-joined semantic-parent chain ≡ getQualifiedNameAsString, so a nested enum
        // spells `Palette::Flavor`), underlying = the decl's integer type
        // (clang_getEnumDeclIntegerType ≡ EnumDecl::getIntegerType — the EXPLICIT
        // underlying for a fixed enum, clang's COMPUTED one otherwise), constants = the
        // EnumConstantDecl children's (name, value) pairs. Scoped vs unscoped needs no
        // flag here: both spell their qualified name and both carry their underlying type
        // (the libclang path never consults clang_EnumDecl_isScoped in construction).
        // The decl is reached through Type::getAsTagDecl() + the generated asEnumDecl
        // dyn-cast (clang::EnumType itself is unbindable — see build.gradle.kts); same
        // decl clang_getTypeDeclaration reports.
        val enumDecl = canonTy.getAsTagDecl()
            ?.let { Decl(it.ptr) }
            ?.asEnumDecl() ?: return UNRESOLVABLE
        // #123: a protected/private nested enum (e.g. clang::Type::PredefinedSugarKind)
        // can't be named from the wrapper — drop any method whose signature references it.
        if (!enumDecl.asDecl().isAccessibleTagType()) return UNRESOLVABLE
        return buildEnumType(enumDecl).maybeConst(isConst)
    }
    // Builtin (and any remaining) leaf: createForType's `else -> WrappedType(spelling)`,
    // spelled from the canonical type — the structural equivalent of visit()'s collapse.
    val spelling = spellingOf(canonical) ?: return UNRESOLVABLE
    // A canonical spelling still carrying a dependent-parameter placeholder (residual
    // dependent shapes that aren't `typename `-prefixed sugar, e.g. an unsugared
    // `_Hashtable<type-parameter-0-0,...>::hasher`) is unmodelable: a surviving leaf
    // here baked `type-parameter-0-0` (an illegal C identifier fragment) into
    // uniqueCNames and broke the wrapper compile (#46 Phase D finding).
    if (spelling.contains("type-parameter-")) return UNRESOLVABLE
    return WrappedTypeReference(spelling).maybeConst(isConst)
}

// #407: the type the template specialization [type] spells aliases, when its template is an alias
// template (`std::conditional_t<false, PV<T>, Box<int>>` aliases `Box<int>`); null otherwise. The
// specialization is the first one its sugar spells, the one numTemplateArgs reads. Desugaring a
// class template's specialization gives its own record (a dependent one does not desugar), whose
// name is the template's; an alias's gives the aliased type, whose name is not the alias's.
context(scope: MemScope)
private fun aliasedTemplateType(type: QualType): QualType? {
    var sugar = type
    while (true) {
        val ty = sugar.typePtr() ?: return null
        val next = ty.getLocallyUnqualifiedSingleStepDesugaredType()
        if (ty.getTypeClassName() == "TemplateSpecialization") {
            return next.takeIf { templateBaseName(it) != templateBaseName(sugar) }
        }
        if (next.typePtr()?.ptr == ty.ptr) return null
        sugar = next
    }
}

// D1b's discrimination (#46): a dependent initializer_list ELEMENT qualifies for the
// faithful decode only when it is a bare NAME-tref of an enclosing template param —
// the family whose libclang survivor spelling matches this front-end's own name-keying:
//  - the param written directly (TemplateTypeParmType — basic_string's `_CharT`);
//  - a typedef that the assoc reducer does NOT claim and whose reduction collapses to a
//    bare tref (vector's `typedef _Tp value_type` — libclang's visit() lands on the same
//    name via the Unexposed-param fallback). The [assocTypedef] exclusion is the exact
//    D1b/D1c fault line: an assoc-reduced alias reduces to a name-tref HERE but to a
//    USR-keyed tref on the libclang side (assocTypedefElement), so its survivor
//    uniqueCNames can never converge without USR synthesis — it keeps dropping.
context(scope: MemScope)
private fun isEnclosingParamIlistElement(elementTy: Type): Boolean {
    if (elementTy.asTemplateTypeParmType() != null) return true
    val typedef = elementTy.asTypedefTypeOrNull()?.getDecl() ?: return false
    if (assocTypedef(typedef) != null) return false
    return buildTypedefTargetType(typedef) is WrappedTemplateRef
}

/**
 * The target type a typedef/alias DECL reduces to — shared between an alias used as a TYPE
 * (buildWrappedType's TypedefType branch) and the WrappedTypedef ELEMENT
 * (ModelBuilder.buildTypedef), both of which run the same TypeFactories reducer stack
 * against the ORIGINAL declaration (createForType's originalDecl block):
 *  - functionPointerTypedefElement (brick 6): a `typedef` over a pointer-to-function-proto
 *    becomes a WrappedFunctionPointer (see [functionPointerTypedef]) — first in the stack,
 *    `typedef`-only.
 *  - sizeTypedefElement: `size_type`/`difference_type` ALWAYS normalize to the
 *    `size_t`/`ptrdiff_t` aliases (so they surface as platform.posix.<name>).
 *  - cAliasTypedefElement: the C platform aliases are preserved as the alias NAME itself
 *    instead of collapsing to the underlying integer. (TypeFactories keys these on a
 *    CXCursor_TypedefDecl only; here they apply to either alias kind — a `using size_t =
 *    ...` is vanishingly rare and the name is the contract either way.)
 *  - referenceTypedefElement / pointerTypedefElement / assocTypedefElement reduce
 *    std-container member aliases whose underlyings are DEPENDENT trait expressions —
 *    [referenceTypedef] / [pointerTypedef] / [assocTypedef] below. pointerTypedefElement
 *    runs for BOTH alias kinds on the libclang path (createForType's TypeAliasDecl block
 *    exists for unique_ptr's `using pointer`); assocTypedefElement is only reached from
 *    the CXCursor_TypedefDecl branches, hence the Kind.Typedef gate.
 *  - Everything else collapses to the underlying type, mirroring ResolverBuilderImpl
 *    .visit()'s CXCursor_TypedefDecl branch (recursive typedefDeclUnderlyingType walk) —
 *    which is also how an in-template `typedef T value_type` lands on the dependent
 *    WrappedTemplateRef (the underlying TemplateTypeParmType branch above).
 *    DIVERGENCE (Phase C normalizer entry): for a C++ `using` alias (TypeAliasDecl) the
 *    libclang path is ORDER-DEPENDENT — visit() leaves the alias un-collapsed
 *    (createForType's `else` then emits the alias NAME as a leaf) unless the underlying's
 *    canonical spelling was already in visit()'s seenNames cache, in which case the cached
 *    record type collapses it anyway. This front-end always collapses both alias kinds —
 *    deterministic, never the order-dependent name leaf.
 */
context(scope: MemScope)
fun buildTypedefTargetType(typedef: TypedefNameDecl): WrappedType {
    // functionPointerTypedefElement runs FIRST in createForType's originalDecl reducer
    // stack, and is keyed on CXCursor_TypedefDecl ONLY — a `using` fn-ptr alias
    // (TypeAliasDecl) has no branch on the libclang path, so the Kind.Typedef gate
    // mirrors that split (it collapses to the bare fn-ptr leaf below instead).
    if (typedef.asDecl().getKind() == Kind.Typedef) {
        functionPointerTypedef(typedef)?.let { return it }
    }
    referenceTypedef(typedef)?.let { return it }
    pointerTypedef(typedef)?.let { return it }
    if (typedef.asDecl().getKind() == Kind.Typedef) {
        assocTypedef(typedef)?.let { return it }
    }
    val name = typedef.getNameAsString() ?: ""
    when (name) {
        "size_type" -> return WrappedTypeReference("size_t")
        "difference_type" -> return WrappedTypeReference("ptrdiff_t")
    }
    if (name in C_ALIAS_TYPEDEFS) return WrappedTypeReference(name)
    // LOSSY-COLLAPSE mirror (D1a, #46): a typedef whose followed underlying is a
    // DEPENDENT pointer/reference shape (initializer_list's `typedef const _E*
    // const_iterator`, allocator's `typedef _Tp* pointer`) collapses on the libclang
    // path to createForType's `else -> WrappedType(spelling)` — visit() returns the
    // underlying POINTER type (kind CXType_Pointer, not Unexposed, decl NoDeclFound),
    // so the spelling parses into pointerTo/referenceTo of a bare NAME leaf ("_E"),
    // never a substitutable WrappedTemplateRef — and every member using the alias
    // drops at resolution (initializer_list<int>'s begin()/end() in the live
    // featuregen oracle: "Couldn't resolve return: const _E*"). The structural decode
    // below would produce pointerTo(const(tref(_E))) instead, which SUBSTITUTES and
    // would surface begin()/end() libclang never binds. Concrete underlyings keep the
    // structural path (identical result, no spelling parse). A chained alias falls
    // through to the recursion (asTypedefTypeOrNull), matching visit()'s follow.
    val underlying = typedef.getUnderlyingType()
    val underTy = underlying.typePtr()
    if (underTy != null && underTy.asTypedefTypeOrNull() == null && underTy.isDependentType() &&
        (underTy.isPointerType() || underTy.isReferenceType())
    ) {
        val spelling = underlying.getAsString()?.trim() ?: return UNRESOLVABLE
        return WrappedType(spelling.removePrefix("const ").substringBefore('<').trim())
    }
    return buildWrappedType(underlying)
}

/**
 * TypeFactories.referenceTypedefElement (#45 brick 3): a std-container
 * `reference`/`const_reference` member alias whose underlying is a DEPENDENT trait
 * expression (libstdc++ routes it through `_Alloc_traits::reference`, which libclang
 * reports as CXType_Unexposed and can't reduce) is rewritten to `value_type&` /
 * `const value_type&` from the sibling `value_type` typedef's underlying — this is what
 * keeps vector's at/operator[]/front/back accessors alive. Gates mirrored:
 *  - only when the underlying is dependent AND not itself a concrete reference/pointer
 *    shape (libclang's Unexposed-kind test: a dependent `_Tp&` spells as
 *    CXType_LValueReference, NOT Unexposed, and must fall through);
 *  - only when the sibling element type is NOT a template specialization (associative
 *    containers' `value_type = pair<const Key, T>` stays opaque — const members).
 */
context(scope: MemScope)
private fun referenceTypedef(typedef: TypedefNameDecl): WrappedType? {
    val name = typedef.getNameAsString()
    val isConstRef = name == "const_reference"
    if (name != "reference" && !isConstRef) return null
    val underlying = typedef.getUnderlyingType().typePtr() ?: return null
    if (!underlying.isDependentType() ||
        underlying.isReferenceType() || underlying.isPointerType()
    ) {
        return null
    }
    val valueTypedef = siblingTypedef(typedef, "value_type") ?: return null
    val elementType = buildWrappedType(valueTypedef.getUnderlyingType())
    if (elementType == UNRESOLVABLE) return null
    if (elementType is WrappedTemplateType) return null
    return referenceTo(if (isConstRef) const(elementType) else elementType)
}

/**
 * TypeFactories.pointerTypedefElement (#46 Phase D): a smart pointer's `pointer` /
 * `const_pointer` member alias whose underlying is a DEPENDENT trait expression
 * (libstdc++ routes unique_ptr's through `__uniq_ptr_impl<...>::pointer`, which libclang
 * reports as CXType_Unexposed) is rewritten to a pointer to the sibling `element_type`
 * alias's underlying — what keeps unique_ptr's get()/release()/operator->() alive. Gates
 * mirrored from the libclang reducer:
 *  - only when the underlying is dependent AND not itself a concrete pointer/reference
 *    shape (the Unexposed-kind test: a real `T*` pointer typedef — even a dependent
 *    `_Tp*` — spells CXType_Pointer, NOT Unexposed, and must fall through);
 *  - the `element_type` sibling may be EITHER alias kind (the libclang reducer's
 *    `TypedefDecl || TypeAliasDecl` sibling filter — unique_ptr uses `using`).
 * Unlike the other reducers, the libclang path runs this one for both alias KINDS of the
 * reduced typedef too (createForType lines 147-149), so no Kind gate at the call site.
 */
context(scope: MemScope)
private fun pointerTypedef(typedef: TypedefNameDecl): WrappedType? {
    val name = typedef.getNameAsString()
    val isConstPtr = name == "const_pointer"
    if (name != "pointer" && !isConstPtr) return null
    val underlying = typedef.getUnderlyingType().typePtr() ?: return null
    if (!underlying.isDependentType() ||
        underlying.isPointerType() || underlying.isReferenceType()
    ) {
        return null
    }
    val elementTypedef = siblingTypedef(typedef, "element_type", allowAlias = true)
        ?: return null
    val elementType = buildWrappedType(elementTypedef.getUnderlyingType())
    if (elementType == UNRESOLVABLE) return null
    return pointerTo(if (isConstPtr) const(elementType) else elementType)
}

/**
 * TypeFactories.assocTypedefElement (#46 Phase D): associative containers' `key_type` /
 * `mapped_type` / `value_type` member aliases that libclang leaves as unresolvable
 * dependent expressions (unordered_map defines them through its `_Hashtable` base;
 * set's `value_type` is a dependent self-reference of `_Key`) are rewritten to a
 * [WrappedTemplateRef] of the enclosing template's corresponding TYPE parameter, so the
 * existing param->concrete substitution engine maps them. Two container shapes,
 * distinguished by sibling typedefs exactly like the libclang reducer:
 *  - key→value map (`key_type` AND `mapped_type` present): key_type→param 0,
 *    mapped_type→param 1;
 *  - key-only set (`key_type`, NO `mapped_type`): key_type and value_type→param 0.
 * The ref keys on the param's NAME (this front-end's in-template convention — the
 * spelling member uniqueCNames bake; the libclang reducer keys the same param by USR,
 * which the resolver accepts interchangeably, Parsing.typedAs). The dependent gate
 * mirrors referenceTypedef/pointerTypedef's Unexposed equivalence; a concretely-resolved
 * alias falls through to normal handling.
 */
context(scope: MemScope)
private fun assocTypedef(typedef: TypedefNameDecl): WrappedType? {
    val name = typedef.getNameAsString()
    if (name != "key_type" && name != "mapped_type" && name != "value_type") return null
    val underlying = typedef.getUnderlyingType().typePtr() ?: return null
    if (!underlying.isDependentType() ||
        underlying.isPointerType() || underlying.isReferenceType()
    ) {
        return null
    }
    fun hasTypedef(n: String) = siblingTypedef(typedef, n) != null
    val isMap = hasTypedef("key_type") && hasTypedef("mapped_type")
    val isKeyOnly = hasTypedef("key_type") && !hasTypedef("mapped_type")
    val paramIndex = when {
        isMap && name == "key_type" -> 0
        isMap && name == "mapped_type" -> 1
        isKeyOnly && (name == "key_type" || name == "value_type") -> 0
        else -> return null
    }
    // The libclang reducer reads the params as SIBLINGS (the ClassTemplate cursor's
    // children mix params and members); on the decl walk the typedef's context is the
    // PATTERN record, whose described class template carries the parameter list.
    val context = typedef.asDecl().getDeclContext() ?: return null
    val record = with(Decl.Companion) { castFromDeclContext(context) }
        ?.let { Decl(it.ptr) }?.asCXXRecordDecl() ?: return null
    val params = record.getDescribedClassTemplate()
        ?.let { TemplateDecl(it.ptr) }
        ?.getTemplateParameters()
        ?.let { TemplateParameterList(it.ptr) } ?: return null
    val typeParams = (0u until params.size()).mapNotNull { i ->
        params.getParam(i)?.let { NamedDecl(it.ptr) }
            ?.takeIf { it.getKind() == Kind.TemplateTypeParm }
    }
    val param = typeParams.getOrNull(paramIndex) ?: return null
    return WrappedTemplateRef(param.getNameAsString() ?: return null)
}

// The sibling typedef of [typedef]'s parent context with the given [name] (the
// `semanticParent.children` walk of the libclang reducers). `typedef`-kind only by
// default, mirroring the CXCursor_TypedefDecl filter; [allowAlias] widens to `using`
// aliases for the lookups whose libclang filter accepts both kinds (element_type).
context(scope: MemScope)
private fun siblingTypedef(
    typedef: TypedefNameDecl,
    name: String,
    allowAlias: Boolean = false
): TypedefNameDecl? {
    val context = typedef.asDecl().getDeclContext() ?: return null
    for (decl in context.declList()) {
        val kind = decl.getKind()
        if (kind != Kind.Typedef && !(allowAlias && kind == Kind.TypeAlias)) continue
        val sibling = decl.asTypedefNameDecl() ?: continue
        if (sibling.getNameAsString() == name) return sibling
    }
    return null
}

// TypeFactories.isCFunctionPointerCompatible, verbatim: only plain native scalars, void,
// and `void*` (the Mode-1 context slot) can be re-declared verbatim in the C interop
// header; enums/refs/class types name C++ types not in scope there.
private val WrappedType.isCFunctionPointerCompatible: Boolean
    get() = isVoid || (isNative && !isString) || (isPointer && pointed.isVoid)

/**
 * TypeFactories.functionPointerTypedefElement (#44 brick 6): a `typedef` over a
 * pointer-to-function-proto (`typedef int (*IntTransform)(int);` — the CB-cfnptr shape) is
 * captured as a [WrappedFunctionPointer]: cName = the UNqualified typedef spelling (the
 * extern-"C" redeclaration name), cppName = the FULLY-QUALIFIED spelling
 * (`getQualifiedNameAsString` ≡ the cursor `fullyQualified` walk; identical to cName for a
 * global typedef), return + every param decoded structurally through [buildWrappedType].
 * The STAGE-1 GATE is mirrored verbatim: only signatures whose return AND every param is
 * [isCFunctionPointerCompatible] qualify — a richer proto (CB-cfnptr-richsig, e.g. a
 * class-pointer param) returns null and falls through to the normal alias collapse, same
 * as the libclang path. The pointer/proto shape checks mirror the CXType_Pointer +
 * CXType_FunctionProto kind tests on typedefDeclUnderlyingType.
 */
context(scope: MemScope)
private fun functionPointerTypedef(typedef: TypedefNameDecl): WrappedType? {
    val underlying = typedef.getUnderlyingType()
    val ty = underlying.typePtr() ?: return null
    if (!ty.isPointerType()) return null
    // The pointee is read CANONICALLY: the declarator `void (*Callback)(int)` wraps its
    // proto in ParenType sugar (Pointer -> Paren -> FunctionProto), which libclang's
    // clang_getPointeeType desugars before the CXType_FunctionProto kind test fires —
    // getCanonicalType is the decl-side desugar. Unlike TypedefType (the bridge above),
    // FunctionProtoType's chain survives resolution — the generated dyn-cast and the
    // inherited getReturnType() are both real.
    val proto = ty.getPointeeType().getCanonicalType().typePtr()
        ?.asFunctionProtoType() ?: return null
    val returnType = buildWrappedType(proto.getReturnType())
    val argTypes = (0u until proto.getNumParams()).map { buildWrappedType(proto.getParamType(it)) }
    if (!returnType.isCFunctionPointerCompatible) return null
    if (argTypes.any { !it.isCFunctionPointerCompatible }) return null
    val cName = typedef.getNameAsString() ?: return null
    val cppName = typedef.getQualifiedNameAsString()?.takeIf { it.isNotEmpty() } ?: cName
    return WrappedFunctionPointer(cName, returnType, argTypes, cppName)
}

// The WrappedEnumType payload for [enumDecl] (TypeFactories' CXCursor_EnumDecl branch).
// Qualified the same inline-namespace-preserving way as the record leaf.
context(scope: MemScope)
private fun buildEnumType(enumDecl: EnumDecl): WrappedType {
    if (!enumDecl.hasNameForLinkage()) return anonymousEnumType(enumDecl)
    val qualified = qualifiedName(enumDecl.asNamedDecl())
        ?.takeIf { it.isNotEmpty() && !it.spellsUnnamedDecl() } ?: return UNRESOLVABLE
    // Constants: the decl's EnumConstantDecl children as (spelling, value) pairs, a
    // missing name dropping just that constant (TypeFactories' mapNotNull).
    val constants = enumDecl.asDeclContext().declList()
        .mapNotNull { it.asEnumConstantDecl() }
        .mapNotNull { constant ->
            val name = constant.getNameAsString() ?: return@mapNotNull null
            // VALUE BRIDGE (the documented extraction choice): libclang's
            // clang_getEnumConstantDeclValue is `getInitVal().getSExtValue()` (CIndex.cpp)
            // — a sign-extension through the constant's bit WIDTH even for an UNSIGNED
            // enum. Here the value reads through llvm::APSInt::getExtValue() — the
            // smallest bindable surface (APSInt's OWN method; getSExtValue lives on the
            // unbound llvm::APInt base) and sign-CORRECT: it extends by the constant's
            // real signedness. The two agree for every signed constant and every unsigned
            // constant below the top bit; for an unsigned constant WITH the top bit set
            // (e.g. `enum X : unsigned { M = 0x80000000 }`) libclang reports the
            // sign-mangled negative — a Phase C normalizer entry (mask: sign-extend the
            // libclang value by the underlying width).
            WrappedEnumConstant(name, constant.getInitVal().getExtValue())
        }
    return WrappedEnumType(
        qualified,
        buildWrappedType(enumDecl.getIntegerType()),
        constants
    )
}

// #316: clang prints a declaration with no name, or one nested in such a scope, as
// `(unnamed struct at /abs/header.h:L:C)` (also `(anonymous ...)`, `(lambda at ...)`). No C++
// can name that type, and as a type name it leaks the checkout path into generated sources and
// the binding index (D1), so a type spelled this way is UNRESOLVABLE.
private fun String.spellsUnnamedDecl(): Boolean =
    "(unnamed " in this || "(anonymous " in this || "(lambda at " in this

// #316: an enum with no name and no typedef name (`struct S { enum { A, B } e; };`). C++ names
// its type only through a declarator, so the wrapper casts through `decltype(p::S::e)`; with no
// constants the Kotlin side is the underlying integer (no enum class, so no name to invent), and
// the enumerators stay what they are in C++, constants of the enclosing scope. With no
// spellable declarator of the enum itself (only `enum { A } *q;`, or one inside an unnamed
// struct), the use is UNRESOLVABLE: dropped and ledgered.
private fun Decl.nextInContext(): Decl? = getNextDeclInContext()?.let { Decl(it.ptr) }

context(scope: MemScope)
private fun anonymousEnumType(enumDecl: EnumDecl): WrappedType {
    val declarator = generateSequence(enumDecl.asDecl().nextInContext()) { it.nextInContext() }
        .mapNotNull { it.asValueDecl() }
        .firstOrNull {
            it.getType().getCanonicalType().typePtr()?.getAsTagDecl()?.ptr == enumDecl.ptr
        } ?: return UNRESOLVABLE
    val name = qualifiedName(declarator.asNamedDecl())
        ?.takeIf { it.isNotEmpty() && !it.spellsUnnamedDecl() } ?: return UNRESOLVABLE
    return WrappedEnumType("decltype($name)", buildWrappedType(enumDecl.getIntegerType()))
}

/**
 * T1.3 RANGE-RETURN mirror (#46 Phase D; ModelFactories.rangeVectorReturn +
 * extractRangeReturn + elementOfIterator): a method returning `llvm::iterator_range<It>`
 * (featuregen's RangeHolder::items, and every Clang `decls()`-style accessor) is
 * materialized at MODEL CONSTRUCTION into a `std::vector<Elem*>` return — a real
 * template type that resolves through the existing vector-instantiation path — with the
 * element spelling recorded for CppWriter's materialization loop
 * (WrappedMethod.rangeElementType). Matching + extraction mirror the libclang factory
 * rule-for-rule, off the CANONICAL return (seeing through the `using X_range = ...`
 * member aliases): the iterator is the range's first template argument, and the element
 * is what `*it` dereferences to — pointer iterator (peel one level, two for `Elem**`),
 * a `value_type` member alias (either alias kind), or the iterator's own first template
 * argument — stripped to the bare class name. Returns null for any non-range return
 * (normal construction applies; an unextractable element drops the method the same way
 * the libclang path does).
 */
context(scope: MemScope)
fun rangeVectorReturn(returnType: QualType): Pair<WrappedType, String>? {
    val canonical = returnType.getCanonicalType()
    val spelling = canonical.getAsString() ?: return null
    if (!spelling.contains("iterator_range<")) return null
    if (numTemplateArgs(canonical) < 1) return null
    val iterator = templateArgAsType(canonical, 0u)
    val element = elementOfIterator(iterator) ?: return null
    return WrappedTemplateType(
        WrappedTypeReference("std::vector"),
        listOf(pointerTo(WrappedTypeReference(element)))
    ) to element
}

// ModelFactories.elementOfIterator, structurally: pointer iterator -> the (doubly-)peeled
// pointee; class iterator -> the `value_type` alias's canonical underlying; else the
// iterator's own first template argument.
context(scope: MemScope)
private fun elementOfIterator(iterator: QualType): String? {
    val canon = iterator.getCanonicalType()
    val ty = canon.typePtr() ?: return null
    if (ty.isPointerType()) {
        val pointee = ty.getPointeeType().getCanonicalType()
        val pointeeTy = pointee.typePtr() ?: return null
        val element = if (pointeeTy.isPointerType()) {
            pointeeTy.getPointeeType().getCanonicalType()
        } else {
            pointee
        }
        return stripDecoration(element.getAsString())
    }
    ty.asRecord()?.let { record ->
        for (decl in record.asDeclContext().declList()) {
            val kind = decl.getKind()
            if (kind != Kind.Typedef && kind != Kind.TypeAlias) continue
            val alias = decl.asTypedefNameDecl() ?: continue
            if (alias.getNameAsString() != "value_type") continue
            return stripDecoration(alias.getUnderlyingType().getCanonicalType().getAsString())
        }
    }
    if (numTemplateArgs(canon) >= 1) {
        val arg = templateArgAsType(canon, 0u)
        return stripDecoration(arg.getAsString())
    }
    return null
}

// ModelFactories.stripDecoration: reduce a spelling to its bare class name. One bridge
// beyond the libclang original: getAsString()'s default policy prints a canonical record
// ELABORATED ("struct Thing" — the same C-LangOptions policy as the `_Bool` bridge in
// spellingOf), where libclang spells the bare name — strip the tag keyword too.
private fun stripDecoration(spelling: String?): String? {
    var s = (spelling ?: return null).trim()
    if (s.isEmpty()) return null
    while (true) {
        val before = s
        if (s.startsWith("const ")) s = s.substring("const ".length).trim()
        for (tag in listOf("struct ", "class ", "union ", "enum ")) {
            if (s.startsWith(tag)) s = s.substring(tag.length).trim()
        }
        if (s.endsWith("*") || s.endsWith("&")) s = s.dropLast(1).trim()
        if (s.endsWith("const")) s = s.dropLast("const".length).trim()
        if (s == before) break
    }
    return s.ifEmpty { null }
}

/**
 * WrappedTemplateParam.defaultType capture (#46 Phase D). The model derives a param's
 * defaultType from its CHILDREN (the first WrappedType child as the base + every
 * WrappedTemplateRef child as the args — WrappedTemplateParam.defaultType), and on the
 * libclang path those children are CURSOR-WALK RESIDUE: ModelFactories.mapAll attaches
 * whatever TypeRef/TemplateRef cursors appear under the TemplateTypeParameter cursor.
 * Probed against the live libclang oracle (krapper_gen --dumpModels):
 *  - `U = Alloc<T>`  -> [UNRESOLVABLE, tref("T")] — a TemplateRef cursor's type is
 *    CXType_Invalid, so the child is the UNRESOLVABLE leaf (once; the memo dedups);
 *  - `U = T` / `U = T*` -> [tref("T")] — only the TypeRef survives (the pointer is LOST);
 *  - `U = Shape`     -> [tref("struct Shape")] — the TypeRef spells tag-keyword + name;
 *  - `U = int`       -> no children (no default captured for a builtin).
 * This walk reproduces those shapes structurally from the default's QualType
 * (kppbridge::defaultArgType): template-specialization -> the UNRESOLVABLE leaf + its
 * args recursed, pointer/reference -> recurse (the lossy collapse), template param ->
 * tref(name), record/enum leaf -> tref("<tag-kind> <qualified>"), builtin -> nothing.
 * Faithful-lossy by design: typedAs consumes defaultType through the SAME mapping either
 * way, so emulating the residue is what byte-parity requires (a faithful rich decode is
 * a Phase D tail item once parity is locked).
 */
context(scope: MemScope)
fun defaultTypeResidue(default: QualType): List<WrappedType> {
    val residue = mutableListOf<WrappedType>()
    val seenRefs = mutableSetOf<String>()
    var unresolvable = false
    fun addRef(target: String) {
        if (seenRefs.add(target)) residue.add(WrappedTemplateRef(target))
    }
    fun walk(type: QualType) {
        val ty = type.typePtr() ?: return
        val argCount = numTemplateArgs(type)
        if (argCount >= 0) {
            if (!unresolvable) {
                unresolvable = true
                residue.add(UNRESOLVABLE)
            }
            for (i in 0u until argCount.toUInt()) {
                val arg = templateArgAsType(type, i)
                if (arg.typePtr() != null) walk(arg)
            }
            return
        }
        if (ty.isPointerType() || ty.isReferenceType()) {
            walk(ty.getPointeeType())
            return
        }
        ty.asTemplateTypeParmType()?.let { parm ->
            parm.getDecl()?.asNamedDecl()?.getNameAsString()?.let { addRef(it) }
            return
        }
        val canonTy = type.getCanonicalType().typePtr() ?: return
        canonTy.getAsTagDecl()?.let { tag ->
            val kindName = TagDecl(tag.ptr).getKindName() ?: return
            val qualified = NamedDecl(tag.ptr).getQualifiedNameAsString()
                ?: return
            addRef("$kindName $qualified")
        }
    }
    walk(default)
    return residue
}

// Leaf spelling, mirroring createForType's const-stripped spelling read (the constness is
// re-applied by maybeConst — here the unqualified type is read instead of string-stripping).
// PrintingPolicy bridge (brick-3 finding): QualType::getAsString()'s no-policy overload
// prints with PrintingPolicy(LangOptions()) — C, not the TU's C++ LangOpts that libclang
// uses — whose one divergent builtin spelling on this slice is `_Bool` for `bool`. Binding
// ASTContext::getPrintingPolicy() + the policy-taking getAsString overload is a whole extra
// class surface for one token, so the spelling is normalized instead — documented bridge.
context(scope: MemScope)
private fun spellingOf(type: QualType): String? {
    val spelling = type.getUnqualifiedType().getAsString()?.trim() ?: return null
    return if (spelling == "_Bool") "bool" else spelling
}
