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

import clang.ASTUnit
import clang.AccessSpecifier
import clang.CXXBaseSpecifier
import clang.CXXConstructorDecl
import clang.CXXDestructorDecl
import clang.CXXMethodDecl
import clang.CXXRecordDecl
import clang.ClassTemplateDecl
import clang.ClassTemplateSpecializationDecl
import clang.Decl
import clang.DeclContext
import clang.FieldDecl
import clang.FunctionDecl
import clang.NamedDecl
import clang.NamespaceDecl
import clang.ParmVarDecl
import clang.QualType
import clang.RecordDecl
import clang.TemplateDecl
import clang.TemplateParameterList
import clang.TemplateTypeParmDecl
import clang.TypedefNameDecl
import clang.decl.Kind
import clang.functionDecl.TemplatedKind.TK_DependentFunctionTemplateSpecialization
import clang.templateArgument.ArgKind
import com.monkopedia.krapper.KrapperConfig
import com.monkopedia.krapper.OperatorType
import com.monkopedia.krapper.SourceLocation
import com.monkopedia.krapper.generator.codegen.Operator
import com.monkopedia.krapper.generator.model.ClassMetadata
import com.monkopedia.krapper.generator.model.TemplateSpecialization
import com.monkopedia.krapper.generator.model.WrappedArgument
import com.monkopedia.krapper.generator.model.WrappedBase
import com.monkopedia.krapper.generator.model.WrappedClass
import com.monkopedia.krapper.generator.model.WrappedConstructor
import com.monkopedia.krapper.generator.model.WrappedDestructor
import com.monkopedia.krapper.generator.model.WrappedElement
import com.monkopedia.krapper.generator.model.WrappedField
import com.monkopedia.krapper.generator.model.WrappedMethod
import com.monkopedia.krapper.generator.model.WrappedNamespace
import com.monkopedia.krapper.generator.model.WrappedTU
import com.monkopedia.krapper.generator.model.WrappedTemplate
import com.monkopedia.krapper.generator.model.WrappedTemplateParam
import com.monkopedia.krapper.generator.model.WrappedTypedef
import com.monkopedia.krapper.generator.model.type.WrappedTemplateType
import com.monkopedia.krapper.generator.model.type.WrappedType
import com.monkopedia.krapper.generator.model.type.WrappedType.Companion.UNRESOLVABLE
import com.monkopedia.krapper.generator.model.type.WrappedType.Companion.packExpansionOf
import com.monkopedia.krapper.generator.model.type.WrappedTypename
import com.monkopedia.krapper.generator.model.type.growsFrom
import com.monkopedia.krapper.generator.resolvedmodel.MethodType
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.toLong
import kppbridge.baseLocation
import kppbridge.declLocation
import kppbridge.defaultArgText
import kppbridge.defaultArgType
import kppbridge.instantiateSpecialization
import kppbridge.partialParameters
import kppbridge.partialPattern
import kppbridge.postParseTemplateDepth
import kppbridge.qualifiedName
import kppbridge.reachesRecoveredDecl
import kppbridge.specializationArgs
import kppbridge.truncatedInstantiation

// The C++-AST front-end's model construction (#44 bricks 2-5): walk a parsed Clang AST on
// the kplusplus-generated libclang-cpp bindings and build :krapper_model's parse-output
// model — the same WrappedTU shape the libclang-C front-end (ModelFactories.kt) produces.
// Every construction rule cites the ModelFactories source it mirrors; types are decoded
// STRUCTURALLY from the QualType tree (TypeBuilder.kt, mirroring TypeFactories.kt).

// IDENTITY CONVENTION: the libclang front-end keys identity fields (WrappedArgument.usr and
// the reducer's lookup maps) on libclang's USR string. This front-end's equivalent is the
// canonical-Decl id proven on clangwalk/decl-identity-probe (b9e19dc): normalize any decl to
// its canonical clang::Decl* (redeclaration-collapse) and read Decl::getID(), spelled
// "cpp:<id>". The two front-ends therefore NEVER agree on the literal identity string —
// Phase C's tree-diff treats identity fields as maskable and compares structure only.
private fun Decl.canonical(): Decl = (getCanonicalDecl() as? Decl) ?: this

// The DEFINING redeclaration of a record (or null when it is never defined). A base/field
// type may be spelled through a forward declaration whose own `decls()` carries no members;
// the #10 gates must introspect the definition. Re-view the RecordDecl-Api result as a
// CXXRecordDecl (address-identical), returning the record itself when it is already the
// definition.
private fun CXXRecordDecl.definitionOrNull(): CXXRecordDecl? = when {
    isThisDeclarationADefinition() -> this
    else -> recordDeclGetDefinition()?.let { CXXRecordDecl(it.ptr) }
}

// ModelFactories.map's top member filter: a private/protected member, or one libclang marks
// CXAvailability_NotAvailable, which is how `= delete` surfaces (bridged here as
// FunctionDecl::isDeleted()).
private fun Decl.isFilteredMember(): Boolean = getAccess() == AccessSpecifier.AS_private ||
    getAccess() == AccessSpecifier.AS_protected ||
    asFunctionDecl()?.isDeleted() == true

// #362: a specialization the walk or an instantiation's members named, and the specializations
// it was reached through.
private data class PendingSpecialization(
    val type: WrappedTemplateType,
    val spec: ClassTemplateSpecializationDecl,
    val through: List<Reached>
)

// A specialization whose members are being read, and the identity of the pattern it binds from.
private data class Reached(val type: WrappedTemplateType, val pattern: String)

// #376: a specialization a decoded type named, with its spelling.
private class Report(val spec: ClassTemplateSpecializationDecl, val type: WrappedTemplateType) {
    val key = type.toString()
}

// Shared with TypeBuilder (the dependent-T WrappedTemplateRef must key on the SAME
// identity string as the WrappedTemplateParam it refers to).
internal fun Decl.cppUsr(): String = "cpp:${canonical().getID()}"

// BRIDGE: the generated `Decl.asClassTemplateDecl()` dyn-cast is missing — the
// ClassTemplateDecl -> RedeclarableTemplateDecl -> TemplateDecl chain doesn't survive
// resolution (RedeclarableTemplateDecl is unbound), the same CastTargets gap as
// TypedefType (TypeBuilder.asTypedefTypeOrNull; probe-confirmed on the brick-5
// generation run). The gate is EXACTLY the class's static `classof`
// (`getKind() == ClassTemplate`), and Decl is ClassTemplateDecl's address-identical
// primary base, so the same-pointer re-view is the generated dyn-cast's semantics.
private fun Decl.asClassTemplateDeclOrNull(): ClassTemplateDecl? =
    if (getKind() == Kind.ClassTemplate) ClassTemplateDecl(ptr) else null

// Load-bearing mirroring, not a gap workaround: ModelFactories.map only has a
// CXCursor_TypedefDecl branch — a C++ `using` alias (CXCursor_TypeAliasDecl, here
// Kind.TypeAlias) produces NO element on the libclang path, so the kind gate must
// exclude it (the generated asTypedefNameDecl() alone would catch both alias kinds).
private fun Decl.asTypedefDeclOrNull(): TypedefNameDecl? =
    if (getKind() == Kind.Typedef) asTypedefNameDecl() else null

// operator new/delete are never bound — neither as members nor as free functions
// (ModelFactories.map's CXXMethod/FunctionDecl branch filters these names).
private val NEW_DELETE_OPERATORS = listOf(
    "operator new",
    "operator new[]",
    "operator delete",
    "operator delete[]"
)

private const val UNBOUND_NAMESPACE = "its namespace is not bound: an anonymous namespace, and " +
    "one declared only inside a linkage block, get no bindings, nor does anything inside them"

/**
 * A declaration clang ERROR-RECOVERED (#252): it failed to parse, so clang kept it marked
 * `isInvalidDecl()` with whatever it could not read replaced (an unknown type becomes `int`).
 * The walk skips it rather than binding the mutated shape, and reports it here so the drop
 * ledger names exactly what the output lacks.
 *
 * @param symbol the declaration's qualified name (`p::W::set`)
 * @param location where it is declared, when clang has a position for it
 * @param reason why it cannot be bound, when that is not a parse error clang recovered from
 */
data class InvalidDecl(
    val symbol: String,
    val location: SourceLocation?,
    val reason: String? = null
)

/**
 * Construct a WrappedTU from the parsed translation unit. Top-level shape matches the
 * libclang front-end (ModelFactories.mapAll): a WrappedNamespace per (named) namespace, a
 * WrappedClass per record, and a MethodType.STATIC WrappedMethod per free function.
 *
 * Every declaration clang marked invalid is left out of the tree and passed to [onInvalid]
 * instead, once per declaration (see [InvalidDecl]). [maxSpecializationDepth] is
 * [KrapperConfig.maxSpecializationDepth].
 */
context(scope: MemScope)
fun buildWrappedTU(
    unit: ASTUnit,
    maxSpecializationDepth: Int = KrapperConfig.DEFAULT_MAX_SPECIALIZATION_DEPTH,
    onInvalid: (InvalidDecl) -> Unit = {}
): WrappedTU {
    val tuDecl = unit.getASTContext()?.getTranslationUnitDecl()
        ?: error("clang built no translation unit")
    return WrappedTU().also {
        ModelBuilder(scope, unit, maxSpecializationDepth, onInvalid)
            .build(tuDecl.asDeclContext(), it)
    }
}

// The former per-wrapper `memScope` field is gone from the generated bindings; the ONE
// ambient MemScope for this parse (from the enclosing `memScoped { }`) is threaded in here
// and used wherever an allocating/`context(scope: MemScope)` binding member is called.
private class ModelBuilder(
    private val memScope: MemScope,
    private val unit: ASTUnit,
    private val maxSpecializationDepth: Int,
    private val onInvalid: (InvalidDecl) -> Unit
) {
    // Mirrors ModelFactories' USR-keyed elementLookup memo for namespaces: every block of
    // `namespace geo { }` shares one libclang USR, so they all collapse into ONE
    // WrappedNamespace that accumulates all the blocks' members. The canonical-Decl
    // identity (cppUsr) collapses namespace redeclarations the same way.
    private val namespaces = mutableMapOf<String, WrappedNamespace>()

    // Redeclaration collapse for classes and class templates (#45 brick 3 — the std
    // headers the forcing parse pulls in are full of forward declarations): the same
    // canonical decl re-encountered maps to the SAME element, exactly like ModelFactories'
    // USR-keyed elementLookup memo. Members attach only from the DEFINING redeclaration
    // (a forward decl's pattern record SHARES DefinitionData with the definition, so
    // reading bases()/members there would double-add — the cursor walk only ever sees a
    // redecl's own children).
    private val classes = mutableMapOf<String, WrappedClass>()
    private val templates = mutableMapOf<String, WrappedTemplate>()

    // #474: the last declaration walked of each free function, by its usr. Every declaration
    // stays an element: they can spell one type differently (a function pointer binds only
    // through its typedef), so the resolver picks the one that binds (resolveFunctions).
    private val functions = mutableMapOf<String, WrappedMethod>()

    // #487: the elements of the free functions and members, with their declarations.
    private val declared = mutableListOf<Pair<FunctionDecl, WrappedMethod>>()

    // #497: the member function template specializations written in class template patterns, by
    // usr, and their instantiations in each specialization attached, with the
    // [TemplateSpecialization.calls] to record their calls in.
    private val dependentMembers = mutableMapOf<String, WrappedMethod>()
    private val instantiatedMembers =
        mutableListOf<Triple<FunctionDecl, WrappedMethod, MutableMap<String, String>>>()

    // #483: the free functions declared outside their namespace, with their qualified names.
    private val outOfLine = mutableListOf<Pair<String, WrappedMethod>>()

    // #332: the specializations the walk's types decoded to, by spelling, waiting for their
    // patterns to attach to the primary template (once the walk has built every template —
    // a use can precede the template's definition). [patterns] holds each specialization
    // body built so far, by its decl's identity: a partial specialization is shared by every
    // specialization instantiated from it.
    private val pendingSpecializations = ArrayDeque<PendingSpecialization>()
    private val patterns = mutableMapOf<String, WrappedTemplate>()

    // #362: each specialization attached, by spelling, with the identity of the pattern it binds
    // from (null when it does not resolve); those whose instantiated members have been read; the
    // chain of those the members being read were reached through (empty for the walk's own
    // types); and the spellings queued through that chain. (#376) A chain other than the walk's
    // ends in the specialization being expanded, and each is expanded once, so no two expansions
    // share one: each expansion starts its own queued set rather than hashing chains.
    private val attached = mutableMapOf<String, String?>()
    private val expandedSpecializations = mutableSetOf<String>()
    private var reachedThrough = emptyList<Reached>()
    private var queued = mutableSetOf<String>()

    // #376: the specializations each type an expansion decoded named, by the type's identity
    // (QualType's opaque pointer, qualifiers included). Instantiations share most of their member
    // types (`bool`, `StringRef`, every type their pattern spells without its parameters), and
    // decoding one reads only the type and the declarations it names, which no instantiation
    // changes. So each is decoded once, and what it named is queued again from there. While one
    // is decoded, [recording] collects what it names.
    private val namedByType = mutableMapOf<Long, List<Report>>()
    private var recording: MutableList<Report>? = null

    // Walk [context] into [tu], then attach every specialization pattern the walk met. A
    // specialization's own member types can meet further specializations, so this drains until
    // none is left.
    fun build(context: DeclContext, tu: WrappedTU) {
        onSpecialization = { spec, type ->
            val report = Report(spec, type)
            val named = recording
            if (named != null) named += report else queue(report)
        }
        try {
            addContextDecls(context, tu)
            ledgerUnboundNamespaces(tu)
            while (pendingSpecializations.isNotEmpty()) {
                val pending = pendingSpecializations.removeFirst()
                val key = pending.type.toString()
                // Not getOrPut: it would attach a dropped one (null) again, ledgering it twice.
                val pattern = if (key in attached) {
                    attached[key]
                } else {
                    attachSpecialization(pending.type, pending.spec, pending.through.size)
                        .also { attached[key] = it }
                }
                pattern?.let { expand(pending, it) }
            }
            // Last: asking which function a call picks can instantiate what the walk read.
            for ((function, element) in declared) element.calledBy(callOf(function, element))
            for ((function, element, calls) in instantiatedMembers) {
                calls[element.usr!!] = callOf(function, element)
            }
        } finally {
            onSpecialization = null
        }
    }

    // How the wrapper of [element] calls [function] (see [WrappedMethod.calledBy]).
    private fun callOf(function: FunctionDecl, element: WrappedMethod): String {
        val operator = Operator.from(element)?.resolvedOperator
        val unnamed = when (element.methodType) {
            MethodType.CONSTRUCTOR -> true

            MethodType.METHOD ->
                operator?.supportsDirectCall == true ||
                    operator?.operatorType == OperatorType.ASSIGN

            else -> false
        }
        return specializationArgs(unit, function, unnamed).orEmpty()
    }

    // Record on [spec]'s primary template the members [spec] really has, unless they are the
    // primary pattern's: an explicit specialization's own body, or the partial specialization
    // clang instantiated it from, with the arguments clang deduced for that partial. Without
    // this the resolver substitutes into the primary pattern, binding members the
    // specialization does not have. Returns the identity of the pattern [spec] binds from, or
    // null when it does not resolve. [depth] is the number of specializations it was reached
    // through.
    private fun attachSpecialization(
        type: WrappedTemplateType,
        spec: ClassTemplateSpecializationDecl,
        depth: Int
    ): String? {
        val key = type.toString()
        val primaryDecl = spec.getSpecializedTemplate() ?: return null
        val primary = templates[Decl(primaryDecl.ptr).cppUsr()] ?: return null
        if (depth >= maxSpecializationDepth) {
            return dropSpecialization(
                primary,
                key,
                spec,
                "specialization chain too deep: $key is named only through $depth " +
                    "specializations, each named by the members of the one before, past the " +
                    "parse's limit of $maxSpecializationDepth"
            )
        }
        // #341: clang leaves a specialization named only through a pointer or reference
        // uninstantiated, still naming the primary as its pattern. Instantiating it here,
        // after the walk, changes no declaration the walk read. One clang cannot complete
        // (invalid, ambiguous, undefined, or declared only) does not resolve, so its users
        // drop rather than bind the primary's members.
        val state = instantiateSpecialization(unit, spec)
        unbindableReason(key, state)?.let { return dropSpecialization(primary, key, spec, it) }
        // #345: nor does one whose completion runs into the recursion depth limit: past it
        // clang falls back to the primary, and a chain that grows without end fails the
        // wrapper's compile. (#371) The parse's limit is lower than clang's.
        truncatedInstantiation(unit, spec)?.let { cut ->
            val template = qualifiedName(cut.asNamedDecl())
            return dropSpecialization(
                primary,
                key,
                spec,
                "template recursion too deep: completing $key instantiates $template " +
                    "specializations past the parse's recursion depth limit of " +
                    "${postParseTemplateDepth()}, so what it binds cannot be read (look for a " +
                    "partial specialization of $template that derives from or holds $template " +
                    "with arguments that grow without end, or nest deeper than " +
                    "${postParseTemplateDepth()})"
            )
        }
        // #371: a completion reached the parse's recursion depth limit, and no partial it fell
        // back from says where: a by-value member past the limit is incomplete, or (#380) one
        // valid to clang still needs the chain complete (a `sizeof` or `static_assert`).
        if (state == 2) {
            return dropSpecialization(
                primary,
                key,
                spec,
                "template recursion too deep: completing $key reaches the parse's recursion " +
                    "depth limit of ${postParseTemplateDepth()} (look for a template it derives " +
                    "from, holds by value or takes the size of with arguments that grow without " +
                    "end, or nest deeper than ${postParseTemplateDepth()})"
            )
        }
        val partial = partialPattern(spec)?.let { CXXRecordDecl(it.ptr) }
        val body = if (spec.isExplicitSpecialization()) {
            CXXRecordDecl(spec.ptr).definitionOrNull()
        } else {
            partial
        } ?: return Decl(primaryDecl.ptr).cppUsr().also {
            val calls = memberCalls(spec)
            val pattern = withInstantiatedBases(primary, spec)
            if (pattern != null || calls.isNotEmpty()) {
                primary.specializations[key] =
                    TemplateSpecialization(pattern ?: primary, type.templateArgs, calls)
            }
        }
        val params = partial?.let { partialParameters(it) }?.let { TemplateParameterList(it.ptr) }
        val pattern = patterns.getOrPut(body.asDecl().cppUsr()) {
            WrappedTemplate(primary.name).also { pattern ->
                // Detached, like a materialized specialization: it is named through the
                // primary's scope but is never one of its children.
                pattern.parent = primary.parent
                pattern.locatedAt(body.asDecl(), isDefinition = true)
                params?.let { addTypeParams(pattern, it) }
                if (!skippedAsInvalid(body.asDecl())) {
                    addBasesAndMembers(body, pattern, pattern.metadata)
                }
            }
        }
        val args = params?.let { deducedTypeArgs(spec, it) }.orEmpty()
        primary.specializations[key] = TemplateSpecialization(
            withInstantiatedBases(pattern, spec) ?: pattern,
            args,
            memberCalls(spec)
        )
        return body.asDecl().cppUsr()
    }

    // #497: how [spec] calls the member function template specializations its pattern has: which
    // one a call picks can differ with the class template's arguments. Each is asked for last, so
    // is empty until then.
    private fun memberCalls(spec: ClassTemplateSpecializationDecl): Map<String, String> {
        val calls = mutableMapOf<String, String>()
        if (dependentMembers.isEmpty()) return calls
        for (decl in CXXRecordDecl(spec.ptr).asDeclContext().declList()) {
            val function = decl.asCXXMethodDecl()?.asFunctionDecl() ?: continue
            val pattern = function.getInstantiatedFromMemberFunction() ?: continue
            val element = dependentMembers[Decl(pattern.ptr).cppUsr()] ?: continue
            calls[element.usr!!] = ""
            instantiatedMembers += Triple(function, element, calls)
        }
        return calls
    }

    // #407: [pattern] with the bases clang instantiated [spec] with, when one of its own is a
    // dependent member type (`typename std::conditional<false, PV<T>, Box<int>>::type`, which
    // `std::conditional_t` aliases): substituting the arguments into it names no class. Null
    // when substituting names them all.
    private fun withInstantiatedBases(
        pattern: WrappedTemplate,
        spec: ClassTemplateSpecializationDecl
    ): WrappedTemplate? {
        val bases = pattern.children.filterIsInstance<WrappedBase>()
        if (bases.none { it.type is WrappedTypename }) return null
        return (pattern.clone() as WrappedTemplate).also { instantiated ->
            bases.forEach(instantiated::removeChild)
            addBases(CXXRecordDecl(spec.ptr), instantiated)
        }
    }

    // Queue [report]'s specialization through [reachedThrough], unless it is already expanded or
    // queued through it.
    private fun queue(report: Report) {
        if (report.key !in expandedSpecializations && queued.add(report.key)) {
            pendingSpecializations.addLast(
                PendingSpecialization(report.type, report.spec, reachedThrough)
            )
        }
    }

    // Report the specializations [type] names (see [namedByType]).
    context(scope: MemScope)
    private fun reportNamedBy(type: QualType) {
        namedByType.getOrPut(type.getAsOpaquePtr().toLong()) {
            val named = mutableListOf<Report>()
            recording = named
            try {
                buildWrappedType(type)
            } finally {
                recording = null
            }
            named
        }.forEach(::queue)
    }

    // #358/#362: a pattern's member types are dependent (`M<T> inner` in `M<T*>`), so a
    // specialization one names once substituted (`M<int*>` in `M<int**>`) never decoded in the
    // walk and resolved from the primary. The instantiation names it concretely, so its bound
    // bases, fields, signatures and typedefs are decoded here, reporting each specialization
    // they name. (An explicit specialization's own body, walked as its pattern, already does.)
    //
    // Each one reported is instantiated in turn, which need not terminate: `G<int>`'s
    // `G<T*> *next()` names `G<int*>`, whose `next` names `G<int**>`, and so on. So [pending] is
    // not expanded where it grows from a specialization of the same pattern it was reached
    // through, the resolver's own bound (#363): it stays attached, so the resolver sees it grow
    // there too. By [growsFrom] every chain stops, and one expanded is never expanded again.
    private fun expand(pending: PendingSpecialization, pattern: String) {
        val (type, spec, through) = pending
        if (spec.isExplicitSpecialization()) return
        if (through.any { it.pattern == pattern && type.growsFrom(it.type) }) return
        val record = CXXRecordDecl(spec.ptr).definitionOrNull() ?: return
        if (!expandedSpecializations.add(type.toString())) return
        val outerChain = reachedThrough
        val outerQueued = queued
        reachedThrough = through + Reached(type, pattern)
        queued = mutableSetOf()
        try {
            with(memScope) { readMembers(record) }
        } finally {
            reachedThrough = outerChain
            queued = outerQueued
        }
    }

    // Report the specializations [record]'s public bases, fields, typedefs and signatures name.
    context(scope: MemScope)
    private fun readMembers(record: CXXRecordDecl) {
        for (base in record.baseList()) {
            if (base.getAccessSpecifier() == AccessSpecifier.AS_public) {
                reportNamedBy(base.getType())
            }
        }
        for (decl in record.asDeclContext().declList()) {
            if (decl.isImplicit() || decl.isFilteredMember()) continue
            decl.asFieldDecl()?.let { reportNamedBy(it.getType()) }
            decl.asTypedefDeclOrNull()?.let { buildTypedefTargetType(it) }
            // The signature's types alone: an instantiated pack (`Ts &&...ts`) repeats a
            // parameter name, which a WrappedMethod cannot hold.
            decl.asFunctionDecl()?.let { function ->
                reportNamedBy(function.getReturnType())
                for (i in 0u until function.getNumParams()) {
                    function.getParamDecl(i)
                        ?.let { reportNamedBy(ParmVarDecl(it.ptr).asValueDecl().getType()) }
                }
            }
        }
    }

    // (#351) Why a specialization instantiateSpecialization answered [state] for cannot be
    // bound, or null when it can or the depth limit (2) cut it, which the caller words itself.
    private fun unbindableReason(key: String, state: Int): String? = when (state) {
        1 ->
            "incomplete type: clang cannot complete $key: its primary template is not " +
                "defined and no partial specialization matches it, so it has no members to bind"

        3 ->
            "invalid type: clang could not instantiate or parse the definition of $key (a " +
                "member or base ill-formed for its arguments, such as a failed static_assert), " +
                "so it has no members to bind"

        4 ->
            "declared only: $key is an explicit specialization that is declared but never " +
                "defined, so it has no members to bind"

        5 ->
            "ambiguous partial specializations: more than one partial specialization matches " +
                "$key and none is more specialized than the others, so clang cannot pick its " +
                "definition"

        6 ->
            "incomplete type: clang cannot complete $key: the partial specialization it " +
                "matches (the most specialized one) is declared but never defined, so it has " +
                "no members to bind"

        else -> null
    }

    // Ledger [spec] for [reason] and record it with no pattern, so it does not resolve.
    private fun dropSpecialization(
        primary: WrappedTemplate,
        key: String,
        spec: ClassTemplateSpecializationDecl,
        reason: String
    ): String? {
        val location = declLocation(Decl(spec.ptr))?.let(SourceLocation::parse)
        onInvalid(InvalidDecl(key, location, reason))
        primary.specializations[key] = TemplateSpecialization(null, emptyList())
        return null
    }

    // The arguments clang deduced for [params] (a partial specialization's) when it
    // instantiated [spec], one per TYPE parameter — the parameters addTypeParams binds, so
    // they line up positionally — and UNRESOLVABLE where an argument is not a type.
    private fun deducedTypeArgs(
        spec: ClassTemplateSpecializationDecl,
        params: TemplateParameterList
    ): List<WrappedType> = with(memScope) {
        val args = spec.getTemplateInstantiationArgs() ?: return emptyList()
        (0u until params.size())
            .filter { i ->
                params.getParam(i)?.let { Decl(it.ptr).getKind() } == Kind.TemplateTypeParm
            }
            .map { i ->
                args.get(i)?.takeIf { it.getKind() == ArgKind.Type }
                    ?.let { buildWrappedType(it.getAsType()) } ?: UNRESOLVABLE
            }
    }

    // Canonical ids of the invalid declarations already reported, so a record met through
    // several redeclarations (forward decl + invalid definition) is ledgered once.
    private val reportedInvalid = mutableSetOf<String>()

    // #252 — THE INVALID-DECL GATE. True (and reported) when clang error-recovered [decl]:
    // binding it would emit clang's substitute (`set(Handle)` as `set(h: Int)`), so the
    // caller skips it. [named] is the declaration whose flag decides — [decl] itself, or for
    // a record the DEFINING redeclaration, since a forward declaration is never marked
    // invalid even when its definition is.
    //
    // Propagation is clang's own, plus one step clang does not take. Sema already marks a
    // function invalid when a parameter or return type is, and a record invalid when one of
    // its fields is (its layout is then unknown, so no wrapper could allocate it) — a whole
    // class goes only when clang itself gave up on it. But clang marks only the declaration
    // it could not read: through a typedef (`typedef Handle H2;` is an invalid `int`) or a
    // function-pointer typedef's parameter, every USER stays valid. So a function / field /
    // typedef whose written type reaches an invalid declaration anywhere inside it is dropped
    // too ([reachesRecoveredDecl], a structural walk over every type node — see
    // clang_slice.h). That drops the member, not its class: the class is valid to clang.
    //
    // #257: some recoveries mark NOTHING invalid — `enum E : Handle` keeps E with an `int`
    // underlying type, `struct B : NotAThing` loses the base specifier from the AST. A record
    // or enum is therefore also skipped when a parse error lies inside its written source and
    // outside every member's (the innermost declaration holding an error owns it), and a
    // signature naming such an enum or record drops with it.
    private fun skippedAsInvalid(decl: Decl, named: Decl = decl): Boolean {
        if (!named.isInvalidDecl() && !reachesRecoveredDecl(named)) return false
        if (reportedInvalid.add(named.cppUsr())) {
            val symbol = decl.asNamedDecl()?.let { qualifiedName(it) }?.takeIf { it.isNotEmpty() }
                ?: "<unnamed ${decl.getDeclKindName()} declaration>"
            onInvalid(InvalidDecl(symbol, declLocation(named)?.let(SourceLocation::parse)))
        }
        return true
    }

    // Walk one DeclContext (the TU, a namespace, or a linkage-spec block) and add its
    // children to [parent]. [attach] mirrors libclang's LinkageSpecDecl semantics (D2,
    // #46): mapAll's `map(parentCursor) ?: return` skips every edge whose parent cursor
    // is a linkage spec (no map branch), so an `extern "C"/"C++" { ... }` block's DIRECT
    // children are never attached as model children — but the walk still DESCENDS, and
    // anything one level deeper attaches to its own mapped parent (members of `extern
    // "C++" { namespace std { ... } }` land on the memoized nm(std); a record defined
    // inside `extern "C" { ... }` gets its members on the USR-memoized class element,
    // which is visible only if some NON-linkage-spec redeclaration attached it — exactly
    // how glibc's `struct _IO_FILE` binds: forward decl at TU scope, definition inside
    // extern "C"). With attach=false: namespaces/classes/templates are created DETACHED
    // (memo only) and their members walked; functions and typedefs — which have no
    // deeper attachment — produce nothing.
    fun addContextDecls(context: DeclContext, parent: WrappedElement, attach: Boolean = true) {
        for (decl in context.declList()) {
            // Skip implicit decls (the builtin TU members like __int128_t,
            // __builtin_va_list) — libclang's cursor walk never surfaces them.
            if (decl.isImplicit()) continue
            if (skippedAsInvalid(decl)) continue
            if (decl.getKind() == Kind.LinkageSpec) {
                val specContext = with(Decl.Companion) {
                    castToDeclContext(decl)
                } ?: continue
                addContextDecls(specContext, parent, attach = false)
                continue
            }
            val namespace = decl.asNamespaceDecl()
            if (namespace != null) {
                addNamespace(namespace, parent, attach)
                continue
            }
            // Brick 5: a `template <typename T> class` is a ClassTemplateDecl (NOT a
            // CXXRecordDecl — the pattern record hangs off it), mirrored to
            // WrappedTemplate (ModelFactories.map's CXCursor_ClassTemplate branch).
            val classTemplate = decl.asClassTemplateDeclOrNull()
            if (classTemplate != null) {
                addTemplate(classTemplate, decl, parent, attach)
                continue
            }
            // A ClassTemplateSpecializationDecl IS-A CXXRecordDecl, but libclang's cursor
            // walk never surfaces IMPLICIT instantiations (they hang off the template's
            // specialization set, not the TU) — guard so one is never mistaken for a
            // plain record. Explicit specializations are brick-6+.
            // #101 — this skip is also the NONCOPYABLE DETERMINISM guarantee. Clang
            // instantiates a specialization's member FUNCTIONS LAZILY (on first odr-use), so
            // an implicitly-instantiated spec's decls() carries only what THIS parse happened
            // to trigger — a PARSE-DEPENDENT set (the report: Persistent<v8::Value> surfacing
            // its copy ctor on one parse, its copy assignment on another). By never walking
            // the specialization and instead materializing it from the template PATTERN's
            // fixed source-order decls() (the resolver's deterministic param substitution,
            // Parsing.typedAs), the special-member set is identical every parse. Locked by
            // the `--noncopyable-determinism` guard.
            if (decl.getKind() == Kind.ClassTemplateSpecialization ||
                decl.getKind() == Kind.ClassTemplatePartialSpecialization
            ) {
                continue
            }
            val record = decl.asCXXRecordDecl()
            if (record != null) {
                addClass(record, decl, parent, attach)
                continue
            }
            // Brick 5: a `typedef` is a WrappedTypedef element at ANY level — TU,
            // namespace, class, template (ModelFactories.map's CXCursor_TypedefDecl
            // branch is level-agnostic); a `using` alias produces no element (no
            // CXCursor_TypeAliasDecl branch) — the Kind.Typedef gate mirrors that split.
            // A typedef or free function DIRECTLY inside a linkage spec has no deeper
            // structure that could attach via the memo, so under attach=false both
            // produce nothing — exactly libclang's skipped LinkageSpec->child edge.
            val typedef = decl.asTypedefDeclOrNull()
            if (typedef != null) {
                if (attach) buildTypedef(typedef)?.let { parent.addChild(it.locatedAt(decl)) }
                continue
            }
            val function = decl.asFunctionDecl()
            if (function != null && decl.asCXXMethodDecl() == null && attach) {
                // A deleted free function: libclang surfaces `= delete` as
                // CXAvailability_NotAvailable and filters the decl out
                // (ModelFactories.map's availability check).
                if (function.isDeleted()) continue
                if (function.asNamedDecl().getNameAsString() in NEW_DELETE_OPERATORS) continue
                // A free function is a STATIC WrappedMethod (ModelFactories.WrappedMethod:
                // STATIC when the semantic parent is not a class).
                val redeclaration = buildFunction(function).locatedAt(decl)
                functions[redeclaration.usr!!] = redeclaration
                declared += function to redeclaration
                // `int p::f(int) { ... }` outside p declares p's function, not one of [parent].
                // Clang also calls a specialization out of line when its primary template's
                // definition is, so a global one has no namespace here.
                val namespace = enclosingNamespace(decl)
                if (decl.isOutOfLine() && namespace != null) {
                    outOfLine += qualifiedName(function.asNamedDecl()).orEmpty() to redeclaration
                    namespaces[namespace.cppUsr()]?.addChild(redeclaration)
                } else {
                    parent.addChild(redeclaration)
                }
            }
            // An EnumDecl deliberately produces NO element: ModelFactories.map has no
            // CXCursor_EnumDecl branch (`else -> return null`); the enum's payload —
            // underlying type + constants — rides on every WrappedEnumType LEAF that
            // references it (TypeBuilder.buildEnumType).
            // brick-6+: global variables and forward-declaration redecl-collapse for
            // classes (elementLookup's other use).
        }
    }

    // The namespace [decl] is a member of, wherever it is written; null for a global one.
    private fun enclosingNamespace(decl: Decl): Decl? = with(memScope) {
        val context = decl.getDeclContext()?.getEnclosingNamespaceContext()
            ?.takeIf { it.isNamespace() } ?: return null
        with(Decl.Companion) { castFromDeclContext(context) }?.let { Decl(it.ptr) }
    }

    // #483: a function written where the walk binds, but belonging to a namespace that is not in
    // [tu], is ledgered. Only after the walk: a later block can still attach the namespace.
    private fun ledgerUnboundNamespaces(tu: WrappedTU) {
        for ((symbol, function) in outOfLine.distinctBy { it.second.usr }) {
            if (generateSequence(function.parent) { it.parent }.lastOrNull() === tu) continue
            onInvalid(InvalidDecl(symbol, function.sourceLocation, UNBOUND_NAMESPACE))
        }
    }

    // ModelFactories.map's CXCursor_TypedefDecl branch: WrappedTypedef(spelling, the
    // reducer-stack target type). The libclang branch drops a typedef whose type can't be
    // built (catch -> null); buildTypedefTargetType never throws (UNRESOLVABLE instead),
    // so only a missing name drops here.
    private fun buildTypedef(typedef: TypedefNameDecl): WrappedTypedef? = with(memScope) {
        val name = typedef.getNameAsString() ?: return@with null
        WrappedTypedef(name, buildTypedefTargetType(typedef))
    }

    // ModelFactories.map's CXCursor_ClassTemplate branch + the WrappedTemplate factory
    // (WrappedTemplate(spelling)): the element is the template's bare name; its children
    // are the WrappedTemplateParams followed by the templated record's bases + members
    // built through the SAME paths as a plain class (mapAll's recursion reuses every
    // member branch on template children; the metadata side-effects land on the
    // WrappedTemplate via the shared `(parent as? WrappedTemplate)?.metadata` mirrors).
    // Redeclarations collapse to ONE element (the memo); EVERY redeclaration's params
    // re-walk through WrappedTemplate's merge machinery — mapAll resets templateArgCounter
    // per template-cursor encounter, so repeat params land in the first params'
    // `otherParams`, letting substitution key on ANY redecl's param name/usr — and the
    // bases/members attach from the DEFINING redeclaration only.
    private fun addTemplate(
        templateDecl: ClassTemplateDecl,
        decl: Decl,
        parent: WrappedElement,
        attach: Boolean
    ) {
        val record = templateDecl.getTemplatedDecl()
            ?.let { CXXRecordDecl(it.ptr) } ?: return
        // Clang marks the PATTERN record invalid, never the ClassTemplateDecl around it.
        record.definitionOrNull()?.let { if (skippedAsInvalid(decl, it.asDecl())) return }
        val name = record.asNamedDecl().getNameAsString() ?: return
        val template = templates.getOrPut(decl.cppUsr()) { WrappedTemplate(name) }
            .locatedAt(decl, templateDecl.isThisDeclarationADefinition())
        attachIfNew(template, parent, attach)
        template.templateArgCounter = 0
        // getTemplateParameters() lives on TemplateDecl — ClassTemplateDecl's
        // address-identical primary base chain, so the same-pointer re-view is exact.
        // Each TYPE parameter mirrors ModelFactories' CXCursor_TemplateTypeParameter ->
        // WrappedTemplateParam(spelling, usr); a non-type/template-template parameter has
        // no map branch on the libclang path (`else -> null`) and is skipped the same way.
        val params = TemplateDecl(templateDecl.ptr)
            .getTemplateParameters()
            ?.let { TemplateParameterList(it.ptr) }
            ?: return
        addTypeParams(template, params)
        if (templateDecl.isThisDeclarationADefinition()) {
            addBasesAndMembers(record, template, template.metadata)
        }
    }

    // Each TYPE parameter of [params] as a WrappedTemplateParam child of [template], with
    // its default type's residue (shared by a primary template and a partial specialization's
    // pattern, #332).
    private fun addTypeParams(template: WrappedTemplate, params: TemplateParameterList) {
        var typeParamIndex = 0
        for (i in 0u until params.size()) {
            val param = params.getParam(i)
                ?.let { NamedDecl(it.ptr) } ?: continue
            if (param.getKind() != Kind.TemplateTypeParm) continue
            template.addChild(
                WrappedTemplateParam(
                    param.getNameAsString() ?: continue,
                    // The identity the dependent-T WrappedTemplateRef keys back to
                    // (TypeBuilder's TemplateTypeParmType branch reads the same decl).
                    Decl(param.ptr).cppUsr(),
                    Decl(param.ptr).isParameterPack()
                )
            )
            // defaultType capture (#46 Phase D): the model derives defaultType from the
            // param element's children (TypeBuilder.defaultTypeResidue — the libclang
            // cursor-walk residue, reproduced structurally). Attached to the CANONICAL
            // instance (a re-walked redeclaration's params route into otherParams), so a
            // default declared on a LATER redeclaration (basic_string is forward-declared
            // default-less in <iosfwd> first) still lands — clang reports the inherited
            // default on every subsequent redecl's param, mirroring how the libclang
            // memo accumulates the residue cursors onto its one USR-keyed instance.
            val canonical = template.templateArgs.getOrNull(typeParamIndex)
            typeParamIndex++
            if (canonical == null || canonical.children.isNotEmpty()) continue
            val parmDecl = TemplateTypeParmDecl(param.ptr)
            if (!parmDecl.hasDefaultArgument()) continue
            val default = with(memScope) { defaultArgType(parmDecl) }
            with(memScope) {
                for (residue in defaultTypeResidue(default)) canonical.addChild(residue)
            }
        }
    }

    private fun addNamespace(decl: NamespaceDecl, parent: WrappedElement, attach: Boolean) {
        val name = decl.asNamedDecl().getNameAsString() ?: error("namespace without a name")
        // An anonymous namespace has an empty spelling; its members have TU-internal
        // linkage and can't cross the C ABI, so it is skipped transitively
        // (ModelFactories.map's CXCursor_Namespace branch).
        if (name.isEmpty()) return
        val namespace = namespaces.getOrPut(decl.asDecl().cppUsr()) { WrappedNamespace(name) }
            .locatedAt(decl.asDecl())
        // Attach at the first sighting outside a linkage spec — including an element
        // created DETACHED inside one earlier (libclang's lazy `parent.addChild` on the
        // first edge whose parent cursor maps).
        attachIfNew(namespace, parent, attach)
        // Members of a linkage-spec-wrapped namespace block DO attach: they are one
        // level below the skipped edge (their parent is the namespace element).
        addContextDecls(decl.asDeclContext(), namespace)
    }

    private fun attachIfNew(element: WrappedElement, parent: WrappedElement, attach: Boolean) {
        if (attach && element.parent == null) parent.addChild(element)
    }

    // #185: stamp the element with the C++ position of the decl it was built from, so a
    // later drop can be reported at `file:line:col` instead of by bare symbol name. Only
    // provenance — no codegen path reads it. A redeclaration-collapsed element keeps the first
    // position it was seen at, unless a later sighting is the DEFINITION (#288): `std::pair` is
    // forward-declared at stl_pair.h:89, and a row about its body belongs at its definition.
    private fun <T : WrappedElement> T.locatedAt(decl: Decl, isDefinition: Boolean = false): T =
        also {
            if (it.sourceLocation == null || isDefinition) {
                declLocation(decl)?.let(SourceLocation::parse)?.let { at -> it.sourceLocation = at }
            }
        }

    private fun addClass(
        record: CXXRecordDecl,
        decl: Decl,
        parent: WrappedElement,
        attach: Boolean
    ) {
        // An ANONYMOUS record is spelled by its typedef name when one exists (`typedef
        // struct { ... } max_align_t;` — libclang's cursor-spelling rule, which is how
        // max_align_t binds on that path); a truly anonymous record (libclang spells
        // "(unnamed struct at <file:line>)", never bindable) is skipped — an empty name
        // would crash WrappedClass.type ("Empty type").
        val name = record.asNamedDecl().getNameAsString()?.takeIf { it.isNotEmpty() }
            ?: RecordDecl(record.ptr).getTypedefNameForAnonDecl()
                ?.getNameAsString()?.takeIf { it.isNotEmpty() }
            ?: return ledgerUnbound(record)
        record.definitionOrNull()?.let { if (skippedAsInvalid(decl, it.asDecl())) return }
        // ModelFactories' WrappedClass factory: name via wrapName (= the bare name for a
        // non-template class; template-args spelling is brick-4+) + the isAbstract flag.
        // hasDefinition() guards a never-defined record, whose definition-data accessors
        // may not be read (DefinitionData is SHARED across redeclarations, so it holds
        // even when the walk meets a forward declaration first). Redeclarations collapse
        // to one element via the memo; members attach from the defining redecl only.
        val cls = classes.getOrPut(decl.cppUsr()) {
            WrappedClass(name, isAbstract = record.hasDefinition() && record.isAbstract())
        }.locatedAt(decl, record.isThisDeclarationADefinition())
        attachIfNew(cls, parent, attach)
        if (record.isThisDeclarationADefinition()) {
            addBasesAndMembers(record, cls, cls.metadata)
        }
    }

    // #274: a record that never binds (an anonymous struct or union) still ledgers what clang
    // error-recovered in it — itself, or by name the member that owns the error, through
    // nested anonymous records — so a parse error inside it is not the ledger's only trace.
    private fun ledgerUnbound(record: CXXRecordDecl) {
        if (skippedAsInvalid(record.asDecl())) return
        for (member in record.asDeclContext().declList()) {
            if (member.isImplicit()) continue
            member.asCXXRecordDecl()?.let(::ledgerUnbound) ?: skippedAsInvalid(member)
        }
    }

    // The shared class-body construction: bases + every member through the same branches,
    // whether [parent] is a WrappedClass or a WrappedTemplate (mapAll's recursion makes no
    // distinction either; ModelFactories' metadata side-effects mirror to both).
    private fun addBasesAndMembers(
        record: CXXRecordDecl,
        parent: WrappedElement,
        metadata: ClassMetadata
    ) = with(memScope) {
        addBases(record, parent)
        for (decl in record.asDeclContext().declList()) {
            // Implicit members (the injected class name, Sema-injected copy ctor/
            // assignment) are never visited by libclang's cursor walk; mirror that.
            if (decl.isImplicit()) continue
            addMember(decl, parent, metadata)
        }
        // #10 GATE 2 (deleted default ctor): generalize the reference-field-only fact
        // addField already records so the resolver's `_new` guard covers ALL deletion
        // reasons, not just a reference member. The direct decl scan catches an already-
        // materialized deleted default ctor (Module::Header family), the structural check
        // the still-lazy implicit case (TargetInfo::GCCRegAlias const-array family). Runs
        // AFTER the member loop so it sees the same decls addMember walked.
        if (defaultCtorIsDeleted(record)) metadata.hasDeletedDefaultConstructor = true
        // #10 GATE 1 (value-equality): record whether this record has an accessible
        // `operator==` (member / public base / enclosing-namespace free function). The
        // consumer (Parsing.typedAs) drops a container `equals`/`operator==` whose
        // element is a record proven to lack `==`, so the container body never fails to
        // instantiate `element == element` deep in <stl_algobase.h>.
        if (recordHasEqualityOperator(record)) metadata.hasEqualityOperator = true
    }

    // [record]'s public bases, as children of [parent].
    private fun addBases(record: CXXRecordDecl, parent: WrappedElement) = with(memScope) {
        for (base in record.baseList()) {
            // ModelFactories.map's TOP access filter applies to base specifiers too: a
            // protected/private base (std::vector : protected _Vector_base) never becomes
            // a WrappedBase on the libclang path. Load-bearing for forcing (#45 brick 3):
            // keeping the dependent _Vector_base would hard-fail the specialization's
            // INCLUDE reference-expansion (the unresolvable-primary-base rule).
            if (base.getAccessSpecifier() != AccessSpecifier.AS_public) continue
            // ModelFactories.map's CXCursor_CXXBaseSpecifier branch: the base's type built
            // through the CXType factory (structural buildWrappedType here, brick 4),
            // isPublic always true (the skip above drops every non-public base; #463),
            // isVirtualBase from `virtual` inheritance.
            // #458: a base pack (`: Bs...`) keeps its pattern, for the instantiation to repeat
            // per element.
            val type = buildWrappedType(base.getType())
            parent.addChild(
                WrappedBase(
                    if (base.isPackExpansion()) packExpansionOf(type) else type,
                    isPublic = true,
                    isVirtualBase = base.isVirtual()
                ).also {
                    it.sourceLocation = baseLocation(record.asDecl(), base)
                        ?.let(SourceLocation::parse)
                }
            )
        }
    }

    // #10 GATE 2 predicate — is [record]'s DEFAULT constructor deleted? Two-step hybrid
    // (`hasDefaultConstructor()` is useless: it returns true even for an implicitly-deleted
    // default ctor, and clang 22 has no `defaultedDefaultConstructorIsDeleted()`):
    //  1. DIRECT — a materialized `CXXConstructorDecl` that isDefaultConstructor() AND
    //     isDeleted() (clang already built the decl because it was odr-used in the parse);
    //  2. STRUCTURAL — when the implicit default ctor is still lazy
    //     (needsImplicitDefaultConstructor), apply `[class.default.ctor]` deletion rules
    //     over bases + non-in-class-initialized fields.
    // Keep-on-doubt: returns true ONLY on a positive proof of deletion; every ambiguous
    // case leaves the existing behaviour (a false KEEP is at worst an unchanged error, a
    // false DROP would lose a valid `_new`).
    private fun defaultCtorIsDeleted(record: CXXRecordDecl): Boolean {
        for (decl in record.asDeclContext().declList()) {
            val ctor = decl.asCXXConstructorDecl() ?: continue
            if (ctor.isDefaultConstructor() &&
                ctor.asFunctionDecl().isDeleted()
            ) {
                return true
            }
        }
        // Only reach the structural rules when the implicit default ctor hasn't been
        // materialized (otherwise the direct scan above is authoritative). If a usable
        // default ctor decl exists, needsImplicitDefaultConstructor() is false and we
        // correctly keep the `_new`.
        if (!record.needsImplicitDefaultConstructor()) return false
        return structuralDefaultCtorDeleted(record)
    }

    // `[class.default.ctor]` structural deletion over the AST: the implicit default ctor is
    // deleted if any base or non-in-class-initialized field can't be default-constructed —
    // a record base/field whose OWN default ctor is unusable (recurse), a reference field,
    // or a const-qualified field. Recursion is depth-bounded by [seen] (a self-referential
    // record type can't complete-construct anyway). Anything not positively proven deleting
    // is treated as constructible (keep-on-doubt).
    private fun structuralDefaultCtorDeleted(
        record: CXXRecordDecl,
        seen: MutableSet<String> = mutableSetOf()
    ): Boolean = with(memScope) {
        if (!seen.add(record.asNamedDecl().getNameAsString().orEmpty().ifEmpty { return false })) {
            return false
        }
        for (base in record.baseList()) {
            if (baseOrFieldTypeDeletesDefaultCtor(base.getType(), seen)) return true
        }
        for (decl in record.asDeclContext().declList()) {
            val field = decl.asFieldDecl() ?: continue
            // A field with an in-class initializer (`int n = 0;`) is default-initialized by
            // that initializer, so it never deletes the default ctor.
            if (field.hasInClassInitializer()) continue
            if (baseOrFieldTypeDeletesDefaultCtor(field.getType(), seen)) return true
        }
        false
    }

    // Whether a base/field of [type] makes the enclosing class's implicit default ctor
    // deleted: a reference member (must be initialized), a const-qualified member (a const
    // scalar/array/pointer has no default initializer), or a record member whose own
    // default ctor is deleted (recurse). A non-const scalar/pointer/enum default-initializes
    // fine and does not delete.
    private fun baseOrFieldTypeDeletesDefaultCtor(
        type: QualType,
        seen: MutableSet<String>
    ): Boolean = with(memScope) {
        val ty = type.typePtr() ?: return false
        if (ty.isReferenceType()) return true
        if (type.isConstQualified()) return true
        val nested = ty.asRecord() ?: return false
        // Only a DEFINED record can be introspected; reach the definition when the leaf
        // itself is a forward declaration, and leave a never-defined record as
        // constructible (keep-on-doubt).
        val defn = nested.definitionOrNull() ?: return false
        defaultCtorIsDeletedForNested(defn, seen)
    }

    // The nested-record arm of the structural recursion: a direct deleted default-ctor decl
    // OR (when still lazy) the structural rules again.
    private fun defaultCtorIsDeletedForNested(
        record: CXXRecordDecl,
        seen: MutableSet<String>
    ): Boolean {
        for (decl in record.asDeclContext().declList()) {
            val ctor = decl.asCXXConstructorDecl() ?: continue
            if (ctor.isDefaultConstructor() && ctor.asFunctionDecl().isDeleted()) return true
        }
        if (!record.needsImplicitDefaultConstructor()) return false
        return structuralDefaultCtorDeleted(record, seen)
    }

    // #10 GATE 1 predicate — does [record] have an accessible `operator==` usable for value
    // comparison? Mirrors the design's probe (§4.1): a member/base `operator==` OR a free
    // `operator==` in the enclosing namespace. The free scan is LOAD-BEARING — SourceLocation
    // / StringRef have no member `==` but a namespace-level one, and dropping their container
    // value-equality would be a false DROP. Keep-on-doubt everywhere else: an unresolvable or
    // undefined record returns... nothing here (the caller only ACTS on a positive hit at the
    // element side, so a missing flag simply keeps the container member).
    private fun recordHasEqualityOperator(record: CXXRecordDecl): Boolean {
        if (recordDeclaresEqualityMember(record, mutableSetOf())) return true
        // Enclosing-namespace free `operator==`. getEnclosingNamespaceContext walks past the
        // record's own context to the nearest namespace (`clang` for `clang::Module::Header`).
        val enclosing = record.asDecl().getDeclContext()?.getEnclosingNamespaceContext()
            ?: return false
        if (!enclosing.isNamespace()) return false
        for (decl in enclosing.declList()) {
            if (decl.asCXXMethodDecl() != null) continue
            val fn = decl.asFunctionDecl() ?: continue
            if (fn.asNamedDecl().getNameAsString() == "operator==") return true
        }
        return false
    }

    // A member `operator==` on [record] or any of its public bases (recurse, depth-bounded).
    private fun recordDeclaresEqualityMember(
        record: CXXRecordDecl,
        seen: MutableSet<String>
    ): Boolean = with(memScope) {
        if (!seen.add(record.asNamedDecl().getNameAsString().orEmpty().ifEmpty { return false })) {
            return false
        }
        for (decl in record.asDeclContext().declList()) {
            val method = decl.asCXXMethodDecl() ?: continue
            if (method.asNamedDecl().getNameAsString() == "operator==") return true
        }
        for (base in record.baseList()) {
            if (base.getAccessSpecifier() != AccessSpecifier.AS_public) continue
            val baseRecord = base.getType().typePtr()?.asRecord() ?: continue
            val defn = baseRecord.definitionOrNull() ?: continue
            if (recordDeclaresEqualityMember(defn, seen)) return true
        }
        false
    }

    private fun addMember(decl: Decl, parent: WrappedElement, metadata: ClassMetadata) {
        // ModelFactories.map's top filter drops a filtered member after recording the
        // metadata the resolver needs about the member's absence.
        if (decl.isFilteredMember()) {
            recordFilteredMember(decl, metadata)
            return
        }
        // After the access filter: a private member is never bound, so an invalid one is not
        // a drop. (A nested record met through a valid forward declaration is caught by its
        // definition in addClass.)
        if (skippedAsInvalid(decl)) return
        val constructor = decl.asCXXConstructorDecl()
        if (constructor != null) {
            addDeclared(constructor.asFunctionDecl(), buildConstructor(constructor), parent)
            return
        }
        val destructor = decl.asCXXDestructorDecl()
        if (destructor != null) {
            parent.addChild(buildDestructor(destructor).locatedAt(decl))
            return
        }
        val method = decl.asCXXMethodDecl()
        if (method != null) {
            if (method.asNamedDecl().getNameAsString() in NEW_DELETE_OPERATORS) return
            addDeclared(method.asFunctionDecl(), buildMethod(method), parent)
            return
        }
        val field = decl.asFieldDecl()
        if (field != null) {
            addField(field, parent, metadata, decl)
            return
        }
        // Brick 5: a member `typedef` (incl. an in-template `typedef T value_type`) is a
        // WrappedTypedef element, same map branch as the TU level; `using` aliases and
        // member EnumDecls produce no element (see addContextDecls).
        val typedef = decl.asTypedefDeclOrNull()
        if (typedef != null) {
            buildTypedef(typedef)?.let { parent.addChild(it.locatedAt(decl)) }
            return
        }
        // NESTED record (#46 Phase D): a class nested in a PLAIN class binds as a
        // WrappedClass child (`Outer::Inner` — ModelFactories.map's ClassDecl/StructDecl
        // branch applies at any level); a class nested in a class TEMPLATE produces NO
        // element (featuregen's T-typename rows: `Wrapper<T>::Inner` must NOT bind —
        // matching the libclang tree, which carries no class under a template).
        if (parent is WrappedClass &&
            decl.getKind() != Kind.ClassTemplateSpecialization &&
            decl.getKind() != Kind.ClassTemplatePartialSpecialization
        ) {
            decl.asCXXRecordDecl()?.let { record ->
                addClass(record, decl, parent, attach = true)
                return
            }
        }
        // Anything else (static data members, nested enums) falls through
        // ModelFactories.map's `else -> return null` and is dropped.
    }

    // #497: add [element], built from the method or constructor [function], to [parent].
    private fun addDeclared(
        function: FunctionDecl,
        element: WrappedMethod,
        parent: WrappedElement
    ) {
        parent.addChild(element.locatedAt(function.asDecl()))
        declared += function to element
        if (function.getTemplatedKind() == TK_DependentFunctionTemplateSpecialization) {
            val usr = function.asDecl().cppUsr()
            element.usr = usr
            dependentMembers[usr] = element
        }
    }

    // Mirror of the metadata side-effects ModelFactories.map records for a member it
    // filters out (private/protected/deleted), keyed by the member's kind and name.
    private fun recordFilteredMember(decl: Decl, metadata: ClassMetadata) {
        val constructor = decl.asCXXConstructorDecl()
        if (constructor != null) {
            metadata.hasConstructor = true
            // A deleted or non-public COPY constructor makes the type non-copyable for
            // the by-value Holder placement-new (T-skip); isCopyConstructor is the
            // C++-AST equivalent of clang_CXXConstructor_isCopyConstructor.
            if (constructor.isCopyConstructor()) {
                metadata.hasDeletedCopyConstructor = true
            }
            return
        }
        // ModelFactories' filter only inspects CXCursor_CXXMethod here — a filtered
        // destructor records nothing — so exclude destructors from this branch.
        val method = decl.asCXXMethodDecl()
        if (method != null && decl.asCXXDestructorDecl() == null) {
            when (method.asNamedDecl().getNameAsString()) {
                "operator new" -> metadata.hasHiddenNew = true

                "operator delete" -> metadata.hasHiddenDelete = true

                // ModelFactories' isCopyAssignmentOf (single non-move lvalue-ref param of
                // the same class) is exactly CXXMethodDecl::isCopyAssignmentOperator().
                "operator=" -> if (method.isCopyAssignmentOperator()) {
                    metadata.hasDeletedCopyAssignment = true
                }
            }
            return
        }
        val field = decl.asFieldDecl()
        if (field != null) {
            // A private/protected CONST field (ModelFactories' CXCursor_FieldDecl filter
            // branch) blocks the generated default-assignment paths.
            if (with(memScope) { buildWrappedType(field.getType()) }.isConst) {
                metadata.hasPrivateConstField = true
            }
        }
    }

    private fun addField(
        field: FieldDecl,
        parent: WrappedElement,
        metadata: ClassMetadata,
        decl: Decl
    ) {
        // Anonymous data members (bitfield padding `int :3;`, anon union/struct members)
        // have a blank spelling and are dropped (ModelFactories' FieldDecl branch).
        val name = field.asNamedDecl().getNameAsString()?.takeIf { it.isNotBlank() } ?: return
        val type = with(memScope) { buildWrappedType(field.getType()) }
        // A public REFERENCE or CONST member implicitly deletes the enclosing class's
        // copy assignment, and a reference member also deletes the implicit default
        // constructor — recorded structurally because the implicit special members are
        // never emitted as decls (ModelFactories' FieldDecl branch, T-skip residuals).
        if (type.isReference || type.isConst) {
            metadata.hasDeletedCopyAssignment = true
        }
        if (type.isReference) {
            metadata.hasDeletedDefaultConstructor = true
        }
        parent.addChild(WrappedField(name, type).locatedAt(decl))
    }

    // ModelFactories.map's CXCursor_Constructor branch: name from the spelling (the class
    // name), VOID return, copy/default flags from the dedicated predicates
    // (clang_CXXConstructor_is{Copy,Default}Constructor ⇒
    // CXXConstructorDecl::is{Copy,Default}Constructor()); allocationStyle stays DIRECT.
    private fun buildConstructor(constructor: CXXConstructorDecl): WrappedConstructor =
        WrappedConstructor(
            constructor.asNamedDecl().getNameAsString() ?: "constructor",
            WrappedType.VOID,
            constructor.isCopyConstructor(),
            constructor.isDefaultConstructor()
        ).also { it.addArgs(constructor.asFunctionDecl()) }

    // ModelFactories.map's CXCursor_Destructor branch: name from the spelling ("~Shape"),
    // VOID return, virtuality threaded for the non-virtual-destructor diagnostic.
    private fun buildDestructor(destructor: CXXDestructorDecl): WrappedDestructor =
        WrappedDestructor(
            destructor.asNamedDecl().getNameAsString() ?: "destructor",
            WrappedType.VOID
        ).also {
            it.isVirtual = destructor.isVirtual()
            it.addArgs(destructor.asFunctionDecl())
        }

    private fun buildMethod(method: CXXMethodDecl): WrappedMethod = with(memScope) {
        val name = method.asNamedDecl().getNameAsString() ?: error("method without a name")
        val isConst = method.isConst()
        // T1.3 mirror (#46): an `iterator_range<It>` return is materialized into
        // `std::vector<Elem*>` at construction, exactly like ModelFactories.WrappedMethod
        // (see TypeBuilder.rangeVectorReturn). The G8 const rule never applies to it
        // (the materialized vector is a by-value template type).
        val range = rangeVectorReturn(method.getReturnType())
        // Mirror the libclang front-end's return-const rule (ModelFactories.WrappedMethod):
        // a `const` method's constness only carries to a pointer/reference return; const on
        // a by-value return is meaningless for the temporary and breaks the Holder path (G8).
        val returnType = range?.first ?: buildWrappedType(method.getReturnType()).let {
            if (isConst && (it.isPointer || it.isReference)) WrappedType.const(it) else it
        }
        // ModelFactories.WrappedMethod: STATIC for a static member (or a non-class-parent
        // function — the buildFunction path here).
        val methodType = if (method.isStatic()) MethodType.STATIC else MethodType.METHOD
        return WrappedMethod(name, returnType, methodType).also {
            it.isConst = isConst
            it.isVirtual = method.isVirtual()
            // Use isExplicitlyDefaulted (user wrote `= default`), NOT isDefaulted: the latter
            // also covers compiler-implicit defaulting, which never applies to a user-declared
            // operator==. Only an explicit `= default`-ed operator== should take the delegating
            // equals + field-fold hashCode path; hand-written == stays on the identity path.
            it.isDefaulted = method.isExplicitlyDefaulted()
            it.rangeElementType = range?.second
            it.addArgs(method.asFunctionDecl())
        }
    }

    private fun buildFunction(function: FunctionDecl): WrappedMethod = with(memScope) {
        val name = function.asNamedDecl().getNameAsString() ?: error("function without a name")
        val returnType = buildWrappedType(function.getReturnType())
        WrappedMethod(name, returnType, MethodType.STATIC).also {
            // Clang chains an `extern "C"` function's declarations across namespaces, so its
            // canonical declaration alone would merge `p::f` and `r::f`.
            it.usr = "${function.asDecl().cppUsr()} ${qualifiedName(function.asNamedDecl())}"
            it.addArgs(function)
        }
    }

    private fun WrappedMethod.addArgs(function: FunctionDecl) = with(memScope) {
        // getParamDecl returns the Api interface (the generated related-object-getter
        // convention); re-wrap to the concrete ParmVarDecl so the upcast chain resolves.
        val params = (0u until function.getNumParams()).mapNotNull { i ->
            function.getParamDecl(i)?.let { ParmVarDecl(it.ptr) }
        }
        val written = params.map { it.asNamedDecl().getNameAsString().orEmpty() }
        // #474: only a free function has one, whose names stand in for those left out here. Its
        // defaults need no such help: clang gives a redeclaration those of the ones before it.
        val previous = usr?.let(functions::get)
        for ((i, param) in params.withIndex()) {
            // Unnamed parameter (e.g. `void freeFunction(int)`) falls back to the same
            // positional name the libclang front-end synthesizes.
            val name = written[i].takeIf { it.isNotBlank() }
                ?: previous?.args?.getOrNull(i)?.name?.takeIf { it !in written }
                ?: "_arg_$i"
            // Brick 6: hasDefault on the libclang path is the cursor-children HEURISTIC
            // (ModelFactories.defaultExpr: the param's last child cursor that isn't a
            // Type/Template/NamespaceRef) — the token-scrape the self-bootstrap deletes.
            // ParmVarDecl::hasDefaultArg() is the first-class Sema-computed fact: it can
            // never fire for an integer token inside the param's TYPE (an array bound, a
            // non-type template arg, a function_ref signature), so the model-side
            // typeCarriesFalseDefault repairs (#36/#41) have nothing to repair on this
            // path — the deletion payoff. defaultValue mirrors ModelFactories.defaultValue
            // (the default sub-expression's token spellings joined with "", blank -> null)
            // through the kppbridge source-text read (see clang_slice.h for the contract
            // + the whitespace normalizer entry).
            val hasDefault = param.hasDefaultArg()
            val defaultValue = if (hasDefault) {
                defaultArgText(param)?.takeIf { it.isNotBlank() }
            } else {
                null
            }
            addChild(
                WrappedArgument(
                    name,
                    buildWrappedType(param.asValueDecl().getType()),
                    param.asDecl().cppUsr(),
                    hasDefault,
                    defaultValue
                ).locatedAt(param.asDecl())
            )
        }
    }
}
