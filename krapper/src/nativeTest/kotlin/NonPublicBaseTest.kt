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
package com.monkopedia.krapper.generator

import com.monkopedia.krapper.AllowListFilter
import com.monkopedia.krapper.ErrorPolicy
import com.monkopedia.krapper.IndexRequest
import com.monkopedia.krapper.KrapperConfig
import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.generator.codegen.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * #463: only a public base is a base of the binding. `D : private A, protected B, public C`
 * inherits C's members and upcasts to C; A and B contribute neither members nor an upcast,
 * and get no base interface.
 */
class NonPublicBaseTest {
    @Test
    fun only_the_public_base_is_bound() {
        val kotlin = generate(
            "struct A { int a; };\nstruct B { int b; };\nstruct C { int c; };\n" +
                "struct D : private A, protected B, public C { int d; };\n"
        )
        val d = kotlin.getValue("p_D.kt")
        assertTrue("var c: Int" in d && "fun asC(): C" in d, d)
        for (hidden in listOf("var a:", "var b:", "fun asA(", "fun asB(")) {
            assertFalse(hidden in d, "$hidden in $d")
        }
        assertEquals(listOf("p_CApi.kt"), kotlin.keys.filter { it.endsWith("Api.kt") })
    }

    private fun generate(decls: String) = runBlocking {
        val dir = File.createTempDir("krapper_non_public_base")
        try {
            val header = File(dir, "p.h")
            header.writeText("#pragma once\nnamespace p {\n$decls}\n")
            val out = File(dir, "out")
            val service = KrapperServiceImpl()
            service.setConfig(
                KrapperConfig(
                    pkg = "p",
                    compiler = "clang++",
                    moduleName = "P",
                    errorPolicy = ErrorPolicy.LOG,
                    referencePolicy = ReferencePolicy.INCLUDE_MISSING,
                    debug = false
                )
            )
            val indexed = service.index(IndexRequest(listOf(header.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(listOf("p::A", "p::B", "p::C", "p::D")))
            indexed.writeTo(out.path)
            File(out, "src").listFiles().associate { it.name to it.readText() }
        } finally {
            dir.rmR()
        }
    }
}
