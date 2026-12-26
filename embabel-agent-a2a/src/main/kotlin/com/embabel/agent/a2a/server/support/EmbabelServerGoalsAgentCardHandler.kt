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
package com.embabel.agent.a2a.server.support

import com.embabel.agent.a2a.server.A2AHandledRequest
import com.embabel.agent.a2a.server.A2AHandledStream
import com.embabel.agent.a2a.server.A2ARequestHandler
import com.embabel.agent.a2a.server.AgentCardHandler
import com.embabel.agent.a2a.server.spi.A2AExtensionRequest
import com.embabel.agent.a2a.server.spi.A2AServerExtension
import com.embabel.agent.core.AgentPlatform
import com.embabel.agent.core.Goal
import com.embabel.common.core.types.Semver
import com.embabel.common.util.indent
import io.a2a.spec.AgentCapabilities
import io.a2a.spec.AgentCard
import io.a2a.spec.AgentInterface
import io.a2a.spec.TransportProtocol
import io.a2a.spec.AgentProvider
import io.a2a.spec.MessageSendParams
import io.a2a.spec.NonStreamingJSONRPCRequest
import io.a2a.spec.SendMessageRequest
import io.a2a.spec.SendStreamingMessageRequest
import io.a2a.spec.StreamingJSONRPCRequest
import org.slf4j.LoggerFactory

typealias GoalFilter = (Goal) -> Boolean

const val DEFAULT_A2A_PATH = "a2a"

/**
 * Expose one agent card for the whole server.
 * @param path Relative path of the endpoint (under the root)
 * @param extensions the extensions this server supports, listed on the card in this order
 */
class EmbabelServerGoalsAgentCardHandler(
    override val path: String = DEFAULT_A2A_PATH,
    private val agentPlatform: AgentPlatform,
    private val a2ARequestHandler: A2ARequestHandler,
    private val goalFilter: GoalFilter,
    private val preferredTransport: String = TransportProtocol.JSONRPC.asString(),
    private val extensions: List<A2AServerExtension>,
) : AgentCardHandler, A2ARequestHandler by a2ARequestHandler {

    /** Without extensions: the signature before extensions, kept for code compiled against it. */
    constructor(
        path: String = DEFAULT_A2A_PATH,
        agentPlatform: AgentPlatform,
        a2ARequestHandler: A2ARequestHandler,
        goalFilter: GoalFilter,
        preferredTransport: String = TransportProtocol.JSONRPC.asString(),
    ) : this(path, agentPlatform, a2ARequestHandler, goalFilter, preferredTransport, emptyList())

    private val logger = LoggerFactory.getLogger(EmbabelServerGoalsAgentCardHandler::class.java)

    override fun agentCard(
        scheme: String,
        host: String,
        port: Int,
    ): AgentCard {
        val hostingUrl = "$scheme://$host:$port/$path"
        val agentCard = AgentCard.Builder()
            .name(agentPlatform.name)
            .description(agentPlatform.description)
            .url(hostingUrl)
            .provider(AgentProvider("Embabel", "https://embabel.com"))
            .version(Semver.DEFAULT_VERSION)
            .documentationUrl("https://embabel.com/docs")
            .capabilities(
                AgentCapabilities.Builder()
                    .streaming(true)
                    .pushNotifications(false)
                    .stateTransitionHistory(false)
                    .extensions(extensions.map { it.agentExtension })
                    .build()
            )
            .defaultInputModes(listOf("application/json", "text/plain"))
            .defaultOutputModes(listOf("application/json", "text/plain"))
            .skills(
                FromGoalsAgentSkillFactory(
                    goals = agentPlatform.goals.filter { goalFilter.invoke(it) }.toSet(),
                ).skills(agentPlatform.name)
            )
            .supportsAuthenticatedExtendedCard(false)
            .protocolVersion("0.3.0")
            .preferredTransport(preferredTransport)
            .additionalInterfaces(listOf(AgentInterface(preferredTransport, hostingUrl)))
            .build()
        logger.info("Returning agent card: {}", agentCard)
        return agentCard
    }

    override fun handleJsonRpc(
        request: NonStreamingJSONRPCRequest<*>,
        requestedExtensionUris: Set<String>,
    ): A2AHandledRequest {
        // Only message/send and message/stream run an agent, so only they activate extensions
        val (activated, sessions) = sessionsFor((request as? SendMessageRequest)?.params, requestedExtensionUris)
        return A2AHandledRequest(a2ARequestHandler.handleJsonRpc(request, sessions), activated)
    }

    override fun handleJsonRpcStream(
        request: StreamingJSONRPCRequest<*>,
        requestId: Any?,
        requestedExtensionUris: Set<String>,
    ): A2AHandledStream {
        val (activated, sessions) = sessionsFor((request as? SendStreamingMessageRequest)?.params, requestedExtensionUris)
        return A2AHandledStream(a2ARequestHandler.handleJsonRpcStream(request, requestId, sessions), activated)
    }

    /**
     * The URIs activated for a request, and their sessions. A request that runs no agent, which
     * has no [params], activates nothing.
     */
    private fun sessionsFor(
        params: MessageSendParams?,
        requestedExtensionUris: Set<String>,
    ): Pair<Set<String>, List<A2AServerExtension.Session>> {
        val active = if (params == null) emptyList()
        else extensions.filter { it.agentExtension.uri() in requestedExtensionUris }
        if (requestedExtensionUris.isNotEmpty()) {
            logger.debug(
                "Requested extensions {}, activated {}",
                requestedExtensionUris,
                active.map { it.agentExtension.uri() },
            )
        }
        val sessions = params?.let { activate(active, requestedExtensionUris, it) } ?: emptyList()
        return active.map { it.agentExtension.uri() }.toSet() to sessions
    }

    /**
     * Starts one session per matched extension, for this request only, in registration order.
     * Every extension gets the same [A2AExtensionRequest]: all the URIs the client asked for,
     * not only its own, and the request's message and configuration.
     *
     * If an extension fails to activate, the sessions already started are closed, in reverse
     * order, before the failure propagates: they never reach the request handler, which is
     * what closes sessions otherwise.
     *
     * @param active the declared extensions whose URI the client asked for
     * @return the sessions, in the order the request handler applies them
     */
    private fun activate(
        active: List<A2AServerExtension>,
        requestedExtensionUris: Set<String>,
        params: MessageSendParams,
    ): List<A2AServerExtension.Session> {
        val extensionRequest = A2AExtensionRequest(requestedExtensionUris, params)
        val sessions = mutableListOf<A2AServerExtension.Session>()
        try {
            active.forEach { sessions += it.activate(extensionRequest) }
        } catch (e: Throwable) {
            sessions.asReversed().forEach { runCatching { it.close() } }
            throw e
        }
        return sessions
    }

    override fun infoString(
        verbose: Boolean?,
        indent: Int,
    ): String = "${javaClass.simpleName}(path='$path', agentPlatform=${agentPlatform.name})".indent(indent)
}
