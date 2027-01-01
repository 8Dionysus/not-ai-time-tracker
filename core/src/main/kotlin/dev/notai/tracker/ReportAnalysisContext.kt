package dev.notai.tracker

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A deliberately small, read-only projection of a report already selected by the user.
 * Unlike ReportText (local copy/share), this contains no IDs, exact instants, zone,
 * filter values, session notes, tags, facets, measurements or raw records.
 * Historical activity labels are private text and require an explicit opt-in.
 */
object ReportAnalysisContext {
    fun build(report: Report, includeActivityLabels: Boolean = false): String = buildJsonObject {
        put("recordedMs", report.recordedMs)
        put("calendarDays", report.calendarDays)
        put("positiveRecordedDays", report.recordedDays.size)
        put("unresolvedSegmentsExcluded", report.unresolved.size)
        put("incomplete", report.incomplete)
        put("filtered", report.filter != Filter())
        if (includeActivityLabels) {
            // Keep disjoint historical classifications separate even when names match.
            // IDs do not leave this function. Ordering is independent of source row order.
            val groups = report.rows
                .groupBy { Triple(it.selection.cardId, it.selection.activityTypeId, it.selection.name) }
                .map { (key, rows) -> key.third to rows.sumExact { it.durationMs } }
                .sortedWith(compareBy({ it.first }, { it.second }))
            put("activities", JsonArray(groups.map { (label, durationMs) ->
                buildJsonObject {
                    put("historicalLabel", label)
                    put("recordedMs", durationMs)
                }
            }))
        }
    }.toString()
}
