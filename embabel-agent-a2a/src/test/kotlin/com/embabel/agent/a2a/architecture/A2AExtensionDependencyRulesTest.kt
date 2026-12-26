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
package com.embabel.agent.a2a.architecture

import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.junit.AnalyzeClasses
import com.tngtech.archunit.junit.ArchTest
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Tag

/** Core A2A works only through the extension SPI, so no extension can become a dependency of core. */
@Tag("architecture")
@AnalyzeClasses(
    packages = ["com.embabel.agent.a2a"],
    importOptions = [ImportOption.DoNotIncludeTests::class]
)
class A2AExtensionDependencyRulesTest {

    @ArchTest
    val coreShouldNotDependOnExtensions: ArchRule =
        noClasses().that().resideOutsideOfPackage("com.embabel.agent.a2a.extension..")
            .should().dependOnClassesThat().resideInAPackage("com.embabel.agent.a2a.extension..")
            .because("core A2A works through the extension SPI and must not know any extension")
}
