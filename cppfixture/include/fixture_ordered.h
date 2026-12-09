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

#include "disposal_order.h"

// #397: cppfixture's half of the cross-module disposal test (crossmodule/ holds the other).
// Its destructor logs its id to the log both modules share.
struct FixtureOrdered {
    int id;

    FixtureOrdered(int id) : id(id) {}
    ~FixtureOrdered() { DisposalOrder::record(id); }

    static FixtureOrdered make(int id) { return FixtureOrdered(id); }
};
