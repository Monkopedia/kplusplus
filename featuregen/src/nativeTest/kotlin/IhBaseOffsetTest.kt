import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.memScoped
import offt.VecLeaf
import offt.readFree
import root.OffAfterPrivate
import root.OffAlike
import root.OffBeforePoly
import root.OffDiamond
import root.OffKeeps
import root.OffLeaf
import root.OffLosesLeaf
import root.OffLosesPrivate
import root.OffOverT
import root.OffP
import root.OffPApi
import root.OffPoly
import root.OffPolyApi
import root.OffProbe
import root.OffSecond
import root.OffTwice
import root.OffViaT
import root.OffVirtual
import root.OffVirtualLeaf
import root.OffVirtualPoly
import root.OffVtable
import root.OffVtableApi
import root.Point

// IH-base-method / IH-upcast (#520): a base that is not at offset 0 inside the derived object.
// Every route to it, flattened member, operator, base-typed argument and base interface, must use
// the base's own address: the derived object's reads the vtable pointer or a neighbour instead,
// and a write there corrupts the object.
class IhBaseOffsetTest {
    /**
     * The inherited surface of one derived class, whose members are inline and so share no type.
     * [intact] reads what a misplaced write would hit: a virtual call and the class's own fields.
     */
    private class Row(
        val derived: OffPApi,
        val base: OffP,
        val getField: () -> Int,
        val setField: (Int) -> Unit,
        val getA: () -> Int,
        val setA: (Int) -> Unit,
        val intact: () -> List<Int>
    )

    context(scope: MemScope)
    private fun check(row: Row) = with(OffProbe) {
        val derived = row.derived
        val intact = row.intact()
        // Each write goes through one route and is read back through every other.
        val writes = listOf<(Int) -> Unit>(
            row.setField,
            row.setA,
            { row.base.a = it },
            { write(derived, it) },
            { writeRef(derived, it) },
            { writeThrough(derived, it) },
            { write(same(derived), it) }
        )
        writes.forEachIndexed { i, write ->
            val v = 42 + i
            write(v)
            assertEquals(v, row.base.a, "write $i, through asOffP()")
            assertEquals(v, row.getField(), "write $i, field")
            assertEquals(v, row.getA(), "write $i, method")
            assertEquals(v, read(derived), "write $i, const P *")
            assertEquals(v, readRef(derived), "write $i, const P &")
            assertEquals(v, readValue(derived), "write $i, P by value")
            assertEquals(v, readFree(derived), "write $i, free function")
            assertEquals(v, OffProbe().readMember(derived), "write $i, member function")
            assertEquals(v, same(derived)!!.let { read(it) }, "write $i, returned P *")
            assertEquals(intact, row.intact(), "write $i corrupted the derived object")
        }
        assertNotEquals(row.base.ptr, derived.ptr, "the base is meant to be displaced")
    }

    // Generic code that knows only the interface.
    private fun <T : OffPApi> writeThrough(p: T, v: Int) = with(OffProbe) { write(p, v) }

    @Test fun derived_adds_the_vtable() = memScoped {
        val d = with(OffVtable) { OffVtable() }
        check(
            Row(d, d.asOffP(), { d.a }, { d.a = it }, { d.getA() }, { d.setA(it) }) {
                listOf(d.vid(), d.own)
            }
        )
        assertEquals(listOf(71, 5), listOf(d.vid(), d.own))
    }

    @Test fun virtual_base_with_data() = memScoped {
        val d = with(OffVirtual) { OffVirtual() }
        val base = with(OffProbe) { virtualBase(d) } as OffP
        check(
            Row(d, base, { d.a }, { d.a = it }, { d.getA() }, { d.setA(it) }) {
                listOf(d.vid(), d.own)
            }
        )
        assertEquals(listOf(72, 5), listOf(d.vid(), d.own))
    }

    @Test fun plain_base_before_a_polymorphic_one() = memScoped {
        val d = with(OffBeforePoly) { OffBeforePoly() }
        check(
            Row(d, d.asOffP(), { d.a }, { d.a = it }, { d.getA() }, { d.setA(it) }) {
                listOf(d.vid(), d.own, d.asOffPoly().vid(), d.asOffPoly().p)
            }
        )
        assertEquals(listOf(74, 5, 74), listOf(d.vid(), d.own, d.asOffPoly().vid()))
    }

    @Test fun public_base_after_a_private_one() = memScoped {
        val d = with(OffAfterPrivate) { OffAfterPrivate() }
        check(
            Row(d, d.asOffP(), { d.a }, { d.a = it }, { d.getA() }, { d.setA(it) }) {
                listOf(d.hiddenSeen(), d.own)
            }
        )
        assertEquals(listOf(13, 5), listOf(d.hiddenSeen(), d.own))
    }

    @Test fun chain_displaced_below_the_top() = memScoped {
        val d = with(OffLeaf) { OffLeaf() }
        check(
            Row(d, d.asOffP(), { d.a }, { d.a = it }, { d.getA() }, { d.setA(it) }) {
                listOf(d.vid(), d.own, d.leaf)
            }
        )
        assertEquals(listOf(75, 5, 6), listOf(d.vid(), d.own, d.leaf))
        // A grandparent reached from the parent's interface.
        val parent: OffVtableApi = d
        with(OffProbe) {
            write(parent, 8)
            assertEquals(805, readVtable(parent))
        }
    }

    @Test fun chain_displaced_at_both_levels() = memScoped {
        val d = with(OffTwice) { OffTwice() }
        check(
            Row(d, d.asOffP(), { d.a }, { d.a = it }, { d.getA() }, { d.setA(it) }) {
                listOf(d.vid(), d.own, d.hiddenSeen(), d.leaf)
            }
        )
        d.own = 55
        assertEquals(listOf(76, 55, 13, 6), listOf(d.vid(), d.own, d.hiddenSeen(), d.leaf))
        assertEquals(55, d.asOffAfterPrivate().own)
    }

    @Test fun chain_over_a_virtual_base() = memScoped {
        val d = with(OffVirtualLeaf) { OffVirtualLeaf() }
        val base = with(OffProbe) { virtualBase(d.asOffVirtual()) } as OffP
        check(
            Row(d, base, { d.a }, { d.a = it }, { d.getA() }, { d.setA(it) }) {
                listOf(d.vid(), d.own, d.leaf0())
            }
        )
        assertEquals(listOf(77, 5, 6), listOf(d.vid(), d.own, d.leaf0()))
    }

    @Test fun through_a_second_base() = memScoped {
        val d = with(OffSecond) { OffSecond() }
        val second = d.asOffVtable()
        check(
            Row(
                second,
                d.asOffP(),
                { second.a },
                { second.a = it },
                { second.getA() },
                { second.setA(it) }
            ) {
                listOf(d.vid(), second.vid(), second.own, d.p, d.leaf)
            }
        )
        assertEquals(
            listOf(78, 78, 5, 3, 6),
            listOf(d.vid(), second.vid(), second.own, d.p, d.leaf)
        )
    }

    @Test fun through_a_template_specialization() = memScoped {
        val d = with(OffViaT) { OffViaT() }
        check(
            Row(d, d.asOffP(), { d.a }, { d.a = it }, { d.getA() }, { d.setA(it) }) {
                listOf(d.vid(), d.t, d.own)
            }
        )
        assertEquals(listOf(79, 4, 5), listOf(d.vid(), d.t, d.own))
    }

    @Test fun a_template_specialization_itself() = memScoped {
        val d = with(OffOverT) { OffOverT() }
        with(OffProbe) {
            d.t = 41
            assertEquals(listOf(41, 41), listOf(d.plainT(), readT(d)))
            d.setPlainT(42)
            assertEquals(listOf(42, 42), listOf(d.t, readT(d)))
            writeT(d, 43)
            assertEquals(listOf(43, 43), listOf(d.t, d.plainT()))
        }
        assertEquals(listOf(80, 5), listOf(d.vid(), d.own))
    }

    // The base is polymorphic, so its methods are on its interface.
    @Test fun virtual_base_through_its_interface() = memScoped {
        val d = with(OffVirtualPoly) { OffVirtualPoly() }
        val api: OffPolyApi = d
        api.setP(42)
        assertEquals(listOf(42, 42, 42), listOf(api.getP(), d.p, d.getP()))
        d.p = 43
        assertEquals(listOf(43, 73, 73), listOf(api.getP(), api.vid(), d.vid()))
        with(OffProbe) {
            assertEquals(43, readPoly(api))
            assertEquals(73, vidPoly(d))
        }
        assertEquals(5, d.own)
    }

    @Test fun inherited_operators_and_by_value_fields() = memScoped {
        val d = with(OffVtable) { OffVtable() }
        d.a = 10
        assertEquals(13, d + 3)
        assertEquals(20, d[2])
        assertEquals(10.0, d.toDouble())
        d.plusEquals(5)
        assertEquals(15, d.asOffP().a)
        assertEquals(15, d.postIncrement())
        assertEquals(16, d.asOffP().a)
        val other = with(OffP) { OffP() }
        other.a = 16
        assertTrue(d.valueEquals(other))
        d._at(with(Point) { Point__int_int(3, 4) })
        assertEquals(listOf(3, 4), d.asOffP().where().let { listOf(it.x, it.y) })
        assertEquals(listOf(3, 4), d.at()!!.let { listOf(it.x, it.y) })
        // A callback method takes another path to the C call.
        assertEquals(17, d.applyA { it + 1 })
        assertEquals(listOf(71, 5), listOf(d.vid(), d.own))
    }

    @Test fun constructor_and_callback_arguments() = memScoped {
        val d = with(OffVirtual) { OffVirtual() }
        d.a = 42
        with(OffProbe) {
            assertEquals((virtualBase(d) as OffP).ptr, d.asOffP().ptr)
            assertEquals(42, OffProbe__const_OffP(d.asOffP()).seen)
            assertEquals(43, apply({ it + 1 }, d))
        }
    }

    // A null pointer stays null: it has no base subobject, and no address to add an offset to.
    @Test fun null_stays_null() = memScoped {
        val none: OffVirtual? = null
        with(OffProbe) {
            assertEquals(-1, read(none))
            assertEquals(-1, read(null as OffVtable?))
            assertEquals(-1, readVtable(null as OffLeaf?))
            assertNull(same(none))
        }
    }

    // A hand-written implementor gives its `ptr` only; the bases' addresses follow from it.
    @Test fun a_hand_written_implementor() = memScoped {
        val d = with(OffVtable) { OffVtable() }
        val borrowed = object : OffVtableApi {
            override val ptr = d.ptr
            override fun vid(): Int = 0
        }
        with(OffProbe) {
            write(borrowed, 42)
            assertEquals(4205, readVtable(borrowed))
        }
        assertEquals(listOf(42, 71), listOf(d.a, d.vid()))
    }

    // `ptr` stays the object's own address, which is what deletes it.
    @Test fun a_delete_gets_the_objects_own_address() = with(OffVtable) {
        memScoped { OffVtable().own = 55 }
        assertEquals(55, destroyedOwn())
        (make(56) as OffVtable).dispose()
        assertEquals(56, destroyedOwn())
    }

    @Test fun names_that_read_alike() = memScoped {
        val v = with(VecLeaf) { VecLeaf() }
        v.t = 11
        v.q = 12
        assertEquals(listOf(11, 12, 5), listOf(v.t, v.q, v.own))
        assertEquals(listOf(11, 12), listOf(v.asVec__Int().t, v.asVec_int().q))
        val d = with(OffAlike) { OffAlike() }
        d.setP(21)
        d.y = 22
        d.asOff_B().x = 23
        d.asOff_B().a = 24
        assertEquals(
            listOf(21, 22, 23, 24, 5),
            listOf(d.p, d.y, d.asB().asOff_B().x, d.asOff_B().a, d.own)
        )
        // `off_B` and `off::B` hold their OffP at different offsets.
        assertEquals(listOf(24, 24), listOf(d.asOff_B().asOffP().a, d.asB().asOffP().a))
    }

    @Test fun a_refused_cast_leaves_the_first_base() = memScoped {
        val d = with(OffKeeps) { OffKeeps() }
        d.setP(21)
        d.own = 22
        assertEquals(listOf(21, 21, 22, 81), listOf(d.p, d.getP(), d.own, d.vid()))
        // The other OffP, which no ambiguity hides from here.
        val repeat = d.asOffBeyond().asOffRepeat()
        repeat.setA(23)
        assertEquals(listOf(23, 9, 8), listOf(repeat.a, repeat.getR(), d.asOffBeyond().b))
        val p: OffPolyApi = d
        assertEquals(81, p.vid())
        assertEquals(listOf(21, 22), listOf(d.p, d.own))
    }

    @Test fun a_repeated_base_is_the_one_in_the_first_base() = memScoped {
        val d = with(OffDiamond) { OffDiamond() }
        check(
            Row(
                d,
                d.asOffVtable().asOffP(),
                { d.a },
                { d.a = it },
                { d.getA() },
                { d.setA(it) }
            ) { listOf(d.vid(), d.own, d.own2, d.asOffOther().o, d.asOffOther().a) }
        )
        assertEquals(
            listOf(82, 5, 4, 7, 6),
            listOf(d.vid(), d.own, d.own2, d.asOffOther().o, d.asOffOther().a)
        )
    }

    @Test fun a_refused_first_base_leaves_the_class() = memScoped {
        val hidden = with(OffLosesPrivate) { OffLosesPrivate() }
        hidden.own = 31
        assertEquals(listOf(31, 83), listOf(hidden.own, hidden.vid()))
        assertTrue((hidden as Any) !is OffPApi)
        val leaf = with(OffLosesLeaf) { OffLosesLeaf() }
        leaf.own = 32
        leaf.leaf = 33
        leaf.asOffLosesBeyond().asOffBeyond().b = 34
        assertEquals(
            listOf(32, 33, 34, 85),
            listOf(leaf.own, leaf.leaf, leaf.asOffLosesBeyond().asOffBeyond().b, leaf.vid())
        )
    }
}
