package com.lm3labs.calllogcompanion.data

import androidx.annotation.StringRes
import com.lm3labs.calllogcompanion.R

data class SyncPrerequisites(
    val hasReadPermission: Boolean,
    val hasValidConfig: Boolean,
) {
    fun isSatisfied(): Boolean = hasReadPermission && hasValidConfig
}

@StringRes
fun missingSyncPrerequisiteResource(prerequisites: SyncPrerequisites): Int = when {
    !prerequisites.hasReadPermission -> R.string.status_denied
    !prerequisites.hasValidConfig -> R.string.status_config_missing
    else -> error("No sync prerequisite is missing")
}
