/*
 * Copyright 2026 Jason Monk
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.monkopedia.kplusplus.compiler.fir

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.jetbrains.kotlin.name.FqName

/**
 * #397: krapper's annotation classes are recognised only where krapper declares them — the
 * shared `krapper` package (before #397) or a module's own `<pkg>.internal` package — so a
 * user's own `CppTemplate` elsewhere is never taken for a facade marker.
 */
class GeneratedAnnotationTest {
    private fun matches(fqName: String?) = CppVectorMapping.isGeneratedAnnotation(
        fqName?.let(::FqName),
        CppVectorMapping.CPP_TEMPLATE
    )

    @Test fun the_shared_and_per_module_packages_match() {
        assertTrue(matches("krapper.CppTemplate"))
        assertTrue(matches("krapper.featuregen.internal.CppTemplate"))
        assertTrue(matches("com.acme.internal.CppTemplate")) // a CLI run with --pkg com.acme
    }

    @Test fun any_other_package_or_name_does_not() {
        assertFalse(matches("probe.CppTemplate"))
        assertFalse(matches("CppTemplate"))
        assertFalse(matches("krapper.featuregen.CppTemplate"))
        assertFalse(matches("krapper.featuregen.internal.CppBinding"))
        assertFalse(matches(null))
    }
}
