package com.embabel.agent.codemode.prototype.services.writes

import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

data class DiscountReceipt(
    val customerId: String,
    val amountCents: Int,
    val balanceCents: Int,
    val receiptId: String,
)

/** One database per tenant, renewal period and campaign. The customer completes the business key. */
class DiscountStore @JvmOverloads constructor(path: Path, private val afterDebit: () -> Unit = {}) {
    private val url = "jdbc:h2:file:${path.toAbsolutePath().resolve("renewals")};WRITE_DELAY=0;LOCK_TIMEOUT=10000"

    init {
        DriverManager.getConnection(url).use { db ->
            db.createStatement().use { sql ->
                sql.execute("""
                    CREATE TABLE IF NOT EXISTS renewal (
                        customer_id VARCHAR PRIMARY KEY,
                        balance_cents INT NOT NULL CHECK (balance_cents >= 0)
                    )
                """.trimIndent())
                sql.execute("""
                    CREATE TABLE IF NOT EXISTS discount (
                        customer_id VARCHAR PRIMARY KEY REFERENCES renewal(customer_id),
                        amount_cents INT NOT NULL CHECK (amount_cents > 0),
                        balance_cents INT NOT NULL,
                        receipt_id VARCHAR NOT NULL UNIQUE
                    )
                """.trimIndent())
                // Reopening the fixture must leave existing balances intact.
                sql.executeUpdate("""
                    INSERT INTO renewal (customer_id, balance_cents)
                    SELECT id, 10000 FROM (VALUES ('C41'), ('C25'), ('C73')) AS seed(id)
                    WHERE NOT EXISTS (SELECT 1 FROM renewal WHERE customer_id = seed.id)
                """.trimIndent())
            }
        }
    }

    fun find(customerId: String): DiscountReceipt? =
        DriverManager.getConnection(url).use { find(it, customerId) }

    fun balance(customerId: String): Int =
        DriverManager.getConnection(url).use { balance(it, customerId, lock = false) }

    fun apply(customerId: String, amountCents: Int): DiscountReceipt = DriverManager.getConnection(url).use { db ->
        db.autoCommit = false
        try {
            // Lock before checking the receipt so overlapping attempts see the winner's commit.
            val balance = balance(db, customerId, lock = true)
            val receipt = find(db, customerId)?.also {
                require(it.amountCents == amountCents) { "A different discount was already applied to this renewal" }
            } ?: run {
                require(amountCents in 1..balance) { "Invalid discount amount" }
                record(db, DiscountReceipt(customerId, amountCents, balance - amountCents, UUID.randomUUID().toString()))
            }
            db.commit()
            receipt
        } catch (failure: Throwable) {
            runCatching { db.rollback() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    private fun record(db: Connection, receipt: DiscountReceipt): DiscountReceipt {
        db.prepareStatement("UPDATE renewal SET balance_cents = ? WHERE customer_id = ?").use {
            it.setInt(1, receipt.balanceCents)
            it.setString(2, receipt.customerId)
            check(it.executeUpdate() == 1)
        }
        afterDebit()
        val insert = "INSERT INTO discount (customer_id, amount_cents, balance_cents, receipt_id) VALUES (?, ?, ?, ?)"
        db.prepareStatement(insert).use {
            it.setString(1, receipt.customerId)
            it.setInt(2, receipt.amountCents)
            it.setInt(3, receipt.balanceCents)
            it.setString(4, receipt.receiptId)
            check(it.executeUpdate() == 1)
        }
        return receipt
    }

    private fun balance(db: Connection, customerId: String, lock: Boolean): Int {
        val sql = "SELECT balance_cents FROM renewal WHERE customer_id = ?" + if (lock) " FOR UPDATE" else ""
        return db.prepareStatement(sql).use { query ->
            query.setString(1, customerId)
            query.executeQuery().use { row ->
                require(row.next()) { "Unknown renewal" }
                row.getInt(1)
            }
        }
    }

    private fun find(db: Connection, customerId: String): DiscountReceipt? {
        val sql = "SELECT amount_cents, balance_cents, receipt_id FROM discount WHERE customer_id = ?"
        return db.prepareStatement(sql).use { query ->
            query.setString(1, customerId)
            query.executeQuery().use { row ->
                if (row.next()) DiscountReceipt(customerId, row.getInt(1), row.getInt(2), row.getString(3)) else null
            }
        }
    }
}
