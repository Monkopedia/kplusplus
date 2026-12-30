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
import com.monkopedia.krapper.InstantiationRequest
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

    /** The Kotlin signatures of the free functions a run bound, and its drop-ledger report. */
    private class Outcome(val signatures: List<String>, val report: String)

    /** Binds [allow] of [header], then forces each specialization of [forced] in turn. */
    private fun generate(
        header: String,
        allow: List<String>,
        forced: List<Pair<String, String>> = emptyList(),
        policy: ReferencePolicy = ReferencePolicy.IGNORE_MISSING
    ): Outcome = runBlocking {
        val dir = File.createTempDir("krapper_drop_report_free")
        val logger = ReportLogger()
        Log.loggerImpl = logger
        try {
            val headerFile = File(dir, "p.h").also { it.writeText("#pragma once\n$header\n") }
            val service = KrapperServiceImpl()
            service.setConfig(
                KrapperConfig(
                    pkg = "p",
                    compiler = "clang++",
                    moduleName = "P",
                    errorPolicy = ErrorPolicy.LOG,
                    referencePolicy = policy,
                    debug = false
                )
            )
            val indexed = service.index(IndexRequest(listOf(headerFile.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(allow))
            for ((template, arg) in forced) {
                indexed.requestInstantiation(InstantiationRequest(template, listOf(arg)))
            }
            val out = File(dir, "out")
            indexed.writeTo(out.path)
            assertTrue(File(out, "libP.a").exists(), "the wrapper did not compile")
            val kotlin = File(out, "src").listFiles()
                .filter { it.name.endsWith("_Functions.kt") }.joinToString("\n") { it.readText() }
            Outcome(
                Regex("""fun (\w+\(.*\))""").findAll(kotlin).map { it.groupValues[1] }.toList(),
                logger.reports.single().replace("${headerFile.path}:", "")
            )
        } finally {
            Log.loggerImpl = StdOutLogger
            dir.rmR()
        }
    }

    /** The drop-ledger report of binding `int f(int x);` in `p` with [allow] allowlisted. */
    private fun report(allow: List<String>): String =
        generate("namespace p {\nint f(int x);\n}", allow).report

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

    // #484: a function pointer binds only through its typedef, so of these two declarations of
    // one function the second, tried first, fails.
    private val typed = "typedef int (*Cb)(int);\nvoid reg(Cb cb);"
    private val redeclared = "$typed\nvoid reg(int (*cb)(int));"
    private val box = "template <typename T> struct Box { T v; };"

    private fun assertOutcome(expected: String, signatures: Int, outcome: Outcome) {
        assertEquals(expected.trimIndent(), outcome.report)
        assertEquals(signatures, outcome.signatures.size, "${outcome.signatures}")
    }

    @Test
    fun a_function_bound_by_another_declaration_has_no_drop_rows() {
        assertOutcome(
            "Drop ledger: requested 1 / bound 1 / dropped 0",
            1,
            generate("namespace p {\n$redeclared\n}", listOf("p::reg"))
        )
    }

    // The template is global, so its instantiations have no facade row of their own.
    @Test
    fun a_function_bound_by_another_declaration_has_no_drop_rows_after_instantiations() {
        val requests = listOf("Box" to "int", "Box" to "double")
        for (count in 1..2) {
            assertOutcome(
                "Drop ledger: requested ${1 + count} / bound ${1 + count} / dropped 0",
                1,
                generate(
                    "$box\nnamespace p {\n$redeclared\n}",
                    listOf("p::reg"),
                    requests.take(count)
                )
            )
        }
    }

    // The failed declaration is the one that pulls Holder in, so its attempt has Holder's row.
    @Test
    fun a_failed_declaration_s_attempt_keeps_the_rows_of_the_classes_it_pulled_in() {
        assertOutcome(
            """
            Drop ledger: requested 1 / bound 2 / dropped 1
              Dropped (1):
                [RESOLVE] p::Holder::raw (3:23) — Field type: int (*)(int)
            """,
            1,
            generate(
                "namespace p {\nstruct Holder { int (*raw)(int); int x; };\n" +
                    "typedef int (*Cb)(int);\nvoid reg(Holder *h, Cb cb);\n" +
                    "void reg(Holder *h, int (*cb)(int));\n}",
                listOf("p::reg"),
                policy = ReferencePolicy.INCLUDE_MISSING
            )
        )
    }

    @Test
    fun an_overload_and_a_namesake_that_do_not_bind_keep_their_rows() {
        assertOutcome(
            """
            Drop ledger: requested 2 / bound 1 / dropped 4
              Dropped (4):
                [RESOLVE] cb: int (*)(long) (6:16) — Missing type int (*)(long)
                [RESOLVE] fun reg(cb: int (*)(long)): void (6:6) — Method failed from argument cb: int (*)(long)
                [RESOLVE] cb: int (*)(int) (9:16) — Missing type int (*)(int)
                [RESOLVE] fun reg(cb: int (*)(int)): void (9:6) — Method failed from argument cb: int (*)(int)
              Requested but NOT bound and NOT dropped (1):
                q::reg
            """,
            1,
            generate(
                "namespace p {\n$redeclared\nvoid reg(int (*cb)(long));\n}\n" +
                    "namespace q {\nvoid reg(int (*cb)(int));\n}",
                listOf("p::reg", "q::reg")
            )
        )
    }

    // The last declaration binds without `u`; the first requires it, and fails.
    @Test
    fun a_declaration_bound_without_a_parameter_keeps_that_parameter_s_row() {
        assertOutcome(
            """
            Drop ledger: requested 1 / bound 1 / dropped 1
              Dropped (1):
                [RESOLVE] u: p::Un* (5:21) — Missing type p::Un*
            """,
            1,
            generate(
                "namespace p {\nstruct Un { int x; };\nvoid reg(int x, Un *u);\n" +
                    "void reg(int x, Un *u = nullptr);\n}",
                listOf("p::reg")
            )
        )
    }

    // The instantiation binds `b` too, but the main resolve's binding, without it, is emitted.
    @Test
    fun a_parameter_only_an_instantiation_binds_keeps_its_row() {
        val outcome = generate(
            "$box\nnamespace p {\nvoid reg(int x, Box<int> *b);\n" +
                "void reg(int x, Box<int> *b = nullptr);\n}",
            listOf("p::reg"),
            listOf("Box" to "int", "Box" to "double")
        )
        assertEquals(listOf("reg(x: Int)"), outcome.signatures)
        assertEquals(
            """
            Drop ledger: requested 3 / bound 3 / dropped 1
              Dropped (1):
                [RESOLVE] b: Box<int>* (5:27) — Missing type Box<int>*
            """.trimIndent(),
            outcome.report
        )
    }

    @Test
    fun a_function_no_declaration_of_which_binds_keeps_every_row() {
        assertOutcome(
            """
            Drop ledger: requested 1 / bound 0 / dropped 4
              Dropped (4):
                [RESOLVE] cb: int (*)(int) (4:16) — Missing type int (*)(int)
                [RESOLVE] fun reg(cb: int (*)(int)): void (4:6) — Method failed from argument cb: int (*)(int)
                [RESOLVE] cb: int (*)(int) (3:16) — Missing type int (*)(int)
                [RESOLVE] fun reg(cb: int (*)(int)): void (3:6) — Method failed from argument cb: int (*)(int)
              Requested but NOT bound and NOT dropped (1):
                p::reg
            """,
            0,
            generate(
                "namespace p {\nvoid reg(int (*cb)(int));\nvoid reg(int (*)(int));\n}",
                listOf("p::reg")
            )
        )
    }

    // The instantiations' resolves bind `reg`, but only what the main one bound is emitted.
    @Test
    fun a_function_only_an_instantiation_binds_keeps_the_rows_of_the_main_resolve() {
        assertOutcome(
            """
            Drop ledger: requested 3 / bound 2 / dropped 4
              Dropped (4):
                [RESOLVE] b: Box<int>* (6:20) — Missing type Box<int>*
                [RESOLVE] fun reg(b: Box<int>*, cb: int (*)(int)): void (6:6) — Method failed from argument b: Box<int>*
                [RESOLVE] b: Box<int>* (5:20) — Missing type Box<int>*
                [RESOLVE] fun reg(b: Box<int>*, cb: Cb): void (5:6) — Method failed from argument b: Box<int>*
              Requested but NOT bound and NOT dropped (1):
                p::reg
            """,
            0,
            generate(
                "$box\nnamespace p {\ntypedef int (*Cb)(int);\n" +
                    "void reg(Box<int> *b, Cb cb);\nvoid reg(Box<int> *b, int (*cb)(int));\n}",
                listOf("p::reg"),
                listOf("Box" to "int", "Box" to "double")
            )
        )
    }

    // `other` is not listed, so only the instantiations resolve it: the first binds it, the
    // second cuts `G<int *>` and does not. Neither copy is emitted, and no other row says why.
    @Test
    fun a_function_the_main_resolve_did_not_bind_keeps_the_rows_of_an_instantiation() {
        val outcome = generate(
            "$box\ntemplate <typename T> struct G { G<T *> *next(); };\n" +
                "namespace p {\nvoid reg(int x);\nvoid other(G<int *> *g);\n}",
            listOf("p::reg"),
            listOf("Box" to "int", "G" to "int"),
            ReferencePolicy.INCLUDE_MISSING
        )
        assertEquals(listOf("reg(x: Int)"), outcome.signatures)
        assertEquals(
            listOf(
                "[RESOLVE] g: G<int*>* (6:22) — Missing type G<int*>*",
                "[RESOLVE] fun other(g: G<int*>*): void (6:6) — " +
                    "Method failed from argument g: G<int*>*"
            ),
            outcome.report.lines().map { it.trim() }.filter { "g: G" in it }
        )
    }

    // Forcing `G<int>` cuts `G<int *>`, so its resolve binds `reg` without `g`, or not at all
    // when `g` is required. The main resolve bound `reg` whole, and that is what is emitted.
    @Test
    fun a_function_an_instantiation_binds_less_of_has_no_drop_rows() {
        val growing = "template <typename T> struct G { G<T *> *next(); };"
        for (declared in listOf(
            "typedef int (*Cb)(int);\nvoid reg(G<int *> *g, Cb cb);\n" +
                "void reg(G<int *> *g, int (*cb)(int));",
            "void reg(int x, G<int *> *g = nullptr);"
        )) {
            for (requests in listOf(
                listOf("G" to "int"),
                listOf("G" to "int", "Box" to "int"),
                listOf("Box" to "int", "G" to "int"),
                // This one's parse has <vector> before the header, as the main one's does not.
                listOf("std::vector" to "G<int>")
            )) {
                val outcome = generate(
                    "$box\n$growing\nnamespace p {\n$declared\n}",
                    listOf("p::reg"),
                    requests,
                    ReferencePolicy.INCLUDE_MISSING
                )
                assertTrue("g: G" in outcome.signatures.single(), "${outcome.signatures}")
                val row = Regex("""\[RESOLVE] (fun reg\(|g: |cb: )""")
                assertEquals(emptyList(), outcome.report.lines().filter { row in it })
            }
        }
    }
}
