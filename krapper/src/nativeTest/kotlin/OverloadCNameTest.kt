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

import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.generator.model.MethodType
import com.monkopedia.krapper.generator.model.WrappedArgument
import com.monkopedia.krapper.generator.model.WrappedClass
import com.monkopedia.krapper.generator.model.WrappedConstructor
import com.monkopedia.krapper.generator.model.WrappedMethod
import com.monkopedia.krapper.generator.model.WrappedNamespace
import com.monkopedia.krapper.generator.model.WrappedTU
import com.monkopedia.krapper.generator.model.WrappedTemplate
import com.monkopedia.krapper.generator.model.WrappedTemplateParam
import com.monkopedia.krapper.generator.model.type.WrappedTemplateRef
import com.monkopedia.krapper.generator.model.type.WrappedTemplateType
import com.monkopedia.krapper.generator.model.type.WrappedType
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedClass
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/** #434: an overload's C name is claimed only once it binds, and spelled from its bound types. */
class OverloadCNameTest {

    /** The C names of `Ns::Box<int>::insert`, whose template `Box<T>` declares [inserts]. */
    private fun insertCNames(vararg inserts: (WrappedTemplateRef) -> WrappedType) =
        boxCNames("Ns_Box_int_insert", inserts.toList()) {
            WrappedMethod("insert", WrappedType.VOID, MethodType.METHOD)
        }

    /** The C names of `Ns::Box<int>`'s constructors, from a `Box<T>` declaring [ctors]. */
    private fun constructorCNames(vararg ctors: (WrappedTemplateRef) -> WrappedType) =
        boxCNames("Ns_Box_int_new", ctors.toList()) {
            WrappedConstructor("Box", WrappedType.VOID, false, false)
        }

    /**
     * The C names starting [prefix] on `Ns::Box<int>`, whose template `Box<T>` declares
     * `size()` and one [member] for each of [argTypes], taking that one argument.
     */
    private fun boxCNames(
        prefix: String,
        argTypes: List<(WrappedTemplateRef) -> WrappedType>,
        member: () -> WrappedMethod
    ): List<String> = runBlocking {
        val tu = WrappedTU()
        val ns = WrappedNamespace("Ns").also {
            tu.addChild(it)
            it.parent = tu
        }
        val param = WrappedTemplateParam("T", "T")
        WrappedTemplate("Box").also { template ->
            ns.addChild(template)
            template.parent = ns
            template.addChild(param)
            // A class with only constructors would be empty and go unbound.
            template.addChild(WrappedMethod("size", WrappedType("int"), MethodType.METHOD))
            for (argType in argTypes) {
                template.addChild(
                    member().also {
                        it.addChild(WrappedArgument("v", argType(WrappedTemplateRef(param.usr))))
                    }
                )
            }
        }
        WrappedClass("User").also { user ->
            ns.addChild(user)
            user.parent = ns
            val box = WrappedTemplateType(WrappedType("Ns::Box"), listOf(WrappedType("int")))
            user.addChild(WrappedMethod("box", WrappedType.pointerTo(box), MethodType.METHOD))
        }
        val run = KrapperRun(GenerationContext())
        KrapperRun.using(run) {
            val resolver = ParsedResolver(tu)
            resolver.findClasses { defaultFilter() }
                .resolveAll(resolver, ReferencePolicy.INCLUDE_MISSING)
                .filterIsInstance<ResolvedClass>()
                .singleOrNull { it.type.typeString == "Ns::Box<int>" }
                .let { it ?: error("Ns::Box<int> did not resolve: ${run.drops.drops}") }
                .children.filterIsInstance<ResolvedMethod>()
                .mapNotNull { method -> method.uniqueCName?.takeIf { it.startsWith(prefix) } }
        }
    }

    // The first-declared overload fails on its argument. It must not hold the base name the
    // overload that binds would otherwise carry suffixed.
    @Test
    fun overload_that_fails_does_not_claim_the_base_name() {
        val names = insertCNames(
            { WrappedType("Ns::Missing") },
            { t -> WrappedType.referenceTo(WrappedType.const(t)) }
        )

        assertEquals(listOf("Ns_Box_int_insert"), names)
    }

    // The suffix reads the specialization's types, not the template's `T`.
    @Test
    fun overload_suffix_spells_the_substituted_types() {
        val names = insertCNames(
            { t -> WrappedType.pointerTo(t) },
            { t -> WrappedType.referenceTo(WrappedType.const(t)) }
        )

        assertEquals(listOf("Ns_Box_int_insert", "Ns_Box_int_insert__const_int_and"), names)
    }

    // The same for a constructor: the first-declared one fails on its argument, so the one
    // that binds is the bare `_new`.
    @Test
    fun constructor_that_fails_does_not_claim_the_base_name() {
        val names = constructorCNames(
            { WrappedType("Ns::Missing") },
            { t -> WrappedType.referenceTo(WrappedType.const(t)) }
        )

        assertEquals(listOf("Ns_Box_int_new"), names)
    }
}
