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

import com.monkopedia.krapper.DefaultFilter
import com.monkopedia.krapper.ErrorPolicy
import com.monkopedia.krapper.IndexRequest
import com.monkopedia.krapper.KrapperConfig
import com.monkopedia.krapper.ReferencePolicy
import com.monkopedia.krapper.generator.codegen.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * #508: the interface of a base declared a method naming a base with the class (`B?`), where the
 * classes implementing it name the interface (`BApi?`). Each case compiles the generated Kotlin
 * beside a `use` of it, which calls through the interfaces.
 */
class BaseInterfaceTypesTest {

    /** The generated Kotlin of [header], by file name, once it compiled together with [use]. */
    private fun compile(header: String, use: String): Map<String, String> = runBlocking {
        val dir = File.createTempDir("krapper_base_interface_types")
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
                    referencePolicy = ReferencePolicy.INCLUDE_MISSING,
                    debug = false
                )
            )
            val indexed = service.index(IndexRequest(listOf(headerFile.path), emptyList()))
            indexed.filterAndResolve(DefaultFilter)
            indexed.writeTo(out.path)
            val src = File(out, "src")
            val generated = src.listFiles().associate { it.name to it.readText() }
            File(src, "Use.kt").writeText("import root.*\n$use\n")
            assertKotlinCompiles(out, "P")
            generated
        } finally {
            dir.rmR()
        }
    }

    private fun Map<String, String>.assertIn(file: String, vararg expected: String) {
        val text = getValue(file)
        for (line in expected) assertTrue(line in text, "no `$line` in:\n$text")
    }

    @Test
    fun a_virtual_returns_its_own_class() {
        val out = compile(
            "struct B { virtual B *me(int x) { return this; }\n" +
                "  virtual B *clone() const { return new B(*this); } virtual ~B() {} };\n" +
                "struct D : B { B *clone() const override { return new D(*this); } };",
            "fun use(b: BApi, d: D): BApi? { d.me(1)?.clone(); return b.me(1)?.clone() }"
        )
        out.assertIn("root_BApi.kt", "fun me(x: kotlin.Int): root.BApi?", "fun clone(): root.BApi?")
        out.assertIn("root_D.kt", "B_me(ptr_as_B, x)", "D_clone(ptr)")
    }

    @Test
    fun a_virtual_takes_a_base() {
        // `X` and `Y` name each other, so neither interface can be rendered first.
        compile(
            "struct Y;\n" +
                "struct X { virtual bool same(const X &o) const { return &o == this; }\n" +
                "  virtual void set(Y *y) {} virtual ~X() {} };\n" +
                "struct Y { virtual X &get(X &x) { return x; } virtual ~Y() {} };\n" +
                "struct X1 : X { bool same(const X &o) const override { return true; } };\n" +
                "struct Y1 : Y { X &get(X &x) override { return x; } };",
            "fun use(x: XApi, y: YApi, x1: X1, y1: Y1) {\n" +
                "    x.same(x1); x1.same(x); x.set(y1); x1.set(y); y1.get(y.get(x1)!!)\n" +
                "}"
        )
    }

    @Test
    fun a_virtual_passes_a_base_by_value() {
        compile(
            "struct B { B() {} B(const B &o) {} virtual B copy() const { return *this; }\n" +
                "  virtual int eat(B o) { return 1; } virtual ~B() {} };\n" +
                "struct D : B { B copy() const override { return *this; }\n" +
                "  int eat(B o) override { return 2; } };",
            "context(scope: kotlinx.cinterop.MemScope)\n" +
                "fun use(b: BApi, d: D): Int = b.eat(d.copy()) + d.eat(b.copy())"
        )
    }

    @Test
    fun an_override_returns_a_derived_class() {
        val out = compile(
            "struct Shape { virtual Shape *clone() const { return new Shape(*this); }\n" +
                "  virtual ~Shape() {} };\n" +
                "struct Sq : Shape { Sq *clone() const override { return new Sq(*this); } };",
            "fun use(s: ShapeApi, q: Sq): Sq? { s.clone()?.clone(); return q.clone() }"
        )
        out.assertIn("root_Sq.kt", "override fun clone(): Sq?", "Sq_clone(ptr)")
    }

    @Test
    fun an_override_returns_a_derived_class_at_each_of_three_levels() {
        val out = compile(
            "struct A { virtual A *me(A *a) { return this; } virtual ~A() {} };\n" +
                "struct B : A { B *me(A *a) override { return this; }\n" +
                "  virtual int own(const A &a) { return 1; } };\n" +
                "struct C : B { C *me(A *a) override { return this; } };",
            "fun use(a: AApi, b: BApi, c: C): C? {\n" +
                "    val up: AApi = b\n" +
                "    val viaB: BApi? = b.me(up)\n" +
                "    viaB?.own(a)\n" +
                "    return c.me(viaB)\n" +
                "}"
        )
        out.assertIn(
            "root_BApi.kt",
            "interface BApi : root.AApi {",
            "override fun me(a: root.AApi?): root.BApi?",
            "    fun own("
        )
        out.assertIn("root_C.kt", "C_me(ptr,", "B_own(ptr_as_B,")
    }

    @Test
    fun a_template_facade_names_a_base() {
        compile(
            "struct Pt { virtual ~Pt() {} };\n" +
                "struct Pt2 : Pt {};\n" +
                "template<class T> struct Bx { T v; Pt *pt(Pt *o) { return o; } };\n" +
                "struct U { Bx<int> *a; Bx<double> *b; };",
            "fun <T> use(b: Bx<T>, p: Pt2): PtApi? = b.pt(b.pt(p))"
        )
    }

    @Test
    fun an_index_get_yields_the_concrete_element() {
        // `i` is no member of `ElApi`, so each of these compiled before and must still.
        compile(
            "struct El { int i; virtual ~El() {} };\n" +
                "struct El2 : El {};\n" +
                "struct C { virtual unsigned long size() const { return 0; }\n" +
                "  virtual El *get(unsigned long i) { return 0; } virtual ~C() {} };\n" +
                "struct C2 : C {};\n" +
                "template<class T> struct V { T v; unsigned long size() const { return 0; }\n" +
                "  El *get(unsigned long i) { return 0; } };\n" +
                "struct U { V<int> *a; V<double> *b; };",
            "fun <T> use(c: CApi, v: V<T>): Int = c.get(0uL)!!.i + v.get(0uL)!!.i"
        )
    }

    @Test
    fun an_index_get_overridden_by_one_that_is_none_names_the_interface() {
        // `C2` has no `size` of its own, so its `get` returns `ElApi?`.
        compile(
            "struct El { int i; virtual ~El() {} };\n" +
                "struct El2 : El {};\n" +
                "struct C { virtual unsigned long size() const { return 0; }\n" +
                "  virtual El *get(unsigned long i) { return 0; } virtual ~C() {} };\n" +
                "struct C2 : C { El *get(unsigned long i) override { return 0; } };",
            "fun use(c: CApi, c2: C2): ElApi? = c.get(0uL) ?: c2.get(0uL)"
        )
    }

    @Test
    fun a_facade_index_get_names_the_interface_when_one_instantiation_is_no_container() {
        // `V<double>` has no `size`, so its `get` returns `ElApi?`.
        compile(
            "struct El { int i; virtual ~El() {} };\n" +
                "struct El2 : El {};\n" +
                "template<class T> struct V { T v; int size() const { return 0; }\n" +
                "  El *get(int i) { return 0; } };\n" +
                "template<> struct V<double> { double v; El *get(int i) { return 0; } };\n" +
                "struct U { V<int> *a; V<double> *b; };",
            "fun <T> use(v: V<T>): ElApi? = v.get(0)"
        )
    }

    @Test
    fun an_index_get_overridden_by_a_covariant_one_names_the_interface() {
        // Both are index gets, but the class `El2` is no subtype of the class `El`.
        compile(
            "struct El { int i; virtual ~El() {} };\n" +
                "struct El2 : El { int j; };\n" +
                "struct C { virtual unsigned long size() const { return 0; }\n" +
                "  virtual El *get(unsigned long i) { return 0; } virtual ~C() {} };\n" +
                "struct C2 : C { unsigned long size() const override { return 0; }\n" +
                "  El2 *get(unsigned long i) override { return 0; } };\n" +
                "struct C3 : C2 {};",
            "fun use(c: CApi, c2: C2Api, c3: C3): Int {\n" +
                "    val el: ElApi? = c.get(0uL)\n" +
                "    return if (el == null) c2.get(0uL)!!.j else c3.get(0uL)!!.j\n" +
                "}"
        )
    }

    @Test
    fun each_of_three_interfaces_extends_the_nearest() {
        val out = compile(
            "struct A { virtual A *me() { return this; } virtual ~A() {} };\n" +
                "struct B : A { B *me() override { return this; } };\n" +
                "struct C : B { C *me() override { return this; } };\n" +
                "struct D : C { D *me() override { return this; } };",
            "fun use(c: CApi, d: D): D? {\n" +
                "    val b: BApi = c\n" +
                "    val viaB: BApi? = b.me()\n" +
                "    val viaC: CApi? = c.me()\n" +
                "    return if (viaB == viaC) null else d.me()\n" +
                "}"
        )
        out.assertIn("root_D.kt", "D_me(ptr)")
    }

    @Test
    fun a_diamond_extends_its_first_side() {
        val out = compile(
            "struct T { virtual T *me(T *o) { return o; } virtual ~T() {} };\n" +
                "struct L : virtual T { L *me(T *o) override { return this; } };\n" +
                "struct M : virtual T { M *me(T *o) override { return this; } };\n" +
                "struct N : L, M { N *me(T *o) override { return this; } };\n" +
                "struct N2 : N { N2 *me(T *o) override { return this; } };",
            "fun use(t: TApi, n: NApi, m: M, n2: N2): N2? {\n" +
                "    val l: LApi = n\n" +
                "    val viaL: LApi? = l.me(m.me(t))\n" +
                "    return n2.me(viaL)\n" +
                "}"
        )
        out.assertIn("root_N2.kt", "N2_me(ptr,")
    }

    @Test
    fun each_interface_casts_one_base_further() {
        // `a::B` and `b::B` share a Kotlin name, and the field `ptr_as_a_B` the name of a pointer.
        val out = compile(
            "namespace a { struct B { int x; virtual ~B() {} }; }\n" +
                "namespace b { struct B : virtual a::B { int ptr_as_a_B; }; }\n" +
                "struct D : b::B {};\n" +
                "struct S { static int f(const a::B *p) { return p->x; } };",
            "fun use(d: D): Int = S.f(d) + S.f(null) + d.x + d.asB().x"
        )
        out.assertIn("a_BApi.kt", "val ptr_as_a_B: COpaquePointer get() = ptr\n")
        out.assertIn(
            "b_BApi.kt",
            "val ptr_as_b_B: COpaquePointer get() = ptr\n",
            "override val ptr_as_a_B: COpaquePointer get() = b_B_as_a_B(ptr_as_b_B)!!"
        )
        out.assertIn("root_D.kt", "D_as_b_B(ptr)", "a_B_x_get(ptr_as_a_B)")
    }

    // `Vec<int>` and `Vec_int`, or `a::B` and `a_B`, read alike once their symbols are dropped.
    @Test
    fun the_pointers_of_one_chain_have_their_own_names() {
        compile(
            "template<class T> struct Vec { T t; virtual ~Vec() {} };\n" +
                "struct Vec_int : Vec<int> { int q; };\n" +
                "struct D : Vec_int { int d; };\n" +
                "struct a_B { int x; virtual ~a_B() {} };\n" +
                "namespace a { struct B : a_B { int y; }; }\n" +
                "struct E : a::B { int e; };\n" +
                "struct S { static int f(const Vec<int> *v, const a_B *b) { return 0; } };",
            "fun use(d: D, e: E): Int = S.f(d, e) + d.t + d.q + d.d + e.x + e.y + e.e"
        )
    }

    // `a_B` and `a::B` again, each now cast from and to, and a class whose name spells the infix.
    @Test
    fun the_cast_helpers_have_their_own_names() {
        val out = compile(
            "struct P { int p; virtual ~P() {} };\n" +
                "struct a_B : P { virtual int f() { return 0; } };\n" +
                "namespace a { struct B : P { virtual int g() { return 0; } }; }\n" +
                "struct X { virtual ~X() {} struct dyncast { virtual ~dyncast() {} }; };\n" +
                "struct Y : X::dyncast { int y; };\n" +
                "namespace dyncast { struct Y : X { int y; }; }",
            "fun use(l: A_B, r: a.B, p: P, x: X): Int =\n" +
                "    l.asP().p + r.asP().p + (p.asA_B()?.p ?: 0) + (p.asB()?.p ?: 0) +\n" +
                "        (x.asY()?.y ?: 0)"
        )
        // The second of a name was once defined as `_a_B_as_P`, while both classes called the first.
        out.assertIn("root_A_B.kt", "P(a_1B_as_P(ptr)!!)")
        out.assertIn("a_B.kt", "P(a_B_as_P(ptr)!!)")
        out.assertIn("root_X.kt", "X_0dyncast_dyncast_Y(ptr)")
        out.assertIn("x_Dyncast.kt", "X_dyncast_0dyncast_Y(ptr)")
    }

    // The methods' C functions are `d_as_t` and `d_dyncast_e`, as the casts' would be.
    @Test
    fun a_cast_helper_gives_way_to_a_method_of_its_name() {
        val out = compile(
            "struct t { int x; virtual ~t() {} };\n" +
                "struct d : virtual t { int as_t() const { return 1; }\n" +
                "  virtual int dyncast_e() const { return 2; } };\n" +
                "struct e : d {};",
            "fun use(v: D): Int = v.as_t() + v.dyncast_e() + v.asT().x + (v.asE()?.x ?: 0)"
        )
        out.assertIn("root_D.kt", "return T(_d_as_t(ptr)!!)", "(_d_dyncast_e(ptr) ?: return null)")
    }

    // The second of a name, here to a base of the same Kotlin name or beside an inherited method.
    @Test
    fun a_cast_gives_way_to_another_member_of_its_name() {
        compile(
            "namespace a { struct B { int x; virtual ~B() {} }; }\n" +
                "namespace b { struct B { int y; virtual ~B() {} }; }\n" +
                "struct T { int t; };\n" +
                "struct P { int asT() const { return 1; } };\n" +
                "struct D : P, a::B, virtual b::B, virtual T {};",
            "fun use(d: D): Int = d.asB().x + d._asB().y + d.asT() + d._asT().t"
        )
    }

    // `b_D.kt` imports `a.D` under an alias, which once renamed the cast in files after it.
    @Test
    fun a_cast_is_named_as_its_class_is_declared() {
        val out = compile(
            "struct P { int p; virtual ~P() {} };\n" +
                "namespace b { struct D; }\n" +
                "namespace a { struct D : P { b::D *other(); }; }\n" +
                "namespace b { struct D : virtual a::D { int own; }; }\n" +
                "struct Z : a::D {};",
            "fun use(d: b.D, z: Z): Int = d.asD().p + z.asD().p"
        )
        out.assertIn("b_D.kt", "import a.D as AD")
    }

    @Test
    fun a_virtual_base_has_an_upcast_and_no_downcast() {
        val out = compile(
            "struct V { int x; virtual ~V() {} };\n" +
                "struct D : virtual V { virtual int v() { return 0; } };\n" +
                "struct E : D {};",
            "fun use(d: D, e: E): Int = d.asV().x + e.asD().asV().x + (d.asE()?.x ?: 0)"
        )
        val text = out.values.joinToString("\n")
        assertTrue("V_dyncast_" !in text, text)
    }

    @Test
    fun a_class_with_two_bound_bases_extends_the_first() {
        val out = compile(
            "struct T { virtual T *me(T *o) { return o; } virtual ~T() {} };\n" +
                "struct Q { virtual Q *q(Q *o) { return o; } virtual ~Q() {} };\n" +
                "struct Q1 : Q {};\n" +
                "struct R : T, Q { R *me(T *o) override { return this; }\n" +
                "  Q *q(Q *o) override { return o; } };\n" +
                "struct R1 : R {};",
            "fun use(t: TApi, r: RApi, r1: R1, q1: Q1): RApi? {\n" +
                "    val up: TApi = r\n" +
                "    val viaQ: QApi? = r.q(r1.asQ()) ?: r1.q(q1)\n" +
                "    return if (viaQ == null) r.me(up.me(t)) else r1.me(r)\n" +
                "}"
        )
        out.assertIn("root_R1.kt", "R_me(ptr_as_R,", "R_q(ptr_as_R,")
    }
}
