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
package com.monkopedia.krapper.generator.model.type

import com.monkopedia.krapper.generator.model.type.WrappedType.Companion.const
import com.monkopedia.krapper.generator.model.type.WrappedType.Companion.pointerTo
import com.monkopedia.krapper.generator.model.type.WrappedType.Companion.referenceTo
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** #363: [growsFrom] is strict homeomorphic embedding on the type tree. */
class GrowsFromTest {
    private val int = WrappedType("int")
    private val char = WrappedType("char")

    private fun g(vararg args: WrappedType) =
        WrappedTemplateType(WrappedType("p::G"), args.toList())
    private fun h(vararg args: WrappedType) =
        WrappedTemplateType(WrappedType("p::H"), args.toList())

    @Test
    fun a_type_grows_from_one_its_tree_embeds() {
        assertTrue(pointerTo(int).growsFrom(int))
        assertTrue(g(pointerTo(int)).growsFrom(g(int)))
        assertTrue(g(const(pointerTo(int))).growsFrom(g(int)))
        assertTrue(g(g(int)).growsFrom(g(int)))
        assertTrue(g(pointerTo(int), char).growsFrom(g(int, char)))
    }

    // #362: arguments embed as an order-preserving subsequence, so a growing pack is growth.
    @Test
    fun a_type_grows_from_one_with_fewer_arguments_it_embeds_in_order() {
        assertTrue(g(int, int).growsFrom(g(int)))
        assertTrue(g(char, pointerTo(int), char).growsFrom(g(int, char)))
        assertFalse(g(char, int).growsFrom(g(int, char)))
    }

    // #362: a leaf spelled whole embeds by its tokens, so a function pointer nesting its own
    // argument grows, while one naming another type does not.
    @Test
    fun a_spelled_leaf_grows_from_the_tokens_it_contains() {
        val fn = WrappedType("void (*)(int)")
        assertTrue(fn.growsFrom(int))
        assertTrue(g(WrappedType("void (*)(void (*)(int))")).growsFrom(g(fn)))
        assertTrue(g(fn).growsFrom(g(int)))
        assertFalse(g(WrappedType("void (*)(char)")).growsFrom(g(fn)))
        // Every number is the same token, so a spelling that only counts up still grows: the
        // labels stay finite, as they must for an expansion to stop.
        assertTrue(WrappedType("int (*)[3]").growsFrom(WrappedType("int (*)[2]")))
    }

    @Test
    fun a_type_does_not_grow_from_itself() {
        assertFalse(int.growsFrom(int))
        assertFalse(g(pointerTo(int)).growsFrom(g(pointerTo(int))))
    }

    @Test
    fun a_type_does_not_grow_from_one_it_does_not_embed() {
        assertFalse(g(char).growsFrom(g(int)))
        assertFalse(h(pointerTo(int)).growsFrom(g(int)))
        assertFalse(g(int).growsFrom(g(pointerTo(int))))
        // A modifier embeds only as itself: `int&` is not in `int*`.
        assertFalse(pointerTo(int).growsFrom(referenceTo(int)))
        // `G<int*>` has no subsequence of two arguments, and no argument embeds `G<int, char>`.
        assertFalse(g(pointerTo(int)).growsFrom(g(int, char)))
    }

    // #377: memoizing the embedding changes its cost only. Check it against the unmemoized
    // definition on random small trees, with both answers common enough to mean something.
    @Test
    fun the_memoized_embedding_agrees_with_the_definition() {
        val random = Random(377)
        var embeds = 0
        repeat(20_000) {
            val a = random.tree(depth = 3)
            val b = random.tree(depth = 4)
            val expected = a.embedsByDefinition(b)
            assertEquals(expected, a.embedsIn(b), "${a.show()} in ${b.show()}")
            if (expected) embeds++
        }
        assertTrue(embeds in 2_000..18_000, "only $embeds of 20000 embed")
    }

    // #377: a `D<T*> : D<T>` chain checks each shorter pointer chain against a longer one, which
    // the unmemoized embedding took binomial time in the depth to reject.
    @Test
    fun a_deep_pointer_chain_is_checked_in_polynomial_time() {
        fun d(stars: Int) = g((1..stars).fold(int) { type, _ -> pointerTo(type) })
        val elapsed = measureTime {
            for (stars in 0 until 40) assertFalse(d(stars).growsFrom(d(40)))
            assertTrue(d(40).growsFrom(d(39)))
        }
        assertTrue(elapsed < 2.seconds, "took $elapsed")
    }

    // #377: the same for a chain nesting through the middle of three arguments, where each level
    // also tries the chain against its two neighbours.
    @Test
    fun a_deep_chain_of_wide_arguments_is_checked_in_polynomial_time() {
        fun e(depth: Int, leaf: WrappedType): WrappedType =
            if (depth == 0) leaf else g(int, e(depth - 1, leaf), int)
        val elapsed = measureTime {
            assertFalse(e(30, char).growsFrom(e(30, int)))
            assertFalse(e(29, char).growsFrom(e(30, int)))
            assertTrue(e(30, int).growsFrom(e(29, int)))
        }
        assertTrue(elapsed < 2.seconds, "took $elapsed")
    }

    private fun Random.tree(depth: Int): Node = Node(
        listOf("a", "b", "c")[nextInt(3)],
        if (depth == 0) emptyList() else List(nextInt(4)) { tree(depth - 1) }
    )

    private fun Node.show(): String =
        if (children.isEmpty()) label else "$label<${children.joinToString { it.show() }}>"

    // The embedding as #375 wrote it, unmemoized: exponential, but plainly the definition.
    private fun Node.embedsByDefinition(other: Node): Boolean =
        (label == other.label && children.embedInOrderByDefinition(other.children)) ||
            other.children.any { embedsByDefinition(it) }

    private fun List<Node>.embedInOrderByDefinition(others: List<Node>): Boolean {
        var next = 0
        for (other in others) {
            if (next < size && this[next].embedsByDefinition(other)) next++
        }
        return next == size
    }
}
