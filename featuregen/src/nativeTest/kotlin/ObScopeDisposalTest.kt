import kotlin.experimental.ExperimentalNativeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlinx.cinterop.memScoped
import krapper.featuregen.internal.deferDispose
import root.Tracked

// #355: a by-value return is deleted when the caller's scope closes. Kotlin/Native runs a
// scope's defers as a chain, each calling the one registered before it, so one defer per
// returned object made closing the scope recurse once per object: a loop over by-value returns
// in one scope overflowed the stack. Consecutive deletes now share one link of that chain, so
// the depth stays flat while everything still unwinds in exact reverse order, as in C++.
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

    // A plain `defer` between generated objects runs exactly where C++ would run it: after the
    // objects declared below it and before those declared above it. Another bindings module's
    // deletes reach the chain the same way, as a link this module did not push.
    @Test fun a_defer_between_returned_objects_runs_in_declaration_order() {
        Tracked.resetDestroyed()
        var seen: Pair<Int, Int>? = null
        memScoped {
            Tracked.byValue(1)
            Tracked.byValue(2)
            defer { seen = Tracked.destroyedCount() to Tracked.lastDestroyedId() }
            Tracked.byValue(3)
        }
        assertEquals(1 to 3, seen, "the defer ran before or after the wrong objects")
        assertEquals(3, Tracked.destroyedCount())
        assertEquals(1, Tracked.lastDestroyedId())
    }

    // A throwing delete skips nothing: every delete and defer still runs, newest first, and the
    // first failure surfaces with the later ones suppressed onto it.
    @Test fun a_throwing_delete_runs_the_rest_and_rethrows_the_first() {
        val ran = mutableListOf<String>()
        val failure = assertFailsWith<IllegalStateException> {
            memScoped {
                deferDispose { ran += "a" }
                deferDispose { error("b") }
                defer { ran += "user" }
                deferDispose { error("c") }
                deferDispose { ran += "d" }
            }
        }
        assertEquals(listOf("d", "user", "a"), ran)
        assertEquals("c", failure.message)
        assertEquals(listOf("b"), failure.suppressedExceptions.map { it.message })
    }

    // The factory queues the delete only once construction returns: storage whose construction
    // failed is never destroyed (#390).
    @Test fun a_failed_construction_is_not_destroyed() {
        Tracked.resetDestroyed()
        assertFailsWith<IllegalStateException> {
            memScoped {
                Tracked.byValue(1)
                Tracked.Tracked_Emplace { error("construction failed") }
            }
        }
        assertEquals(1, Tracked.destroyedCount(), "the unconstructed storage was destroyed")
        assertEquals(1, Tracked.lastDestroyedId())
    }

    // As documented on deferDispose: a delete queued while the scope is closing never runs, the
    // same as a `defer` made then.
    @Test fun a_delete_queued_while_the_scope_closes_never_runs() {
        var ran = false
        memScoped {
            deferDispose { deferDispose { ran = true } }
        }
        assertFalse(ran)
    }
}
