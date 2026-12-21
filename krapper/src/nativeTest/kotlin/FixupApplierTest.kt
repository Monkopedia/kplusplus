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
import com.monkopedia.krapper.Diagnostic
import com.monkopedia.krapper.ErrorPolicy
import com.monkopedia.krapper.IndexRequest
import com.monkopedia.krapper.KrapperConfig
import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.RemoteLogger
import com.monkopedia.krapper.RemoveMethodByCName
import com.monkopedia.krapper.generator.codegen.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * #447: a fixup keys on generated names, so a generator change that renames one leaves the
 * fixup matching nothing. That used to pass silently; it is now a warning naming the fixup.
 */
class FixupApplierTest {

    private class WarningLogger : RemoteLogger {
        val warnings = mutableListOf<String>()
        override suspend fun e(message: String) = Unit
        override suspend fun i(message: String) = Unit
        override suspend fun w(message: String) {
            warnings += message
        }
        override suspend fun diagnostics(batch: List<Diagnostic>) = Unit
    }

    @Test
    fun an_unmatched_remove_method_is_warned_by_name() = runBlocking {
        val dir = File.createTempDir("krapper_fixup_applier")
        val logger = WarningLogger()
        Log.loggerImpl = logger
        try {
            val header = File(dir, "p.h").also {
                it.writeText(
                    "#pragma once\nnamespace p {\nstruct S { int keep(); int gone(); };\n}\n"
                )
            }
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
            val indexed = service.index(IndexRequest(listOf(header.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(listOf("p::S")))
            indexed.applyFixups(
                listOf(RemoveMethodByCName("p_S_gone"), RemoveMethodByCName("p_S_renamed"))
            )
            val out = File(dir, "out")
            indexed.writeTo(out.path)

            val generated = File(out, "P.h").readText()
            assertTrue("p_S_keep" in generated, generated)
            assertFalse("p_S_gone" in generated, generated)
            val dead = listOf(
                "Fixup removeMethod(\"p_S_renamed\") matched nothing; remove or update it"
            )
            assertEquals(dead, logger.warnings)

            // A second generation round finds nothing left for the first fixup to remove; it
            // matched in the first round, so it stays matched.
            logger.warnings.clear()
            indexed.writeTo(out.path)
            assertEquals(dead, logger.warnings)
        } finally {
            Log.loggerImpl = StdOutLogger
            dir.rmR()
        }
    }
}
