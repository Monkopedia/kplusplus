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

        // #423: a template argument expanding a pack, `Ts *...` (only ever a template argument;
        // WrappedTemplate.typedAs repeats [pattern] once per element of the pack).
        const val PACK_EXPANSION = "..."

        fun packExpansionOf(pattern: WrappedType): WrappedType =
            WrappedModifiedType(pattern, PACK_EXPANSION)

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
 * [earlier] (`int` in `int*`, `G<int>` in `G<const int*>`, `G<G<int>>` or `G<int, int>`), and the
 * two differ. By Kruskal's tree theorem every infinite sequence of types has a later one that grows
 * from an earlier one this way, so an expansion that stops where a type grows from one it is still
 * expanding always terminates, with no depth limit to choose (#363).
 *
 * That needs two things. A node's arguments embed as an order-preserving subsequence of the
 * other's, so arity is unbounded (#362: `G<int, Ts...>` grows a pack). And the labels come from a
 * finite set: template and modifier labels and simple names come from the translation unit, a
 * leaf spelled whole (a bare function pointer `void(*)(int)`) is a node of its tokens with every
 * number one token, and every non-type template argument decodes to the one leaf `unresolveable`.
 * Decoding those values would break it (`C<0>`, `C<1>`, ... embed nothing under equality), so it
 * would need an order on the values or a bound on their depth.
 *
 * So two spellings that differ only in a number (`int[2]` and `int[3]`) have the same tree, and
 * each grows from the other.
 */
fun WrappedType.growsFrom(earlier: WrappedType): Boolean =
    toString() != earlier.toString() && earlier.tree.embedsIn(tree)

// A type as a tree for [growsFrom]: what distinguishes a node from others, and its subtrees.
internal class Node(val label: String, val children: List<Node> = emptyList())

// Homeomorphic embedding: [other] has the same label with these children embedding in an
// order-preserving subsequence of its own, or one of [other]'s subtrees embeds this whole node.
// Each pair of nodes is decided once, and deciding one scans [other]'s children twice, so a check
// costs O(|this|·|other|) pair lookups (#377): unmemoized it was exponential in nesting depth.
internal fun Node.embedsIn(other: Node): Boolean = Embedding().embeds(this, other)

private class Embedding {
    private val known = HashMap<Pair<Node, Node>, Boolean>()

    fun embeds(node: Node, other: Node): Boolean = known.getOrPut(node to other) {
        (node.label == other.label && inOrder(node.children, other.children)) ||
            other.children.any { embeds(node, it) }
    }

    // Matching each child to the first of [others] left that embeds it finds an embedding iff
    // one exists.
    private fun inOrder(nodes: List<Node>, others: List<Node>): Boolean {
        var next = 0
        for (other in others) if (next < nodes.size && embeds(nodes[next], other)) next++
        return next == nodes.size
    }
}

private val NAME = Regex("""[A-Za-z_]\w*(::[A-Za-z_]\w*)*( [A-Za-z_]\w*)*""")
private val TOKEN = Regex("""[A-Za-z_]\w*|\d+|\S""")

private val WrappedType.tree: Node
    get() = when (this) {
        is WrappedModifiedType -> Node("_$modifier", listOf(baseType.tree))

        is WrappedPrefixedType -> Node("$modifier _", listOf(baseType.tree))

        is WrappedTemplateType -> Node("$baseType<>", templateArgs.map { it.tree })

        else -> toString().let { spelling ->
            if (NAME.matches(spelling)) {
                Node(spelling)
            } else {
                Node(
                    "spelled",
                    TOKEN.findAll(spelling).map {
                        Node(if (it.value[0].isDigit()) "0" else it.value)
                    }.toList()
                )
            }
        }
    }
