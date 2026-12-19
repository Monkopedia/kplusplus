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
    private fun insertCNames(vararg inserts: (WrappedTemplateRef) -> WrappedType): List<String> =
        runBlocking {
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
                for (argType in inserts) {
                    template.addChild(
                        WrappedMethod("insert", WrappedType.VOID, MethodType.METHOD).also {
                            it.addChild(
                                WrappedArgument("v", argType(WrappedTemplateRef(param.usr)))
                            )
                        }
                    )
                }
            }
            WrappedClass("User").also { user ->
                ns.addChild(user)
                user.parent = ns
                val box = WrappedTemplateType(WrappedType("Ns::Box"), listOf(WrappedType("int")))
                user.addChild(
                    WrappedMethod("box", WrappedType.pointerTo(box), MethodType.METHOD)
                )
            }
            KrapperRun.using(KrapperRun(GenerationContext())) {
                val resolver = ParsedResolver(tu)
                resolver.findClasses { defaultFilter() }
                    .resolveAll(resolver, ReferencePolicy.INCLUDE_MISSING)
                    .filterIsInstance<ResolvedClass>()
                    .single { it.type.typeString == "Ns::Box<int>" }
                    .children.filterIsInstance<ResolvedMethod>()
                    .filter { it.name == "insert" }
                    .map { it.uniqueCName!! }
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
}
