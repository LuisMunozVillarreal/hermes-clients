package com.lm3labs.calllogcompanion.data

import android.annotation.SuppressLint
import android.content.Context
import android.provider.CallLog
import com.lm3labs.calllogcompanion.domain.Call
import com.lm3labs.calllogcompanion.domain.CallDirectionMapper

/**
 * Lee el historial de llamadas del sistema a través de [CallLog.Calls].
 *
 * Para el MVP se usa solo [CallLog.Calls.CACHED_NAME] (el nombre que el sistema
 * guarda con cada llamada), sin consultar la agenda de contactos.
 */
object CallLogRepository {

    /**
     * Devuelve la lista de llamadas ordenada de más reciente a más antigua.
     *
     * Si no hay permiso (SecurityException) o el proveedor no devuelve datos,
     * se devuelve una lista vacía. La comprobación de permiso se hace en la
     * capa de UI antes de llegar aquí; por eso se silencia MissingPermission.
     */
    @SuppressLint("MissingPermission")
    fun queryCalls(context: Context): List<Call> {
        val projection = arrayOf(
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.DATE,
            CallLog.Calls.TYPE,
            CallLog.Calls.DURATION,
        )

        val cursor = try {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC",
            )
        } catch (e: SecurityException) {
            return emptyList()
        }

        val calls = mutableListOf<Call>()
        cursor?.use {
            val nameIdx = it.getColumnIndex(CallLog.Calls.CACHED_NAME)
            val dateIdx = it.getColumnIndex(CallLog.Calls.DATE)
            val typeIdx = it.getColumnIndex(CallLog.Calls.TYPE)
            val durationIdx = it.getColumnIndex(CallLog.Calls.DURATION)

            while (it.moveToNext()) {
                calls.add(
                    Call(
                        name = if (nameIdx >= 0) it.getString(nameIdx) else null,
                        dateMillis = if (dateIdx >= 0) it.getLong(dateIdx) else 0L,
                        direction = CallDirectionMapper.fromCallLogType(
                            if (typeIdx >= 0) it.getInt(typeIdx) else -1
                        ),
                        durationSeconds = if (durationIdx >= 0) it.getLong(durationIdx) else 0L,
                    )
                )
            }
        }
        return calls
    }
}
