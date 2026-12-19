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
package com.embabel.agent.api.annotation.support

import com.embabel.agent.api.annotation.CodeModeScope
import com.embabel.agent.api.codemode.CodeModeSelection
import com.embabel.agent.api.common.support.MultiTransformationAction
import com.embabel.agent.core.Action
import org.springframework.core.annotation.MergedAnnotations
import org.springframework.util.ReflectionUtils
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.Method

/** Resolve declarations while the reader still has the actual methods and user class. */
internal class CodeModeScopes(
    type: Class<*>,
    methods: List<Method>,
    enclosingScope: CodeModeSelection? = null,
) {
    val ceiling = resolve(type, enclosingScope)

    init {
        ReflectionUtils.doWithMethods(type, { method ->
            require(method in methods) { "@CodeModeScope requires a registered @Action on $method" }
        }, { !it.isSynthetic && it.isAnnotationPresent(CodeModeScope::class.java) })
    }

    fun bind(method: Method, action: Action) {
        val scope = resolve(method, ceiling) ?: return
        require(action is MultiTransformationAction<*>) {
            "Action method manager cannot bind @CodeModeScope on $method"
        }
        action.bindCodeModeScope(scope)
    }

    private fun resolve(element: AnnotatedElement, parent: CodeModeSelection?): CodeModeSelection? {
        val declarations = MergedAnnotations.from(element, MergedAnnotations.SearchStrategy.TYPE_HIERARCHY)
            .stream(CodeModeScope::class.java)
            .map {
                CodeModeSelection(
                    it.getClassArray("value").toSet(),
                    it.getStringArray("actions").toSet(),
                    it.getStringArray("agents").toSet(),
                )
            }
            .toList()
        val selected = declarations.firstOrNull() ?: return parent
        // An override must also respect inherited declarations, including those on interfaces.
        require(parent?.includes(selected) != false && declarations.all { it.includes(selected) }) {
            "Code mode scope on $element exceeds its enclosing or inherited declaration"
        }
        return selected
    }
}
