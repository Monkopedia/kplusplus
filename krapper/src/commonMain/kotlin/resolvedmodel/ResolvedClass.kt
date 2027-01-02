/*
 * Copyright 2022 Jason Monk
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
package com.monkopedia.krapper.generator.resolvedmodel

import com.monkopedia.krapper.FilterableTypes.CLASS
import com.monkopedia.krapper.TypeTarget
import com.monkopedia.krapper.generator.resolvedmodel.MethodType.ALIGN_OF
import com.monkopedia.krapper.generator.resolvedmodel.MethodType.SIZE_OF
import com.monkopedia.krapper.generator.resolvedmodel.type.ResolvedCppType
import com.monkopedia.krapper.generator.resolvedmodel.type.ResolvedType
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ResolvedClassMetadata(
    val hasHiddenNew: Boolean = false,
    val hasHiddenDelete: Boolean = false,
    val hasConstructor: Boolean = false,
    val hasPrivateConstField: Boolean = false,
    val hasDefaultConstructor: Boolean = false,
    val hasCopyConstructor: Boolean = false
)

// One resolved DIRECT base of a class: the base's resolved type plus the access /
// virtual-base attributes captured from the C++ base specifier. `isVirtualBase`
// marks a `virtual` base, which gets an upcast but never a checked down-cast.
@Serializable
data class ResolvedMultiBase(
    val type: ResolvedType,
    val isPublic: Boolean = true,
    val isVirtualBase: Boolean = false
) {
    fun cloneWithoutChildren(): ResolvedMultiBase = copy(type = type.cloneWithoutChildren())
}

@Serializable
@SerialName("clazz")
data class ResolvedClass(
    val name: String,
    val isAbstract: Boolean = false,
    val specifiedType: ResolvedType? = null,
    val metadata: ResolvedClassMetadata,
    val baseClass: ResolvedType?,
    @SerialName("cppType")
    val type: ResolvedCppType,
    // Every (resolvable) DIRECT base of this class, in declaration order. `baseClass`
    // above is the first base (not always at offset 0), kept for the existing single-inheritance
    // paths; this carries all of them so multi-inheritance codegen can flatten 2nd+
    // bases with an offset-aware C wrapper. Empty list for a class with no bases.
    val allBaseClasses: List<ResolvedMultiBase> = emptyList(),
    // The C++ types of the bases, direct or not, clang refuses to cast this class to: an
    // ambiguous base, or one only reached through a non-public one (#520, #522).
    val refusedUpcasts: Set<String> = emptySet()
) : ResolvedElement() {

    override fun toString(): String = "cls($name)"

    private var isNotEmptyCache: Boolean? = null

    override fun cloneWithoutChildren(): ResolvedClass = copy(
        specifiedType = specifiedType?.cloneWithoutChildren(),
        type = type.copy(),
        baseClass = baseClass?.cloneWithoutChildren(),
        metadata = metadata.copy(),
        allBaseClasses = allBaseClasses.map { it.cloneWithoutChildren() }
    )

    override fun addAllChildren(list: List<ResolvedElement>) {
        isNotEmptyCache = null
        super.addAllChildren(list)
    }

    override fun addChild(child: ResolvedElement) {
        isNotEmptyCache = null
        super.addChild(child)
    }

    fun isNotEmpty(): Boolean = isNotEmptyCache ?: calculateNotEmpty().also {
        isNotEmptyCache = it
    }

    private fun calculateNotEmpty(): Boolean = baseClass != null || children.any {
        ((it as? ResolvedMethod)?.methodType != SIZE_OF) &&
            ((it as? ResolvedMethod)?.methodType != ALIGN_OF) &&
            ((it as? ResolvedConstructor)?.children?.isNotEmpty() != false)
    }

    companion object : TypeTarget<ResolvedClass>(CLASS, ResolvedClass::class)
}
