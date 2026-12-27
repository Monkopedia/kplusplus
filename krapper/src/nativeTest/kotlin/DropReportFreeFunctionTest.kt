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
import com.monkopedia.krapper.generator.codegen.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * #475: the drop ledger's bound set counted only classes, so every allowlisted free function
 * that bound was reported "Requested but NOT bound and NOT dropped".
 */
class DropReportFreeFunctionTest {

    private class ReportLogger : RemoteLogger {
        val reports = mutableListOf<String>()
        override suspend fun e(message: String) = Unit
        override suspend fun i(message: String) {
            if (message.startsWith("Drop ledger:")) reports += message
        }
        override suspend fun w(message: String) = Unit
        override suspend fun diagnostics(batch: List<Diagnostic>) = Unit
    }

    /** The drop-ledger report of binding `int f(int x);` in `p` with [allow] allowlisted. */
    private fun report(allow: List<String>): String = runBlocking {
        val dir = File.createTempDir("krapper_drop_report_free")
        val logger = ReportLogger()
        Log.loggerImpl = logger
        try {
            val header = File(dir, "p.h")
                .also { it.writeText("#pragma once\nnamespace p {\nint f(int x);\n}\n") }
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
            indexed.filterAndResolve(AllowListFilter(allow))
            val out = File(dir, "out")
            indexed.writeTo(out.path)
            assertTrue(File(out, "libP.a").exists(), "the wrapper did not compile")
            logger.reports.single()
        } finally {
            Log.loggerImpl = StdOutLogger
            dir.rmR()
        }
    }

    @Test
    fun a_bound_free_function_is_not_reported_unbound() {
        assertEquals("Drop ledger: requested 1 / bound 1 / dropped 0", report(listOf("p::f")))
    }

    @Test
    fun a_missing_free_function_is_still_reported_unbound() {
        assertEquals(
            """
            Drop ledger: requested 2 / bound 1 / dropped 0
              Requested but NOT bound and NOT dropped (1):
                p::missing
            """.trimIndent(),
            report(listOf("p::f", "p::missing"))
        )
    }
}
