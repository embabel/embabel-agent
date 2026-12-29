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
package com.embabel.agent.sandbox.docker

import com.embabel.agent.sandbox.ExecutionArtifact
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class DockerExecutorArtifactsTest {
    @TempDir
    lateinit var root: Path

    private val executor = DockerExecutor("unused")

    @Test
    fun `regular output is copied and remains available after workspace cleanup`() {
        val output = Files.createDirectory(root.resolve("output"))
        Files.writeString(output.resolve("report.txt"), "report")
        val nested = Files.createDirectories(output.resolve("work/intermediate"))
        Files.writeString(nested.resolve("draft.txt"), "draft")

        val artifact = assertIs<ExecutionArtifact.File>(executor.collectAndCopyArtifacts(output).single())
        try {
            executor.cleanupDirectory(output)
            assertFalse(Files.exists(output))
            assertEquals("report.txt", artifact.name)
            assertEquals(6L, artifact.sizeBytes)
            assertEquals("report", Files.readString(artifact.path))
        } finally {
            executor.cleanupDirectory(artifact.path.parent)
        }
    }

    @Test
    fun `artifact collection skips file links and cleanup leaves directory link targets intact`() {
        val output = Files.createDirectory(root.resolve("output"))
        val sibling = Files.createDirectory(root.resolve("sibling"))
        val fixture = Files.writeString(sibling.resolve("fixture.txt"), "fixture")
        Files.writeString(output.resolve("report.txt"), "report")
        link(output.resolve("file-link"), fixture)
        link(output.resolve("directory-link"), sibling)

        val artifacts = executor.collectAndCopyArtifacts(output)
        try {
            assertEquals(listOf("report.txt"), artifacts.map { it.name })
            executor.cleanupDirectory(output)
            assertFalse(Files.exists(output))
            assertEquals("fixture", Files.readString(fixture))
        } finally {
            artifacts.filterIsInstance<ExecutionArtifact.File>().forEach { executor.cleanupDirectory(it.path.parent) }
        }
    }

    private fun link(path: Path, target: Path) {
        try {
            Files.createSymbolicLink(path, target)
        } catch (e: IOException) {
            if (!System.getProperty("os.name").startsWith("Windows")) throw e
            assumeTrue(false, "Symbolic links are unavailable on this Windows host")
        } catch (_: UnsupportedOperationException) {
            assumeTrue(false, "This test filesystem does not support symbolic links")
        }
    }
}
