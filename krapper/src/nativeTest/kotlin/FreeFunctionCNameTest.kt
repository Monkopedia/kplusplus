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
import com.monkopedia.krapper.InstantiationRequest
import com.monkopedia.krapper.KrapperConfig
import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.generator.codegen.File
import com.monkopedia.krapper.generator.resolvedmodel.MethodType
import com.monkopedia.krapper.generator.resolvedmodel.ResolvedMethod
import com.monkopedia.krapper.generator.resolvedmodel.ReturnStyle
import com.monkopedia.krapper.generator.resolvedmodel.type.ResolvedType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import platform.posix.system

/**
 * One binding per C++ free function and namespace (#474), calling a wrapper of its own (#469):
 * redeclarations bind once, and different functions of one `duplicateKey` each keep their own
 * C name.
 */
class FreeFunctionCNameTest {

    private class Output(
        val wrapper: String,
        val kotlin: String,
        val index: String,
        /** What each wrapper returns, sorted. */
        val results: List<Int>
    ) {
        val defined =
            Regex("""^\w+ (\w*_(?:f|operator_lt)(?:__\w+)?)\(.*\) \{$""", RegexOption.MULTILINE)
                .findAll(wrapper).map { it.groupValues[1] }.toList()
        val called = Regex("""return (\w+)\(""")
            .findAll(kotlin).map { it.groupValues[1] }.toList()
        val signatures = Regex("""fun (\w+\(.*\)): \w+ \{""")
            .findAll(kotlin).map { it.groupValues[1] }.toList()
    }

    /**
     * Binds `p::f`, `p::q::f` and `p::v1::f` of [header], then instantiates the class template [forced] for
     * `int`, and checks each binding calls its own wrapper. With [call], also runs each wrapper with
     * those arguments.
     */
    private fun generate(
        header: String,
        forced: String? = null,
        call: String? = null,
        std: String = "c++14",
        policy: ReferencePolicy = ReferencePolicy.IGNORE_MISSING,
        functions: List<String> = listOf("p::f", "p::q::f", "p::v1::f", "p::operator<")
    ): Output = runBlocking {
        val dir = File.createTempDir("krapper_free_cname")
        try {
            val headerFile = File(dir, "p.h").also { it.writeText("#pragma once\n$header\n") }
            val out = File(dir, "out")
            val service = KrapperServiceImpl()
            service.setConfig(
                KrapperConfig(
                    pkg = "p",
                    compiler = "clang++",
                    moduleName = "P",
                    errorPolicy = ErrorPolicy.LOG,
                    referencePolicy = policy,
                    debug = false,
                    cppStandard = std
                )
            )
            val indexed = service.index(IndexRequest(listOf(headerFile.path), emptyList()))
            indexed.filterAndResolve(AllowListFilter(functions + "p::S"))
            forced?.let {
                indexed.requestInstantiation(InstantiationRequest(it, listOf("int")))
            }
            indexed.writeTo(out.path)
            assertTrue(File(out, "libP.a").exists(), "the wrapper did not compile")
            Output(
                File(out, "P.cc").readText(),
                File(out, "src").listFiles().filter { it.name.endsWith("_Functions.kt") }
                    .joinToString("\n") { it.readText() },
                File(out, "binding-index.json").readText(),
                call?.let { runWrappers(out, it, std) }.orEmpty()
            )
        } finally {
            dir.rmR()
        }
    }.also {
        assertEquals(it.defined.sorted(), it.called.sorted(), "${it.wrapper}\n${it.kotlin}")
    }

    /** Calls every wrapper `P.h` in [out] declares with the arguments [call]. */
    private fun runWrappers(out: File, call: String, std: String): List<Int> {
        val names = Regex("""(\w+)\(.*\);$""", RegexOption.MULTILINE)
            .findAll(File(out, "P.h").readText()).map { it.groupValues[1] }
            .filter { "_f" in it || "_operator_lt" in it }.toList()
        val main = File(out, "main.cc")
        main.writeText(
            "#include <cstdio>\n#include \"P.h\"\nint main() {\n" +
                names.joinToString("") { "std::printf(\"%d\\n\", (int)$it($call));\n" } + "}\n"
        )
        val log = File(out, "main.log")
        val status = system(
            "cd '${out.path}' && clang++ -std=$std main.cc libP.a -o main > main.log 2>&1 && " +
                "./main > main.log 2>&1"
        )
        assertEquals(0, status, log.readText())
        return log.readText().lines().filter { it.isNotBlank() }.map { it.toInt() }.sorted()
    }

    /** Asserts that each header of [cases] binds the given signatures, and drops nothing. */
    private fun assertBinds(vararg cases: Pair<String, List<String>>) {
        val outs = cases.map { (header, _) -> generate(header) }
        assertEquals(cases.map { it.second.sorted() }, outs.map { it.signatures.sorted() })
        for (out in outs) assertTrue("\"drops\": []" in out.index, out.index)
    }

    @Test
    fun a_redeclared_function_binds_once() {
        val once = listOf("f(x: Int)")
        assertBinds(
            "namespace p { int f(int x); int f(int x); }" to once,
            "namespace p { int f(int x); }\nnamespace p { inline int f(int x) { return x; } }" to
                once,
            "namespace p { static int f(int x); static int f(int x) { return x; } }" to once
        )
    }

    @Test
    fun each_overload_binds_once() {
        assertBinds(
            "namespace p { int f(int x); int f(double x); int f(int x, int y); }\n" +
                "namespace p { int f(double x); int f(int x); }" to
                listOf("f(x: Int)", "_f(x: Double)", "__f(x: Int, y: Int)")
        )
    }

    // #469: `f(int)` and `f<int>(int)` have one duplicateKey but are two functions.
    @Test
    fun different_functions_of_one_key_each_call_their_own_wrapper() {
        assertBinds(
            "namespace p { template <typename T> int f(T x) { return 1; }\n" +
                "template <> inline int f<int>(int x) { return 2; }\nint f(int x); }" to
                listOf("f(x: Int)", "_f(x: Int)")
        )
    }

    // #487: called by its bare name, `f<int>` is the plain `f`, or not deducible at all.
    @Test
    fun a_specialization_s_wrapper_calls_that_specialization() {
        val out = generate(
            "namespace p { template <typename T> int f(T x) { return 1; }\n" +
                "template <> inline int f<int>(int x) { return 2; }\n" +
                "inline int f(int x) { return 3; } }",
            call = "7"
        )
        assertTrue("p::f<int>(" in out.wrapper, out.wrapper)
        assertEquals(listOf("_f(x: Int)", "f(x: Int)"), out.signatures.sorted())
        assertEquals(listOf(2, 3), out.results)
        val moreSpecialized = generate(
            "namespace p { template <typename T> int f(T x) { return 1; }\n" +
                "template <> inline int f<int *>(int *x) { return 2; }\n" +
                "template <typename T> int f(T *x) { return 3; }\n" +
                "template <> inline int f<char>(char *x) { return 4; } }",
            call = "nullptr"
        )
        assertEquals(listOf(2, 4), moreSpecialized.results, moreSpecialized.wrapper)
        assertEquals(
            listOf(1),
            generate(
                "namespace p { template <typename T> int f(); " +
                    "template <> inline int f<int>() { return 1; } }",
                call = ""
            ).results
        )
    }

    // Each argument is written so that it compiles at global scope, and names what it did in p.
    @Test
    fun a_specialization_s_arguments_of_every_kind_are_written() {
        val specialized = listOf(
            "typename T" to "S",
            "typename T" to "const S &",
            "typename T" to "struct ::stat",
            "typename T" to "Named",
            "typename T" to "Hidden",
            "typename T" to "Inline",
            "typename T" to "Box<Box<E>>",
            "typename T" to "int (*)(S)",
            "typename... T" to "int, S",
            "typename... T" to "",
            "E V" to "B",
            "Scoped V" to "Scoped::C",
            "bool V" to "true",
            "char V" to "'\\''",
            "int V" to "-3",
            "long V" to "(-9223372036854775807L - 1)",
            "int *V" to "nullptr",
            "int *V" to "&object",
            "int *V" to "array",
            "int &V" to "hidden",
            "int S::*V" to "&S::m",
            "int (*V)(int)" to "overloaded",
            "template <typename> class T" to "Box",
            "int (*V)[3]" to "grid",
            "const int &V" to "object",
            "typename T" to "Constant<long, (-9223372036854775807L - 1)>",
            "typename T" to "Constant<int *, nullptr>",
            // Hidden by a parameter named `stat`, but for their `::`.
            "typename T" to "Box< ::Global<int>>"
        )
        val out = generate(
            """
            struct stat { };
            int stat(int);
            template <typename T> struct Global { };
            namespace p {
            struct S { int m; };
            enum E { A, B };
            enum class Scoped { C = 4 };
            typedef struct { } Named;
            namespace { struct Hidden { }; int hidden; }
            inline namespace v1 { struct Inline { }; }
            template <typename T> struct Box { };
            template <typename T, T V> struct Constant { };
            extern int object, array[2], grid[2][3];
            inline int overloaded(int) { return 0; }
            inline int overloaded(long) { return 0; }
            """.trimIndent() + specialized.withIndex().joinToString("") { (i, it) ->
                // Overloads of one another, each called with a null pointer. `stat` hides a type.
                val parameter = "int *${"*".repeat(i)}stat"
                "\ntemplate <${it.first}> int f($parameter) { return -1; }\n" +
                    "template <> inline int f<${it.second}>($parameter) { return $i; }"
            } + "\n}",
            call = "nullptr"
        )
        assertEquals(specialized.indices.toList(), out.results, out.wrapper)
        assertTrue("\"drops\": []" in out.index, out.index)
    }

    // An `auto` parameter takes its type from what is written, so one written with another type
    // is another specialization, or the primary template.
    @Test
    fun an_argument_of_an_auto_parameter_keeps_its_type() {
        val specialized = listOf(
            "auto V" to "3u",
            "auto V" to "nullptr",
            "auto V" to "(int *)nullptr",
            "auto V" to "&object",
            "auto V" to "(const int *)&object",
            "auto V" to "grid",
            "auto V" to "&grid",
            "auto *V" to "grid",
            "auto V" to "static_cast<int (*)(int)>(&overloaded)",
            "auto V" to "static_cast<bool (*)(S, S)>(&operator> )",
            "const auto &V" to "object",
            "decltype(auto) V" to "(object)",
            "typename T" to "Value<(-2147483647 - 1)>",
            "typename T" to "Value<(-9223372036854775807LL - 1)>",
            "typename T" to "Value<(int *)nullptr>",
            "typename T" to "Value<nullptr>",
            "typename T" to "Value<grid>",
            "typename T" to "Value<(const int *)&hidden>",
            "typename T" to "Value<static_cast<int (*)(int)>(&overloaded)>",
            "typename T" to "Value<B>",
            "typename T" to "Value< ::V>",
            "typename T" to "::Named"
        )
        // The parameter's name hides a global one of each kind of name written.
        val hidden = listOf("V", "Named", "E", "x")
        val out = generate(
            """
            enum E { V };
            typedef struct { } Named;
            namespace p {
            struct S { int m; };
            enum F { A, B };
            namespace { int hidden; }
            template <auto V> struct Value { };
            inline int object, grid[2][3];
            inline int overloaded(int) { return 0; }
            inline int overloaded(long) { return 0; }
            inline bool operator>(S, S) { return false; }
            """.trimIndent() + specialized.withIndex().joinToString("") { (i, it) ->
                val parameter = "int *${"*".repeat(i)}${hidden[i % hidden.size]}"
                "\ntemplate <${it.first}> int f(int *${"*".repeat(i)}) { return -1; }\n" +
                    "template <> inline int f<${it.second}>($parameter) { return $i; }"
            } + "\n}",
            call = "nullptr",
            std = "c++17"
        )
        assertEquals(specialized.indices.toList(), out.results, out.wrapper)
        assertTrue("\"drops\": []" in out.index, out.index)
    }

    // Writing `<T>` where the name alone does would instantiate every `f` with it, and
    // `Checked<int>` cannot be.
    @Test
    fun a_specialization_its_name_alone_calls_is_called_by_it() {
        val out = generate(
            "namespace p {\ntemplate <typename T> struct Checked {\n" +
                "static_assert(sizeof(T) == 1, \"\"); Checked(T); };\n" +
                "template <typename T> int f(T x) { return 1; }\n" +
                "template <typename T> int f(const Checked<T> &x) { return 3; }\n" +
                "template <> inline int f<int>(int x) { return 2; } }",
            call = "7"
        )
        assertTrue("p::f(x)" in out.wrapper, out.wrapper)
        assertEquals(listOf(2), out.results)
        assertTrue("\"drops\": []" in out.index, out.index)
        // The wrapper moves its `unique_ptr`, which no `T &` takes.
        val moved = generate(
            "#include <memory>\nnamespace p { template <typename T> int f(T x) { return 1; }\n" +
                "template <typename T> int f(T &x) { return 3; }\ntemplate <> inline int " +
                "f<std::unique_ptr<int>>(std::unique_ptr<int> x) { return 2; } }",
            call = "new void *()",
            policy = ReferencePolicy.INCLUDE_MISSING
        )
        assertTrue("p::f(std::move(" in moved.wrapper, moved.wrapper)
        assertEquals(listOf(2), moved.results)
    }

    // Once a template is cut at the depth limit, clang does not reach the limit again for another
    // use of it: each `q::f` is dropped. `p::f` has no other candidate the cut could hide.
    @Test
    fun a_cut_template_leaves_only_the_calls_it_may_decide_unknown() {
        val out = generate(
            "namespace p { template <int N> struct R { typedef typename R<N - 1>::type type; };\n" +
                "template <> struct R<0> { typedef int type; };\n" +
                "namespace q { template <typename T> int f(T x) { return 1; }\n" +
                "template <> inline int f<int *>(int *x) { return 2; }\n" +
                "template <> inline int f<long *>(long *x) { return 2; }\n" +
                "template <typename T> typename R<240 + 0 * sizeof(T)>::type f(T *x) " +
                "{ return 3; } }\ntemplate <typename T> int f(T x) { return 1; }\n" +
                "template <> inline int f<int>(int x) { return 2; } }",
            call = "7"
        )
        assertEquals(listOf("f(x: Int)"), out.signatures)
        assertEquals(listOf(2), out.results)
        assertEquals(2, out.index.split("whether a call can pick it is not known").size - 1)
    }

    // The wrapper's variables lose qualifiers of the parameters, and it leaves out an argument no
    // binding takes, so its call can fit a function that the parameters themselves do not.
    @Test
    fun a_specialization_is_called_with_the_arguments_its_wrapper_passes() {
        for ((specialized, plain) in listOf(
            "f(volatile T *x)" to "f(int *x)",
            "f(volatile T &x)" to "f(int &x)",
            "f(const volatile T *x)" to "f(const int *x)",
            "f(T *const *x)" to "f(const int **x)",
            "f(T *x, int &&y = 5)" to "f(const int *x)",
            "f(T x, int S::*y = nullptr)" to "f(int x)",
            "f(T x, int S::*y = nullptr)" to "f(double x)"
        )) {
            val type = if ("**" in plain) "const int" else "int"
            val out = generate(
                "namespace p { struct S { int m; };\n" +
                    "template <typename T> int $specialized { return 1; }\n" +
                    "template <> inline int " +
                    specialized.replace("f(", "f<$type>(").replace(Regex("""\bT\b"""), type)
                        .replace(Regex(" = \\w+"), "") +
                    " { return 2; }\ninline int $plain { return 3; } }",
                call = "{}"
            )
            assertEquals(listOf(2, 3), out.results, out.wrapper)
        }
    }

    // `f(x)` would pick the other template, whatever is written after its name. The wrapper only
    // calls that when it leaves out `y`, and `y` binds.
    @Test
    fun a_specialization_keeps_a_default_its_wrapper_passes() {
        for (rest in listOf("", ", int S::*z = nullptr")) {
            val out = generate(
                "namespace p { struct S { int m; };\n" +
                    "template <typename T> int f(T x, int y = 5$rest) { return 1; }\n" +
                    "template <> inline int f<int>(int x, int y${rest.substringBefore(" =")}) " +
                    "{ return y; }\ntemplate <typename T> int f(T x) { return 3; } }",
                call = "7, 9"
            )
            assertEquals(listOf("f(x: Int, y: Int = 5)"), out.signatures)
            assertTrue("p::f(x, y)" in out.wrapper, out.wrapper)
            assertEquals(listOf(9), out.results)
        }
    }

    @Test
    fun an_unwritable_specialization_keeps_a_default_its_wrapper_passes() {
        val out = generate(
            "namespace p { struct { int m; } object;\n" +
                "template <typename T = decltype(object)> int f(int x, int y = 5) { return 1; }\n" +
                "template <> inline int f<decltype(object)>(int x, int y) { return y; }\n" +
                "template <typename = int, int = 0> int f(int x) { return 3; } }",
            call = "7, 9"
        )
        assertEquals(listOf(9), out.results)
    }

    // Each type is the parameter of a specialization beside a template taking each other type of its
    // list. The wrapper either calls the specialization or is dropped, and only where C++ would not
    // pick it for the variable the wrapper passes.
    @Test
    fun a_specialization_s_wrapper_is_checked_with_the_variable_it_passes() {
        val groups = listOf(
            listOf("int *", "const int *", "volatile int *", "const volatile int *"),
            listOf("int &", "const int &", "volatile int &", "const volatile int &"),
            listOf(
                "int **",
                "int *const *",
                "const int **",
                "const int *const *",
                "int *volatile *"
            ),
            listOf("int *&", "int *const &", "int *volatile &"),
            listOf("int ***", "const int ***", "const int *const *const *", "int *const *const *"),
            listOf("S &", "const S &", "volatile S &"),
            listOf("S **", "const S **", "const S *const *"),
            listOf("E &", "const E &", "volatile E &"),
            listOf("Cb &", "const Cb &", "volatile Cb &"),
            listOf("Cb *", "const Cb *"),
            listOf("Box<int> &", "Box<const int> &", "Box<volatile int> &"),
            listOf("Box<const int *> &", "Box<int *const> &", "Box<const int *const *> &"),
            listOf("Box<Cb> &", "Box<const Cb> &", "Of<volatile int> &", "Two<int> &"),
            listOf("Row *", "const Row *")
        )
        val pairs = groups.flatMap { types ->
            types.flatMap { type -> (types - type).map { type to it } }
        }
        val out = generate(
            "typedef void (*Cb)(int);\ntypedef int Row[3];\n" +
                "namespace p { struct S { int m; }; enum E { A };\n" +
                "template <typename T> struct Box { T *v; };\n" +
                "template <typename T> using Of = Box<int>;\n" +
                "template <typename T, typename = volatile int> struct Two { T *v; };\n" +
                pairs.withIndex().joinToString("\n") { (i, pair) ->
                    "namespace n$i { template <typename T = int> int f(${pair.first}) " +
                        "{ return 1; }\ntemplate <> inline int f<int>(${pair.first}) " +
                        "{ return 2; }\ntemplate <typename T = int, int = 0> " +
                        "int f(${pair.second}) { return 3; } }"
                } + " }",
            call = "{}",
            policy = ReferencePolicy.INCLUDE_MISSING,
            functions = pairs.indices.map { "p::n$it::f" }
        )
        val dropped = pairs.filterIndexed { i, _ -> "p::n$i::f" !in out.wrapper }
        assertEquals(
            listOf(
                "volatile int *" to "int *",
                "volatile int *" to "const int *",
                "const volatile int *" to "const int *",
                "volatile int &" to "int &",
                "volatile int &" to "const int &",
                "const volatile int &" to "const int &",
                "const int *const *" to "const int **",
                "int *volatile *" to "int **",
                "int *volatile *" to "int *const *",
                "int *volatile *" to "const int *const *",
                "int *const &" to "int *&",
                "int *const &" to "int *volatile &",
                "int *volatile &" to "int *&",
                "int *volatile &" to "int *const &",
                "const int *const *const *" to "const int ***",
                "volatile S &" to "S &",
                "volatile S &" to "const S &",
                "const S *const *" to "const S **",
                "volatile E &" to "E &",
                "volatile E &" to "const E &",
                "volatile Cb &" to "Cb &",
                "volatile Cb &" to "const Cb &",
                // The wrapper has no way to spell these.
                "Box<volatile int> &" to "Box<int> &",
                "Box<volatile int> &" to "Box<const int> &",
                "Box<int *const> &" to "Box<const int *> &",
                "Box<int *const> &" to "Box<const int *const *> &",
                "Box<const int *const *> &" to "Box<const int *> &",
                "Box<const int *const *> &" to "Box<int *const> &",
                "Row *" to "const Row *",
                "const Row *" to "Row *"
            ),
            dropped
        )
        assertEquals(List(pairs.size - dropped.size) { 2 }, out.results)
    }

    @Test
    fun a_specialization_of_an_operator_is_called() {
        val out = generate(
            "namespace p { struct S { int m; };\n" +
                "template <typename T> bool operator<(const S &a, T b) { return false; }\n" +
                "template <> inline bool operator< <int>(const S &a, int b) { return true; }\n" +
                "inline bool operator<(const S &a, int b) { return false; } }",
            call = "new int, 0"
        )
        assertEquals(listOf(0, 1), out.results)
        assertTrue("p::operator< <int>(" in out.wrapper, out.wrapper)
    }

    // A mapping edits a clone of the resolved function.
    @Test
    fun a_copy_of_a_resolved_specialization_keeps_its_arguments() {
        val method = ResolvedMethod(
            "f",
            ResolvedType.STRING,
            MethodType.STATIC,
            "p_f",
            null,
            emptyList(),
            ReturnStyle.RETURN,
            false,
            "p"
        ).also { it.templateArguments = "<int>" }
        assertEquals("<int>", (method.clone() as ResolvedMethod).templateArguments)
    }

    // Any wrapper for these would fail to compile, or call another function.
    @Test
    fun a_specialization_no_call_can_pick_is_ledgered() {
        val written = "the wrapper has no way to write one of its template arguments"
        val picked = "no call can pick it"
        val primary = "template <typename T> int f(int x) { return 1; }"
        for ((header, reason) in listOf(
            "struct { int m; } object; $primary\n" +
                "template <> inline int f<decltype(object)>(int x) { return 2; }" to written,
            "inline auto local() { struct L { }; return L(); } $primary\n" +
                "template <> inline int f<decltype(local())>(int x) { return 2; }" to written,
            "class C { struct P { }; }; $primary\n" +
                "template <> inline int f<C::P>(int x) { return 2; }" to written,
            "template <typename... T> int f(T... x) { return 1; }\n" +
                "template <> inline int f<int>(int x) { return 2; }\n" +
                "template <typename T> int f(T x) { return 3; }" to picked,
            "template <typename T> int f(T x) { return 1; }\n" +
                "template <> inline int f<int>(int x) { return 2; }\n" +
                "template <typename T> int f(const T &x) { return 3; }" to picked,
            "template <int N, typename T> struct Deep { enum { v = Deep<N - 1, T>::v }; };\n" +
                "template <typename T> struct Deep<0, T> { enum { v = 0 }; };\n" +
                "template <typename T> int f(T x) { return 1; }\n" +
                "template <> inline int f<int>(int x) { return 2; }\n" +
                "template <typename T, int = Deep<240, T>::v> int f(T x, ...) { return 3; }" to
                "whether a call can pick it is not known",
            // Its name alone picks it only while the better template's return type is cut.
            "template <int N> struct R { typedef typename R<N - 1>::type type; };\n" +
                "template <> struct R<0> { typedef int type; };\n" +
                "template <typename T> int f(T x) { return 1; }\n" +
                "template <> inline int f<int *>(int *x) { return 2; }\n" +
                "template <typename T> typename R<sizeof(T) * 60>::type f(T *x) { return 3; }" to
                "whether a call can pick it is not known",
            // The wrapper leaves out `y`, which does not bind.
            "template <typename T> int f(T x, int C::*y = nullptr) { return 1; }\n" +
                "template <> inline int f<int>(int x, int C::*y) { return 2; }\n" +
                "template <typename T> int f(T x) { return 3; }" to
                "the wrapper leaves out its arguments from `y` on, which do not bind, and that " +
                "call is not known to pick it",
            // Beside this, `p::Hidden` does not name the one in the anonymous namespace.
            "namespace { struct Hidden { }; } $primary\n" +
                "template <> inline int f<Hidden>(int x) { return 2; }\n" +
                "struct Hidden { };" to written,
            // The wrapper's own pointer is not const.
            "template <typename T> int f(const T &x) { return 1; }\n" +
                "template <> inline int f<int *>(int *const &x) { return 2; }\n" +
                "template <typename T> int f(T &x) { return 3; }" to picked,
            // Nor is a variable volatile.
            "template <typename T> int f(int *x) { return 1; }\n" +
                "template <typename T> int f(volatile int *x) { return 1; }\n" +
                "template <> inline int f<char>(volatile int *x) { return 2; }" to picked,
            "template <typename T> int f(volatile T x) { return 1; }\n" +
                "template <> inline int f<int>(volatile int x) { return 2; }\n" +
                "template <typename T> int f(const T &x) { return 3; }" to picked,
            // Nor is the view it makes of a string.
            "} namespace llvm { struct StringRef { StringRef(const char *); }; } namespace p {\n" +
                "template <typename T> int f(const T &x) { return 1; }\ntemplate <> inline int " +
                "f<llvm::StringRef>(const llvm::StringRef &x) { return 2; }\n" +
                "template <typename T> int f(T &x) { return 3; }" to picked
        )) {
            val out =
                generate("class C;\nnamespace p { $header\ninline int f(int x) { return 9; } }")
            assertEquals(listOf("f(x: Int)"), out.signatures, header)
            assertEquals(1, out.index.split(reason).size - 1, out.index)
        }
    }

    @Test
    fun the_binding_has_the_defaults_and_names_of_every_declaration() {
        assertBinds(
            "namespace p { int f(int x, int y); int f(int, int y = 7); int f(int x = 3, int); }" to
                listOf("f(x: Int = 3, y: Int = 7)"),
            "namespace p { int f(int x = 3); int f(int); }" to listOf("f(x: Int = 3)"),
            // Position 0 may not take the name `x` that the last declaration gives position 1.
            "namespace p { int f(int x, int); int f(int, int x); }" to
                listOf("f(_arg_0: Int, x: Int)")
        )
    }

    // A function pointer binds only through its typedef, whichever declaration has it.
    @Test
    fun a_declaration_that_binds_wins_over_a_later_one_that_does_not() {
        val typed = "int f(int x, Cb cb);"
        val bare = "int f(int x, int (*cb)(int));"
        val signatures = listOf(typed + bare, bare + typed).map {
            generate("namespace p { typedef int (*Cb)(int); $it }").signatures.single()
        }
        assertEquals(listOf(true, true), signatures.map { it.startsWith("f(x: Int, cb: ") })
    }

    // Clang makes one function of an `extern "C"` one's declarations in every namespace, but
    // `p::f` and `p::q::f` are two names a caller uses. Each keeps its own declarations.
    @Test
    fun a_c_function_binds_in_each_namespace_that_declares_it() {
        val declared =
            "namespace p { namespace q { } }\nextern \"C\" { namespace p { int f(int x); " +
                "namespace q { int f(int); } } }"
        assertBinds(
            declared to listOf("f(x: Int)", "f(_arg_0: Int)"),
            "$declared\ninline int p::f(int y) { return y; }" to
                listOf("f(y: Int)", "f(_arg_0: Int)")
        )
    }

    // An instantiation re-resolves the functions already bound, and its copy is the one written.
    @Test
    fun an_instantiation_keeps_the_declaration_that_won() {
        val out = generate(
            "namespace p { template <typename T> struct Box { T v; };\n" +
                "int f(int x, int y); int f(int x, int y = 7); }",
            forced = "p::Box"
        )
        assertEquals(listOf("f(x: Int, y: Int = 7)"), out.signatures)
    }

    // A direct child of a linkage block does not bind. It may not cost the function a
    // declaration that does.
    @Test
    fun a_declaration_that_does_not_bind_hides_none_that_does() {
        val linkage = "extern \"C\" { int f(int x); }"
        assertBinds(
            "namespace p { $linkage int f(int x); }" to listOf("f(x: Int)"),
            "namespace p { $linkage }\ninline int p::f(int x) { return x; }\n" +
                "namespace p { int f(int x); }" to listOf("f(x: Int)")
        )
    }

    @Test
    fun an_out_of_line_definition_binds_in_the_function_s_own_namespace() {
        assertBinds(
            "namespace p { namespace q { int f(int x); }\n" +
                "inline int q::f(int y) { return y; } }" to listOf("f(y: Int)")
        )
    }

    // #483: a function first declared directly in a linkage block, or as a template, has no
    // element for its definition to join.
    @Test
    fun a_definition_whose_first_declaration_does_not_bind_binds_in_its_own_namespace() {
        val linkage = "namespace q { extern \"C\" { int f(int x); } }"
        val template = "namespace q { template <typename T> T f(T x) { return x; } }"
        for ((header, signature) in listOf(
            "namespace p { $linkage inline int q::f(int y) { return y; } }" to "f(y: Int)",
            "namespace p { $linkage }\ninline int p::q::f(int y) { return y; }" to "f(y: Int)",
            "namespace p { $template template <> inline int q::f<int>(int x) { return 2; } }" to
                "f(x: Int)",
            "namespace p { $template }\ntemplate <> inline int p::q::f<int>(int x) { return 2; }" to
                "f(x: Int)"
        )) {
            val out = generate(header)
            assertEquals(listOf(signature), out.signatures, header)
            assertTrue("p::q::f(" in out.wrapper, out.wrapper)
            assertTrue("\"drops\": []" in out.index, out.index)
        }
    }

    @Test
    fun a_definition_joins_only_the_c_function_of_its_own_namespace() {
        val declared = "extern \"C\" { namespace p { int f(int x); } }\n" +
            "namespace p { namespace q { extern \"C\" { int f(int x); } } }\n"
        assertBinds(
            "namespace p { }\n${declared}namespace p { inline int q::f(int y) { return y; } }" to
                listOf("f(x: Int)", "f(y: Int)"),
            "namespace p { }\n${declared}inline int p::q::f(int y) { return y; }" to
                listOf("f(x: Int)", "f(y: Int)")
        )
    }

    // An ordinary function of an inline namespace binds there, not in the enclosing one.
    @Test
    fun a_definition_binds_in_its_inline_namespace() {
        for (first in listOf("int f(int x);", "extern \"C\" { int f(int x); }")) {
            for (name in listOf("v1::f", "f")) {
                val header = "namespace p { inline namespace v1 { $first } }\n" +
                    "inline int p::$name(int y) { return y; }"
                val out = generate(header)
                assertEquals(listOf("f(y: Int)"), out.signatures, header)
                assertTrue("p::v1::f(" in out.wrapper, out.wrapper)
            }
        }
    }

    // `p::q::f` names each of these, but no q here is in the bindings.
    @Test
    fun a_definition_whose_namespace_does_not_bind_is_ledgered_once() {
        val definition = "inline int q::f(int y) { return y; }"
        val specialization = "template <> inline int q::f<int>(int x)"
        for ((header, symbol) in listOf(
            "namespace p { namespace { namespace q { int f(int x); } } $definition }" to
                "p::(anonymous namespace)::q::f",
            "namespace p { namespace { namespace q { int f(int x); } } }\n" +
                "inline int p::q::f(int y) { return y; }" to "p::(anonymous namespace)::q::f",
            "namespace p { extern \"C++\" { namespace q { extern \"C\" { int f(int x); } } }\n" +
                "$definition }" to "p::q::f",
            "namespace p { namespace { namespace q { template <typename T> T f(T x); } }\n" +
                "$specialization; $specialization { return 2; } }" to
                "p::(anonymous namespace)::q::f"
        )) {
            val out = generate(header)
            assertEquals(emptyList(), out.signatures, header)
            assertEquals(1, out.index.split("its namespace is not bound").size - 1, out.index)
            assertTrue("\"$symbol" in out.index, out.index)
        }
    }

    // Clang calls a specialization out of line when its primary template's definition is, though
    // it is written in its own scope. A global one has no namespace to be missing.
    @Test
    fun a_specialization_of_a_template_defined_out_of_line_is_not_ledgered() {
        val friend = "struct M { int v; template <typename T> friend T g(T x) { return x; } };"
        val qualified = "template <typename T> T g(T x);\n" +
            "extern \"C++\" { template <typename T> T (::g)(T x) { return x; } }"
        val specialization = "template <> inline int g<int>(int x) { return 2 * x; }"
        val bound = "namespace p { inline int f(int x) { return x; } }"
        assertBinds(
            "$friend\n$specialization\n$bound" to listOf("f(x: Int)"),
            "$qualified\n$specialization\n$bound" to listOf("f(x: Int)"),
            "namespace p { template <typename T> T f(T x);\n${friend.replace(" g(", " f(")}\n" +
                "${specialization.replace("g<", "f<")} }" to listOf("f(x: Int)")
        )
    }

    // The namespace may be attached only by a block after the definition.
    @Test
    fun a_definition_binds_in_a_namespace_that_a_later_block_attaches() {
        assertBinds(
            "extern \"C++\" { namespace p { extern \"C\" { int f(int x); } } }\n" +
                "inline int p::f(int y) { return y; }\nnamespace p { }" to listOf("f(y: Int)")
        )
    }
}
