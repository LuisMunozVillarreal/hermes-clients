package com.lm3labs.calllogcompanion.domain

/** Dirección de una llamada según el registro del sistema. */
enum class CallDirection { INCOMING, OUTGOING, MISSED, OTHER }

/**
 * Llamada tal y como la lee la app del registro del sistema.
 *
 * @param name nombre asociado (CACHED_NAME del sistema); puede ser null o vacío.
 * @param dateMillis fecha en epoch ms.
 * @param durationSeconds duración en segundos.
 */
data class Call(
    val name: String?,
    val dateMillis: Long,
    val direction: CallDirection,
    val durationSeconds: Long,
) {
    val hasContact: Boolean get() = !name.isNullOrBlank()
}

/** Resumen agregado de un contacto (nombre + totales de llamadas). */
data class ContactSummary(
    val contactName: String,
    val lastDateMillis: Long,
    val lastDirection: CallDirection,
    val callCount: Int,
    val totalDurationSeconds: Long,
)

/** Agrega llamadas por contacto, excluyendo las que no tienen contacto. */
class CallLogAggregator {

    fun aggregate(calls: List<Call>): List<ContactSummary> {
        return calls
            .filter { it.hasContact }
            .groupBy { it.name!!.trim().lowercase() }
            .map { (_, group) ->
                val latest = group.maxByOrNull { it.dateMillis }!!
                ContactSummary(
                    contactName = latest.name!!.trim(),
                    lastDateMillis = latest.dateMillis,
                    lastDirection = latest.direction,
                    callCount = group.size,
                    totalDurationSeconds = group.sumOf { it.durationSeconds },
                )
            }
            .sortedByDescending { it.lastDateMillis }
    }
}
