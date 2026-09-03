package com.lm3labs.calllogcompanion.data

data class SyncPrerequisites(
    val hasReadPermission: Boolean,
    val hasValidConfig: Boolean,
) {
    fun isSatisfied(): Boolean = hasReadPermission && hasValidConfig
}
