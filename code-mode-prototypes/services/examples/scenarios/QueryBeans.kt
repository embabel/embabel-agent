package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.annotation.CodeModeRead
import dev.langchain4j.agent.tool.Tool as LangChainTool
import org.springframework.ai.tool.annotation.Tool
import org.springframework.jdbc.core.ResultSetExtractor
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.stereotype.Service
import org.sqlite.ProgressHandler
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteConnection
import org.sqlite.SQLiteLimits
import java.sql.ResultSet

data class Filter(val region: String, val minimum: Int)
data class Score(val customer: String, val score: Int)
data class Report(val rows: List<Score>)

// This projection is synthetic. No connection to a shared application database exists.
internal object Storefront {
    val customers = listOf("C17" to "west", "C24" to "west", "C39" to "west", "C41" to "east", "C56" to "east")
    data class Purchase(val id: String, val customer: String, val state: String, val lines: List<Int>, val refunds: List<Int>) {
        val net get() = lines.sum() - refunds.sum()
    }
    val orders = listOf(
        Purchase("O1", "C17", "PAID", listOf(400, 500), listOf(100, 50)),
        Purchase("O2", "C17", "PAID", listOf(250), emptyList()),
        Purchase("O3", "C24", "PAID", listOf(1000), emptyList()),
        Purchase("O4", "C39", "PAID", listOf(700), listOf(100)),
        Purchase("O5", "C39", "PENDING", listOf(5000), emptyList()),
        Purchase("O6", "C41", "PAID", listOf(1500, 50), listOf(50)),
        Purchase("O7", "C56", "PENDING", listOf(9000), emptyList()),
    )
    val nodes = customers.map { (id, region) -> mapOf("id" to id, "region" to region) }
    val purchases = orders.map { mapOf("id" to it.id, "customerId" to it.customer, "state" to it.state, "cents" to it.net) }
}

private const val SQL_DESCRIPTION =
    "SQLite. customers(id, region), orders(id, customer_id, state), lines(order_id, cents), refunds(order_id, cents). " +
        "Use one SELECT or WITH, no semicolon or comments. Bind :region and :minimum. Return exactly customer (text), " +
        "score (integer), at most 10 rows. Multiple lines and refunds are possible per order. Paid state is 'PAID'."

@Service
class SalesReports internal constructor(private val purchases: List<Storefront.Purchase> = Storefront.orders) {
    @CodeModeRead(SQL_DESCRIPTION, maxCalls = 1)
    @Tool(description = SQL_DESCRIPTION)
    @LangChainTool(SQL_DESCRIPTION)
    fun sql(statement: String, region: String, minimum: Int): List<Score> {
        require(statement.length in 1..4096 && !statement.contains(';') && "--" !in statement && "/*" !in statement)
        require(Regex("(?i)^\\s*(WITH|SELECT)\\b").containsMatchIn(statement))
        require(":region" in statement && ":minimum" in statement)
        // An isolated, disposable projection per callback. The SELECT wrapper is for shape and row budget.
        val config = SQLiteConfig().apply { enableLoadExtension(false) }
        return config.createConnection("jdbc:sqlite::memory:").use { connection ->
            val source = SingleConnectionDataSource(connection, true)
            val sql = NamedParameterJdbcTemplate(source)
            val db = sql.jdbcTemplate
            db.execute("CREATE TABLE customers(id TEXT PRIMARY KEY, region TEXT)")
            db.execute("CREATE TABLE orders(id TEXT PRIMARY KEY, customer_id TEXT, state TEXT)")
            db.execute("CREATE TABLE lines(order_id TEXT, cents INTEGER)")
            db.execute("CREATE TABLE refunds(order_id TEXT, cents INTEGER)")
            Storefront.customers.forEach { (id, area) -> db.update("INSERT INTO customers VALUES (?, ?)", id, area) }
            purchases.forEach { order ->
                db.update("INSERT INTO orders VALUES (?, ?, ?)", order.id, order.customer, order.state)
                order.lines.forEach { db.update("INSERT INTO lines VALUES (?, ?)", order.id, it) }
                order.refunds.forEach { db.update("INSERT INTO refunds VALUES (?, ?)", order.id, it) }
            }
            db.execute("PRAGMA query_only = ON")
            connection as SQLiteConnection
            connection.setLimit(SQLiteLimits.SQLITE_LIMIT_ATTACHED, 0)
            connection.setLimit(SQLiteLimits.SQLITE_LIMIT_LENGTH, 65536)
            connection.setLimit(SQLiteLimits.SQLITE_LIMIT_VARIABLE_NUMBER, 16)
            ProgressHandler.setHandler(connection, 1000, object : ProgressHandler() {
                private var remaining = 200
                override fun progress() = if (--remaining > 0) 0 else 1
            })
            sql.query(
                "SELECT * FROM ($statement) LIMIT 11",
                mapOf("region" to region, "minimum" to minimum),
                ResultSetExtractor { rs -> rows(rs) },
            )!!
        }
    }

    private fun rows(rs: ResultSet): List<Score> = buildList {
        val columns = rs.metaData
        require((1..columns.columnCount).map(columns::getColumnLabel) == listOf("customer", "score"))
        while (rs.next()) {
            val id = rs.getObject(1)
            val amount = rs.getObject(2)
            require(size < 10 && id is String && id.length in 1..32 && amount is Int)
            add(Score(id, amount))
        }
    }
}

@Service
class OrderGraph(private val read: (String, Map<String, Any>) -> List<Pair<String, Int>>) {
    @CodeModeRead(
        "Cypher. (c:Customer)-[:PLACED]->(o:Order). c.id, c.region, o.state ('PAID' or 'PENDING'), o.cents (net). " +
            "Bind \$region and \$minimum. One MATCH, WHERE, WITH, RETURN and ORDER BY. Use c and o as aliases, " +
            "sum(o.cents) AS score, c.id AS customer. Return exactly customer, score, at most 10 rows. No semicolon.",
        maxCalls = 1,
    )
    fun cypher(statement: String, region: String, minimum: Int): List<Score> {
        // Deliberately small vocabulary for this synthetic read. No procedures or additional clauses.
        require(statement.length in 1..2048 && statement.trimStart().startsWith("MATCH ", ignoreCase = true))
        require("\$region" in statement && "\$minimum" in statement)
        val body = statement.replace(Regex("""(?i)\s+LIMIT\s+(?:[1-9]|10)\s*$"""), "")
        val words = Regex("""[A-Za-z_][A-Za-z_0-9]*""")
        val allowed = setOf("MATCH", "C", "CUSTOMER", "PLACED", "O", "ORDER", "WHERE", "REGION", "AND",
            "STATE", "PAID", "WITH", "SUM", "CENTS", "AS", "SCORE", "MINIMUM", "RETURN", "ID", "BY", "DESC", "ASC")
        require(words.findAll(body).all { it.value.uppercase() in allowed })
        require(words.replace(body, "").all { it in " \n\t\r(){}-[]:.>=,$'" })
        require("//" !in statement && "--" !in statement)
        return read(statement, mapOf("region" to region, "minimum" to minimum)).also { require(it.size <= 10) }
            .map { (id, amount) -> require(id.length in 1..32); Score(id, amount) }
    }
}
