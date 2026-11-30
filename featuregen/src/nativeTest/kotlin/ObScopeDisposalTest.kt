import kotlin.experimental.ExperimentalNativeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.memScoped
import root.Tracked

// #355: a by-value return is deleted when the caller's scope closes. Kotlin/Native runs a
// scope's defers as a chain, each calling the one registered before it, so one defer per
// returned object made closing the scope recurse once per object: a loop over by-value returns
// in one scope overflowed the stack. The binding's deletes now share one defer per scope.
class ObScopeDisposalTest {

    // The frame depth of a defer registered before [count] by-value returns: the scope runs it
    // last, so everything the returns registered unwinds above it.
    @OptIn(ExperimentalNativeApi::class)
    private fun cleanupDepth(count: Int): Int {
        var depth = 0
        memScoped {
            defer { depth = Throwable().getStackTrace().size }
            repeat(count) { Tracked.byValue(it) }
        }
        return depth
    }

    @Test fun closing_a_scope_does_not_recurse_per_returned_object() {
        assertEquals(cleanupDepth(1), cleanupDepth(1_000))
    }

    // The issue's acceptance bar: 100k in one scope close under the default 8 MB stack on a
    // debug binary, each destroyed once, in reverse order (the first one returned goes last).
    @Test fun a_scope_of_100k_returned_objects_closes() {
        val count = 100_000
        Tracked.resetDestroyed()
        memScoped {
            repeat(count) { Tracked.byValue(it) }
            assertEquals(0, Tracked.destroyedCount(), "deleted before the scope closed")
        }
        assertEquals(count, Tracked.destroyedCount())
        assertEquals(0, Tracked.lastDestroyedId())
    }
}
