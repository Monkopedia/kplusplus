import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.memScoped
import root.DefaultArgs

// DA-variadic, pinned (#386): C variadic `sumN(int count, ...)` is wrapped with the `...`
// dropped, as `sumN(count: Int)`, so no extra argument can reach C++.
//
// A test of the dropped binding cannot see the limitation lift: `sumN(0)` returns 0 either way.
// So this asserts the limitation itself. Inside `with(DefaultArgs)`, `sumN(3, 1, 2, 3)` resolves
// to a binding member before it reaches a top-level function. Today no member takes the extra
// arguments, so the call falls through to the probe below. Once krapper forwards variadics, the
// member takes the call, returns 6, and this test fails: re-status the row then.
private const val PROBE = Int.MIN_VALUE

@Suppress("UNUSED_PARAMETER")
private fun sumN(count: Int, vararg rest: Int): Int = PROBE

class DaVariadicPinnedTest {
    // In `memScoped`: a lift whose marshalling allocates takes `context(scope: MemScope)`, and
    // outside a scope that member could not take the call.
    @Test fun extra_args_do_not_reach_the_binding() = memScoped {
        with(DefaultArgs) {
            assertEquals(PROBE, sumN(3, 1, 2, 3), "sumN now forwards variadic arguments")
        }
    }
}
