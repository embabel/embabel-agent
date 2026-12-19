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
package com.embabel.agent.spi.support

import com.embabel.agent.spi.codemode.CodeModeProvider
import com.embabel.agent.test.integration.IntegrationTestUtils
import com.embabel.agent.test.integration.ScriptedLlmOperations
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.NoUniqueBeanDefinitionException
import org.springframework.beans.factory.config.BeanDefinitionCustomizer
import org.springframework.context.support.GenericApplicationContext
import org.springframework.context.support.SimpleThreadScope
import java.util.function.Supplier

class SpringCodeModeProviderTest {

    private fun provider(name: String) = CodeModeProvider { _, _ -> error("Lookup must not invoke $name") }

    private fun GenericApplicationContext.services() =
        IntegrationTestUtils.dummyAgentPlatform(ScriptedLlmOperations(), this).platformServices

    @Test
    fun `without a provider code mode stays disabled`() {
        assertNull(IntegrationTestUtils.dummyAgentPlatform().platformServices.codeModeProvider())
        GenericApplicationContext().use { context ->
            context.refresh()
            assertNull(context.services().codeModeProvider())
        }
    }

    @Test
    fun `each platform resolves its own provider even when bean names match`() {
        GenericApplicationContext().use { first ->
            GenericApplicationContext().use { second ->
                val a = provider("first")
                val b = provider("second")
                first.beanFactory.registerSingleton("environment", a)
                second.beanFactory.registerSingleton("environment", b)
                first.refresh()
                second.refresh()
                val firstServices = first.services()
                val secondServices = second.services()
                assertSame(a, firstServices.codeModeProvider())
                assertSame(b, secondServices.codeModeProvider())
                assertSame(a, firstServices.codeModeProvider())
            }
        }
    }

    @Test
    fun `ambiguous providers fail at lookup`() {
        GenericApplicationContext().use { context ->
            context.beanFactory.registerSingleton("first", provider("first"))
            context.beanFactory.registerSingleton("second", provider("second"))
            context.refresh()
            val services = context.services()
            assertThrows<NoUniqueBeanDefinitionException> { services.codeModeProvider() }
        }
    }

    @Test
    fun `a platform never retains a provider past its Spring scope`() {
        GenericApplicationContext().use { context ->
            val scope = SimpleThreadScope()
            context.beanFactory.registerScope("invocation", scope)
            var id = 0
            context.registerBean(
                "environment", CodeModeProvider::class.java, Supplier { provider("provider-${++id}") },
                BeanDefinitionCustomizer { it.scope = "invocation" },
            )
            context.refresh()
            val services = context.services()
            val first = requireNotNull(services.codeModeProvider())
            assertSame(first, services.codeModeProvider())
            assertSame(first, scope.remove("environment"))
            assertNotSame(first, requireNotNull(services.codeModeProvider()))
        }
    }
}
