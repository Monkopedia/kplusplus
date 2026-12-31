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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * #498: a pointer or reference to an array was spelled `int[3]*`, so the wrapper naming one did
 * not compile and the whole run aborted. The declaration is dropped with a row naming the type
 * instead. Every case compiles the generated wrapper, and a sibling still binds.
 */
class ArrayPointerTest {

    private class ReportLogger : RemoteLogger {
        val reports = mutableListOf<String>()
        override suspend fun e(message: String) = Unit
        override suspend fun i(message: String) {
            if (message.startsWith("Drop ledger:")) reports += message
        }
        override suspend fun w(message: String) = Unit
        override suspend fun diagnostics(batch: List<Diagnostic>) = Unit
    }

    /** The Kotlin a run emitted, and its drop rows (`symbol — reason`), RESOLVE phase only. */
    private class Outcome(val kotlin: String, val drops: List<String>) {
        fun binds(function: String) = Regex("""\bfun $function\(""").containsMatchIn(kotlin)
    }

    /** Binds [allow] of [body], in namespace `p`, and compiles the wrapper. */
    private fun generate(
        body: String,
        allow: List<String>,
        policy: ReferencePolicy = ReferencePolicy.IGNORE_MISSING
    ): Outcome = runBlocking {
        val dir = File.createTempDir("krapper_array_pointer")
        val logger = ReportLogger()
        Log.loggerImpl = logger
        try {
            val headerFile = File(dir, "p.h").also {
                it.writeText("#pragma once\nnamespace p {\n$body\n}\n")
            }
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
            val out = File(dir, "out")
            indexed.writeTo(out.path)
            assertTrue(File(out, "libP.a").exists(), "[$body] the wrapper did not compile")
            Outcome(
                buildString { collectKotlin(File(out, "src"), this) },
                logger.reports.single().lines().map { it.trim() }
                    .filter { it.startsWith("[RESOLVE] ") }
                    .map { row ->
                        row.removePrefix("[RESOLVE] ")
                            .replace(Regex(""" \(${Regex.escape(headerFile.path)}:\d+:\d+\)"""), "")
                    }
            )
        } finally {
            Log.loggerImpl = StdOutLogger
            dir.rmR()
        }
    }

    private fun collectKotlin(dir: File, into: StringBuilder) {
        for (file in dir.listFiles().sortedBy { it.name }) {
            if (file.isDir()) collectKotlin(file, into) else into.append(file.readText())
        }
    }

    /** `f`, declared by [declaration], drops for its parameter `a` of [type]; `ok` binds. */
    private fun assertParameterDrops(
        declaration: String,
        type: String,
        policy: ReferencePolicy = ReferencePolicy.IGNORE_MISSING
    ) {
        val out = generate("$declaration\nvoid ok(int x);", listOf("p::f", "p::ok"), policy)
        assertEquals(
            listOf(
                "a: $type — Missing type $type",
                "fun f(a: $type): void — Method failed from argument a: $type"
            ),
            out.drops,
            "[$declaration]"
        )
        assertFalse(out.binds("f"), "[$declaration] `f` must not bind:\n${out.kotlin}")
        assertTrue(out.binds("ok"), "[$declaration] its sibling binds:\n${out.kotlin}")
    }

    @Test
    fun a_parameter_naming_a_pointer_to_an_array_drops_its_function() {
        assertParameterDrops("void f(int a[2][3]);", "int[3]*")
        assertParameterDrops("void f(const int (*a)[3]);", "const int[3]*")
        assertParameterDrops("typedef int Arr[3];\nvoid f(Arr *a);", "int[3]*")
        assertParameterDrops("typedef int (*Ptr)[3];\nvoid f(Ptr a);", "int[3]*")
        assertParameterDrops("void f(int (**a)[3]);", "int[3]**")
        assertParameterDrops("void f(int (*&a)[3]);", "int[3]*&")
        assertParameterDrops("void f(int (*a)[]);", "int[]*")
    }

    @Test
    fun a_return_naming_a_pointer_or_reference_to_an_array_drops_its_function() {
        for ((declaration, type) in listOf(
            "int (*f())[3];" to "int[3]*",
            "int (&f())[3];" to "int[3]&",
            "int (**f())[3];" to "int[3]**"
        )) {
            val out = generate("$declaration\nvoid ok(int x);", listOf("p::f", "p::ok"))
            assertEquals(listOf("fun f(): $type — Couldn't resolve return"), out.drops)
            assertFalse(out.binds("f"), "[$declaration] `f` must not bind:\n${out.kotlin}")
            assertTrue(out.binds("ok"), "[$declaration] its sibling binds:\n${out.kotlin}")
        }
    }

    // Each member drops alone, under its class, which keeps the rest.
    @Test
    fun a_class_keeps_its_other_members() {
        val out = generate(
            """
            struct W {
              W();
              W(int x);
              W(int (*a)[3]);
              void f(int (*a)[3]);
              static void s(int (*a)[3]);
              int (&r())[3];
              int (*p)[3];
              int (*const c)[3];
              int x;
              int ok();
            };
            struct Out { W w; int ok(); };
            """.trimIndent(),
            listOf("p::W", "p::Out")
        )
        assertEquals(
            listOf(
                "p::W::W(a) — Missing type int[3]*",
                "p::W::W — Method failed from argument a: int[3]*",
                "p::W::f(a) — Missing type int[3]*",
                "p::W::f — Method failed from argument a: int[3]*",
                "p::W::s(a) — Missing type int[3]*",
                "p::W::s — Method failed from argument a: int[3]*",
                "p::W::r — Couldn't resolve return: int[3]&",
                "p::W::p — Field type: int[3]*",
                "p::W::c — Field type: const int[3]*"
            ).sorted(),
            out.drops.sorted()
        )
        for (name in listOf("f", "s", "r")) assertFalse(out.binds(name), "$name:\n${out.kotlin}")
        for (name in listOf("W", "ok")) assertTrue(out.binds(name), "$name:\n${out.kotlin}")
        assertTrue("var x: Int" in out.kotlin, out.kotlin)
    }

    // The C++ default fills the parameter in, so `f` binds without it.
    @Test
    fun a_defaulted_parameter_is_left_out() {
        val out = generate("void f(int x, int (*a)[3] = nullptr);", listOf("p::f"))
        assertEquals(listOf("a: int[3]* — Missing type int[3]*"), out.drops)
        assertTrue("fun f(x: Int): Unit" in out.kotlin, out.kotlin)
    }

    // The wrapper names a callback by its typedef and compiles; it is the C header's redeclaration
    // of the typedef and the Kotlin function type that spelled the array.
    @Test
    fun a_callback_whose_signature_names_one_drops_its_function() {
        assertParameterDrops("typedef void (*Cb)(int (*)[3]);\nvoid f(Cb a);", "Cb")
        assertParameterDrops("typedef void (*Cb)(int (&)[3]);\nvoid f(Cb a);", "Cb")
        assertParameterDrops("typedef int (*(*Cb)(int))[3];\nvoid f(Cb a);", "Cb")
    }

    @Test
    fun a_template_argument_naming_one_drops_its_function() {
        val box = "template <class T> struct Box { int v; };"
        val policy = ReferencePolicy.INCLUDE_MISSING
        assertParameterDrops("$box\nvoid f(Box<int (*)[3]> *a);", "p::Box<int[3]*>*", policy)
        assertParameterDrops("$box\nvoid f(Box<int (&)[3]> *a);", "p::Box<int[3]&>*", policy)
        assertParameterDrops(
            "$box\nvoid f(Box<Box<int (*)[3]>> *a);",
            "p::Box<p::Box<int[3]*>>*",
            policy
        )
        assertParameterDrops(
            "$box\nvoid f(Box<int (*[2])[3]> *a);",
            "p::Box<int[3]*[2]>*",
            ReferencePolicy.OPAQUE_MISSING
        )
    }

    // MUST DIFFER: the shapes next to the refused ones are spelled correctly, and still bind.
    @Test
    fun neighbouring_shapes_still_bind() {
        for (declaration in listOf(
            "void f(int a[3]);",
            "void f(int *a[3]);",
            "typedef void (*Cb)(int *);\nvoid f(Cb a);"
        )) {
            val out = generate(declaration, listOf("p::f"))
            assertEquals(emptyList(), out.drops, "[$declaration]")
            assertTrue(out.binds("f"), "[$declaration]:\n${out.kotlin}")
        }
        val opaque = generate(
            "template <class T> struct Box { int v; };\nvoid f(Box<int[3]> *a);",
            listOf("p::f"),
            ReferencePolicy.OPAQUE_MISSING
        )
        assertEquals(emptyList(), opaque.drops)
        assertTrue(opaque.binds("f"), opaque.kotlin)
    }
}
