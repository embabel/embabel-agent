package com.embabel.agent.codemode.prototype.services.examples

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.test.unit.FakeOperationContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.aop.support.AopUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.stereotype.Service
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus
import org.springframework.transaction.support.TransactionSynchronizationManager

class InventoryTransactionTest {
    data class StockReport(val available: Int)

    fun interface InventoryRepository {
        fun available(sku: String): Int
    }

    @Service
    class InventoryService(private val repository: InventoryRepository) {
        @CodeModeRead
        @Transactional(readOnly = true)
        fun available(sku: String): Int = repository.available(sku)

        @Transactional(readOnly = true)
        fun unitCost(sku: String): Int = error("Unit cost is private")
    }

    @Test
    fun `the callback opens and commits a read only transaction for the opted in method`() {
        checkInventory(ServiceSandbox(RhinoProvider()))
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    fun `the remote callback also enters the transaction on the host`() {
        checkInventory(ServiceSandbox(RemoteProvider()))
    }

    private fun checkInventory(sandbox: ServiceSandbox) {
        AnnotationConfigApplicationContext(Beans::class.java).use { spring ->
            val inventoryService = spring.getBean(InventoryService::class.java)
            assertTrue(AopUtils.isCglibProxy(inventoryService))
            val context = FakeOperationContext.create()
            context.expectResponse(Draft("""
                function main(input) {
                  if (typeof inventoryService.unitCost !== 'undefined') throw new Error('Unexpected method');
                  return {available: inventoryService.available('tea')};
                }
            """.trimIndent()))

            val report = ServicePrograms.using(context, sandbox)
                .withServices(inventoryService)
                .createObject<StockReport>("Check stock")

            assertEquals(StockReport(12), report)
            assertFalse(context.llmInvocations.single().prompt.contains("unitCost"))
            assertEquals(listOf("begin readOnly=true", "read tea", "commit"), spring.getBean(Transactions::class.java).events)
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement(proxyTargetClass = true)
    @Import(InventoryService::class)
    class Beans {
        @Bean fun transactions() = Transactions()

        @Bean fun repository(transactions: Transactions) = InventoryRepository { sku ->
            check(TransactionSynchronizationManager.isActualTransactionActive())
            check(TransactionSynchronizationManager.isCurrentTransactionReadOnly())
            transactions.events.add("read $sku")
            12
        }
    }

    class Transactions : AbstractPlatformTransactionManager() {
        val events = mutableListOf<String>()
        override fun doGetTransaction() = Any()
        override fun doBegin(transaction: Any, definition: TransactionDefinition) {
            events.add("begin readOnly=${definition.isReadOnly}")
        }
        override fun doCommit(status: DefaultTransactionStatus) {
            events.add("commit")
        }
        override fun doRollback(status: DefaultTransactionStatus) {
            events.add("rollback")
        }
    }
}
