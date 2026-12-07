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
package com.embabel.agent.api.tool.config

import com.embabel.agent.api.common.Asyncer
import com.embabel.agent.api.tool.config.ToolLoopConfiguration.ExecutorType
import com.embabel.agent.api.tool.config.ToolLoopConfiguration.ToolLoopType
import com.embabel.agent.spi.config.spring.ToolLoopFactoryConfiguration
import com.embabel.agent.spi.loop.ToolLoopFactory
import com.embabel.agent.spi.support.ExecutorAsyncer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestPropertySource
import java.time.Duration
import java.util.concurrent.Executors

/**
 * Spring Boot integration test for [ToolLoopConfiguration] properties binding.
 * Tests include deprecated executor properties to ensure backward compatibility.
 */
@Suppress("DEPRECATION")
@SpringBootTest(classes = [ToolLoopConfigurationIntegrationTest.TestConfig::class])
@TestPropertySource(
    properties = [
        "embabel.agent.platform.toolloop.type=parallel",
        "embabel.agent.platform.toolloop.max-iterations=15",
        "embabel.agent.platform.toolloop.parallel.per-tool-timeout=20s",
        "embabel.agent.platform.toolloop.parallel.batch-timeout=45s",
        "embabel.agent.platform.toolloop.parallel.executor-type=fixed",
        "embabel.agent.platform.toolloop.parallel.fixed-pool-size=8",
    ]
)
class ToolLoopConfigurationIntegrationTest {

    @EnableConfigurationProperties(ToolLoopConfiguration::class)
    @Import(ToolLoopFactoryConfiguration::class)
    class TestConfig {
        @Bean
        fun asyncer(): Asyncer = ExecutorAsyncer(Executors.newSingleThreadExecutor())
    }

    @Autowired
    lateinit var config: ToolLoopConfiguration

    @Autowired
    lateinit var toolLoopFactory: ToolLoopFactory

    @Test
    fun `properties are bound correctly`() {
        assertEquals(ToolLoopType.PARALLEL, config.type)
        assertEquals(15, config.maxIterations)
    }

    /**
     * The setting is the cap for every loop whose call sets none; the configuration docs tell
     * users to raise it for retry headroom.
     */
    @Test
    fun `max-iterations setting is the tool loop factory's default cap`() {
        assertEquals(15, toolLoopFactory.defaultMaxIterations)
    }

    @Test
    fun `parallel mode properties are bound correctly`() {
        assertEquals(Duration.ofSeconds(20), config.parallel.perToolTimeout)
        assertEquals(Duration.ofSeconds(45), config.parallel.batchTimeout)
        assertEquals(ExecutorType.FIXED, config.parallel.executorType)
        assertEquals(8, config.parallel.fixedPoolSize)
    }
}
