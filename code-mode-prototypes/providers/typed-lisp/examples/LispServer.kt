package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.codemode.prototype.lisp.TypedLisp
import com.embabel.agent.codemode.prototype.services.api.ServiceSchema
import com.embabel.agent.codemode.prototype.services.spi.LanguageServer
import com.embabel.agent.codemode.prototype.services.spi.NativeLanguageServer

/** Explain the interpreter’s effects with an unrelated example. No application operations are added. */
internal object LispServer : LanguageServer by NativeLanguageServer(TypedLisp) {
    override fun instructions(schema: ServiceSchema) = TypedLisp.instructions(schema) + "\n" + """
        For a read per item, map a function returning a Query, then bind the whole sequence in let<-.
        Both branches of if must have the same type. Do not mix a Query and a record.
        Example of the form only, using imaginary books and shelves:
        (let<- [books (bookshelf/all bookshelf)
                rows (sequence (map (fn [book]
                  (let<- [shelf (library/find library (:isbn book))]
                    {:title (:title book) :shelf shelf})) books))]
          {:items rows})
        Use only the actual listed services. Check balanced parentheses, brackets and braces.
    """.trimIndent()
}
