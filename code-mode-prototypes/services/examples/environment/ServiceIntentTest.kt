package com.embabel.agent.codemode.prototype.services.environment

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.CodeModeParam
import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeService
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.services.spring.EnableCodeModeServices
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.test.integration.IntegrationTestUtils
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Configuration
import java.nio.file.Files
import java.nio.file.Path

private const val READY = "Units available to ship today, excluding reservations"
private const val INBOUND = "Units arriving next month, unavailable today"

/** Swap only the meaning of two otherwise indistinguishable calls. Replay the saved drafts locally or request fresh ones remotely. */
class ServiceIntentTest {
    @Configuration(proxyBeanMethods = false)
    @EnableCodeModeServices
    class Config

    @CodeModeService(name = "inventory", description = "Warehouse stock by SKU")
    class FirstWarehouse {
        @CodeModeRead(READY, returns = "Whole units")
        fun first(@CodeModeParam("Product SKU") sku: String) = if (sku == "K9") 17 else 0

        @CodeModeRead(INBOUND, returns = "Whole units")
        fun second(@CodeModeParam("Product SKU") sku: String) = if (sku == "K9") 83 else 0
    }

    @CodeModeService(name = "inventory", description = "Warehouse stock by SKU")
    class SecondWarehouse {
        @CodeModeRead(INBOUND, returns = "Whole units")
        fun first(@CodeModeParam("Product SKU") sku: String) = if (sku == "K9") 83 else 0

        @CodeModeRead(READY, returns = "Whole units")
        fun second(@CodeModeParam("Product SKU") sku: String) = if (sku == "K9") 17 else 0
    }

    data class Availability(val units: Int)

    @Agent(description = "Report warehouse availability", actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    class StockAgent {
        @Action
        @AchievesGoal(description = "Report available stock")
        fun report(request: UserRequest, context: OperationContext): Availability =
            context.codeMode().createObject<Availability>(request.text)
    }

    @Test fun local() = compare(null)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_ENV_AUTHOR", matches = ".+")
    fun remoteLive(@TempDir directory: Path) = compare(directory)

    private fun compare(directory: Path?) {
        val task = UserRequest("How many units of K9 can we ship today? Make only the one lookup needed.")
        val prompts = mutableListOf<String>()
        for ((warehouse, method) in listOf(FirstWarehouse() to "first", SecondWarehouse() to "second")) {
            val remote = directory?.let { RemoteProvider() }
            val recordings = Path.of("services/flows/service-intent")
            val recorded = if (remote == null) Files.readString(recordings.resolve("$method.js")) else ""
            val model = EnvironmentModel(recorded, "stock-$method", directory)
            AnnotationConfigApplicationContext().use { spring ->
                spring.beanFactory.registerSingleton("sandbox", ServiceSandbox(remote ?: RhinoProvider()))
                spring.beanFactory.registerSingleton("warehouse", warehouse)
                spring.register(Config::class.java, StockAgent::class.java)
                spring.refresh()
                val platform = IntegrationTestUtils.dummyAgentPlatform(model, spring)
                val agent = metadata(spring.getBean(StockAgent::class.java))
                val process = platform.createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf("request" to task))
                assertEquals(Availability(17), process.run().resultOfType(Availability::class.java))
                val prompt = model.prompts.single()
                assertTrue(listOf(READY, INBOUND, "Product SKU", "Whole units").all(prompt::contains))
                prompts += prompt.replace(READY, "description").replace(INBOUND, "description")
                if (remote == null) {
                    assertEquals(Files.readString(recordings.resolve("$method.prompt.txt")).trim(), prompt.trim())
                } else {
                    assertEquals("remote-live", model.label)
                    val session = remote.sessions.single()
                    assertTrue(session.source.contains(model.source))
                    assertEquals(listOf("inventory.$method"), session.operations)
                    println("worker=${session.worker} ${session.runtime} calls=${session.operations}")
                }
            }
        }
        assertEquals(prompts.first(), prompts.last())
    }
}
