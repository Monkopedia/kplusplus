package probe.internal

import kotlin.test.Test
import kotlin.test.assertEquals

// In an `….internal` package, where the plugin does look, but with no `base`: still not a facade.
annotation class CppTemplate(val note: String)

class Money(val cents: Long) {
    companion object {
        fun Money(s: String): Money = Money(s.toLong())
    }
}

@CppTemplate("unrelated")
fun parseDollars(s: String): Money = Money(s.toLong() * 100)

// #397 review: the IR lowers a call only for a `@CppTemplate` carrying `base`, as FIR requires;
// otherwise `parseDollars("5")` would become `Money.Companion.Money("5")`.
class BaselessCppTemplateTest {
    @Test fun a_CppTemplate_without_base_is_not_a_template_facade() {
        assertEquals(500L, parseDollars("5").cents)
    }
}
