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
package com.embabel.agent.codemode.prototype.usecases

import java.security.MessageDigest

/**
 * The shape an authoring model is asked to fill in. Every alternative gets one of these
 * from the existing structured-output call on the prompt runner. Getting a draft back
 * runs nothing and checks nothing about what the program will later return.
 */
data class ProgramDraft(
    val language: String,
    val entryPoint: String,
    val source: String,
)

/** Names of the host operations the sample programs ask for. */
object SampleOperations {
    const val PLACES_SEARCH = "places.search"
    const val CLASSIFY_AMBIENCE = "model.classifyAmbience"
    const val RECORDS_READ = "records.read"
}

/**
 * Program text of the kind a model might return, or an application might maintain itself.
 *
 * The text is illustrative. The guest language is an open decision, and nothing in these
 * prototypes parses or runs it. Each text is paired with a canned Kotlin stand-in, found
 * by content digest, that plays the guest's part in the examples.
 */
object SamplePrograms {

    /** Use cases A and B: search by interest, label what has no ambience yet, rank quiet places by distance. */
    val RANKING = ProgramDraft(
        language = "javascript",
        entryPoint = "rank",
        source = """
            export async function rank({ city, visitDate, interests, maxPlaces }, host) {
              const found = new Map();
              for (const category of interests) {
                for (const place of await host.call("places.search", { area: city, category })) {
                  if (!found.has(place.id)) found.set(place.id, place);
                }
              }
              const unlabelled = [...found.values()].filter(p => p.ambience == null).slice(0, 4);
              let labels = {};
              if (unlabelled.length > 0) {
                try {
                  labels = await host.call("model.classifyAmbience", {
                    items: unlabelled.map(p => ({ id: p.id, description: p.description })),
                    labels: ["quiet", "busy", "unknown"],
                  });
                } catch (fault) { /* leave them unknown */ }
              }
              const ranked = [...found.values()]
                .map(p => ({ ...p, ambience: p.ambience ?? labels[p.id] ?? "unknown",
                             labelSource: p.ambience ? "service" : (labels[p.id] ? "model" : "none") }))
                .filter(p => p.ambience !== "busy")
                .sort((a, b) => (a.ambience === "quiet" ? 0 : 1) - (b.ambience === "quiet" ? 0 : 1)
                             || a.distanceMetres - b.distanceMetres)
                .slice(0, maxPlaces);
              return {
                placeIds: ranked.map(p => p.id),
                evidence: Object.fromEntries(ranked.map(p =>
                  [p.id, ["search:" + p.category, "ambience:" + p.labelSource]])),
              };
            }
        """.trimIndent(),
    )

    /** Use case C: read each selected record through the host and return nothing. */
    val ACCESS_CHECK = ProgramDraft(
        language = "javascript",
        entryPoint = "verify",
        source = """
            export async function verify({ recordRefs }, host) {
              for (const ref of recordRefs) {
                try { await host.call("records.read", { ref }); } catch (fault) { /* carry on */ }
              }
            }
        """.trimIndent(),
    )

    /** Use case D: a weighted score with ties. It asks the host for nothing. */
    val SCORING = ProgramDraft(
        language = "javascript",
        entryPoint = "score",
        source = """
            export function score({ rows, weights }) {
              const scores = Object.fromEntries(rows.map(r =>
                [r.id, weights.walk * r.walkMinutes + weights.price * r.price]));
              const byScore = new Map();
              for (const [id, s] of Object.entries(scores)) {
                byScore.set(s, [...(byScore.get(s) ?? []), id]);
              }
              return { scores, ties: [...byScore.values()].filter(ids => ids.length > 1) };
            }
        """.trimIndent(),
    )

    /** A stable name for a piece of program text: the SHA-256 of its source. */
    fun digestOf(source: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(source.toByteArray())
            .joinToString("") { "%02x".format(it) }
            .let { "sha256:${it.take(16)}" }

    /**
     * The canned stand-in for a known sample text, as a fresh guest ready to start.
     * Fails for text it does not know, because nothing here can interpret a program.
     */
    fun standInFor(source: String): ScriptedGuest =
        ScriptedGuest(
            standIns[digestOf(source)]
                ?: error("No stand-in for this program text. The prototypes cannot run real programs."),
        )

    private val standIns: Map<String, GuestBody> = mapOf(
        digestOf(RANKING.source) to { arguments -> rank(arguments) },
        digestOf(ACCESS_CHECK.source) to { arguments -> verify(arguments) },
        digestOf(SCORING.source) to { arguments -> score(arguments) },
    )

    @Suppress("UNCHECKED_CAST")
    private suspend fun GuestScope.rank(arguments: Map<String, Any?>): Any? {
        val city = arguments["city"] as String
        val interests = arguments["interests"] as List<String>
        val maxPlaces = (arguments["maxPlaces"] as Number).toInt()

        val found = LinkedHashMap<String, Map<String, Any?>>()
        for (category in interests) {
            val matches = call(SampleOperations.PLACES_SEARCH, mapOf("area" to city, "category" to category))
            (matches as List<Map<String, Any?>>).forEach { found.putIfAbsent(it["id"] as String, it) }
        }

        val unlabelled = found.values.filter { it["ambience"] == null }.take(4)
        var labels: Map<String, String> = emptyMap()
        if (unlabelled.isNotEmpty()) {
            try {
                labels = call(
                    SampleOperations.CLASSIFY_AMBIENCE,
                    mapOf(
                        "items" to unlabelled.map { mapOf("id" to it["id"], "description" to it["description"]) },
                        "labels" to listOf("quiet", "busy", "unknown"),
                    ),
                ) as Map<String, String>
            } catch (_: GuestFault) {
                // The sample program leaves those places unknown.
            }
        }

        data class Candidate(val id: String, val category: String, val ambience: String, val source: String, val distance: Int)

        val ranked = found.values
            .map {
                val id = it["id"] as String
                val fromService = it["ambience"] as String?
                Candidate(
                    id = id,
                    category = it["category"] as String,
                    ambience = fromService ?: labels[id] ?: "unknown",
                    source = if (fromService != null) "service" else if (id in labels) "model" else "none",
                    distance = (it["distanceMetres"] as Number).toInt(),
                )
            }
            .filter { it.ambience != "busy" }
            .sortedWith(compareBy<Candidate> { if (it.ambience == "quiet") 0 else 1 }.thenBy { it.distance })
            .take(maxPlaces)

        return mapOf(
            "placeIds" to ranked.map { it.id },
            "evidence" to ranked.associate { it.id to listOf("search:${it.category}", "ambience:${it.source}") },
        )
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun GuestScope.verify(arguments: Map<String, Any?>): Any? {
        for (ref in arguments["recordRefs"] as List<String>) {
            try {
                call(SampleOperations.RECORDS_READ, mapOf("ref" to ref))
            } catch (_: GuestFault) {
                // The sample program carries on, which is exactly why the host cannot trust its Unit.
            }
        }
        return Unit
    }

    @Suppress("UNCHECKED_CAST", "RedundantSuspendModifier", "UnusedReceiverParameter")
    private suspend fun GuestScope.score(arguments: Map<String, Any?>): Any? {
        val rows = arguments["rows"] as List<Map<String, Any?>>
        val weights = arguments["weights"] as Map<String, Number>
        val scores = rows.associate { row ->
            row["id"] as String to
                weights.getValue("walk").toDouble() * (row["walkMinutes"] as Number).toDouble() +
                weights.getValue("price").toDouble() * (row["price"] as Number).toDouble()
        }
        val ties = scores.entries.groupBy({ it.value }, { it.key }).values.filter { it.size > 1 }
        return mapOf("scores" to scores, "ties" to ties)
    }
}
