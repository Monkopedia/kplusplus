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

// #397: TWO generated bindings modules in one binary. This module's own bindings
// (include/cross_ordered.h) and :cppfixture's are linked into one test, which builds their
// objects interleaved in one scope and checks the destructors run in exact reverse order.
//
// Only included with the in-tree plugin (`--include-build compiler`, see settings.gradle.kts):
// the released plugin's generation declares the annotation classes in the shared `krapper`
// package, so two of its modules cannot link together.

plugins {
    kotlin("multiplatform")
    id("com.monkopedia.kplusplus.compiler")
}

repositories {
    mavenCentral()
}

kotlin {
    linuxX64("native") {
        compilations.all {
            compileTaskProvider.configure {
                compilerOptions {
                    optIn.add("kotlinx.cinterop.ExperimentalForeignApi")
                }
            }
        }
    }
    sourceSets {
        getByName("nativeTest").dependencies {
            implementation(project(":cppfixture"))
        }
    }
}

kplusplus {
    header("include/cross_ordered.h")
    // For disposal_order.h, which both modules include. Its DisposalOrder is :cppfixture's
    // binding, so this module binds only its own class.
    headerDirectory("../cppfixture/include")
    only("CrossOrdered")
}
