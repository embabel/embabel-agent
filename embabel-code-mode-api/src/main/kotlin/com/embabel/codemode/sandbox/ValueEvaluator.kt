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
package com.embabel.codemode.sandbox

/**
 * Trusted engine for a closed calculation. The source and original pre-checked JSON are the only
 * inputs. Enforce the selected language, numeric semantics and resource limits within the engine.
 * The host checks JSON syntax and byte ceilings but cannot impose a deadline on this synchronous
 * call. Never expose host objects, invoke services or fall back to another engine.
 *
 * Return exactly one JSON value. The literal "null" is JSON for the application to assess.
 * A missing Java return or an exception is an evaluation failure. Propagate interruption.
 */
fun interface ValueEvaluator {
    @Throws(InterruptedException::class)
    fun evaluate(source: String, inputJson: String): String
}
