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
import kotlin.test.assertTrue
import kotlin.text.RegexOption.MULTILINE
import kotlinx.coroutines.runBlocking

/**
 * #507: a class that declares no constructor binds a default one exactly when C++ gives it a
 * usable one, and binds the rest of its members either way.
 */
class DefaultConstructorTest {

    /**
     * Binds the classes [made] and [unmade] of [header] (each with a field or function of its own
     * named `f`), and checks that the wrapper compiles, that only [made] have a default
     * constructor, and that no drop is reported but a field's (an array of classes has no
     * getter). A class is named as its wrappers spell it: `Bx_int` is `Bx<int>`, which a member of
     * a listed class must name.
     */
    private fun assertMade(
        header: String,
        made: List<String> = emptyList(),
        unmade: List<String> = emptyList(),
        check: (File) -> Unit = { }
    ) = runBlocking {
        val dir = File.createTempDir("krapper_default_constructor")
        try {
            val headerFile = File(dir, "p.h").also {
                it.writeText("#pragma once\nnamespace p {\n$header\n}\n")
            }
            val out = File(dir, "out")
            val service = KrapperServiceImpl()
            service.setConfig(
                KrapperConfig(
                    pkg = "p",
                    compiler = "clang++",
                    moduleName = "P",
                    errorPolicy = ErrorPolicy.LOG,
                    referencePolicy = ReferencePolicy.INCLUDE_MISSING,
                    debug = false,
                    cppStandard = "c++17"
                )
            )
            val indexed = service.index(IndexRequest(listOf(headerFile.path), emptyList()))
            val classes = (made + unmade).filterNot { "_" in it }.map { "p::$it" }
            indexed.filterAndResolve(AllowListFilter(classes))
            indexed.writeTo(out.path)
            assertTrue(File(out, "libP.a").exists(), "the wrapper did not compile: $header")
            val wrapper = File(out, "P.cc").readText()
            val defaults = Regex("""^void\* p_(\w+)_new\(void\* location\) \{$""", MULTILINE)
                .findAll(wrapper).map { it.groupValues[1] }.toList()
            assertEquals(made.sorted(), defaults.sorted(), "$header\n$wrapper")
            for (cls in made + unmade) {
                assertTrue(Regex("""\bp_${cls}_f(_get)?\(""") in wrapper, "$cls::f\n$wrapper")
            }
            val index = File(out, "binding-index.json").readText()
            val reasons = Regex(""""message": "(.*)"""").findAll(index).map { it.groupValues[1] }
                .filterNot { it.startsWith("template facade dropped") }
                .filterNot { it.startsWith("Field type: ") }.toList()
            assertEquals(emptyList(), reasons, index)
            check(out)
        } finally {
            dir.rmR()
        }
    }

    private val noDefault = "struct W { int v; explicit W(int i) : v(i) {} };\n"

    @Test
    fun a_member_or_base_without_a_default_constructor_deletes_the_enclosing_one() {
        assertMade(
            noDefault +
                "struct Member { W w; int f; };\n" +
                "struct Base : W { int f; };\n" +
                "class Hidden : W { W w; public: int f; };\n" +
                "struct HiddenBase : private W { int f; };\n" +
                "struct Array { W w[2][3]; int f; };\n" +
                "struct Anonymous { struct { W w; }; int f; };\n" +
                "struct Deep { Member m; int f; };\n" +
                "struct DeepBase : Deep { int f; };\n" +
                "struct Virtual : virtual W { Virtual() : W(1) {} int f; };\n" +
                "struct DeepVirtual : Virtual { int f; };\n" +
                "union Either { W w; int f; };",
            made = listOf("Virtual"),
            unmade = listOf(
                "Member",
                "Base",
                "Hidden",
                "HiddenBase",
                "Array",
                "Anonymous",
                "Deep",
                "DeepBase",
                "DeepVirtual",
                "Either"
            )
        ) { assertKotlinCompiles(it, "P") }
    }

    @Test
    fun a_member_initializer_or_a_declared_constructor_keeps_the_default_one() {
        assertMade(
            noDefault +
                "inline int global;\n" +
                "struct Initialized { W w{1}; int f; };\n" +
                "struct InitializedArray { W w[2]{W(1), W(2)}; int f() { return 1; } };\n" +
                "struct InitializedReference { int &r = global; int f; };\n" +
                "struct Declared { W w; int &r; Declared() : w(1), r(global) {} int f; };\n" +
                "struct Variant { union { int a; W w; }; int f; Variant() : a(1) {} };\n" +
                "struct Reference { int &r; int f; };\n" +
                "struct Constant { const int c; int f; };\n" +
                "struct Defaulted { W w; Defaulted() = default; int f; };",
            made = listOf("Initialized", "InitializedReference", "Declared", "Variant"),
            unmade = listOf("Reference", "Constant", "Defaulted")
        )
    }

    // Which constructors make a default one is overload resolution's to say, and access's.
    @Test
    fun a_member_keeps_the_default_constructor_only_if_one_of_its_own_is_usable() {
        assertMade(
            "struct Arg { int f; Arg(int i = 1) : f(i) {} };\n" +
                "struct Pack { int f; template <class... A> Pack(A...) : f(1) {} };\n" +
                "struct Explicit { int f; explicit Explicit() : f(1) {} };\n" +
                "struct One { int f; template <class A> One(A) : f(1) {} };\n" +
                "struct Two { int f; Two(int = 1) : f(1) {} Two(char = 2) : f(2) {} };\n" +
                "class Private { Private() {} public: int f; Private(int i) : f(i) {} };\n" +
                "class Protected { protected: Protected() {} public: int f; };\n" +
                "struct Undying { int f; ~Undying() = delete; };\n" +
                "struct HasArg { Arg m; int f; };\n" +
                "struct HasPack { Pack m; int f; };\n" +
                "struct HasExplicit { Explicit m; int f; };\n" +
                "struct HasOne { One m; int f; };\n" +
                "struct HasTwo { Two m; int f; };\n" +
                "struct HasPrivate { Private m; int f; };\n" +
                "struct HasProtected { Protected m; int f; };\n" +
                "struct HasUndying { Undying m; int f; };\n" +
                "struct AnyPack { int f; template <class... A> AnyPack(A...) : f(1) {} };\n" +
                "struct AnyOne { int f; template <class A> AnyOne(A) : f(1) {} };\n" +
                "class AnyPrivate { template <class... A> AnyPrivate(A...) {} public: int f; };",
            made = listOf(
                "Pack",
                "Explicit",
                "Undying",
                "HasArg",
                "HasPack",
                "HasExplicit",
                "AnyPack"
            ),
            unmade = listOf(
                "HasOne",
                "HasTwo",
                "HasPrivate",
                "HasProtected",
                "HasUndying",
                "AnyOne",
                "AnyPrivate"
            )
        )
    }

    @Test
    fun a_specialization_keeps_the_default_constructor_its_arguments_allow() {
        for (body in listOf("T t;", "T t; Bx() = default;", "T t[2];", "struct { T t; } in;")) {
            assertMade(
                noDefault +
                    "template <class T> struct Bx { $body int f() { return 1; } };\n" +
                    "struct S { Bx<W> *a; Bx<int> *b; int f; };",
                made = listOf("S", "Bx_int"),
                unmade = listOf("Bx_p_W")
            ) { assertKotlinCompiles(it, "P") }
        }
    }

    @Test
    fun a_specialization_of_a_partial_or_explicit_one_is_asked_for_itself() {
        assertMade(
            noDefault +
                "template <class T> struct Bx { T t; int f; };\n" +
                "template <class T> struct Bx<T *> { T t; int f; };\n" +
                "template <> struct Bx<char> { W w; int f; };\n" +
                "template <> struct Bx<W> { int f; };\n" +
                "struct S { Bx<W *> *a; Bx<int *> *b; Bx<char> *c; Bx<W> *d; int f; };",
            made = listOf("S", "Bx_int_P", "Bx_p_W"),
            unmade = listOf("Bx_p_W_P", "Bx_char")
        )
    }

    // Only `Ox`'s instantiation names `Bx<unsigned long>`, whose pattern alone deletes it.
    @Test
    fun a_specialization_named_only_by_another_one_is_asked_too() {
        assertMade(
            noDefault +
                "typedef unsigned long sz;\n" +
                "template <class T> struct Bx { W w; T *t; int f; };\n" +
                "template <class T> struct Ox { Bx<T> *i; int f; };\n" +
                "struct S { Ox<sz> *a; int f; };",
            made = listOf("S", "Ox_unsigned_long"),
            unmade = listOf("Bx_unsigned_long")
        )
    }
}
