package com.aidexx.reader.backup

import org.junit.Assert.*
import org.junit.Test

class BackupFolderAccessTest {
    @Test fun missingFolderRequiresSelection() {
        assertEquals(BackupFolderAccess.NOT_SELECTED, BackupFolderAccessPolicy.grantStatus(false, false, false, false))
    }

    @Test fun savedUriWithoutPersistedGrantNeedsReconnect() {
        assertEquals(BackupFolderAccess.RECONNECT_REQUIRED, BackupFolderAccessPolicy.grantStatus(true, true, false, false))
        assertEquals(BackupFolderAccess.RECONNECT_REQUIRED, BackupFolderAccessPolicy.grantStatus(true, true, true, false))
        assertEquals(BackupFolderAccess.RECONNECT_REQUIRED, BackupFolderAccessPolicy.grantStatus(true, true, false, true))
        assertEquals(BackupFolderAccess.RECONNECT_REQUIRED, BackupFolderAccessPolicy.grantStatus(true, false, true, true))
    }

    @Test fun bothGrantsStillRequireProviderCheck() {
        val pending = BackupFolderAccessPolicy.grantStatus(true, true, true, true)
        assertEquals(BackupFolderAccess.CHECKING, pending)
        assertFalse(pending.canBackUp)
    }

    @Test fun verifiedWritableDirectoryAllowsListingAndBackup() {
        val access = BackupFolderAccessPolicy.probeStatus(true, true)
        assertEquals(BackupFolderAccess.CONNECTED, access)
        assertTrue(access.canList)
        assertTrue(access.canBackUp)
    }

    @Test fun readOnlyDirectoryAllowsRestoreListingButNotBackup() {
        val access = BackupFolderAccessPolicy.probeStatus(true, false)
        assertEquals(BackupFolderAccess.READ_ONLY, access)
        assertTrue(access.canList)
        assertFalse(access.canBackUp)
    }

    @Test fun missingDirectoryCannotBeMistakenForEmptyBackupList() {
        val access = BackupFolderAccessPolicy.probeStatus(false, true)
        assertEquals(BackupFolderAccess.UNAVAILABLE, access)
        assertFalse(access.canList)
        assertFalse(access.canBackUp)
    }

    @Test fun providerWithUnknownFlagsCanAttemptBackupAfterVerifiedGrant() {
        assertEquals(BackupFolderAccess.CONNECTED, BackupFolderAccessPolicy.probeStatus(true, null))
    }
}
