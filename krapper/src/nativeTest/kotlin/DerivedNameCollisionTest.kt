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
import com.monkopedia.krapper.InstantiationRequest
import com.monkopedia.krapper.KrapperConfig
import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.generator.codegen.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * #333: a C++ class named like a file or type the generator derives (the namespace's
 * `<ns>_Functions.kt`, a base's `<Base>Api` interface, a template's `<T>_Facade.kt`) reached the
 * same generated source, and the overwrite backstop aborted the run. The C++ class keeps its
 * name; the derived one yields to the next free name.
 */
class DerivedNameCollisionTest {

    private fun generate(
        body: String,
        only: List<String>,
        instantiations: List<InstantiationRequest> = emptyList(),
        rootPackage: String? = null,
        moduleAnnotations: Boolean = false
    ): Map<String, String> =
        generate(body, only, instantiations, rootPackage, moduleAnnotations, ::sources)

    private fun sources(out: File): Map<String, String> =
        File(out, "src").listFiles().associate { it.name to it.readText() }

    // Generates [body] (inside `namespace p`) and returns what [read] takes from the output dir.
    private fun <T> generate(
        body: String,
        only: List<String>,
        instantiations: List<InstantiationRequest>,
        rootPackage: String?,
        moduleAnnotations: Boolean = false,
        read: (File) -> T
    ): T = runBlocking {
        val dir = File.createTempDir("krapper_derived_name")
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
                    debug = false,
                    rootPackage = rootPackage,
                    moduleAnnotations = moduleAnnotations
                )
            )
            val indexed = service.index(IndexRequest(listOf(headerFile.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(only))
            instantiations.forEach { indexed.requestInstantiation(it) }
            indexed.writeTo(out.path)
            read(out)
        } finally {
            dir.rmR()
        }
    }

    private fun Map<String, String>.file(name: String): String =
        this[name] ?: error("no $name in $keys")

    private val packageLine = Regex("^package (\\S+)$", RegexOption.MULTILINE)
    private val classifier =
        Regex("^(?:[a-z]+ )*(?:class|interface|object) (\\w+)", RegexOption.MULTILINE)

    // Every top-level classifier the generated sources declare, as `pkg.Name`.
    private fun Map<String, String>.declaredClassifiers(): List<String> = values.flatMap { text ->
        val pkg = packageLine.find(text)?.groupValues?.get(1)?.let { "$it." }.orEmpty()
        classifier.findAll(text).map { pkg + it.groupValues[1] }.toList()
    }

    // Two sources declaring one classifier is a Kotlin redeclaration the writer must not emit.
    private fun Map<String, String>.assertNoRedeclaration() {
        val declared = declaredClassifiers()
        assertEquals(declared.distinct().sorted(), declared.sorted(), "redeclared in $keys")
    }

    @Test
    fun a_class_named_functions_keeps_its_file_beside_the_free_functions() {
        val out = generate(
            "struct Functions { int i; };\nvoid f(int x);",
            listOf("p::Functions", "p::f")
        )
        val cls = out.file("p_Functions.kt")
        assertTrue("@krapper.CppBinding(\"p::Functions\")" in cls, cls)
        assertTrue("var i: Int" in cls, cls)
        val functions = out.file("p_Functions_.kt")
        assertTrue("package p\n" in functions, functions)
        assertTrue("fun f(x: Int)" in functions, functions)
    }

    @Test
    fun a_class_named_like_a_base_interface_keeps_its_name() {
        val out = generate(
            "struct Foo { virtual int v(); };\nstruct Bar : Foo {};\nstruct FooApi { int i; };",
            listOf("p::Foo", "p::Bar", "p::FooApi")
        )
        val cls = out.file("p_FooApi.kt")
        assertTrue("@krapper.CppBinding(\"p::FooApi\")" in cls, cls)
        assertTrue("class FooApi(" in cls, cls)
        val api = out.file("p_FooApi_.kt")
        assertTrue("interface FooApi_ {" in api, api)
        for (implementor in listOf("p_Foo.kt", "p_Bar.kt")) {
            val text = out.file(implementor)
            assertTrue("FooApi_" in text, text)
        }
        assertEquals(
            listOf("CppBinding.kt", "p_Bar.kt", "p_Foo.kt", "p_FooApi.kt", "p_FooApi_.kt"),
            out.keys.sorted()
        )
    }

    @Test
    fun a_class_named_like_a_template_facade_keeps_its_file() {
        val out = generate(
            // A facade is generated for a global-namespace template only.
            "}\ntemplate<class T> struct Box { T v; };\nstruct Box_Facade { int i; };\n" +
                "namespace p {",
            listOf("Box_Facade"),
            listOf(InstantiationRequest("Box", listOf("int")))
        )
        val cls = out.file("root_Box_Facade.kt")
        assertTrue("@krapper.CppBinding(\"Box_Facade\")" in cls, cls)
        val facade = out.file("root_Box_Facade_.kt")
        assertTrue("interface Box<T>" in facade, facade)
        assertTrue("fun <T> Box(): Box<T> =" in facade, facade)
    }

    @Test
    fun a_base_interface_yields_to_a_template_facades_name() {
        val out = generate(
            // #339: the facade file is `root_QApi_Facade.kt`, but it declares `root.QApi`,
            // which is also `Q`'s base interface name.
            "}\ntemplate<class T> struct QApi { T v; };\nstruct Q { virtual ~Q(); };\n" +
                "struct R : Q {};\nnamespace p {",
            listOf("Q", "R"),
            listOf(InstantiationRequest("QApi", listOf("int")))
        )
        out.assertNoRedeclaration()
        val facade = out.file("root_QApi_Facade.kt")
        assertTrue("interface QApi<T>" in facade, facade)
        val api = out.file("root_QApi_.kt")
        assertTrue("interface QApi_ {" in api, api)
        for (implementor in listOf("root_Q.kt", "root_R.kt")) {
            val text = out.file(implementor)
            assertTrue("QApi_" in text, text)
        }
    }

    @Test
    fun a_template_facade_yields_to_a_class_of_its_kotlin_name() {
        val out = generate(
            // `box` binds as `root.Box`, the name template `Box`'s facade declares.
            "}\ntemplate<class T> struct Box { T v; };\nstruct box { int i; };\nnamespace p {",
            listOf("box"),
            listOf(InstantiationRequest("Box", listOf("int")))
        )
        out.assertNoRedeclaration()
        val cls = out.file("root_Box.kt")
        assertTrue("@krapper.CppBinding(\"box\")" in cls, cls)
        val facade = out.file("root_Box__Facade.kt")
        assertTrue("interface Box_<T>" in facade, facade)
        assertTrue("@krapper.CppTemplate(base = \"Box\")" in facade, facade)
        assertTrue("fun <T> Box_(): Box_<T> =" in facade, facade)
        val instantiation = out.file("root_Box__Int.kt")
        assertTrue("Box_<Int>" in instantiation, instantiation)
    }

    @Test
    fun a_class_in_namespace_krapper_yields_the_annotation_classes_names() {
        // #344: with no rootPackage, `krapper::CppBinding` binds as `krapper.CppBinding`, the
        // annotation class every run declares in CppBinding.kt (likewise `CppTemplate`).
        val (out, index) = generate(
            "}\nnamespace krapper {\nstruct CppBinding { int i; };\n" +
                "struct CppTemplate { int j; };\nstruct Keep { int k; };\n}\nnamespace p {",
            listOf("krapper::CppBinding", "krapper::CppTemplate", "krapper::Keep"),
            emptyList(),
            rootPackage = null
        ) { sources(it) to File(it, "binding-index.json").readText() }
        out.assertNoRedeclaration()
        assertEquals(listOf("CppBinding.kt", "krapper_Keep.kt"), out.keys.sorted())
        val annotations = out.file("CppBinding.kt")
        assertTrue("annotation class CppBinding(val spec: String)" in annotations, annotations)
        assertTrue("annotation class CppTemplate(val base: String)" in annotations, annotations)
        for (name in listOf("CppBinding", "CppTemplate")) {
            assertTrue(
                "Kotlin name `krapper.$name` is already bound to `@krapper.$name`" in index,
                index
            )
        }
    }

    @Test
    fun module_annotations_are_declared_and_used_in_the_modules_own_package() {
        // #397: each module declares its own annotation classes, so two modules can link into
        // one binary, and `krapper::CppBinding` no longer clashes with anything.
        val out = generate(
            "struct Foo { int i; };\n}\ntemplate<class T> struct Box { T v; };\n" +
                "namespace krapper {\nstruct CppBinding { int j; };\n}\nnamespace p {",
            listOf("p::Foo", "krapper::CppBinding"),
            listOf(InstantiationRequest("Box", listOf("int"))),
            moduleAnnotations = true
        )
        out.assertNoRedeclaration()
        val annotations = out.file("CppBinding.kt")
        assertTrue(annotations.startsWith("package p.internal\n\n"), annotations)
        assertTrue("annotation class CppBinding(val spec: String)" in annotations, annotations)
        assertTrue("annotation class CppTemplate(val base: String)" in annotations, annotations)
        val foo = out.file("p_Foo.kt")
        assertTrue("@p.internal.CppBinding(\"p::Foo\")" in foo, foo)
        val facade = out.file("root_Box_Facade.kt")
        assertTrue("@p.internal.CppTemplate(base = \"Box\")" in facade, facade)
        val cls = out.file("krapper_CppBinding.kt")
        assertTrue("@p.internal.CppBinding(\"krapper::CppBinding\")" in cls, cls)
        assertFalse(out.values.any { "@krapper." in it })
    }

    @Test
    fun a_class_named_like_a_module_annotation_class_yields_it_the_name() {
        // #344 under #397: the annotation classes are now the module's, in `p.internal`.
        val (out, index) = generate(
            "namespace internal {\nstruct CppBinding { int i; };\nstruct Keep { int k; };\n}",
            listOf("p::internal::CppBinding", "p::internal::Keep"),
            emptyList(),
            rootPackage = null,
            moduleAnnotations = true
        ) { sources(it) to File(it, "binding-index.json").readText() }
        out.assertNoRedeclaration()
        assertEquals(listOf("CppBinding.kt", "p_internal_Keep.kt"), out.keys.sorted())
        assertTrue(
            "Kotlin name `p.internal.CppBinding` is already bound to " +
                "`@p.internal.CppBinding`" in index,
            index
        )
    }

    @Test
    fun a_template_facade_yields_the_annotation_classes_names() {
        // #344: under rootPackage `krapper`, template `CppBinding`'s facade would declare
        // `krapper.CppBinding`, which no resolved type spells, beside the annotation class.
        val out = generate(
            "}\ntemplate<class T> struct CppBinding { T v; };\nnamespace p {",
            emptyList(),
            listOf(InstantiationRequest("CppBinding", listOf("int"))),
            rootPackage = "krapper"
        )
        out.assertNoRedeclaration()
        val facade = out.file("krapper_CppBinding__Facade.kt")
        assertTrue("interface CppBinding_<T>" in facade, facade)
        assertTrue("@krapper.CppTemplate(base = \"CppBinding\")" in facade, facade)
        val annotations = out.file("CppBinding.kt")
        assertTrue("annotation class CppBinding(val spec: String)" in annotations, annotations)
    }

    @Test
    fun a_template_keeps_its_facade_name_whatever_order_the_classes_arrive_in() {
        // #344: class `box` takes `root.Box`, so template `Box`'s facade yields; it must not
        // then take `Box_` from template `Box_`'s own facade, in either arrival order.
        val templates = listOf(
            "template<class T> struct Box { T v; };",
            "template<class T> struct Box_ { T w; };"
        )
        val requests = listOf(
            InstantiationRequest("Box", listOf("int")),
            InstantiationRequest("Box_", listOf("int"))
        )
        val outputs = listOf(templates to requests, templates.reversed() to requests.reversed())
            .map { (declared, requested) ->
                generate(
                    "}\n${declared.joinToString("\n")}\nstruct box { int i; };\nnamespace p {",
                    listOf("box"),
                    requested
                )
            }
        for (out in outputs) {
            out.assertNoRedeclaration()
            val own = out.file("root_Box__Facade.kt")
            assertTrue("interface Box_<T>" in own, own)
            assertTrue("@krapper.CppTemplate(base = \"Box_\")" in own, own)
            val yielded = out.file("root_Box___Facade.kt")
            assertTrue("interface Box__<T>" in yielded, yielded)
            assertTrue("@krapper.CppTemplate(base = \"Box\")" in yielded, yielded)
        }
        assertEquals(outputs[0], outputs[1])
    }

    @Test
    fun yielding_template_facades_take_their_names_in_base_order() {
        // #344: classes `box` and `box_` push both facades off their names, so they compete
        // for `Box__`; base order (`Box` < `Box_`) decides, whatever order the classes arrive.
        val templates = listOf(
            "template<class T> struct Box { T v; };",
            "template<class T> struct Box_ { T w; };"
        )
        val requests = listOf(
            InstantiationRequest("Box", listOf("int")),
            InstantiationRequest("Box_", listOf("int"))
        )
        val outputs = listOf(templates to requests, templates.reversed() to requests.reversed())
            .map { (declared, requested) ->
                generate(
                    "}\n${declared.joinToString("\n")}\nstruct box { int i; };\n" +
                        "struct box_ { int j; };\nnamespace p {",
                    listOf("box", "box_"),
                    requested
                )
            }
        for (out in outputs) {
            out.assertNoRedeclaration()
            for ((base, name) in listOf("Box" to "Box__", "Box_" to "Box___")) {
                val facade = out.file("root_${name}_Facade.kt")
                assertTrue("interface $name<T>" in facade, facade)
                assertTrue("@krapper.CppTemplate(base = \"$base\")" in facade, facade)
            }
        }
        assertEquals(outputs[0], outputs[1])
    }

    @Test
    fun two_names_with_one_file_stem_are_reported_as_a_file_stem_collision() {
        // #344: `p.a_B.C` and `p.a.B_C` are distinct names that share the file stem `p_a_B_C`.
        val failure = assertFailsWith<IllegalStateException> {
            generate(
                "namespace a_B { struct C { int i; }; }\nnamespace a { struct B_C { int j; }; }",
                listOf("p::a_B::C", "p::a::B_C")
            )
        }
        val message = failure.message.orEmpty()
        assertTrue("file stem `p_a_B_C`" in message, message)
        assertFalse("already declared" in message, message)
    }
}
