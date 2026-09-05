package com.lm3labs.calllogcompanion.data

import androidx.annotation.StringRes
import com.lm3labs.calllogcompanion.R

data class SyncPrerequisites(
    val hasCallLogPermission: Boolean,
    val hasSmsPermission: Boolean,
    val hasValidConfig: Boolean,
) {
    fun hasAnyDataPermission(): Boolean = hasCallLogPermission || hasSmsPermission
    fun isSatisfied(): Boolean = hasAnyDataPermission() && hasValidConfig
}

@StringRes
fun missingSyncPrerequisiteResource(prerequisites: SyncPrerequisites): Int = when {
    !prerequisites.hasAnyDataPermission() -> R.string.status_denied
    !prerequisites.hasValidConfig -> R.string.status_config_missing
    else -> error("No sync prerequisite is missing")
}
