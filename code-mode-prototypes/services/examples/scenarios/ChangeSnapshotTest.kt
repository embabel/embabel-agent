package com.embabel.agent.codemode.prototype.services.scenarios

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

class ChangeSnapshotTest {
    @Test
    fun exportFixtures() {
        val snapshots = Portfolio.entries.associate { portfolio ->
            ChangeFixture(portfolio).use { fixture ->
                portfolio.name to mapOf(
                    "spending" to fixture.spring.getBean(Accounts::class.java).history(),
                    "blocked" to fixture.spring.getBean(Care::class.java).blocked(),
                    "options" to fixture.spring.getBean(Stock::class.java).options(),
                )
            }
        }
        val output = Path.of("target", "change-fixtures.json")
        Files.createDirectories(output.parent)
        Files.writeString(output, pilotJson.writeValueAsString(snapshots))
        val frozen = Path.of("services/flows/recovery/fixtures.json")
        assertEquals(pilotJson.readTree(Files.readString(frozen)), pilotJson.readTree(Files.readString(output)))
    }
}
