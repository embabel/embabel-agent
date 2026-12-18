/*
 * Copyright 2024-2026 Embabel Pty Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.embabel.agent.codemode.prototype.usecases

import org.slf4j.LoggerFactory
import java.io.File

/**
 * Says where a logged step comes from, so a reader can tell at a glance
 * what the framework already does and what a prototype is proposing.
 */
enum class Origin(val label: String) {

    /** A call into framework code that exists at the reviewed commit. */
    EXISTING("existing"),

    /**
     * Framework behavior that exists at the reviewed commit but that the example only
     * describes, because the test doubles cannot play it (the planner, the tool loop, a person answering).
     */
    NARRATED("existing, narrated only"),

    /** A call on an interface this prototype proposes. */
    PROPOSED("proposed"),

    /** A logging mock. It records what a real part would be asked to do and enforces nothing. */
    MOCK("mock, enforces nothing"),

    /** The canned stand-in that plays the guest program. No program text is ever interpreted. */
    GUEST("guest stand-in"),
}

/**
 * An ordered record of who asked whom for what during one example.
 * Every mock writes here, and the examples assert on it and print it.
 */
class FlowLog(val name: String) {

    data class Entry(
        val index: Int,
        val origin: Origin,
        val actor: String,
        val message: String,
    ) {
        override fun toString(): String =
            "%02d [%-23s] %-28s %s".format(index, origin.label, actor, message)
    }

    private val logger = LoggerFactory.getLogger("codemode.flow.$name")

    private val recorded = mutableListOf<Entry>()

    val entries: List<Entry> get() = recorded.toList()

    fun existing(actor: String, message: String) = add(Origin.EXISTING, actor, message)

    fun narrated(actor: String, message: String) = add(Origin.NARRATED, actor, message)

    fun proposed(actor: String, message: String) = add(Origin.PROPOSED, actor, message)

    fun mock(actor: String, message: String) = add(Origin.MOCK, actor, message)

    fun guest(actor: String, message: String) = add(Origin.GUEST, actor, message)

    /** How many steps this actor logged. */
    fun count(actor: String): Int = recorded.count { it.actor == actor }

    /** How many steps this actor logged whose message contains [fragment]. */
    fun count(actor: String, fragment: String): Int =
        recorded.count { it.actor == actor && fragment in it.message }

    fun render(): String = recorded.joinToString(separator = "\n", prefix = "== $name ==\n")

    /** Print the flow and keep a copy under target/flows, so a reviewer can read it after the run. */
    fun publish() {
        val text = render()
        println(text)
        val file = File("target/flows/${name.replace('/', '_')}.txt")
        file.parentFile.mkdirs()
        file.writeText(text + "\n")
    }

    private fun add(origin: Origin, actor: String, message: String) {
        val entry = Entry(recorded.size + 1, origin, actor, message)
        recorded += entry
        logger.info("{}", entry)
    }
}
