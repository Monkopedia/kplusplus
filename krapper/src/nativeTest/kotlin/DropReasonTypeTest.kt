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
import com.monkopedia.krapper.generator.model.WrappedField
import com.monkopedia.krapper.generator.model.WrappedMethod
import com.monkopedia.krapper.generator.model.WrappedNamespace
import com.monkopedia.krapper.generator.model.WrappedTU
import com.monkopedia.krapper.generator.model.type.WrappedType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/**
 * (#470) A member's RESOLVE row names the type that failed in its reason. Whether the message
 * already spells it is said by the call site, not guessed by substring: a short type such as
 * `ret` occurs inside "Couldn't resolve return" and used to be left out.
 */
class DropReasonTypeTest {

    @Test
    fun a_short_type_spelled_inside_the_message_is_still_named() = runBlocking {
        val tu = WrappedTU()
        val ns = WrappedNamespace("Skip").also {
            tu.addChild(it)
            it.parent = tu
        }
        WrappedClass("Widget").also {
            ns.addChild(it)
            it.parent = ns
            it.addChild(WrappedMethod("value", WrappedType("int"), MethodType.METHOD))
            // None of `ret`, `Field` or `Skip::Missing` is declared, so each fails to resolve.
            it.addChild(WrappedMethod("bad", WrappedType("ret"), MethodType.METHOD))
            it.addChild(WrappedField("held", WrappedType("Field")))
            it.addChild(
                WrappedMethod("take", WrappedType.VOID, MethodType.METHOD).also { m ->
                    m.addChild(WrappedArgument("v", WrappedType("Skip::Missing")))
                }
            )
        }
        val run = KrapperRun(GenerationContext())
        KrapperRun.using(run) {
            val resolver = ParsedResolver(tu)
            resolver.findClasses { defaultFilter() }
                .resolveAll(resolver, ReferencePolicy.IGNORE_MISSING)
        }

        assertEquals(
            mapOf(
                "Skip::Widget::bad" to "Couldn't resolve return: ret",
                "Skip::Widget::held" to "Field type: Field",
                // This message already spells the type, so it is not named twice.
                "Skip::Widget::take(v)" to "Missing type Skip::Missing",
                "Skip::Widget::take" to "Method failed from argument v: Skip::Missing"
            ),
            run.drops.drops.filter { it.phase == DropPhase.RESOLVE }
                .associate { it.symbol to it.reason }
        )
    }
}
