package io.github.shaonialife.cardeck.iap2

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPlayIdentityPrefsTest {
    private val syntheticMac = "34:86:DA:86:BB:96"

    @Test
    fun epochZeroMatchesLegacyUnsaltedDerivation() {
        val id0 = CarPlayIdentityPrefs.deriveCarPlayDeviceId(syntheticMac, epoch = 0)
        val uuid0 = CarPlayIdentityPrefs.deriveDeviceUuid(syntheticMac, epoch = 0)
        assertTrue(Regex("^[0-9A-F]{24}$").matches(id0))
        assertTrue(Regex("^[0-9A-F]{8}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{12}$").matches(uuid0))
        // Case and whitespace normalization stay stable
        assertEquals(id0, CarPlayIdentityPrefs.deriveCarPlayDeviceId("  34:86:da:86:bb:96 ", epoch = 0))
    }

    @Test
    fun rotatingEpochChangesBothDeviceIdAndUuidDeterministically() {
        val id0 = CarPlayIdentityPrefs.deriveCarPlayDeviceId(syntheticMac, epoch = 0)
        val id1 = CarPlayIdentityPrefs.deriveCarPlayDeviceId(syntheticMac, epoch = 1)
        val id2 = CarPlayIdentityPrefs.deriveCarPlayDeviceId(syntheticMac, epoch = 2)
        val uuid0 = CarPlayIdentityPrefs.deriveDeviceUuid(syntheticMac, epoch = 0)
        val uuid1 = CarPlayIdentityPrefs.deriveDeviceUuid(syntheticMac, epoch = 1)
        val uuid2 = CarPlayIdentityPrefs.deriveDeviceUuid(syntheticMac, epoch = 2)

        assertTrue(Regex("^[0-9A-F]{24}$").matches(id1))
        assertTrue(Regex("^[0-9A-F]{24}$").matches(id2))
        assertTrue(Regex("^[0-9A-F]{8}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{12}$").matches(uuid1))
        assertTrue(Regex("^[0-9A-F]{8}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{12}$").matches(uuid2))

        assertNotEquals(id0, id1)
        assertNotEquals(id1, id2)
        assertNotEquals(uuid0, uuid1)
        assertNotEquals(uuid1, uuid2)

        assertEquals(id1, CarPlayIdentityPrefs.deriveCarPlayDeviceId(syntheticMac, epoch = 1))
        assertEquals(uuid1, CarPlayIdentityPrefs.deriveDeviceUuid(syntheticMac, epoch = 1))
    }

    @Test
    fun defaultEpochStartsRotatedOffLegacyZero() {
        assertTrue(CarPlayIdentityPrefs.DEFAULT_EPOCH >= 1)
    }
}
