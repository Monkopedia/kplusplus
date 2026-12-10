import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.memScoped
import root.AnonNeighbor

// NS-anon: `namespace { struct Hidden; }` is skipped, not bound. Its members have internal
// linkage, so no C wrapper can name them across the ABI. An anonymous namespace has an empty
// spelling, and binding it used to emit an empty `package ` line, which does not compile.
//
// Coverage is structural, like TiInaccessibleTypeTest: this module compiling proves no such line
// was emitted. The test proves the struct declared beside the namespace still binds and calls
// through.
class NsAnonTest {
    @Test fun neighbour_of_an_anonymous_namespace_binds() = memScoped {
        val n = with(AnonNeighbor) { AnonNeighbor() }
        assertEquals(7, n.value())
    }
}
