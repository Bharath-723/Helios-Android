package com.helios.mobile.data.remote.cloud

import com.helios.mobile.domain.agent.routing.model.NetworkAvailability
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidNetworkStatusProviderTest {

    @Test
    fun `reports Available with INTERNET capability even when VALIDATED is absent for ADB reverse proxies`() {
        val unmetered = AndroidNetworkStatusProvider {
            NetworkCapabilitiesSnapshot(
                hasActiveNetwork = true,
                hasInternetCapability = true,
                isNotMetered = true,
            )
        }
        assertEquals(NetworkAvailability.Available(isMetered = false), unmetered.currentAvailability())

        val metered = AndroidNetworkStatusProvider {
            NetworkCapabilitiesSnapshot(
                hasActiveNetwork = true,
                hasInternetCapability = true,
                isNotMetered = false,
            )
        }
        assertEquals(NetworkAvailability.Available(isMetered = true), metered.currentAvailability())
    }

    @Test
    fun `reports Unavailable when offline airplane mode or ConnectivityManager missing`() {
        val noService = AndroidNetworkStatusProvider { null }
        assertTrue(noService.currentAvailability() is NetworkAvailability.Unavailable)

        val airplaneOrDisconnected = AndroidNetworkStatusProvider {
            NetworkCapabilitiesSnapshot(
                hasActiveNetwork = false,
                hasInternetCapability = false,
                isNotMetered = false,
            )
        }
        assertTrue(airplaneOrDisconnected.currentAvailability() is NetworkAvailability.Unavailable)

        val noInternetCap = AndroidNetworkStatusProvider {
            NetworkCapabilitiesSnapshot(
                hasActiveNetwork = true,
                hasInternetCapability = false,
                isNotMetered = true,
            )
        }
        assertTrue(noInternetCap.currentAvailability() is NetworkAvailability.Unavailable)
    }
}
