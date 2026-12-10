import kotlin.test.Test
import kotlin.test.assertNull
import kotlinx.cinterop.memScoped
import std.Unique_ptr__Int

// SP-unique's 🟡, pinned (#386): `std::unique_ptr<int>` has no wrapped constructor, so
// SpUniquePtrTest works around it by zeroing the raw `_Holder` storage into a null unique_ptr.
//
// This asserts the gap that workaround covers. Inside `with(Unique_ptr__Int)`, `Unique_ptr__Int()`
// resolves to a companion member before it reaches a top-level function. Today the companion has
// no such member, so the call falls through to the probe below. Once krapper wraps the default
// constructor, the member takes the call, returns a unique_ptr, and this test fails: drop the
// workaround and re-status the row then.
@Suppress("FunctionName")
private fun Unique_ptr__Int(): Unique_ptr__Int? = null

class SpUniquePinnedTest {
    @Test fun there_is_no_wrapped_default_constructor() = memScoped {
        assertNull(
            with(Unique_ptr__Int) { Unique_ptr__Int() },
            "unique_ptr<int> now has a wrapped default constructor"
        )
    }
}
