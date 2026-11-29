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
package com.monkopedia.krapper.parser

import kotlin.experimental.ExperimentalNativeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.cinterop.memScoped
import kppbridge.buildASTWithArgs

/**
 * #336: Kotlin/Native unwinds a scope's defers as a chain, one frame set per defer, so every
 * vector the walk leaves in the parse's scope deepens the stack when that scope closes. That
 * chain grew with the header (about 21k frames deep when the debug build overflowed 8 MB on
 * clang_slice.h). The walk must leave nothing in the parse's scope that scales with the input.
 */
class DeferChainDepthTest {

    private val args = CppParser.driverArgs(std = "c++17", includeDirs = emptyList())

    private fun records(count: Int) = (0 until count).joinToString("\n") { i ->
        "struct Base$i { int a; };\nstruct Rec$i : Base$i { int b; bool operator==(const Rec$i&) const; };"
    }

    // The frame depth of the parse scope's LAST cleanup: registered first, so the whole chain
    // runs above it.
    @OptIn(ExperimentalNativeApi::class)
    private fun cleanupDepth(code: String): Int {
        var depth = 0
        memScoped {
            defer { depth = Throwable().getStackTrace().size }
            val unit = buildASTWithArgs(code, "records.cc", args) ?: error("no AST")
            buildWrappedTU(unit)
        }
        return depth
    }

    @Test
    fun the_cleanup_chain_does_not_grow_with_the_header() {
        assertEquals(cleanupDepth(records(1)), cleanupDepth(records(200)))
    }
}
