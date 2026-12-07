package eu.magicsk.transi.timetable

import eu.magicsk.transi.data.models.ArrivalDeparture
import eu.magicsk.transi.data.models.Part
import java.text.Normalizer
import java.util.Locale

/** One ride of a journey, to tell journeys on the same rides apart from others; times are epoch seconds. */
internal data class OfflineRide(val tripKey: String, val boardStop: Int, val alightStop: Int, val boardTime: Long, val alightTime: Long)

/** A ride on a trip of [day], whose stops fill the ride's part of a journey shown. */
internal class DayRide(val day: OfflineDay, val ride: Ride)

/** A journey found by the router; seconds count from the start of the requested service day. */
internal class OfflineCandidate(
    val parts: List<Part>,
    val rides: List<OfflineRide>,
    val dayRides: List<DayRide>,
    val zones: Set<String>,
    val departureSeconds: Int,
    val arrivalSeconds: Int,
    val walkSeconds: Int,
    /** The first part starts, or the last ends, at a place, which is no stop. */
    val startsAtPoint: Boolean = false,
    val endsAtPoint: Boolean = false,
) {
    val transferCount get() = (rides.size - 1).coerceAtLeast(0)
    val durationSeconds get() = arrivalSeconds - departureSeconds
}

private const val NEEDLESS_TRANSFER_SLACK_MINUTES = 3
private const val NEEDLESS_TRANSFER_WALK_SLACK_SECONDS = 180
private const val MAX_TRANSFER_WAIT_SECONDS = 2 * 60 * 60
private const val MAX_DURATION_DETOUR_SLACK_SECONDS = 30 * 60
private const val MAX_DURATION_DETOUR_MULTIPLIER = 2
private val NAME_PREFIXES = listOf("Bratislava, ", "Rovinka, ", "Dunajská Lužná, ", "Miloslavov, ")
private val SLOVAK = Locale.forLanguageTag("sk-SK")
private val MARKS = Regex("\\p{M}+")

/**
 * The iOS OfflineJourneyGrouper: drops looping, dominated and detouring journeys, groups the rest by their lines and
 * arrival (3 minute buckets) and keeps the best of each group, without changes that save almost no time. Ranked
 * shortest first.
 */
internal fun groupJourneys(candidates: List<OfflineCandidate>, mode: ArrivalDeparture): List<OfflineCandidate> {
    val rank = ranker(mode)
    val representatives = prune(candidates).groupBy(::groupKey).values.map { group -> group.sortedWith(rank).first() }
    return withoutNeedlessTransfers(representatives).sortedWith(rank)
}

/** Drops journeys that change more often than another one, yet save at most a few minutes over it. */
private fun withoutNeedlessTransfers(journeys: List<OfflineCandidate>): List<OfflineCandidate> {
    val kept = ArrayList<OfflineCandidate>()
    // Fewest transfers first, so a journey only gives way to one that stays.
    for (journey in journeys.sortedBy { it.transferCount }) {
        if (kept.none { isSimplerAlternative(it, journey) }) kept += journey
    }
    return kept
}

private fun isSimplerAlternative(simpler: OfflineCandidate, journey: OfflineCandidate): Boolean =
    simpler.transferCount < journey.transferCount &&
        minute(simpler.departureSeconds) >= minute(journey.departureSeconds) - NEEDLESS_TRANSFER_SLACK_MINUTES &&
        minute(simpler.arrivalSeconds) <= minute(journey.arrivalSeconds) + NEEDLESS_TRANSFER_SLACK_MINUTES &&
        simpler.walkSeconds <= journey.walkSeconds + NEEDLESS_TRANSFER_WALK_SLACK_SECONDS &&
        endpointKey(simpler) == endpointKey(journey)

private fun prune(candidates: List<OfflineCandidate>): List<OfflineCandidate> {
    val withoutLoops = candidates.filter { !hasRepeatedTransitLine(it) && !revisitsStop(it) && !hasExcessiveTransferWait(it) }
    val source = withoutLoops.ifEmpty { candidates }
    val nonDominated = source.filter { candidate -> source.none { other -> other.rides != candidate.rides && dominates(other, candidate) } }
    return pruneExtremeDurationDetours(nonDominated.ifEmpty { source })
}

private fun pruneExtremeDurationDetours(candidates: List<OfflineCandidate>): List<OfflineCandidate> {
    val best = candidates.map { it.durationSeconds }.filter { it > 0 }.minOrNull() ?: return candidates
    val limit = maxOf(best + MAX_DURATION_DETOUR_SLACK_SECONDS, best * MAX_DURATION_DETOUR_MULTIPLIER)
    return candidates.filter { it.durationSeconds <= limit }.ifEmpty { candidates }
}

private fun hasRepeatedTransitLine(candidate: OfflineCandidate): Boolean =
    transitLines(candidate).let { it.toSet().size != it.size }

/**
 * A journey that comes back to a stop it already left (ride away, ride back to the origin, board a third line) is never
 * a sensible suggestion. Consecutive repeats (platform changes at the same stop) are fine. A place is no stop: its name
 * may be anything, even the other end's.
 */
private fun revisitsStop(candidate: OfflineCandidate): Boolean {
    val names = candidate.parts.flatMap { listOf(it.startStopName, it.endStopName) }
    val stops = names.subList(if (candidate.startsAtPoint) 1 else 0, names.size - if (candidate.endsAtPoint) 1 else 0)
    val visited = ArrayList<String>()
    for (raw in stops) {
        val name = normalizedName(raw.orEmpty())
        if (name == visited.lastOrNull()) continue
        if (name in visited) return true
        visited += name
    }
    return false
}

/** Waiting hours at a transfer stop for the day's next departure is never a journey worth suggesting. */
private fun hasExcessiveTransferWait(candidate: OfflineCandidate): Boolean =
    candidate.parts.zipWithNext().any { (previous, part) ->
        part.startDeparture.epochSecond - previous.endArrival.epochSecond > MAX_TRANSFER_WAIT_SECONDS
    }

/**
 * Times compare in whole minutes, as the list shows them: a variant leaving a few seconds later with more changes or
 * walking looks the same and only adds noise.
 */
private fun dominates(lhs: OfflineCandidate, rhs: OfflineCandidate): Boolean {
    val lhsDeparture = minute(lhs.departureSeconds)
    val rhsDeparture = minute(rhs.departureSeconds)
    val lhsArrival = minute(lhs.arrivalSeconds)
    val rhsArrival = minute(rhs.arrivalSeconds)
    if (endpointKey(lhs) != endpointKey(rhs) || lhsDeparture < rhsDeparture || lhsArrival > rhsArrival ||
        lhs.transferCount > rhs.transferCount
    ) {
        return false
    }
    // Walking only breaks ties: a journey an hour slower must not survive to save a few minutes of walking.
    return lhsDeparture > rhsDeparture || lhsArrival < rhsArrival || lhs.transferCount < rhs.transferCount ||
        lhs.walkSeconds < rhs.walkSeconds
}

private fun minute(seconds: Int) = Math.floorDiv(seconds, 60)

private fun endpointKey(candidate: OfflineCandidate) =
    normalizedName(candidate.parts.firstOrNull()?.startStopName.orEmpty()) to
        normalizedName(candidate.parts.lastOrNull()?.endStopName.orEmpty())

private fun groupKey(candidate: OfflineCandidate) = listOf(
    endpointKey(candidate),
    transitLines(candidate),
    // Truncated toward zero, as Swift divides.
    candidate.arrivalSeconds / 180,
)

private fun transitLines(candidate: OfflineCandidate) = candidate.parts.filter { !it.isWalk }.mapNotNull { it.routeShortName }

/** Without the town, diacritics and case. */
internal fun normalizedName(name: String): String =
    Normalizer.normalize(NAME_PREFIXES.fold(name) { it, prefix -> it.replace(prefix, "") }, Normalizer.Form.NFD)
        .replace(MARKS, "")
        .lowercase(SLOVAK)

private fun ranker(mode: ArrivalDeparture): Comparator<OfflineCandidate> {
    val quality = compareBy<OfflineCandidate>({ it.durationSeconds }, { it.transferCount }, { it.walkSeconds })
    return if (mode == ArrivalDeparture.DEPARTURE) {
        quality.thenBy { it.arrivalSeconds }.thenBy { it.departureSeconds }
    } else {
        quality.thenByDescending { it.departureSeconds }.thenBy { it.arrivalSeconds }
    }
}

/** Soonest departure first, or for arrive-by the latest arrival first; then the quickest, as iOS shows a page. */
internal fun displayOrder(mode: ArrivalDeparture): Comparator<OfflineCandidate> {
    val quality = compareBy<OfflineCandidate>({ it.durationSeconds }, { it.transferCount }, { it.walkSeconds })
    return if (mode == ArrivalDeparture.DEPARTURE) {
        compareBy<OfflineCandidate> { it.departureSeconds }.then(quality).thenBy { it.arrivalSeconds }
    } else {
        compareByDescending<OfflineCandidate> { it.arrivalSeconds }.then(quality).thenByDescending { it.departureSeconds }
    }
}
