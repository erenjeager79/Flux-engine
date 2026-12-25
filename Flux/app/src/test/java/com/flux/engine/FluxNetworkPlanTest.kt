package com.flux.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FluxNetworkPlanTest {

    private val plan = FluxNetworkPlan<String>()

    private fun wifi() = plan.defaultChanged("wifi", true, false)
    private fun mobile() = plan.defaultChanged("mobile", false, false)
    private fun none() = plan.defaultChanged(null, false, false)

    @Test
    fun withoutPermissionAndroidDecides() {

        mobile()
        assertEquals("mobile", plan.main)
        assertNull(plan.bound)

        // Not one byte may use a second network.
        plan.mobileChanged("mobile")
        wifi()
        assertEquals("wifi", plan.main)
        assertNull(plan.second)
        assertNull(plan.bound)
        assertFalse(plan.swap())

        none()
        assertFalse(plan.any)
    }

    @Test
    fun workingConnectionsStayWhenWifiJoins() {

        plan.allow(true)
        mobile()
        plan.mobileChanged("mobile")
        assertNull(plan.second)

        wifi()
        assertEquals("mobile", plan.main)
        assertEquals("wifi", plan.second)

        // And when it is lost again, first without any default network.
        none()
        assertEquals("mobile", plan.main)
        assertNull(plan.second)
        assertTrue(plan.any)

        mobile()
        assertEquals("mobile", plan.main)
    }

    @Test
    fun aLostMainNetworkMovesToTheOther() {

        plan.allow(true)
        wifi()
        plan.mobileChanged("mobile")
        assertEquals("wifi", plan.main)
        assertEquals("mobile", plan.second)

        none()
        assertEquals("mobile", plan.main)
        assertNull(plan.second)

        plan.mobileChanged(null)
        assertFalse(plan.any)
    }

    @Test
    fun theFasterNetworkBecomesTheMainOne() {

        plan.allow(true)
        wifi()
        plan.mobileChanged("mobile")

        assertTrue(plan.swap())
        assertEquals("mobile", plan.main)
        assertEquals("wifi", plan.second)

        // The user turns mobile data off.
        plan.allow(false)
        assertEquals("wifi", plan.main)
        assertNull(plan.second)
        assertNull(plan.bound)
    }

    @Test
    fun aVpnIsNeverBypassed() {

        plan.allow(true)
        wifi()
        plan.mobileChanged("mobile")

        plan.defaultChanged("vpn", true, true)
        assertEquals("vpn", plan.main)
        assertNull(plan.second)
        assertNull(plan.bound)
    }
}
