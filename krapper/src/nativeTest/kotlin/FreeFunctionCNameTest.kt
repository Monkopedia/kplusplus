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

import com.monkopedia.krapper.AllowListFilter
import com.monkopedia.krapper.ErrorPolicy
import com.monkopedia.krapper.IndexRequest
import com.monkopedia.krapper.KrapperConfig
import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.generator.codegen.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * #469: methods of one `duplicateKey` share a C name only in a class, whose dedup binds one of
 * them. Free functions have no dedup: a redeclared `p::f(int)` is two free functions of one key
 * that both bind. Sharing `p_f` left the C writer to rename the second wrapper `_p_f`, which
 * nothing called, while both Kotlin facades called `p_f`.
 */
class FreeFunctionCNameTest {

    private class Output(val wrapper: String, val kotlin: String, val index: String)

    private fun generate(body: String): Output = runBlocking {
        val dir = File.createTempDir("krapper_free_cname")
        try {
            val headerFile = File(dir, "p.h")
                .also { it.writeText("#pragma once\nnamespace p {\n$body\n}\n") }
            val out = File(dir, "out")
            val service = KrapperServiceImpl()
            service.setConfig(
                KrapperConfig(
                    pkg = "p",
                    compiler = "clang++",
                    moduleName = "P",
                    errorPolicy = ErrorPolicy.LOG,
                    referencePolicy = ReferencePolicy.IGNORE_MISSING,
                    debug = false
                )
            )
            val indexed = service.index(IndexRequest(listOf(headerFile.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(listOf("p::f")))
            indexed.writeTo(out.path)
            assertTrue(File(out, "libP.a").exists(), "the wrapper did not compile")
            Output(
                File(out, "P.cc").readText(),
                File(out, "src/p_Functions.kt").readText(),
                File(out, "binding-index.json").readText()
            )
        } finally {
            dir.rmR()
        }
    }

    @Test
    fun redeclared_free_functions_each_call_their_own_wrapper() {
        val out = generate("int f(int x);\nint f(int x);")
        val defined = Regex("""^int (\w+)\(int x\) \{$""", RegexOption.MULTILINE)
            .findAll(out.wrapper).map { it.groupValues[1] }.toList()
        val called = Regex("""return (\w+)\(x\)""")
            .findAll(out.kotlin).map { it.groupValues[1] }.toList()
        assertEquals(2, defined.distinct().size, out.wrapper)
        assertEquals(defined.sorted(), called.sorted(), "${out.wrapper}\n${out.kotlin}")
        assertTrue("\"drops\": []" in out.index, out.index)
    }
}
