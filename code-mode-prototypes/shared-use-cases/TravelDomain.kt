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

import java.time.LocalDate

// The application's own types for the four use cases. These are ordinary host objects.
// None of them crosses into a guest program. The application projects them into plain
// values (text, numbers, lists and maps) first.

/** What the traveller asked for. Use cases A and B rank places for one of these. */
data class TripRequest(
    val city: String,
    val visitDate: LocalDate,
    val interests: List<String>,
    val maxPlaces: Int,
) {

    /** The entry arguments a ranking program receives: selected fields only, as plain values. */
    fun toEntryArguments(): Map<String, Any?> = mapOf(
        "city" to city,
        "visitDate" to visitDate.toString(),
        "interests" to interests,
        "maxPlaces" to maxPlaces,
    )
}

data class RankedPlace(
    val placeId: String,
    val evidence: List<String>,
)

/** What the research Action hands to the next Action once the host has checked it. */
data class PlaceShortlist(
    val city: String,
    val places: List<RankedPlace>,
    val caveat: String? = null,
)

/** One row of the comparison in use case D. */
data class ScoreRow(
    val id: String,
    val walkMinutes: Int,
    val price: Double,
)

data class ScoreBreakdown(
    val scores: Map<String, Double>,
    val ties: List<List<String>>,
)

/** What the records application learns from use case C. The program itself returns nothing. */
data class AccessCheckReport(
    val checked: List<String>,
    val notChecked: List<String>,
) {
    val complete: Boolean get() = notChecked.isEmpty()
}

/**
 * A pretend place service owned by the host. A guest program can only reach it
 * through whatever mediated route an alternative proposes.
 */
class PlaceDirectory {

    private val places: Map<String, List<Map<String, Any?>>> = mapOf(
        "Ghent" to listOf(
            place("ghent-1", "Hidden Garden Tearoom", "tea", 250, "quiet"),
            place("ghent-2", "Canal Reading Room", "books", 400, null, "Small room with armchairs, rarely full"),
            place("ghent-3", "Market Square Brasserie", "tea", 150, "busy"),
            place("ghent-4", "Cloister Courtyard", "gardens", 600, null, "Walled courtyard behind the museum"),
        ),
        "Antwerp" to listOf(
            place("antwerp-1", "Print Room Cafe", "books", 300, "quiet"),
            place("antwerp-2", "Harbour Food Hall", "tea", 200, "busy"),
            place("antwerp-3", "Botanic Bench Garden", "gardens", 500, "quiet"),
        ),
    )

    fun search(area: String, category: String): List<Map<String, Any?>> =
        places[area].orEmpty().filter { it["category"] == category }

    fun details(placeId: String): Map<String, Any?>? =
        places.values.flatten().firstOrNull { it["id"] == placeId }

    private fun place(
        id: String,
        name: String,
        category: String,
        distanceMetres: Int,
        ambience: String?,
        description: String = name,
    ): Map<String, Any?> = mapOf(
        "id" to id,
        "name" to name,
        "category" to category,
        "distanceMetres" to distanceMetres,
        "ambience" to ambience,
        "description" to description,
    )
}

/**
 * A pretend record store for use case C. A reference in [withheld] stands for a record
 * the current user may not read.
 */
class RecordVault(private val withheld: Set<String> = emptySet()) {

    fun mayRead(recordRef: String): Boolean = recordRef !in withheld

    fun read(recordRef: String): Map<String, Any?> = mapOf("ref" to recordRef, "readable" to true)
}

/**
 * A pretend stand-in for the one restricted model call in use case A.
 * A real one would be a host-controlled model call with a fixed instruction and no tools.
 */
class AmbienceLabeller {

    fun label(items: List<Map<String, Any?>>): Map<String, String> =
        items.associate { item ->
            val description = item["description"].toString().lowercase()
            item["id"].toString() to if ("rarely full" in description || "walled" in description) "quiet" else "unknown"
        }
}
