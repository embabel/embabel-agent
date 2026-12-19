package com.embabel.agent.codemode.prototype.sandbox.examples

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.codemode.prototype.sandbox.api.Operation
import com.embabel.agent.codemode.prototype.sandbox.api.ProgramContract
import com.embabel.agent.codemode.prototype.sandbox.api.Reply
import com.embabel.agent.codemode.prototype.sandbox.api.Scope
import com.embabel.agent.codemode.prototype.usecases.AccessCheckReport
import com.embabel.agent.codemode.prototype.usecases.AmbienceLabeller
import com.embabel.agent.codemode.prototype.usecases.PlaceDirectory
import com.embabel.agent.codemode.prototype.usecases.PlaceShortlist
import com.embabel.agent.codemode.prototype.usecases.RankedPlace
import com.embabel.agent.codemode.prototype.usecases.RecordVault
import com.embabel.agent.codemode.prototype.usecases.SampleOperations.CLASSIFY_AMBIENCE
import com.embabel.agent.codemode.prototype.usecases.SampleOperations.PLACES_SEARCH
import com.embabel.agent.codemode.prototype.usecases.SampleOperations.RECORDS_READ
import com.embabel.agent.codemode.prototype.usecases.ScoreBreakdown
import com.embabel.agent.codemode.prototype.usecases.ScoreRow
import com.embabel.agent.codemode.prototype.usecases.TripRequest
import tools.jackson.databind.JsonNode
import java.util.UUID

object Contracts {
    @JvmStatic
    @JvmOverloads
    fun ranking(directory: PlaceDirectory = PlaceDirectory(), labeller: AmbienceLabeller = AmbienceLabeller()) =
        ProgramContract<TripRequest, PlaceShortlist>(
            "quiet-places/1",
            "{interests: string[], maxPlaces: number}. The host binds the city.",
            "{refs: string[]} with unique quiet place refs in order. Return no other fields.",
            listOf(
                Operation(PLACES_SEARCH, "args {category: one string from input.interests}. Value is an array " +
                    "of {ref:string, metres:number, ambience:'quiet'|'busy'|null}.", 3),
                Operation(CLASSIFY_AMBIENCE, "args {refs: string[]} with 1-4 unlabeled refs from search. " +
                    "Value is an object mapping each ref to 'quiet', 'busy' or 'unknown'. Skip when no labels needed.", 1),
            ),
            { trip -> Ranking(trip, directory, labeller) },
        )

    @JvmStatic
    @JvmOverloads
    fun access(vault: RecordVault = RecordVault()) = ProgramContract<List<String>, AccessCheckReport>(
        "access/1", "{refs: string[]}", "No return value",
        listOf(Operation(RECORDS_READ, "args {ref: string}. Value is the scoped record.", 2)),
        { refs -> Access(refs, vault) },
    )

    @JvmStatic
    fun scoring() = ProgramContract<Scoring, ScoreBreakdown>(
        "score/1", "{rows: [{id, walkMinutes, price}], walk: number, price: number}",
        "A JSON object mapping each row ID to its numeric score", emptyList(), ::ScoreCheck,
    )
}

private fun JsonNode.only(field: String) = isObject && size() == 1 && has(field)

private fun JsonNode.refs(): List<String>? {
    if (!only("refs")) return null
    val refs = path("refs")
    if (!refs.isArray || refs.any { !it.isString }) return null
    return refs.asSequence().map { it.asString() }.toList().takeIf { it.size == it.distinct().size }
}

/** Row references and released labels live only as long as this invocation. */
private class Ranking(
    private val trip: TripRequest,
    private val directory: PlaceDirectory,
    private val labeller: AmbienceLabeller,
) : Scope<PlaceShortlist> {
    override val input = mapOf("interests" to trip.interests, "maxPlaces" to trip.maxPlaces)
    private val searches = mutableSetOf<String>()
    private val byId = mutableMapOf<String, String>()
    private val rows = mutableMapOf<String, Map<String, Any?>>()
    private val labels = mutableMapOf<String, String>()

    override fun read(operation: String, args: JsonNode): Reply = when (operation) {
        PLACES_SEARCH -> search(args)
        CLASSIFY_AMBIENCE -> label(args)
        else -> Reply.Denied
    }

    private fun search(args: JsonNode): Reply {
        if (!args.only("category") || !args.path("category").isString) return Reply.Denied
        val category = args.path("category").asString()
        if (category !in trip.interests) return Reply.Denied
        val results = directory.search(trip.city, category).map { row ->
            val ref = byId.getOrPut(row["id"] as String) { UUID.randomUUID().toString() }
            rows[ref] = row
            mapOf("ref" to ref, "metres" to row["distanceMetres"], "ambience" to row["ambience"])
        }
        searches += category
        return Reply.Released(results)
    }

    private fun label(args: JsonNode): Reply {
        val refs = args.refs() ?: return Reply.Denied
        if (refs.size !in 1..4 || refs.any { it !in rows || rows[it]?.get("ambience") != null }) return Reply.Denied
        val items = refs.map { ref -> mapOf("id" to ref, "description" to rows.getValue(ref)["description"]) }
        labels.putAll(labeller.label(items))
        return Reply.Released(labels)
    }

    override fun judge(result: JsonNode): Assessment<PlaceShortlist> {
        val refs = result.refs() ?: return Assessment.Rejected("Expected unique refs only")
        if (refs.size > trip.maxPlaces) return Assessment.Rejected("Too many places")
        val places = refs.map { ref ->
            val row = rows[ref] ?: return Assessment.Rejected("Unreleased place")
            val source = when {
                row["ambience"] == "quiet" -> "service"
                labels[ref] == "quiet" -> "model"
                else -> return Assessment.Rejected("No evidence for quiet ambience")
            }
            RankedPlace(row["id"] as String, listOf("search:${row["category"]}", "ambience:$source"))
        }
        fun distance(ref: String) = rows.getValue(ref).getValue("distanceMetres") as Int
        val nearest = rows.keys.filter { rows[it]?.get("ambience") == "quiet" || labels[it] == "quiet" }
            .map(::distance).sorted().take(trip.maxPlaces)
        if (refs.map(::distance) != nearest) return Assessment.Rejected("Expected the nearest supported places in order")
        val unknown = rows.count { (ref, row) -> row["ambience"] == null && labels[ref] !in setOf("quiet", "busy") }
        val gaps = buildList {
            if (unknown > 0) add("$unknown places without an ambience label")
            for (missing in trip.interests.distinct() - searches) add("missing search: $missing")
            if (places.size < trip.maxPlaces) add("${places.size} of ${trip.maxPlaces} places supported")
        }
        return Assessment.Supported(PlaceShortlist(trip.city, places, gaps.firstOrNull()), gaps)
    }
}

private class Access(private val refs: List<String>, private val vault: RecordVault) : Scope<AccessCheckReport> {
    override val input = mapOf("refs" to refs)
    private val released = mutableSetOf<String>()

    override fun read(operation: String, args: JsonNode): Reply {
        if (operation != RECORDS_READ || !args.only("ref") || !args.path("ref").isString) return Reply.Denied
        val ref = args.path("ref").asString()
        if (ref !in refs) return Reply.Denied
        if (!vault.mayRead(ref)) return Reply.Withheld
        val record = vault.read(ref)
        released += ref
        return Reply.Released(record)
    }

    override fun judge(result: JsonNode): Assessment<AccessCheckReport> {
        if (!result.isNull) return Assessment.Rejected("Expected no value")
        val missing = refs - released
        return Assessment.Supported(AccessCheckReport(released.toList(), missing), missing.map { "Not verified: $it" })
    }
}

data class Scoring(val rows: List<ScoreRow>, val walk: Double, val price: Double) {
    companion object {
        fun sample() = Scoring(listOf(ScoreRow("a", 10, 4.0), ScoreRow("b", 5, 14.0)), 2.0, 1.0)
    }
}

private class ScoreCheck(override val input: Scoring) : Scope<ScoreBreakdown> {
    override fun judge(result: JsonNode): Assessment<ScoreBreakdown> {
        if (!result.isObject || result.size() != input.rows.size) return Assessment.Rejected("Wrong row count")
        val scores = input.rows.associate { row ->
            val score = result.path(row.id)
            if (!score.isNumber || !score.asDouble().isFinite()) return Assessment.Rejected("Missing or invalid score")
            row.id to score.asDouble()
        }
        val ties = scores.entries.groupBy({ it.value }, { it.key }).values.filter { it.size > 1 }
        return Assessment.Supported(ScoreBreakdown(scores, ties))
    }
}
