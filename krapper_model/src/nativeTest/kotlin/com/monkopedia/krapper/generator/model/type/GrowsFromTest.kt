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
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
}
