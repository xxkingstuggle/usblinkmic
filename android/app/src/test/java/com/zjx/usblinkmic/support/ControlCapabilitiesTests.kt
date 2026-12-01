package com.zjx.usblinkmic.support

import com.zjx.usblinkmic.contracts.Capabilities
import com.zjx.usblinkmic.platform.CapabilityProvider
import com.zjx.usblinkmic.platform.Runtime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ControlCapabilitiesTests {
    @Test
    fun providerAdvertisesAbstractControlWithoutChangingTheProtocol() {
        val result = CapabilityProvider().call("capabilities", null, null)
        assertEquals(4, result.getInt("protocol"))
        assertEquals(1, result.getInt("controlRevision"))
        assertEquals(417, result.getInt("runtimeRevision"))
        assertEquals("usblinkmic-control-v4-", result.getString("controlAbstractPrefix"))
        assertEquals("usblinkmic-control-v4-48125", Capabilities.controlSocketName(48125))
    }

    @Test
    fun abstractControlOnlyAcceptsShellRootAndTheApp() {
        val appUid = 10234
        for (uid in listOf(0, 2000, appUid)) assertTrue(Runtime.isAllowedLocalControlUid(uid, appUid))
        for (uid in listOf(1000, 10235, 9999, -1)) assertFalse(Runtime.isAllowedLocalControlUid(uid, appUid))
    }
}
