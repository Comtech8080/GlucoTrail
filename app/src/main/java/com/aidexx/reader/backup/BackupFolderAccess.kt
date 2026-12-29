package com.aidexx.reader.backup

/** Separate a remembered folder from Android's actual grants and provider access. */
enum class BackupFolderAccess {
    NOT_SELECTED,
    RECONNECT_REQUIRED,
    CHECKING,
    CONNECTED,
    READ_ONLY,
    UNAVAILABLE;

    val canBackUp: Boolean get() = this == CONNECTED
    val canList: Boolean get() = this == CONNECTED || this == READ_ONLY

    val message: String
        get() = when (this) {
            NOT_SELECTED -> "Choose a backup folder."
            RECONNECT_REQUIRED -> "Folder permission was lost. Reconnect the backup folder and allow access."
            CHECKING -> "Checking backup folder access…"
            CONNECTED -> "Backup folder: Connected"
            READ_ONLY -> "Backup folder is read-only. Choose a writable folder to resume backups."
            UNAVAILABLE -> "Backup folder is unavailable. Check storage or reconnect the folder."
        }
}

data class BackupFolderStatus(
    val access: BackupFolderAccess,
    val name: String? = null,
    val provider: String? = null
)

internal object BackupFolderAccessPolicy {
    fun grantStatus(hasFolder: Boolean, isTree: Boolean, read: Boolean, write: Boolean): BackupFolderAccess =
        when {
            !hasFolder -> BackupFolderAccess.NOT_SELECTED
            !isTree || !read || !write -> BackupFolderAccess.RECONNECT_REQUIRED
            else -> BackupFolderAccess.CHECKING
        }

    fun probeStatus(isDirectory: Boolean, supportsCreate: Boolean?): BackupFolderAccess =
        when {
            !isDirectory -> BackupFolderAccess.UNAVAILABLE
            supportsCreate == false -> BackupFolderAccess.READ_ONLY
            else -> BackupFolderAccess.CONNECTED
        }
}
