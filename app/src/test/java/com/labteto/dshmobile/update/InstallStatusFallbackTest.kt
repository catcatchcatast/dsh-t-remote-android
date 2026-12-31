package com.labteto.dshmobile.update

import android.content.pm.PackageInstaller
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallStatusFallbackTest {

    @Test
    fun internalPermissionDeniedOnFailureTriggersFallback() {
        assertTrue(
            shouldFallbackToViewInstaller(
                PackageInstaller.STATUS_FAILURE,
                "INSTALL_FAILED_INTERNAL_ERROR: Permission Denied",
            ),
        )
    }

    @Test
    fun internalPermissionDeniedOnBlockedCaseInsensitiveTriggersFallback() {
        assertTrue(
            shouldFallbackToViewInstaller(
                PackageInstaller.STATUS_FAILURE_BLOCKED,
                "install_failed_internal_error: permission denied by oem",
            ),
        )
    }

    @Test
    fun abortedStatusDoesNotTriggerFallback() {
        assertFalse(
            shouldFallbackToViewInstaller(
                PackageInstaller.STATUS_FAILURE_ABORTED,
                "INSTALL_FAILED_INTERNAL_ERROR: Permission Denied",
            ),
        )
    }

    @Test
    fun conflictStatusDoesNotTriggerFallback() {
        assertFalse(
            shouldFallbackToViewInstaller(
                PackageInstaller.STATUS_FAILURE_CONFLICT,
                "INSTALL_FAILED_INTERNAL_ERROR: Permission Denied",
            ),
        )
    }

    @Test
    fun insufficientStorageDoesNotTriggerFallback() {
        assertFalse(
            shouldFallbackToViewInstaller(
                PackageInstaller.STATUS_FAILURE,
                "INSTALL_FAILED_INSUFFICIENT_STORAGE",
            ),
        )
    }

    @Test
    fun nullMessageDoesNotTriggerFallback() {
        assertFalse(
            shouldFallbackToViewInstaller(
                PackageInstaller.STATUS_FAILURE,
                null,
            ),
        )
    }
}
