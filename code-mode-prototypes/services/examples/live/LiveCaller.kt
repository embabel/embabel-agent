package com.embabel.agent.codemode.prototype.services.live

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.api.Program
import com.embabel.agent.codemode.prototype.sandbox.live.LiveAuthor
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.services.spi.JavaScript
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.test.integration.IntegrationTestUtils
import org.aopalliance.intercept.MethodInterceptor
import org.springframework.aop.framework.ProxyFactory
import org.springframework.aop.support.AopUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import com.embabel.agent.core.Agent as CoreAgent

private const val TASK = "Use the current ticket key from the service. Record that ticket exactly once. " +
    "Return true only if the service confirmed it."
private const val KEY = "T7"
private const val READ = "ticketService.currentKey"
private const val WRITE = "ticketService.record"

open class TicketService(private val confirm: (String) -> Boolean) {
    @CodeModeRead("Return the current ticket key", maxCalls = 1)
    open fun currentKey(): String = KEY

    @CodeModeWrite("Record this ticket and return true on confirmation", maxCalls = 1)
    open fun record(key: String): Boolean = confirm(key)
}

@Agent(description = "Draft a ticket program")
internal class TicketAuthor(private val environment: ServiceEnvironment<Unit, Boolean>) {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Produce the ticket program")
    fun draft(task: UserInput, context: OperationContext) = ServicePrograms(context).write(environment, task.content)
}

private fun send(line: String) {
    println("BRIDGE $line")
    System.out.flush()
}

private fun draft(environment: ServiceEnvironment<Unit, Boolean>, author: LiveAuthor): Program {
    val agent = AgentMetadataReader().createAgentMetadata(TicketAuthor(environment)) as CoreAgent
    val process = IntegrationTestUtils.dummyAgentPlatform(author)
        .createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf("task" to UserInput(TASK)))
    val program = process.run().resultOfType(Program::class.java)
    check(process.history.size == 1 && author.requests == 1 && program.source == author.source)
    return program
}

fun main(args: Array<String>) {
    val output = Files.createDirectories(Path.of(args[0]))
    val cases = args[1].toInt().also { require(it in 1..32) }
    val replies = System.`in`.bufferedReader()
    val caller = Thread.currentThread()
    val advice = mutableListOf<String>()
    var index = 0
    var reply: String? = null
    val target = TicketService { key ->
        check(index > 0 && Thread.currentThread() === caller)
        send("REQUEST $index $key")
        reply = replies.readLine()
        when (reply) {
            "OK" -> true
            "DENIED" -> error("Ticket confirmation unavailable")
            else -> error("Invalid confirmation response")
        }
    }
    val workers = mutableSetOf<String>()
    val failures = mutableListOf<String>()
    val json = jacksonObjectMapper()
    val scratch = Files.createTempDirectory("ticket-author-")
    try {
        AnnotationConfigApplicationContext().use { spring ->
            val proxy = ProxyFactory(target).apply {
                isProxyTargetClass = true
                addAdvice(MethodInterceptor { invocation ->
                    if (invocation.method.declaringClass == TicketService::class.java) {
                        advice.add("ticketService.${invocation.method.name}")
                        check(Thread.currentThread() === caller)
                    }
                    invocation.proceed()
                })
            }.proxy
            spring.beanFactory.registerSingleton("ticketService", proxy)
            spring.refresh()
            val bean = spring.getBean(TicketService::class.java)
            check(AopUtils.isCglibProxy(bean))
            val catalog = ServiceCatalog.of(bean).allowWrite(TicketService::record) { it.path("key").asString() == KEY }
            val environment = ServiceEnvironment(catalog, Unit::class.java, Boolean::class.javaObjectType)
                .withAssessment { _, value, calls ->
                    if (value && calls.map { it.operation } == listOf(READ, WRITE) &&
                        !calls[0].isWrite && calls[0].value.asString() == KEY && calls[1].isWrite &&
                        calls[1].arguments.path("key").asString() == calls[0].value.asString() &&
                        calls[1].value.booleanValue()) Assessment.Supported(true)
                    else Assessment.Rejected("Ticket report lacks matching confirmation")
                }
            val author = LiveAuthor(Path.of(requireNotNull(System.getenv("CODE_MODE_RENEWAL_AUTHOR"))), scratch, output)
            val authored = runCatching {
                require(!System.getenv("CODE_MODE_SANDBOX_SSH").isNullOrBlank())
                val program = draft(environment, author)
                val prompt = Files.readString(output.resolve("prompt.txt"))
                check("Task: $TASK" in prompt && READ in prompt && "WRITE $WRITE" in prompt && KEY !in prompt)
                check(advice.isEmpty())
                program
            }
            val program = authored.getOrNull()
            val linked = program?.let {
                JavaScript.link(it.source, catalog.functions, environment.contract.entry, environment.contract.result)
            }
            if (linked != null) Files.writeString(output.resolve("linked.js"), linked)
            val linkedHash = linked?.let { RemoteProvider.sha256(it) }
            Files.newBufferedWriter(output.resolve("trace.jsonl")).use { trace ->
                for (i in 1..cases) {
                    index = i
                    advice.clear()
                    reply = null
                    val remote = RemoteProvider()
                    val run = runCatching {
                        ServiceSandbox(remote).run(environment, authored.getOrThrow(), Unit)
                    }
                    val outcome = run.getOrNull()
                    val session = remote.sessions.singleOrNull()
                    val status = outcome?.status ?: Status.FAILED
                    val possible = outcome?.writeMayHaveRun ?: (WRITE in advice)
                    val verified = session != null && workers.add(session.worker) &&
                        session.source == linked && session.sha256 == linkedHash &&
                        session.operations == advice && advice == listOf(READ, WRITE) &&
                        outcome != null && outcome.program === program && outcome.receipts.map { it.operation } == advice &&
                        author.requests == 1 && possible && outcome.receipts.first().disposition == Disposition.RELEASED &&
                        when (reply) {
                            "OK" -> status == Status.ACCEPTED && outcome.value == true &&
                                outcome.receipts.last().disposition == Disposition.RELEASED
                            // The external bridge throws a business exception after dispatch.
                            "DENIED" -> status == Status.FAILED && outcome.value == null &&
                                outcome.receipts.last().disposition == Disposition.FAILED &&
                                outcome.receipts.last().denialPhase == null
                            else -> false
                        }
                    if (!verified) failures.add("Case $i failed evidence checks")
                    val evidence = mapOf(
                        "case" to i, "authorRequests" to author.requests,
                        "sourceSha256" to program?.let { RemoteProvider.sha256(it.source) },
                        "programDigest" to program?.digest, "linkedSha256" to linkedHash,
                        "worker" to session?.worker, "runtime" to session?.runtime, "workerSha256" to session?.sha256,
                        "calls" to session?.operations, "advice" to advice, "reply" to reply,
                        "status" to status, "value" to outcome?.value, "writeMayHaveRun" to possible,
                        "receipts" to outcome?.receipts, "gaps" to outcome?.gaps, "diagnostic" to session?.diagnostic,
                        "runnerError" to run.exceptionOrNull()?.javaClass?.name, "verified" to verified,
                    )
                    trace.write(json.writeValueAsString(evidence))
                    trace.newLine()
                    trace.flush()
                    send("RESULT $i $status ${outcome?.value} $possible")
                }
            }
            authored.getOrThrow()
            check(failures.isEmpty()) { failures.joinToString() }
        }
    } finally {
        send("END")
        scratch.toFile().deleteRecursively()
    }
}
