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

import com.embabel.agent.core.PlanChecker
import com.embabel.common.util.loggerFor
import org.springframework.beans.BeanUtils
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.core.annotation.AnnotationAwareOrderComparator
import org.springframework.core.type.filter.AssignableTypeFilter
import org.springframework.stereotype.Component
import org.springframework.util.ClassUtils

/**
 * [PlanChecker]s found on the classpath in the comma-separated packages of
 * `embabel.agent.plan-checkers.packages`. Nothing is scanned when no package is set.
 *
 * Checkers are plain classes with a no-arg constructor; they need not be Spring beans.
 * They run in `@Order` / `Ordered` order, then by class name.
 * A class that cannot be instantiated is logged and skipped,
 * or fails startup when `embabel.agent.plan-checkers.fail-on-error` is true.
 */
@Component
internal class PlanCheckerRegistry(
    @Value("\${embabel.agent.plan-checkers.packages:}")
    packages: String,
    @Value("\${embabel.agent.plan-checkers.fail-on-error:false}")
    private val failOnError: Boolean,
) {

    private val logger = loggerFor<PlanCheckerRegistry>()

    val planCheckers: List<PlanChecker> = packages.split(",")
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .let { scan(it) }

    private fun scan(packages: List<String>): List<PlanChecker> {
        if (packages.isEmpty()) return emptyList()
        val scanner = ClassPathScanningCandidateComponentProvider(false)
        scanner.addIncludeFilter(AssignableTypeFilter(PlanChecker::class.java))
        val classNames = packages
            .flatMap { scanner.findCandidateComponents(it) }
            .mapNotNull { it.beanClassName }
            .toSortedSet()
        val checkers = classNames
            .mapNotNull { instantiate(it) }
            .sortedWith(AnnotationAwareOrderComparator.INSTANCE)
        logger.info("Found {} plan checkers in {}: {}", checkers.size, packages, checkers.map { it.javaClass.name })
        return checkers
    }

    private fun instantiate(className: String): PlanChecker? =
        try {
            BeanUtils.instantiateClass(ClassUtils.forName(className, ClassUtils.getDefaultClassLoader())) as PlanChecker
        } catch (e: Exception) {
            if (failOnError) {
                throw IllegalStateException("Failed to instantiate plan checker '$className': ${e.message}", e)
            }
            logger.error("Failed to instantiate plan checker '{}': {}", className, e.message, e)
            null
        }
}
