package probe

import kotlin.test.Test
import kotlin.test.assertEquals

// A user's own annotation that happens to be called `CppTemplate`, unrelated to krapper's.
annotation class CppTemplate(val note: String)

class Money(val cents: Long) {
    companion object {
        fun Money(s: String): Money = Money(s.toLong())
    }
}

@CppTemplate("unrelated")
fun parseDollars(s: String): Money = Money(s.toLong() * 100)

// #397 review: the plugin matches krapper's annotation classes by simple name, but only where
// krapper declares them (`krapper` or a module's `….internal` package). A user annotation of
// the same name elsewhere must leave the call alone; lowered as a template facade,
// `parseDollars("5")` became `Money.Companion.Money("5")`, 5 cents instead of 500.
class UnrelatedCppTemplateTest {
    @Test fun a_user_annotation_named_CppTemplate_is_not_a_template_facade() {
        assertEquals(500L, parseDollars("5").cents)
    }
}
