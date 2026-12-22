package com.embabel.agent.codemode.prototype.services.spi

import com.embabel.agent.codemode.prototype.services.api.*

/**
 * A language service for a complete draft. Implementations may call an LSP server, an embedded
 * parser or a compiler. They see only the selected schema. They must never evaluate the draft.
 */
interface LanguageServer {
    /** Calling convention of emitted source, which can differ from the authoring language. */
    val targetLanguageId: String
    fun instructions(schema: ServiceSchema): String
    fun callForm(function: ServiceFunction): String
    fun prepare(source: String, schema: ServiceSchema): Preparation
}

/** For languages whose checked source is already executable by the selected runtime. */
class NativeLanguageServer(private val language: ServiceLanguage) : LanguageServer {
    override val targetLanguageId get() = language.id
    override fun instructions(schema: ServiceSchema) = language.instructions(schema)
    override fun callForm(function: ServiceFunction) = language.callForm(function)
    override fun prepare(source: String, schema: ServiceSchema) =
        Preparation.checked(source, language.check(source, schema))
}
