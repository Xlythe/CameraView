package com.xlythe.camera.compose

import kotlin.math.roundToLong

/** What one qualification run found, which [toJson] writes as the run's report. */
internal class QualificationReport(
    /** The platform, as [QualificationHost.platform] names it. */
    val platform: String,
    /** What the host says about the machine. */
    val machine: Map<String, String>,
    /** What the frames came from. */
    val source: QualificationSource,
    /** Where the camera permission stood when the run began. */
    val permission: PermissionStatus,
    /** The cameras the platform listed. */
    val cameras: List<CameraInfo>,
    /** What [QualificationHost.memoryMeasure] says memory is. */
    val memoryMeasure: String,
    /** Each check, in the order it ran. */
    val checks: List<CheckResult>,
    /** What else the host said about the run. */
    val notes: List<String>,
    /** How long the run took, in seconds. */
    val seconds: Double,
) {
    /** Whether no check failed. Skipped checks don't fail a run; the report lists them. */
    val passed: Boolean
        get() = checks.none { it.status == CheckStatus.FAILED }

    /** What a real camera would still have to show, check by check. */
    val needsRealCamera: List<String>
        get() = checks.mapNotNull { check -> check.needsRealCamera?.let { "${check.name}: $it" } }

    /** The report as one JSON object, the same shape on every platform. */
    fun toJson(): String = json(
        linkedMapOf(
            "suite" to "camera-compose qualification",
            "schema" to SCHEMA,
            "platform" to platform,
            "machine" to machine,
            "source" to source.reportName,
            "permission" to permission.name,
            "cameras" to cameras.map { camera ->
                linkedMapOf(
                    "id" to camera.id.value,
                    "facing" to camera.facing.name,
                    "name" to camera.name,
                    "lenses" to camera.lenses.size,
                    "formats" to camera.formats.size,
                )
            },
            "memoryMeasure" to memoryMeasure,
            "passed" to passed,
            "seconds" to seconds,
            "checks" to checks.map { it.toMap() },
            "needsRealCamera" to needsRealCamera,
            "notes" to notes,
        ),
    )

    companion object {
        /** The report's shape; it goes up when a field changes meaning or goes away. */
        const val SCHEMA = 1
    }
}

/** How a check came out. */
internal enum class CheckStatus {
    /** It ran, and everything held. */
    PASSED,

    /** It ran, and something didn't hold: [CheckResult.problems] says what. */
    FAILED,

    /** It couldn't run here: [CheckResult.reason] says why. */
    SKIPPED,
}

/** One check's outcome. */
internal class CheckResult(
    /** The check, as the report names it. */
    val name: String,
    /** How it came out. */
    val status: CheckStatus,
    /** Why it was skipped, where it was. */
    val reason: String?,
    /** What it measured. */
    val measurements: List<Measurement>,
    /** What didn't hold, where it failed. */
    val problems: List<String>,
    /** What a real camera would still have to show, or null where this run showed it all. */
    val needsRealCamera: String?,
    /** What the check saw that doesn't fail it but a reader should know. */
    val observations: List<String> = emptyList(),
) {
    /** The check as the report writes it. */
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "name" to name,
        "status" to status.name.lowercase(),
        "reason" to reason,
        "measurements" to measurements.map { it.toMap() },
        "problems" to problems,
        "observations" to observations,
        "needsRealCamera" to needsRealCamera,
    )

    companion object {
        /** A check that couldn't run, for [reason]. */
        fun skipped(name: String, reason: String, needsRealCamera: String?) =
            CheckResult(name, CheckStatus.SKIPPED, reason, emptyList(), emptyList(), needsRealCamera)

        /**
         * A check that ran: failed where [problems] or a measurement outside its budget says so,
         * and passed otherwise.
         */
        fun ran(
            name: String,
            measurements: List<Measurement>,
            problems: List<String>,
            needsRealCamera: String?,
            observations: List<String> = emptyList(),
        ): CheckResult {
            val all = problems +
                measurements.mapNotNull { m -> m.doubt?.let { "${m.name} can't be trusted: $it" } } +
                measurements.filterNot { it.withinBudget }.map {
                    "${it.name} was ${format(it.value)} ${it.unit}, over its budget of ${it.budget} ${it.unit}"
                }
            val status = if (all.isEmpty()) CheckStatus.PASSED else CheckStatus.FAILED
            return CheckResult(name, status, null, measurements, all, needsRealCamera, observations)
        }
    }
}

/** One figure a check measured, and the budget it's held to, if any. */
internal class Measurement(
    /** What was measured. */
    val name: String,
    /** The figure. */
    val value: Double,
    /** Its unit, such as ms, fps, cores or MB. */
    val unit: String,
    /** The budget it's held to, or null where it's only reported. */
    val budget: Budget? = null,
    /** Why the figure can't be trusted, or null where nothing says it's wrong. */
    val doubt: String? = null,
) {
    /** Whether the figure keeps to its budget; true where it has none. */
    val withinBudget: Boolean
        get() = budget?.allows(value) ?: true

    /** The measurement as the report writes it. */
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "name" to name,
        "value" to value,
        "unit" to unit,
        "atMost" to budget?.atMost,
        "atLeast" to budget?.atLeast,
        "withinBudget" to withinBudget,
        "doubt" to doubt,
    )
}

/** A limit a figure must keep to: at most one value, or at least one. */
internal class Budget private constructor(
    /** The most the figure may be, or null. */
    val atMost: Double?,
    /** The least the figure may be, or null. */
    val atLeast: Double?,
) {
    /** Whether [value] keeps to the limit. */
    fun allows(value: Double): Boolean =
        (atMost == null || value <= atMost) && (atLeast == null || value >= atLeast)

    /** The limit, as a problem names it. */
    override fun toString(): String =
        if (atMost != null) "at most ${format(atMost)}" else "at least ${format(atLeast ?: 0.0)}"

    companion object {
        /** No more than [limit]. */
        fun atMost(limit: Double) = Budget(limit, null)

        /** No less than [limit]. */
        fun atLeast(limit: Double) = Budget(null, limit)
    }
}

/** [value] to two decimal places, as the report writes figures. */
internal fun format(value: Double): String = ((value * 100).roundToLong() / 100.0).toString()

/** [value] as JSON: maps, lists, strings, numbers, booleans and null. */
internal fun json(value: Any?): String = StringBuilder().also { appendJson(it, value) }.toString()

private fun appendJson(out: StringBuilder, value: Any?) {
    when (value) {
        null -> out.append("null")
        is Boolean -> out.append(value)
        is Int, is Long -> out.append(value)
        is Float -> appendJson(out, value.toDouble())
        is Double -> out.append(if (value.isFinite()) format(value) else "null")
        is String -> appendString(out, value)
        is Map<*, *> -> {
            out.append('{')
            value.entries.forEachIndexed { index, (key, item) ->
                if (index > 0) out.append(',')
                appendString(out, key.toString())
                out.append(':')
                appendJson(out, item)
            }
            out.append('}')
        }
        is Iterable<*> -> {
            out.append('[')
            value.forEachIndexed { index, item ->
                if (index > 0) out.append(',')
                appendJson(out, item)
            }
            out.append(']')
        }
        else -> appendString(out, value.toString())
    }
}

private fun appendString(out: StringBuilder, value: String) {
    out.append('"')
    for (char in value) {
        when {
            char == '"' -> out.append("\\\"")
            char == '\\' -> out.append("\\\\")
            char == '\n' -> out.append("\\n")
            char == '\r' -> out.append("\\r")
            char == '\t' -> out.append("\\t")
            char < ' ' -> out.append("\\u").append(char.code.toString(16).padStart(4, '0'))
            else -> out.append(char)
        }
    }
    out.append('"')
}
