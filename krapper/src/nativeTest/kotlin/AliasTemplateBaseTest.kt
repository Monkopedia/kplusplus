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
import com.monkopedia.krapper.BindingIndex
import com.monkopedia.krapper.ErrorPolicy
import com.monkopedia.krapper.IndexRequest
import com.monkopedia.krapper.KrapperConfig
import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.generator.codegen.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

/**
 * #407: a base written through an alias template is the class the alias names, not the alias.
 * `std::conditional_t<false, PV<T>, Box<int>>` is `Box<int>`, so `Hc<int>` binds with that base;
 * the unchosen `PV<int>`, cut at the depth limit, is not part of it.
 */
class AliasTemplateBaseTest {

    private val decls = "template<class T> struct PV { int c; PV<T*> next; };\n" +
        "template<class U> struct Box { U *p; int q; };\n"

    private fun assertBindsBox(kotlin: Map<String, String>, spec: String, context: String) {
        val binding = kotlin.values.single { "@krapper.CppBinding(\"$spec\")" in it }
        assertTrue("var s: Int" in binding && "var q: Int" in binding, "$context: $binding")
    }

    @Test
    fun a_base_chosen_through_conditional_t_binds_in_either_order() {
        val hc = "template<class T> struct Hc : std::conditional_t<false, PV<T>, Box<int>> " +
            "{ int s; };\n"
        for (user in listOf("PV<int> *a; Hc<int> *hc;", "Hc<int> *hc; PV<int> *a;")) {
            val (kotlin, drops) = generate(decls + hc, user)
            assertEquals(emptyList(), drops.filter { "Hc" in it }, user)
            assertBindsBox(kotlin, "p::Hc<int>", user)
        }
    }

    // Any alias template: in a class, a template or a partial specialization, transparent or not,
    // a base or a member.
    @Test
    fun a_type_spelled_through_an_alias_template_binds_as_the_aliased_type() {
        val shapes = "template<class T> using Al = Box<T>;\n" +
            "struct Hn : std::conditional_t<false, PV<int>, Box<int>> { int s; };\n" +
            "template<class T> struct Hd : std::conditional_t<false, T *, Box<int>> { int s; };\n" +
            "template<class T> struct Ha : Al<T> { int s; };\n" +
            "template<class T> struct Hp { };\n" +
            "template<class T> struct Hp<T *> : std::conditional_t<false, PV<T>, Box<int>> " +
            "{ int s; };\n" +
            "struct Hm { std::conditional_t<false, PV<int>, Box<int>> m; Al<int> n; int s; };\n"
        val user = "PV<int> *a; Hn *hn; Hd<int> *hd; Ha<int> *ha; Hp<int *> *hp; Hm *hm;"
        val (kotlin, drops) = generate(decls + shapes, user)
        assertEquals(emptyList(), drops.filter { "H" in it }, user)
        for (spec in listOf("p::Hn", "p::Hd<int>", "p::Ha<int>", "p::Hp<int*>")) {
            assertBindsBox(kotlin, spec, spec)
        }
        val hm = kotlin.values.single { "@krapper.CppBinding(\"p::Hm\")" in it }
        assertTrue("fun m(): Box__Int?" in hm && "fun n(): Box__Int?" in hm, hm)
    }

    // #411: a base written as a dependent member type, with no alias, takes its instantiated base.
    @Test
    fun a_dependent_member_type_base_binds_as_the_instantiated_base() {
        val hq = "template<class T> struct Traits { typedef Box<int> Base; };\n" +
            "template<class T> struct Hq : Traits<T>::Base { int s; };\n"
        val (kotlin, drops) = generate(decls + hq, "Hq<int> *hq;")
        assertEquals(emptyList(), drops.filter { "Hq" in it })
        assertBindsBox(kotlin, "p::Hq<int>", "Hq")
    }

    // #411: a member typed through a dependent alias of a dependent member type drops under the
    // alias's written spelling, arguments included, so two such members keep two rows.
    @Test
    fun a_dependent_alias_keeps_its_spelling_in_drop_rows() {
        val hx = "template<class T> struct Id { typedef T type; };\n" +
            "template<class T> using IdT = typename Id<T>::type;\n" +
            "template<class T> struct Hx { void f(IdT<T> a); void f(IdT<Box<T>> a); int s; };\n"
        val (_, drops) = generate(decls + hx, "Hx<int> *hx;")
        val rows = drops.filter { it.startsWith("p::Hx<int>::f: ") }
        assertEquals(2, rows.size, "$rows")
        assertTrue(rows.any { "IdT<T>" in it } && rows.any { "IdT<Box<T>" in it }, "$rows")
    }

    private fun generate(decls: String, user: String) = runBlocking {
        val dir = File.createTempDir("krapper_alias_template_base")
        try {
            val header = File(dir, "p.h")
            header.writeText(
                "#pragma once\n#include <type_traits>\nnamespace p {\n$decls" +
                    "struct User { $user };\n}\n"
            )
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
            indexed.filterAndResolve(AllowListFilter(listOf("p::User")))
            indexed.writeTo(out.path)
            val index = File(out, BindingIndex.FILE_NAME).readText()
            File(out, "src").listFiles().associate { it.name to it.readText() } to
                Json.decodeFromString(BindingIndex.serializer(), index).drops
                    // Every template here is namespaced, so has no facade (#438): not a drop.
                    .filterNot { it.message.startsWith("template facade dropped: namespaced") }
                    .map { "${it.symbol}: ${it.message}" }
        } finally {
            dir.rmR()
        }
    }
}
