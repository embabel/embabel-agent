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
package com.embabel.agent.api.annotation

import org.jetbrains.annotations.ApiStatus
import kotlin.reflect.KClass

/**
 * Select exact code mode service views and the metadata rows available to an Action.
 * A class declaration is the default and maximum for its Actions. A method can
 * declare its own complete subset. Each type must be an approved, registered declaring view.
 * Types match exactly, never by name or assignability. The declaration limits what a
 * program may use. It does not select a runtime, require a program or opt ordinary Tools in.
 *
 * @param value declaring service view classes or interfaces, such as `InventoryLookup::class`
 * @param actions registered Action names whose descriptions may be listed
 * @param agents registered agent names whose descriptions may be listed
 */
@ApiStatus.Experimental
@MustBeDocumented
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
annotation class CodeModeScope(
    vararg val value: KClass<*>,
    val actions: Array<String> = [],
    val agents: Array<String> = [],
)
