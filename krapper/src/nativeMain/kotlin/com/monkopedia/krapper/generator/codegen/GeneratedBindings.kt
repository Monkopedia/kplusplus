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
package com.monkopedia.krapper.generator.codegen

import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.Severity
import com.monkopedia.krapper.generator.DropPhase
import com.monkopedia.krapper.generator.NO_BASE_HINT
import com.monkopedia.krapper.generator.NO_FACADE_HINT
import com.monkopedia.krapper.generator.builders.CodeGenerationPolicy
import com.monkopedia.krapper.generator.builders.CppCodeBuilder
import com.monkopedia.krapper.generator.dropLedger
import com.monkopedia.krapper.generator.resolvedmodel.MethodType
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedClass
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedElement
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedField
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedMethod
import com.monkopedia.krapper.generator.resolvedmodel.recursiveSequence
import com.monkopedia.krapper.generator.resolvedmodel.type.ResolvedCppType
import com.monkopedia.krapper.generator.resolvedmodel.type.ResolvedKotlinType

/**
 * Ledgers the facades this, the final round's writer, left out: a base at two arities (#422), an
 * instantiation over arguments of no Kotlin type (#433, every one of them: #440), a namespaced
 * template (#438). Such an instantiation whose every such argument is itself a drop is INFO: their
 * own rows say what to act on, and this one is their consequence. A namespaced template is INFO
 * too: it never had a facade for a caller to lose. Each row's bindings are still generated, so
 * each carries [NO_FACADE_HINT] (#439).
 */
private fun KotlinWriter.ledgerDroppedFacades() {
    fun record(symbol: String, reason: String, severity: Severity) =
        dropLedger.record(symbol, reason, DropPhase.GENERATE, null, severity, NO_FACADE_HINT)
    for ((base, reason) in droppedFacades) record(base, reason, Severity.WARNING)
    val droppedSymbols = dropLedger.drops.mapTo(mutableSetOf()) { it.symbol }
    for ((spec, args) in unboundFacadeArgs) {
        val what = if (args.size == 1) {
            "argument ${args.single()} is neither a supported primitive nor a generated binding"
        } else {
            "arguments ${args.joinToString()} are neither supported primitives nor generated " +
                "bindings"
        }
        record(
            spec,
            "template facade dropped: $what",
            if (droppedSymbols.containsAll(args)) Severity.INFO else Severity.WARNING
        )
    }
    for ((base, specs) in namespacedFacades) {
        record(
            base,
            "template facade dropped: namespaced (${specs.joinToString()}); only a global " +
                "template gets one",
            Severity.INFO
        )
    }
}

/** What [generateBindings] emitted: the `.h` and `.cc` text, and the model all writers used. */
class GeneratedBindings(val header: String, val wrapper: String, val emitted: List<ResolvedElement>)

/**
 * Emit [classes] through every writer — the C interop header, the C++ wrapper, and the Kotlin
 * sources into [srcDir] — all-or-nothing per element (#260).
 *
 * The outputs only work together: the Kotlin calls what the header declares and the wrapper
 * defines, and `binding-index.json` advertises the Kotlin classes. So when [policy] swallows a
 * writer's failure (`ErrorPolicy.LOG`), the failed element is removed from the model and every
 * writer runs again without it, until a pass fails on nothing. A failed class leaves every
 * output; a failed method or field leaves every output while its class keeps the rest, except
 * for the members a class cannot ship without (see [FailureCollector]). Nothing a writer
 * half-wrote survives, and each failure is ledgered once. A clean model takes one pass.
 *
 * A dropped class is then treated as unlisted, under the run's [referencePolicy] (#265): an
 * element that names it (a member's signature, a class's base or template argument) would
 * otherwise emit a reference to a binding that no longer exists. Under `THROW_MISSING` that
 * fails the run, as an unlisted reference fails resolution; under every other policy the
 * element is dropped too, ledgered with the dropped class as its cause. (`OPAQUE_MISSING`
 * retypes a pointer or reference to an unlisted class at resolve time; a class dropped here is
 * known only after resolution, so what names it is dropped rather than re-resolved.) A class
 * dropped this way is a cause in turn; each round removes what it reports, so the cascade ends
 * within the pass.
 *
 * Then the wrapper is compiled ([compile]), and an element whose wrapper function does not
 * compile is dropped the same way (#383). Clang instantiates a template's member function body,
 * exception specification and the default member initializers a constructor reads only when
 * one is used: the header need not, the wrapper does, and one may be ill-formed for the
 * arguments it is bound with. Each error is traced, through clang's own record of what it was
 * instantiating and why, to the wrapper functions it is reached from, and [CppWriter.functions]
 * says which element each was generated for. What fails is ledgered with the error, and the
 * outputs are generated again and recompiled. A cast to a base clang refuses drops that cast
 * alone, or the base when it is the first (#520). An error that reaches no wrapper function (one
 * outside any instantiation of the headers' declarations: a defect of the generated code) fails
 * the run, as does a wrapper still failing after [maxFailedCompiles] rounds. A use of what an
 * error left ill-formed is dropped with it, so one round normally finds them all; the bound is a
 * backstop. A wrapper that compiles costs one compile, as it always did.
 *
 * Every failure names an element of the model, so each failing pass removes at least one and
 * this terminates.
 */
suspend fun generateBindings(
    moduleName: String,
    headers: List<String>,
    classes: List<ResolvedElement>,
    cppFile: File,
    kotlinPkg: String,
    srcDir: File,
    policy: CodeGenerationPolicy,
    referencePolicy: ReferencePolicy,
    maxFailedCompiles: Int = MAX_FAILED_COMPILES,
    annotationPkg: String = kotlinPkg,
    compile: suspend (GeneratedBindings) -> CppCompiler.Failure? = { null }
): GeneratedBindings {
    var model = classes
    var failedCompiles = 0
    // Kotlin FQ name -> C++ spec of every class dropped so far.
    val dropped = mutableMapOf<String, String>()
    while (true) {
        val failures = FailureCollector(policy)
        val header = CppCodeBuilder().also {
            HeaderWriter(it, failures).generate(moduleName, headers, model)
        }.toString()
        // qualifyFunctionPointers: the .cc wrapper names namespace-scoped function-pointer
        // typedefs with their fully-qualified spelling so they resolve in C++ (the .h header
        // keeps the unqualified extern-"C" form).
        val writer = CppWriter(cppFile, CppCodeBuilder(qualifyFunctionPointers = true), failures)
        writer.generate(moduleName, headers, model)
        val wrapper = writer.codeBuilder.toString()
        val kotlinWriter = KotlinWriter(kotlinPkg, failures, annotationPkg)
        kotlinWriter.generate(srcDir, model)
        if (failures.failed.isEmpty()) {
            val bindings = GeneratedBindings(header, wrapper, model)
            val failure = compile(bindings) ?: return bindings.also {
                kotlinWriter.ledgerDroppedFacades()
            }
            if (++failedCompiles > maxFailedCompiles) {
                failure.raise(
                    "still failing after dropping what failed $maxFailedCompiles times: " +
                        failure.errors.joinToString("; ")
                )
            }
            // On their own: an `llvm::dyn_cast` back from such a base fails too, and goes with the
            // upcast rather than dropping the base.
            val refused = failure.errors.mapNotNull { error ->
                writer.functions[error.function]?.upcast?.let { it to error }
            }.distinctBy { (upcast, _) -> upcast }
            if (refused.isNotEmpty()) {
                refused.forEach { (upcast, error) -> upcast.ledgerRefused(error) }
                model = model.withoutUpcasts(refused.map { (upcast, _) -> upcast })
                continue
            }
            failure.dropFailedIn(writer.functions, failures)
        }
        var remaining = model
        var removed = 0
        while (failures.failed.size > removed) {
            removed = failures.failed.size
            failures.failed.filterIsInstance<ResolvedClass>()
                .associateTo(dropped) { it.type.kotlinType.fullyQualified to it.type.toString() }
            remaining = remaining.without(failures.failed)
            remaining.failReferencesTo(dropped, referencePolicy, failures)
        }
        check(remaining.recursiveSequence().count() < model.recursiveSequence().count()) {
            "a failing generation pass removed nothing: ${failures.failed}"
        }
        model = remaining
    }
}

/** Whether [CastTarget.base] is the one whose interface and members its class inherits. */
private val CastTarget.isToFirstBase: Boolean
    get() = base.type.toString() == cls.baseClass?.toString()

/**
 * Ledgers the upcast clang refuses with [error] (#520, #522). It is one C++ refuses its callers
 * too, so losing `asB()` alone is INFO.
 */
private fun CastTarget.ledgerRefused(error: WrapperError) {
    // Clang lists the paths to an ambiguous base on lines of their own.
    val reason = "clang refuses the cast to it: ${error.message.replace(Regex(" +"), " ")}"
    if (isToFirstBase) {
        dropLedger.record(
            "${cls.type}",
            "Base class ${base.type} dropped (its inherited members and upcast are not bound, " +
                "here or in a class derived from this one): $reason",
            DropPhase.GENERATE,
            hint = NO_BASE_HINT
        )
    } else {
        dropLedger.record(
            "${cls.type}::$kotlinMethodName",
            "Upcast to ${base.type} dropped: $reason",
            DropPhase.GENERATE,
            severity = Severity.INFO
        )
    }
}

/**
 * This model with each class in [refused] losing those upcasts, and with the one to its first
 * base, that base: its members are reached at the address the cast gives, and no other is right.
 */
private fun List<ResolvedElement>.withoutUpcasts(refused: List<CastTarget>) = map { element ->
    val upcasts = refused.filter { it.cls === element }
    if (upcasts.isEmpty()) return@map element
    val cls = element as ResolvedClass
    cls.copy(
        baseClass = cls.baseClass.takeIf { upcasts.none { it.isToFirstBase } },
        refusedUpcasts = cls.refusedUpcasts + upcasts.map { it.base.type.toString() }
    ).also { clone -> clone.addAllChildren(cls.children.map { it.clone() }) }
}

/** How many failing wrapper compiles [generateBindings] recovers from before giving up. */
internal const val MAX_FAILED_COMPILES = 8

/**
 * Report to [failures] each element (of [functions]) whose wrapper function an error of this
 * compile is reached from, or fail the run when an error is reached from none.
 */
private suspend fun CppCompiler.Failure.dropFailedIn(
    functions: Map<String, WrappedBy>,
    failures: FailureCollector
) {
    if (errors.isEmpty()) raise("clang finds no error in it")
    val unattributed = errors.filter { it.function !in functions }
    if (unattributed.isNotEmpty()) {
        raise("no bound element to drop for ${unattributed.joinToString("; ")}")
    }
    for (error in errors) {
        val wrapped = functions.getValue(error.function)
        val t = WrapperCompileError(error)
        when (val element = wrapped.element) {
            is ResolvedClass -> failures.onGenerateClassFailed(element, t)
            is ResolvedMethod -> failures.onGenerateMethodFailed(wrapped.cls, element, t)
            is ResolvedField -> failures.onGenerateFieldFailed(wrapped.cls!!, element, t)
        }
    }
}

/** The wrapper function generated for an element does not compile: [error]. */
class WrapperCompileError(val error: WrapperError) :
    IllegalStateException("does not compile in the wrapper: ${error.message}")

/**
 * Remembers every element a writer failed on, and reports each to [policy] the first time
 * only, so an element two writers fail on is ledgered once.
 *
 * A failed destructor, `size_of` or `align_of` fails its whole class. Without the destructor
 * the binding's scoped constructor registers no cleanup, so the C++ destructor would silently
 * never run (destruction is scope-bound and deterministic); without size/align the binding
 * cannot allocate. Constructors, other methods and fields are safe to drop alone.
 */
private class FailureCollector(private val policy: CodeGenerationPolicy) : CodeGenerationPolicy {
    val failed = mutableListOf<ResolvedElement>()

    private fun isNew(element: ResolvedElement): Boolean =
        failed.none { it === element }.also { if (it) failed += element }

    override fun onGenerateModuleFailed(
        moduleName: String,
        headers: List<String>,
        classes: List<ResolvedElement>,
        t: Throwable
    ) = policy.onGenerateModuleFailed(moduleName, headers, classes, t)

    override fun onGenerateMethodFailed(cls: ResolvedClass?, method: ResolvedMethod, t: Throwable) {
        if (cls != null && method.methodType in CLASS_CRITICAL) {
            onGenerateClassFailed(cls, IllegalStateException("${method.name}: ${t.message}", t))
        } else if (isNew(method)) {
            policy.onGenerateMethodFailed(cls, method, t)
        }
    }

    override fun onGenerateFieldFailed(cls: ResolvedClass, field: ResolvedField, t: Throwable) {
        if (isNew(field)) policy.onGenerateFieldFailed(cls, field, t)
    }

    override fun onGenerateClassFailed(cls: ResolvedClass, t: Throwable) {
        if (isNew(cls)) policy.onGenerateClassFailed(cls, t)
    }

    private companion object {
        val CLASS_CRITICAL = setOf(MethodType.DESTRUCTOR, MethodType.SIZE_OF, MethodType.ALIGN_OF)
    }
}

/**
 * Report to [failures] every element that names a class in [dropped] (Kotlin FQ name -> C++
 * spec), or fail the run under `THROW_MISSING`. A class that names one is reported whole, so
 * its members are not inspected.
 */
private fun List<ResolvedElement>.failReferencesTo(
    dropped: Map<String, String>,
    referencePolicy: ReferencePolicy,
    failures: FailureCollector
) {
    for (element in this) {
        val cause = element.namedKotlinTypes().flatMap { it.fqNames }
            .firstNotNullOfOrNull { dropped[it] }
        if (cause == null) {
            element.children.failReferencesTo(dropped, referencePolicy, failures)
            continue
        }
        val reason = "references $cause, which was dropped"
        if (referencePolicy == ReferencePolicy.THROW_MISSING) error("$element $reason")
        val t = IllegalStateException(reason)
        when (element) {
            is ResolvedClass -> failures.onGenerateClassFailed(element, t)

            is ResolvedMethod -> failures.onGenerateMethodFailed(
                element.parent as? ResolvedClass,
                element,
                t
            )

            is ResolvedField -> failures.onGenerateFieldFailed(
                element.parent as ResolvedClass,
                element,
                t
            )
        }
    }
}

/** The Kotlin types [this] itself names in the generated bindings, its children excluded. */
private fun ResolvedElement.namedKotlinTypes(): List<ResolvedKotlinType> = when (this) {
    is ResolvedClass ->
        (listOfNotNull(baseClass) + allBaseClasses.map { it.type })
            .filterIsInstance<ResolvedCppType>().map { it.kotlinType } + type.kotlinType.templates

    is ResolvedMethod ->
        (args.flatMap { listOf(it.type, it.signatureType) } + returnType).map { it.kotlinType }

    is ResolvedField ->
        listOf(kotlinType, getter.returnType.kotlinType) +
            setter.argument.flatMap { listOf(it.type.kotlinType, it.signatureType.kotlinType) }

    else -> emptyList()
}

/**
 * This model minus [failed] (matched by identity: a data-class field equals any same-named,
 * same-typed field of another class). A class that loses a member is cloned rather than
 * edited, so the caller's model is untouched.
 */
private fun List<ResolvedElement>.without(failed: List<ResolvedElement>): List<ResolvedElement> {
    fun ResolvedElement.isFailed() = failed.any { it === this }
    return filterNot { it.isFailed() }.map { element ->
        val kept = element.children.filterNot { it.isFailed() }
        if (kept.size == element.children.size) {
            element
        } else {
            element.cloneWithoutChildren().also { clone ->
                clone.addAllChildren(kept.map { it.clone() })
            }
        }
    }
}
