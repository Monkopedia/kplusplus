import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.cinterop.CValuesRef
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import platform.posix.size_t
import root.DefaultArgs
import std.Initializer_list__Int

// DA-initlist, pinned (#386): `std::initializer_list<int>` wraps as `Initializer_list__Int`, but
// the binding has only an empty constructor and `size()`. Kotlin cannot populate a list, so
// `sumIlist` only ever sees an empty one.
//
// Each test asserts that one way of populating a list does not exist. A call resolves to a member
// of the `with` receiver before it reaches a top-level function, so each call below falls
// through to its probe only while the binding lacks that member. If krapper adds it, the member
// takes the call, the probe's sentinel is not returned, and the test fails: re-status the row
// then. The calls run in `memScoped`, since the generator gives anything that allocates a
// `context(scope: MemScope)` parameter. Each probe guesses the shape of the lift; a lift of
// another shape passes them by.
private const val PROBE = Int.MIN_VALUE

// libstdc++'s only element-taking constructor is the private `initializer_list(const_iterator,
// size_type)`. The class already has a default constructor, so the generator would name a bound
// one by its parameter types (constructorFactoryName), as with `Basic_string__Char__const_char_P_size_t`.
@Suppress("UNUSED_PARAMETER", "FunctionName")
private fun Initializer_list__Int__const_int_P_size_t(
    a: CValuesRef<IntVar>?,
    l: size_t
): Initializer_list__Int? = null

@Suppress("UNUSED_PARAMETER")
private fun sumIlist(vals: List<Int>): Int = PROBE

class DaInitlistPinnedTest {
    @Test fun a_list_cannot_be_built_from_elements() = memScoped {
        val elems = allocArray<IntVar>(3)
        assertNull(
            with(Initializer_list__Int) { Initializer_list__Int__const_int_P_size_t(elems, 3uL) },
            "Initializer_list__Int can now be built from elements"
        )
    }

    @Test fun sum_ilist_does_not_take_a_kotlin_list() = memScoped {
        with(DefaultArgs) {
            assertEquals(PROBE, sumIlist(listOf(1, 2, 3)), "sumIlist now takes a Kotlin list")
        }
    }

    // What the binding can do: an empty list, which sums to 0.
    @Test fun the_only_list_is_empty() = memScoped {
        val il = with(Initializer_list__Int) { Initializer_list__Int() }
        assertEquals(0uL, il.size())
        assertEquals(0, with(DefaultArgs) { sumIlist(il) })
    }
}
