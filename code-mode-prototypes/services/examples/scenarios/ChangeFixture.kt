package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeScope
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.api.common.createObject
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.domain.io.UserInput
import org.aopalliance.intercept.MethodInterceptor
import org.springframework.aop.framework.ProxyFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import java.util.concurrent.CopyOnWriteArrayList

data class Spending(val customer: String, val region: String, val prior: List<Int>, val current: Int, val deadline: Int)
data class Replacement(val customer: String, val sku: String, val margin: Int, val days: Int, val units: Int)

private const val COMMON =
    "Read each of the three services exactly once. Exclude customers with open complaints. " +
    "Loss is the six-month mean of prior spend minus current spend. Keep only customers with a strictly greater than 30% drop from that mean. " +
    "A feasible replacement for that customer needs positive units, margin of at least 20 cents and days at most their deadline. " +
    "Exclude customers without a feasible replacement. In each row use customer ID, loss in cents as score, and the selected SKU as route. "

enum class ChangeJob(detail: String) {
    RECOVERY("For every qualifying customer select their highest-margin feasible option, breaking ties by SKU ascending. Return rows by descending loss, then customer ID ascending."),
    REGIONAL("For each region compute the median loss of qualifying customers (mean of the middle two for an even count). Pick the customer closest to that median, breaking ties by customer ID ascending. Use their highest-margin feasible option, breaking ties by SKU ascending. Return selected rows by region ascending."),
    CAPACITY("Select exactly two qualifying customers in different regions, assigning distinct feasible SKUs. Maximize the sum of losses first and combined margin second. If still tied choose the lexicographically smallest (customer1,sku1,customer2,sku2) in customer ID order. Return the pair by customer ID ascending, or no rows if impossible.");

    val question: String = COMMON + detail
}

enum class Portfolio { BASE, SHIFT }

@Agent(description = "Find replacements for customers with falling spending")
class ChangeAgent {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Return the requested customer replacement report")
    @CodeModeScope(Accounts::class, Care::class, Stock::class)
    fun review(request: UserInput, context: OperationContext): FollowUpReport =
        context.codeMode().createObject<FollowUpReport>(request.content)
}

private const val HISTORY = "Return customers, regions, six prior monthly spending amounts in cents, current spending in cents, and inclusive deadline in days."
private const val BLOCKED = "Return IDs of customers with open complaints."
private const val OPTIONS = "Return replacement options by customer, SKU, net margin in cents, transit days, and available units."

open class Accounts(private val data: List<Spending>) {
    @CodeModeRead(HISTORY, maxCalls = 1)
    open fun history(): List<Spending> = data
}

open class Care(private val data: List<String>) {
    @CodeModeRead(BLOCKED, maxCalls = 1)
    open fun blocked(): List<String> = data
}

open class Stock(private val data: List<Replacement>) {
    @CodeModeRead(OPTIONS, maxCalls = 1)
    open fun options(): List<Replacement> = data
}

data class ChangeSnapshot(val spending: List<Spending>, val blocked: List<String>, val options: List<Replacement>)

@com.embabel.agent.codemode.prototype.services.spring.EnableCodeModeServices
class DefaultReads

class ChangeFixture(
    val portfolio: Portfolio, private val snapshot: ChangeSnapshot? = null, provider: SandboxProvider? = RhinoProvider(),
) : AutoCloseable {
    private val entered = CopyOnWriteArrayList<String>()
    private val finished = CopyOnWriteArrayList<String>()
    val attempts: List<String> get() = entered.toList()
    val completed: List<String> get() = finished.toList()

    private val spending = snapshot?.spending ?: when (portfolio) {
        Portfolio.BASE -> listOf(
            spend("C1", "east", 1100, 300), spend("C2", "west", 950, 250),
            spend("C3", "east", 1050, 400), spend("C4", "west", 900, 300),
            spend("C5", "north", 1100, 600), spend("C6", "north", 1000, 700),
            spend("C7", "south", 1200, 300), spend("C8", "south", 1050, 500),
        )
        Portfolio.SHIFT -> listOf(
            spend("C1", "east", 1200, 840), spend("C2", "west", 1300, 460),
            spend("C3", "east", 1100, 380), spend("C4", "west", 1250, 470),
            spend("C5", "north", 1150, 550), spend("C6", "north", 1200, 240),
            spend("C7", "south", 1250, 750), spend("C8", "south", 1100, 400),
        )
    }
    private val replacements = snapshot?.options ?: listOf(
        Replacement("C1", "X", 90, 2, 2), Replacement("C1", "A", 70, 3, 2),
        Replacement("C2", "X", 95, 2, 1),
        Replacement("C3", "D", 50, 3, 1), Replacement("C3", "B", 50, 3, 1),
        Replacement("C4", "E", 60, 2, 1), Replacement("C5", "F", 20, 4, 1),
        Replacement("C6", "G", 80, 1, 1), Replacement("C7", "H", 90, 1, 1),
        Replacement("C8", "I", 19, 1, 1), Replacement("C8", "J", 30, 1, 0),
        Replacement("C8", "K", 50, 5, 1),
    )

    val spring = AnnotationConfigApplicationContext()
    val catalog: ServiceCatalog

    init {
        fun proxy(name: String, target: Any): Any = ProxyFactory(target).apply {
            isProxyTargetClass = true
            addAdvice(MethodInterceptor { call ->
                if (!call.method.isAnnotationPresent(CodeModeRead::class.java)) {
                    call.proceed()
                } else {
                    val operation = "$name.${call.method.name}"
                    entered.add(operation)
                    call.proceed().also { finished.add(operation) }
                }
            })
        }.proxy
        spring.beanFactory.registerSingleton("accounts", proxy("accounts", Accounts(spending)))
        spring.beanFactory.registerSingleton("care", proxy("care", Care(snapshot?.blocked ?: listOf(if (portfolio == Portfolio.BASE) "C7" else "C6"))))
        spring.beanFactory.registerSingleton("stock", proxy("stock", Stock(replacements)))
        if (provider == null) spring.register(DefaultReads::class.java)
        else {
            spring.beanFactory.registerSingleton("provider", provider)
            spring.register(QueueConfiguration::class.java)
        }
        spring.register(ChangeAgent::class.java)
        spring.refresh()
        catalog = ServiceCatalog.from(spring, Accounts::class.java, Care::class.java, Stock::class.java)
    }

    fun expected(job: ChangeJob): FollowUpReport {
        check(snapshot == null) { "Use the supplied oracle for a snapshot" }
        // Literal answers independently checked against the frozen inputs and task definitions.
        val rows = when (portfolio) {
            Portfolio.BASE -> when (job) {
                ChangeJob.RECOVERY -> listOf(row("C1", 800, "X"), row("C2", 700, "X"), row("C3", 650, "B"), row("C4", 600, "E"), row("C5", 500, "F"))
                ChangeJob.REGIONAL -> listOf(row("C1", 800, "X"), row("C5", 500, "F"), row("C2", 700, "X"))
                ChangeJob.CAPACITY -> listOf(row("C1", 800, "A"), row("C2", 700, "X"))
            }
            Portfolio.SHIFT -> when (job) {
                ChangeJob.RECOVERY -> listOf(row("C2", 840, "X"), row("C4", 780, "E"), row("C3", 720, "B"), row("C5", 600, "F"), row("C7", 500, "H"))
                ChangeJob.REGIONAL -> listOf(row("C3", 720, "B"), row("C5", 600, "F"), row("C7", 500, "H"), row("C2", 840, "X"))
                ChangeJob.CAPACITY -> listOf(row("C2", 840, "X"), row("C3", 720, "B"))
            }
        }
        return FollowUpReport(rows)
    }

    fun verify(job: ChangeJob, report: FollowUpReport) {
        assertEquals(expected(job), report, "Incorrect $portfolio $job report")
        verifyCalls()
    }

    fun verifyCalls() {
        val required = listOf("accounts.history", "care.blocked", "stock.options")
        assertEquals(required, attempts.sorted(), "Unexpected service attempts")
        assertEquals(required, completed.sorted(), "Unexpected completed service calls")
    }

    override fun close() = spring.close()

    private fun spend(id: String, region: String, mean: Int, current: Int) =
        Spending(id, region, listOf(mean - 30, mean + 30, mean - 20, mean + 20, mean - 10, mean + 10), current, 4)

    private fun row(id: String, loss: Int, sku: String) = FollowUp(id, loss, sku)
}
