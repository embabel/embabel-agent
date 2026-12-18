package com.embabel.agent.codemode.prototype.g.remote

import com.embabel.agent.codemode.prototype.f.api.*
import com.embabel.agent.codemode.prototype.f.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.g.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

class ServicePolicyParityTest {
    class Vault {
        val effects = mutableListOf<String>()

        @CodeModeRead
        fun lookup(id: String): String {
            effects += "lookup $id"
            return PROTECTED
        }

        @CodeModeWrite
        fun issue(id: String): String {
            effects += "issue $id"
            return PROTECTED
        }
    }

    @Test
    fun `local service policy`() = checkPolicy(ServiceSandbox(RhinoProvider()))

    @Test
    @EnabledIfEnvironmentVariable(named = "G_SANDBOX_SSH", matches = ".+")
    fun `remote service policy`() {
        val provider = RemoteProvider()
        checkPolicy(ServiceSandbox(provider))
        assertEquals(
            listOf(listOf("vault.lookup"), listOf("vault.issue"), listOf("vault.issue")),
            provider.sessions.map { it.operations },
        )
    }

    private fun checkPolicy(sandbox: ServiceSandbox) {
        val vault = Vault()
        val grants = mutableListOf<Boolean>()
        val catalog = ServiceCatalog.of(vault).allowWrite("vault.issue") { args ->
            // Issuing the token consumes the grant before the reply can be released.
            (args.path("id").asString() == "A" && vault.effects.isEmpty()).also { grants += it }
        }
        val env = ServiceEnvironment(catalog, String::class.java, String::class.java)
            .withAssessment { id, candidate, calls ->
                val write = calls.singleOrNull { it.isWrite }
                if (write != null && write.operation == "vault.issue" &&
                    write.arguments.path("id").asString() == id && write.value.asString() == candidate
                ) Assessment.Supported(candidate) else Assessment.Rejected("Missing matching issue")
            }
        fun program(method: String) = env.program(
            "function main(id) { try { return vault.$method(id); } catch (e) { return 'fallback'; } }"
        )
        val read = program("lookup")
        val write = program("issue")
        val checks = mutableListOf<String>()
        val denied = env.withAccess { operation, _ ->
            checks += operation
            false
        }

        val deniedWrite = Receipt("vault.issue", Disposition.DENIED, isWrite = true)
        val lookup = sandbox.run(denied, read, "A")
        val issue = sandbox.run(denied, write, "A")
        assertEquals(Status.REJECTED, lookup.status)
        assertEquals(Status.REJECTED, issue.status)
        checkDenied(lookup, Receipt("vault.lookup", Disposition.DENIED))
        checkDenied(issue, deniedWrite.copy(writeMayHaveRun = false))
        assertFalse(issue.writeMayHaveRun)
        assertEquals(listOf("vault.lookup", "vault.issue"), checks)
        assertTrue(grants.isEmpty())
        assertTrue(vault.effects.isEmpty())

        val revoked = sandbox.run(env, write, "A")
        checkDenied(revoked, deniedWrite)
        assertTrue(revoked.writeMayHaveRun)
        assertEquals(listOf(true, false), grants)
        assertEquals(listOf("issue A"), vault.effects)
    }

    private fun checkDenied(outcome: Outcome<String>, receipt: Receipt) {
        assertEquals(listOf(receipt), outcome.receipts)
        assertNotEquals(Status.ACCEPTED, outcome.status)
        assertNotEquals(Status.PARTIAL, outcome.status)
        assertNull(outcome.value)
        assertTrue(outcome.gaps.none { PROTECTED in it })
    }

    private companion object {
        const val PROTECTED = "vault-only-token"
    }
}
