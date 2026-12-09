import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.memScoped
import root.CrossOrdered
import root.DisposalOrder
import root.FixtureOrdered

// #397: objects of two bindings modules, linked into one binary, interleaved in one scope. Each
// module queues its deletes with its own `deferDispose`, so the scope's chain alternates links
// of both; it must still unwind in exact reverse construction order, as C++ destroys locals
// (#357). The destructors log to one order both modules share: ids dying 4, 3, 2, 1 read 4321.
class CrossModuleDisposalTest {

    @Test fun interleaved_objects_of_two_modules_die_in_reverse_construction_order() {
        DisposalOrder.reset()
        memScoped {
            FixtureOrdered.make(1)
            CrossOrdered.make(2)
            FixtureOrdered.make(3)
            CrossOrdered.make(4)
            assertEquals(0L, DisposalOrder.get(), "destroyed before the scope closed")
        }
        assertEquals(4321L, DisposalOrder.get())
    }

    @Test fun runs_of_one_module_between_the_other_unwind_in_order() {
        DisposalOrder.reset()
        memScoped {
            CrossOrdered.make(1)
            FixtureOrdered.make(2)
            FixtureOrdered.make(3)
            CrossOrdered.make(4)
            CrossOrdered.make(5)
            FixtureOrdered.make(6)
        }
        assertEquals(654321L, DisposalOrder.get())
    }
}
