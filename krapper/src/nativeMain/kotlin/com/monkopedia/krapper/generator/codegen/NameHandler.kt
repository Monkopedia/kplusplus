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

import com.monkopedia.krapper.generator.duplicateKey
import com.monkopedia.krapper.generator.model.MethodType
import com.monkopedia.krapper.generator.model.WrappedClass
import com.monkopedia.krapper.generator.model.WrappedElement
import com.monkopedia.krapper.generator.model.WrappedField
import com.monkopedia.krapper.generator.model.WrappedMethod
import com.monkopedia.krapper.generator.model.WrappedNamespace
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedArgument

interface Namer {
    val cName: String

    /** Claims a name for this method, once it binds with [params] (#434). */
    fun WrappedMethod.uniqueCName(params: List<ResolvedArgument>): String
    val WrappedField.uniqueCGetter: String
    val WrappedField.uniqueCSetter: String

    fun uniqify(source: Any, name: String): String
}

class NameHandler {
    object Empty : Namer {
        override val cName: String
            get() = throw NotImplementedError("Root naming unavailable")
        override fun WrappedMethod.uniqueCName(params: List<ResolvedArgument>): String =
            throw NotImplementedError("Root naming unavailable")
        override val WrappedField.uniqueCGetter: String
            get() = throw NotImplementedError("Root naming unavailable")
        override val WrappedField.uniqueCSetter: String
            get() = throw NotImplementedError("Root naming unavailable")

        override fun uniqify(source: Any, name: String): String =
            throw NotImplementedError("Root naming unavailable")
    }

    private val allNames = mutableSetOf<String>()
    private val namerStorage = mutableMapOf<WrappedElement, NamerImpl>()

    private fun uniqueNameFor(name: String): String {
        if (!allNames.add(name)) {
            return uniqueNameFor("_$name")
        }
        return name
    }

    fun namerFor(wrappedClass: WrappedClass): Namer = namerStorage.getOrPut(wrappedClass) {
        NamerImpl(
            cName = wrappedClass.type.toString().cleanupName(),
            sharesCopies = true
        )
    }

    fun namerFor(wrappedClass: WrappedNamespace): Namer = namerStorage.getOrPut(wrappedClass) {
        NamerImpl(
            cName = wrappedClass.fullyQualified.cleanupName(),
            sharesCopies = false
        )
    }

    /**
     * [sharesCopies]: methods with one [duplicateKey] share a C name. Only a class's may: its
     * dedup binds at most one copy (#442). Two free functions of one key are different functions
     * (`f(int)` and the specialization `f<int>(int)`), so each keeps its own name (#469).
     */
    private inner class NamerImpl(override val cName: String, private val sharesCopies: Boolean) :
        Namer {
        private val nameLookup = mutableMapOf<Any, String>()

        override fun WrappedMethod.uniqueCName(params: List<ResolvedArgument>): String =
            name(if (sharesCopies) duplicateKey else this) {
                val base = when (methodType) {
                    MethodType.CONSTRUCTOR -> cName + "_new"

                    MethodType.DESTRUCTOR -> cName + "_dispose"

                    MethodType.SIZE_OF -> cName + "_size_of"

                    MethodType.ALIGN_OF -> cName + "_align_of"

                    MethodType.STATIC,
                    MethodType.STATIC_OP,
                    MethodType.METHOD ->
                        Operator.from(this)?.let {
                            it.name(this@NamerImpl, this)
                        } ?: (
                            cName + "_" + name.splitCamelcase()
                                .joinToString("_") { it.lowercase() }
                                .cleanupOperatorName()
                                .cleanupName()
                            )
                }
                uniqueOverloadName(base, this, params)
            }

        // First claimant keeps the base name; later overloads of it get an
        // order-independent `__<argtypes>` suffix from their own signature (same
        // convention as KotlinWriter.constructorFactoryName). Falls back to the
        // `_`-prefix uniquifier on the rare collision after typing. The suffix spells the
        // bound types, so a specialization's reads `const_int_and`, not its template's
        // `const_template_T_and` (#434).
        private fun uniqueOverloadName(
            base: String,
            method: WrappedMethod,
            params: List<ResolvedArgument>
        ): String {
            if (allNames.add(base)) return base
            val suffix = method.args.zip(params) { arg, param ->
                param.type.typeString + if (arg.type.isReference) "&" else ""
            }.joinToString("_").cleanupName()
            return uniqueNameFor(if (suffix.isEmpty()) base else "${base}__$suffix")
        }

        private inline fun name(obj: Any, generator: () -> String): String =
            nameLookup.getOrPut(obj, generator)

        override val WrappedField.uniqueCGetter: String
            get() = name(this) {
                "${cName}_${name}_get"
            }
        override val WrappedField.uniqueCSetter: String
            get() = name(this.other) {
                "${cName}_${name}_set"
            }

        override fun uniqify(source: Any, name: String): String = name(source) { name }
    }
}

// Defensive sanitization for the C wrapper name of any operator method whose
// symbol is NOT covered by ALL_OPERATORS (so it falls through to the generic
// name path). Every C++ operator symbol is mapped to a DISTINCT, alphabetic,
// valid C-identifier token so that (a) no invalid character leaks into the C
// name and (b) two different operators never collide / truncate to the same
// token. The symbol set + longest-first ordering come from the shared
// [OPERATOR_SYMBOLS] table (via [cOperatorToken]) so this and the Kotlin-side
// renderer cannot drift apart.
//
// This is intentionally a SEPARATE pass from `cleanupName()` (which is also
// applied to type spellings like `type-parameter-0-0`): mapping `-`/`+`/`/`
// globally there would corrupt those type names. Here we only touch strings on
// the operator-name path, and we run before `cleanupName()` so that by the time
// the shared pass runs there are no operator symbols left for it to mishandle.
internal fun String.cleanupOperatorName(): String {
    // Only operator method names carry these symbols; bail early otherwise so
    // the common (non-operator) case stays cheap and untouched.
    if (!startsWith("operator")) return this
    return replaceCOperatorTokens()
}

internal fun String.cleanupName(): String = replace("::", "_")
    .replace("<", "_")
    .replace(",", "__")
    .replace("!", "_EXP")
    .replace(">", "")
    .replace("*", "_P")
    .replace(" ", "_")
    .replace("==", "_cmp")
    .replace("[]", "_ind")
    // `operator()` (call operator) — not in ALL_OPERATORS, so it reaches this
    // fallback; without sanitizing the parens it produced an invalid C identifier
    // and SIGABRT'd the whole sync. Maps to a plain `_call` method (idiomatic
    // `invoke` mapping is a future improvement).
    .replace("()", "_call")
    .replace("=", "_eq")
    .replace("\"", "_qt")
    // Bitwise operator overloads (notably free flag-enum operators like
    // `std::operator&(E, E)`): sanitize the symbols into valid C identifiers.
    // These only surface now that enum-typed operators resolve.
    .replace("&", "_and")
    .replace("|", "_or")
    .replace("^", "_xor")
    .replace("~", "_inv")
    // An unexposed self-referential typedef arg (e.g. std::set's `value_type`) reaches
    // the overload-suffix mangler as its raw USR (`c:<file>@<offset>`, e.g.
    // `c:stl_set.h@3529`); sanitize `:` `@` `.` so the emitted C identifier is valid
    // (else the wrapper fails to compile / SIGABRTs).
    .replace(":", "_")
    .replace("@", "_")
    .replace(".", "_")
