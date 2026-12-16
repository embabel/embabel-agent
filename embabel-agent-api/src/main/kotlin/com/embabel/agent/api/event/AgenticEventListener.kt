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
package com.embabel.agent.api.event

import com.embabel.agent.api.tool.TerminateAgentException
import org.slf4j.LoggerFactory

/**
 * Listen to events related to processes and the platform itself.
 * Subclasses can implement this interface to handle specific events.
 * Default implementations do nothing.
 */
interface AgenticEventListener {

    /**
     * An event relating to the platform or leading to the creation
     * of an AgentProcess, such as the choice of a goal.
     * No process is available at this point.
     */
    fun onPlatformEvent(event: AgentPlatformEvent) {}

    /**
     * Listen to an event during the execution of an AgentProcess.
     * Throw [TerminateAgentException] from an [AgentProcessPlanFormulatedEvent]
     * to veto the plan: the process terminates before any action of the plan runs.
     */
    fun onProcessEvent(event: AgentProcessEvent) {}

    companion object {

        fun of(vararg listeners: AgenticEventListener): AgenticEventListener =
            from(listeners.toList())

        fun from(listeners: List<AgenticEventListener>): AgenticEventListener =
            MulticastAgenticEventListener(listeners)

        /**
         * EventListener that does nothing
         */
        @JvmField
        val DevNull: AgenticEventListener = object : AgenticEventListener {
        }
    }

}

/**
 * Multicast event listener that forwards events to multiple listeners.
 * If any listener throws an exception, it is logged but does not stop
 * the processing of other listeners.
 * The one exception that is not swallowed is a [TerminateAgentException] thrown from an
 * [AgentProcessPlanFormulatedEvent]: it vetoes the plan, so it is rethrown once every
 * listener has received the event.
 */
class MulticastAgenticEventListener(
    private val eventListeners: List<AgenticEventListener>,
) : AgenticEventListener {

    private val logger = LoggerFactory.getLogger(javaClass)

    override fun onPlatformEvent(event: AgentPlatformEvent) {
        eventListeners.forEach {
            try {
                it.onPlatformEvent(event)
            } catch (t: Throwable) {
                logger.warn("Exception in onPlatformEvent from $it", t)
            }
        }
    }

    override fun onProcessEvent(event: AgentProcessEvent) {
        var veto: TerminateAgentException? = null
        eventListeners.forEach {
            try {
                it.onProcessEvent(event)
            } catch (e: TerminateAgentException) {
                if (event is AgentProcessPlanFormulatedEvent) {
                    veto = veto ?: e
                } else {
                    logger.warn("Exception in onProcessEvent from $it", e)
                }
            } catch (t: Throwable) {
                logger.warn("Exception in onProcessEvent from $it", t)
            }
        }
        veto?.let { throw it }
    }
}
