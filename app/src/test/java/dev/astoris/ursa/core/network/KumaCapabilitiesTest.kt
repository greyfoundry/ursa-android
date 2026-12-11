package dev.astoris.ursa.core.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KumaCapabilitiesTest {

    @Test fun onlyTheExplicitlyTestedPreviewEnablesWrites() {
        val preview = KumaCapabilities.evaluate("3.0.0-beta.4")
        assertTrue(preview.writesVerified)
        assertTrue(preview.supports(KumaFeature.SFTP_SCHEMA))
        assertTrue(MonitorEditorRegistry.createVerified("manual", preview))
        assertTrue(MonitorEditorRegistry.writeVerified("snmp", preview))
        assertFalse(KumaCapabilities.evaluate("3.0.0-beta.3").writesVerified)
        assertFalse(KumaCapabilities.evaluate("3.0.0-beta.5").writesVerified)
        assertFalse(KumaCapabilities.evaluate("3.0.0").writesVerified)
    }

    @Test fun parsesOnlyCompleteStableVersions() {
        assertEquals(KumaVersion(2, 5, 5), KumaVersion.parse(" 2.5.5 "))
        assertNull(KumaVersion.parse("2.5"))
        assertNull(KumaVersion.parse("v2.5.5"))
        assertNull(KumaVersion.parse("2.5.5-beta.1"))
        assertNull(KumaVersion.parse("02.5.5"))
        assertNull(KumaVersion.parse("2147483648.0.0"))
    }

    @Test fun awaitingAndUnrecognizedVersionsKeepOnlySafeReads() {
        val awaiting = KumaCapabilities.evaluate(null)
        val prerelease = KumaCapabilities.evaluate("2.5.6-beta.1")

        assertEquals(KumaCompatibilityTier.AWAITING_VERSION, awaiting.tier)
        assertEquals(KumaCompatibilityTier.UNRECOGNIZED, prerelease.tier)
        assertEquals(setOf(KumaFeature.CORE_READS), awaiting.features)
        assertEquals(setOf(KumaFeature.CORE_READS), prerelease.features)
        assertFalse(prerelease.writesVerified)
    }

    @Test fun reportedVersionIsTrimmedAndBoundedForDiagnostics() {
        val result = KumaCapabilities.evaluate("  ${"x".repeat(100)}  ")

        assertEquals(KumaCompatibilityTier.UNRECOGNIZED, result.tier)
        assertEquals(64, result.reportedVersion?.length)
        assertTrue(result.reportedVersion.orEmpty().all { it == 'x' })
    }

    @Test fun olderAndNewerStableVersionsAreReadOnlyUnverified() {
        val older = KumaCapabilities.evaluate("2.3.1")
        val newer = KumaCapabilities.evaluate("2.5.14")

        assertEquals(KumaCompatibilityTier.UNVERIFIED_OLDER, older.tier)
        assertEquals(KumaCompatibilityTier.UNVERIFIED_NEWER, newer.tier)
        assertEquals(setOf(KumaFeature.CORE_READS), older.features)
        assertEquals(setOf(KumaFeature.CORE_READS), newer.features)
    }

    @Test fun verifiedFloorHasBaselineWritesButNotNewerSchemas() {
        val result = KumaCapabilities.evaluate("2.4.0")

        assertEquals(KumaCompatibilityTier.VERIFIED, result.tier)
        assertTrue(result.writesVerified)
        assertTrue(result.supports(KumaFeature.MONITOR_STATE_WRITE))
        assertTrue(result.supports(KumaFeature.MONITOR_COMMON_WRITE))
        assertTrue(result.supports(KumaFeature.MONITOR_DELETE))
        assertTrue(result.supports(KumaFeature.MAINTENANCE_WRITE))
        assertTrue(result.supports(KumaFeature.MANAGED_PUSH_WRITE))
        assertTrue(result.supports(KumaFeature.PUBLIC_INCIDENT_WRITE))
        assertFalse(result.supports(KumaFeature.NTP_PM2_SCHEMA))
        assertFalse(result.supportsMonitorSchema("system-service"))
        assertFalse(result.supportsMonitorSchema("tailscale-ping"))
        assertFalse(result.supportsMonitorSchema("sip-options"))
        assertFalse(result.supports(KumaFeature.SFTP_SCHEMA))
        assertFalse(result.supportsMonitorSchema("sftp"))
        assertTrue(result.supportsMonitorSchema("http"))
    }

    @Test fun featureThresholdsMatchKumaReleases() {
        val v250 = KumaCapabilities.evaluate("2.5.0")
        val v253 = KumaCapabilities.evaluate("2.5.3")
        val v254 = KumaCapabilities.evaluate("2.5.4")
        val v255 = KumaCapabilities.evaluate("2.5.5")
        val v256 = KumaCapabilities.evaluate("2.5.6")
        val v257 = KumaCapabilities.evaluate("2.5.7")

        assertTrue(v250.supports(KumaFeature.NTP_PM2_SCHEMA))
        assertTrue(v250.supportsMonitorSchema("system-service"))
        assertTrue(v250.supportsMonitorSchema("tailscale-ping"))
        assertTrue(v250.supportsMonitorSchema("sip-options"))
        assertFalse(v250.supports(KumaFeature.SFTP_SCHEMA))
        assertFalse(v253.supports(KumaFeature.SFTP_SCHEMA))
        assertTrue(v254.supports(KumaFeature.SFTP_SCHEMA))
        assertTrue(v254.supportsMonitorSchema("sftp"))
        assertTrue(v255.supports(KumaFeature.SFTP_SCHEMA))
        assertTrue(v255.writesVerified)
        assertTrue(v256.supports(KumaFeature.SFTP_SCHEMA))
        assertTrue(v256.writesVerified)
        assertTrue(v257.supports(KumaFeature.SFTP_SCHEMA))
        assertTrue(v257.writesVerified)
        for (patch in 8..13) assertTrue(KumaCapabilities.evaluate("2.5.$patch").writesVerified)
        assertFalse(MonitorTypeCatalog.creatableFor(v253).any { it.key == "sftp" })
        assertTrue(MonitorTypeCatalog.creatableFor(v250).any { it.key == "system-service" })
        assertTrue(MonitorTypeCatalog.creatableFor(v250).any { it.key == "pm2" })
        assertTrue(MonitorTypeCatalog.creatableFor(v250.copy(isContainer = false)).any { it.key == "tailscale-ping" })
        assertTrue(MonitorTypeCatalog.creatableFor(v250.copy(isContainer = false)).any { it.key == "sip-options" })
        assertFalse(MonitorTypeCatalog.creatableFor(v250.copy(isContainer = true)).any { it.key == "tailscale-ping" })
        assertFalse(MonitorTypeCatalog.creatableFor(v250.copy(isContainer = true)).any { it.key == "sip-options" })
        assertTrue(MonitorTypeCatalog.creatableFor(v254).any { it.key == "sftp" })
    }

    @Test fun allStable24PatchesRemainInsideDocumentedRange() {
        val result = KumaCapabilities.evaluate("2.4.99")

        assertEquals(KumaCompatibilityTier.VERIFIED, result.tier)
        assertTrue(result.writesVerified)
    }
}
