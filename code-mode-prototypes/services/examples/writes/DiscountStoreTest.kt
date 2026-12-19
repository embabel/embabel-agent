package com.embabel.agent.codemode.prototype.services.writes

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DiscountStoreTest {
    @Test
    fun `reopening the database recovers the committed receipt even when the reply was lost`(@TempDir path: Path) {
        val original = DiscountStore(path).apply("C41", 6_000)
        val reopened = DiscountStore(path)
        assertEquals(original, reopened.find("C41"))
        assertEquals(original, reopened.apply("C41", 6_000))
        assertEquals(4_000, reopened.balance("C41"))
        assertEquals(10_000, reopened.balance("C73"))
        assertNull(reopened.find("C73"))
    }

    @Test
    fun `concurrent attempts on separate connections produce one debit and one receipt`(@TempDir path: Path) {
        val stores = List(4) { DiscountStore(path) }
        val start = CyclicBarrier(stores.size)
        Executors.newFixedThreadPool(stores.size).use { pool ->
            val calls = stores.map { store ->
                pool.submit<DiscountReceipt> {
                    start.await(10, TimeUnit.SECONDS)
                    store.apply("C73", 1_000)
                }
            }
            val receipts = calls.map { it.get(20, TimeUnit.SECONDS) }
            assertEquals(stores.first().find("C73"), receipts.distinct().single())
            assertEquals(9_000, stores.first().balance("C73"))
        }
    }

    @Test
    fun `failure between updating the balance and inserting the receipt rolls back both`(@TempDir path: Path) {
        val interrupted = DiscountStore(path) { error("Simulated failure after debit") }
        assertThrows(IllegalStateException::class.java) { interrupted.apply("C41", 1_000) }
        val reopened = DiscountStore(path)
        assertNull(reopened.find("C41"))
        assertEquals(10_000, reopened.balance("C41"))
        assertEquals(9_000, reopened.apply("C41", 1_000).balanceCents)
    }

    @Test
    fun `a changed amount conflicts and invalid requests cannot create a renewal`(@TempDir path: Path) {
        val store = DiscountStore(path)
        val original = store.apply("C41", 1_000)
        assertThrows(IllegalArgumentException::class.java) { store.apply("C41", 500) }
        assertThrows(IllegalArgumentException::class.java) { store.apply("unknown", 1_000) }
        assertThrows(IllegalArgumentException::class.java) { store.apply("C73", -1) }
        assertThrows(IllegalArgumentException::class.java) { store.apply("C73", 10_001) }
        assertNull(store.find("unknown"))
        assertNull(store.find("C73"))
        assertEquals(original, store.find("C41"))
        assertEquals(9_000, store.balance("C41"))
    }
}
