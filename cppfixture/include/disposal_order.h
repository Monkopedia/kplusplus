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
#pragma once

// #397: one destruction log shared by two bindings modules (cppfixture and crossmodule), so a
// test linking both can see the order their objects die in. Each module's wrapper compiles
// its own copy of these inline functions; the linker keeps one, so both write to one `slot`.
// Each destruction appends its id (1-9) as a decimal digit: 1, 2, 3 dying newest first reads
// 321.
struct DisposalOrder {
    static long long get() { return slot(); }
    static void reset() { slot() = 0; }
    static void record(int id) { slot() = slot() * 10 + id; }

private:
    static long long& slot() {
        static long long order = 0;
        return order;
    }
};
