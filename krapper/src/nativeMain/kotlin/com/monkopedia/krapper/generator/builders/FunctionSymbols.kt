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
package com.monkopedia.krapper.generator.builders

import com.monkopedia.krapper.generator.resolvedmodel.type.ResolvedType

inline fun <T : LangFactory> CodeBuilder<T>.funSig(
    name: String,
    retType: Symbol?,
    args: List<LocalVar>
): Symbol = factory.funSig(name, retType, args)

sealed class FunctionBuilder<T : LangFactory>(
    var name: String? = null,
    var retType: Symbol? = null,
    val functionBuilder: CodeBuilder<T>
) {
    protected val args = mutableListOf<LocalVar>()

    // Kotlin context parameters (`context(name: Type, …)`) emitted before `fun`. Only
    // meaningful for the KotlinFactory (KotlinFunctionSig carries them); other factories
    // ignore it. Set on the builder; propagated to the signature in [FunctionSymbol.init].
    var contextParams: List<ContextParam> = emptyList()

    abstract val body: CodeBuilder<T>?

    inline fun body(block: BodyBuilder<T>) {
        body!!.apply(block)
    }

    fun define(name: String, type: ResolvedType): LocalVar = functionBuilder.define(
        name,
        type
    ).also(args::add).also {
        (it as? KotlinLocalVar)?.isVal = null
    }

    // Defines a parameter carrying a default value [initializer] (rendered as
    // `name: Type = <initializer>`). Used to surface a C++ default argument as a
    // Kotlin default parameter value.
    fun define(name: String, type: ResolvedType, initializer: Symbol): LocalVar =
        functionBuilder.define(
            name,
            type,
            initializer,
            null
        ).also(args::add).also {
            (it as? KotlinLocalVar)?.isVal = null
        }
}

private object EndFunction : Symbol {
    override fun build(builder: CodeStringBuilder) {
        builder.append('}')
    }
}

open class FunctionSymbol<T : LangFactory>(functionBuilder: CodeBuilder<T>) :
    FunctionBuilder<T>(functionBuilder = functionBuilder),
    Symbol,
    SymbolContainer {
    private val block = BlockSymbol(functionBuilder, this, EndFunction)
    lateinit var signature: Symbol
    val symbol: Symbol
        get() = block
    override val body: CodeBuilder<T>
        get() = block

    override val symbols: List<Symbol>
        get() = listOf(signature)

    open fun init() {
        val given = functionBuilder.scope.allocateName(name ?: error("Name was not specified"))
        name = given
        signature = functionBuilder.funSig(given, retType, args)
        (signature as? KotlinFunctionSig)?.contextParams = contextParams
    }

    override fun build(builder: CodeStringBuilder) {
        signature.build(builder)
        builder.append(" {\n")
    }

    override fun toString(): String = signature.toString()
}

inline fun <T : LangFactory> CodeBuilder<T>.function(
    functionBuilder: FunctionBuilder<T>.() -> Unit
): Symbol {
    val builder = functionScope {
        FunctionSymbol(this).also(functionBuilder)
    }
    builder.init()
    return +builder.symbol
}

class FunctionDeclarationSymbol<T : LangFactory>(functionBuilder: CodeBuilder<T>) :
    FunctionBuilder<T>(functionBuilder = functionBuilder) {
    override val body: CodeBuilder<T>?
        get() = null

    fun init(): Symbol =
        functionBuilder.funSig(name ?: error("Name was not specified"), retType, args)
}

inline fun <T : LangFactory> CodeBuilder<T>.functionDeclaration(
    functionBuilder: FunctionBuilder<T>.() -> Unit
): Symbol {
    val builder = functionScope {
        FunctionDeclarationSymbol(this).also(functionBuilder)
    }
    return +builder.init()
}
