package com.helios.mobile.domain.agent.tool

/**
 * Pure domain outcome returned when reading device system state through [SystemToolsGateway].
 */
sealed interface SystemReadResult<out T> {
    data class Success<T>(val value: T) : SystemReadResult<T>
    data class Unavailable(val reason: String) : SystemReadResult<Nothing>
}

/**
 * Non-identifying device hardware and OS snapshot (excludes serials, IMEI, and ANDROID_ID).
 */
data class DeviceInfoSnapshot(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val androidVersion: String,
    val sdkInt: Int,
    val securityPatch: String?,
    val supportedAbis: List<String>,
    val totalRamBytes: Long?,
    val availableRamBytes: Long?,
    val lowMemory: Boolean?,
    val internalStorageTotalBytes: Long?,
    val internalStorageAvailableBytes: Long?,
    val cpuCores: Int,
)

enum class BatteryChargeState {
    CHARGING,
    DISCHARGING,
    FULL,
    NOT_CHARGING,
    UNKNOWN,
}

enum class PowerSource {
    AC,
    USB,
    WIRELESS,
    BATTERY,
    UNKNOWN,
}

enum class BatteryHealthStatus {
    GOOD,
    OVERHEAT,
    DEAD,
    OVER_VOLTAGE,
    COLD,
    UNKNOWN,
}

/**
 * Non-privileged battery and power-save snapshot obtained from Android power broadcasts/services.
 */
data class BatteryStatusSnapshot(
    val levelPercent: Int,
    val chargeState: BatteryChargeState,
    val powerSource: PowerSource,
    val isPowerSaveMode: Boolean?,
    val temperatureCelsius: Double?,
    val health: BatteryHealthStatus,
)

enum class NetworkTransportKind {
    WIFI,
    CELLULAR,
    ETHERNET,
    VPN,
    OTHER,
    NONE,
}

/**
 * Privacy-minimal network connectivity snapshot (excludes SSID, BSSID, MAC, and private IPs).
 */
data class NetworkStatusSnapshot(
    val isConnected: Boolean,
    val activeTransport: NetworkTransportKind,
    val hasInternetCapability: Boolean,
    val isValidated: Boolean,
    val isMetered: Boolean,
    val isVpnActive: Boolean,
)

/**
 * Bounded, privacy-minimal summary of a user-launchable application (`MAIN`/`LAUNCHER`).
 */
data class InstalledAppSummary(
    val displayName: String,
    val packageName: String,
    val activityName: String,
)

/**
 * Outcome of attempting to launch a resolved launcher activity in the foreground.
 */
sealed interface AppLaunchOutcome {
    data class Launched(val app: InstalledAppSummary) : AppLaunchOutcome
    data class Failed(val reason: String) : AppLaunchOutcome
}

/**
 * Outcome of writing user-approved text to the Android clipboard.
 */
sealed interface ClipboardWriteOutcome {
    data class Copied(val characterCount: Int) : ClipboardWriteOutcome
    data class Failed(val reason: String) : ClipboardWriteOutcome
}

/**
 * Android-agnostic boundary providing read-only access to device, battery, network, and
 * explicit-confirmation app-discovery/launch/clipboard operations.
 */
interface SystemToolsGateway {
    suspend fun readDeviceInfo(): SystemReadResult<DeviceInfoSnapshot>

    suspend fun readBatteryStatus(): SystemReadResult<BatteryStatusSnapshot>

    suspend fun readNetworkStatus(): SystemReadResult<NetworkStatusSnapshot>

    suspend fun listInstalledApps(): SystemReadResult<List<InstalledAppSummary>> =
        SystemReadResult.Unavailable("Installed application discovery is unavailable.")

    suspend fun launchApplication(
        packageName: String,
        activityName: String,
    ): AppLaunchOutcome = AppLaunchOutcome.Failed("Application launching is unavailable.")

    suspend fun writeToClipboard(text: String): ClipboardWriteOutcome =
        ClipboardWriteOutcome.Failed("Clipboard writing is unavailable.")
}
