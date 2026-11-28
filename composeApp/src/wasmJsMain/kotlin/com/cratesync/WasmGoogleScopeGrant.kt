package com.cratesync

internal const val DRIVE_READ_ONLY_SCOPE = "https://www.googleapis.com/auth/drive.readonly"
internal const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
internal const val YOUTUBE_SCOPE = "https://www.googleapis.com/auth/youtube"

internal fun missingGoogleScopes(
    grantedScopes: Set<String>,
    drive: Boolean,
    youtube: Boolean,
): Set<String> = buildSet {
    if (drive) {
        if (DRIVE_READ_ONLY_SCOPE !in grantedScopes) add(DRIVE_READ_ONLY_SCOPE)
        if (DRIVE_FILE_SCOPE !in grantedScopes) add(DRIVE_FILE_SCOPE)
    }
    if (youtube && YOUTUBE_SCOPE !in grantedScopes) add(YOUTUBE_SCOPE)
}
