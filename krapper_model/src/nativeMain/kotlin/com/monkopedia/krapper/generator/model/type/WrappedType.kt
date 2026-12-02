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
package com.monkopedia.krapper.generator.model.type

import com.monkopedia.krapper.generator.GenerationContext
import com.monkopedia.krapper.generator.model.WrappedElement

abstract class WrappedType : WrappedElement() {
    abstract val cType: WrappedType

    override fun cloneImpl(): WrappedType = this

    abstract val isNative: Boolean
    open val isEnum: Boolean
        get() = false
    abstract val isString: Boolean
    abstract val isReturnable: Boolean
    abstract val isVoid: Boolean

    abstract val pointed: WrappedType
    abstract val isPointer: Boolean

    abstract val isArray: Boolean

    abstract val unreferenced: WrappedType

    abstract val isReference: Boolean
    abstract val isConst: Boolean
    abstract val unconst: WrappedType

    // Construction from a libclang CXType lives in the front-end (TypeFactories.kt) as
    // `WrappedType.Companion.invoke(CValue<CXType>, ...)` extensions — the type model
    // itself carries no clang/cinterop dependency (the front-end seam, issue #44).
    companion object : (String) -> WrappedType {

        const val LONG_DOUBLE_STR = "long double"
        val LONG_DOUBLE = WrappedTypeReference(LONG_DOUBLE_STR)
        val VOID = WrappedTypeReference("void")

        override fun invoke(type: String): WrappedType {
            if (type == "void") return VOID
            if (type == "std::size_t") return invoke("size_t")
            return GenerationContext.current.internedTypes.getOrPut(type) {
                if (type.startsWith("const ")) return const(invoke(type.substring("const ".length)))
                if (type.startsWith("typename ")) {
                    return WrappedTypename(type.substring("typename ".length))
                }
                if (type.endsWith("*")) {
                    return pointerTo(invoke(type.substring(0, type.length - 1).trim()))
                }
                if (type.endsWith("&")) {
                    return referenceTo(invoke(type.substring(0, type.length - 1).trim()))
                }
                if (type.isEmpty()) {
                    throw IllegalArgumentException("Empty type")
                }
                WrappedTypeReference(type)
            }
        }

        fun pointerTo(type: WrappedType): WrappedType = WrappedModifiedType(type, "*")

        fun referenceTo(type: WrappedType): WrappedType = WrappedModifiedType(type, "&")

        fun arrayOf(type: WrappedType): WrappedType = WrappedModifiedType(type, "[]")

        fun const(type: WrappedType): WrappedType {
            if (type.isConst) return type
            return WrappedPrefixedType(type, "const")
        }

        val UNRESOLVABLE: WrappedTypeReference
            get() = WrappedTypeReference("unresolveable")
    }
}

/**
 * True when this type strictly grows from [earlier]: deleting nodes of this type's tree gives
 * [earlier] (`int` in `int*`, `G<int>` in `G<const int*>` or `G<G<int>>`), and the two differ.
 * By Kruskal's tree theorem every infinite sequence of types has a later one that grows from an
 * earlier one this way, so an expansion that stops where a type grows from one it is still
 * expanding always terminates, with no depth limit to choose (#363).
 *
 * That needs the leaves, compared by spelling, drawn from a finite set. They are: names from
 * the translation unit, and every non-type template argument decodes to the one leaf
 * `unresolveable`. Decoding those values would break it (`C<0>`, `C<1>`, ... embed nothing
 * under equality), so it would need an order on the values or a bound on their depth.
 */
fun WrappedType.growsFrom(earlier: WrappedType): Boolean =
    toString() != earlier.toString() && earlier.embedsIn(this)

// Homeomorphic embedding: [other] has the same node with each subtree embedding in its
// counterpart, or one of [other]'s subtrees embeds this whole type.
private fun WrappedType.embedsIn(other: WrappedType): Boolean {
    val (label, subtrees) = node
    val (otherLabel, otherSubtrees) = other.node
    return (
        label == otherLabel && subtrees.size == otherSubtrees.size &&
            subtrees.zip(otherSubtrees).all { (a, b) -> a.embedsIn(b) }
        ) || otherSubtrees.any { embedsIn(it) }
}

// This type as a tree node: what distinguishes it from other nodes, and its subtrees.
private val WrappedType.node: Pair<String, List<WrappedType>>
    get() = when (this) {
        is WrappedModifiedType -> "_$modifier" to listOf(baseType)
        is WrappedPrefixedType -> "$modifier _" to listOf(baseType)
        is WrappedTemplateType -> "$baseType<>" to templateArgs
        else -> toString() to emptyList()
    }
