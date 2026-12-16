package com.helios.mobile.data.remote.cloud

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.helios.mobile.domain.agent.routing.NetworkStatusProvider
import com.helios.mobile.domain.agent.routing.model.NetworkAvailability

/**
 * Snapshot of active network capabilities extracted from Android [ConnectivityManager].
 */
internal data class NetworkCapabilitiesSnapshot(
    val hasActiveNetwork: Boolean,
    val hasInternetCapability: Boolean,
    val isNotMetered: Boolean,
)

/**
 * Android [NetworkStatusProvider] backed by [ConnectivityManager].
 *
 * Intentionally checks [NetworkCapabilities.NET_CAPABILITY_INTERNET] without requiring
 * `NET_CAPABILITY_VALIDATED` so local-LAN Wi-Fi or USB `adb reverse` localhost proxies remain
 * reachable when external WAN validation is unavailable, while Airplane Mode / disconnected radios
 * report [NetworkAvailability.Unavailable].
 */
class AndroidNetworkStatusProvider internal constructor(
    private val readSnapshot: () -> NetworkCapabilitiesSnapshot?,
) : NetworkStatusProvider {

    constructor(context: Context) : this(
        readSnapshot = { readAndroidNetworkSnapshot(context.applicationContext) }
    )

    override fun currentAvailability(): NetworkAvailability {
        val snapshot = readSnapshot()
            ?: return NetworkAvailability.Unavailable("Connectivity service is unavailable.")
        if (!snapshot.hasActiveNetwork) {
            return NetworkAvailability.Unavailable("No active network connection.")
        }
        if (!snapshot.hasInternetCapability) {
            return NetworkAvailability.Unavailable("Active network lacks internet routing capability.")
        }
        return NetworkAvailability.Available(isMetered = !snapshot.isNotMetered)
    }

    private companion object {
        fun readAndroidNetworkSnapshot(appContext: Context): NetworkCapabilitiesSnapshot? {
            return runCatching {
                val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return null
                val network = cm.activeNetwork
                    ?: return NetworkCapabilitiesSnapshot(
                        hasActiveNetwork = false,
                        hasInternetCapability = false,
                        isNotMetered = false,
                    )
                val capabilities = cm.getNetworkCapabilities(network)
                    ?: return NetworkCapabilitiesSnapshot(
                        hasActiveNetwork = false,
                        hasInternetCapability = false,
                        isNotMetered = false,
                    )
                NetworkCapabilitiesSnapshot(
                    hasActiveNetwork = true,
                    hasInternetCapability = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    isNotMetered = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                )
            }.getOrNull()
        }
    }
}
