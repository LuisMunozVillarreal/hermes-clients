package com.lm3labs.hermesbridge.archive

fun ArchiveError.guidance(): String = when (this) {
    ArchiveError.AUTHENTICATION -> "Receiver authentication failed. Open Receiver settings and check the token."
    ArchiveError.VPN_CONFLICT -> "The current route failed. Another VPN was left unchanged. Open VPN settings."
    ArchiveError.VPN_PERMISSION -> "Open VPN settings to grant Android permission."
    ArchiveError.VPN_CONFIG -> "Open VPN settings to configure the private route."
    ArchiveError.VPN_START -> "Android could not start the owned VPN. Open VPN settings and retry."
    ArchiveError.VPN_STOP -> "The owned connection did not finish stopping. Configuration is unchanged. Open VPN settings."
    ArchiveError.LOCAL_STORAGE -> "Encrypted local state is unavailable. Nothing was erased. Retry when device storage is available."
    ArchiveError.PROVIDER -> "Provider access failed or records were skipped. Check Permissions and History."
    ArchiveError.WRONG_ENVIRONMENT, ArchiveError.UNSUPPORTED -> "The receiver is incompatible. Check Receiver settings."
    ArchiveError.BUSY -> "Connection busy. Wait for the active operation or cancel it."
    else -> "Sync did not complete: $name. Check History and retry."
}
