package com.helios.mobile.data.system

import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import com.helios.mobile.domain.agent.tool.AppLaunchOutcome
import com.helios.mobile.domain.agent.tool.BatteryChargeState
import com.helios.mobile.domain.agent.tool.BatteryHealthStatus
import com.helios.mobile.domain.agent.tool.BatteryStatusSnapshot
import com.helios.mobile.domain.agent.tool.ClipboardWriteOutcome
import com.helios.mobile.domain.agent.tool.ClipboardWriteTool
import com.helios.mobile.domain.agent.tool.DeviceInfoSnapshot
import com.helios.mobile.domain.agent.tool.InstalledAppSummary
import com.helios.mobile.domain.agent.tool.NetworkStatusSnapshot
import com.helios.mobile.domain.agent.tool.NetworkTransportKind
import com.helios.mobile.domain.agent.tool.PowerSource
import com.helios.mobile.domain.agent.tool.SystemReadResult
import com.helios.mobile.domain.agent.tool.SystemToolsGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Android platform implementation of [SystemToolsGateway] using minimum-privilege read-only APIs.
 *
 * Uses application-context references only and deliberately omits hardware serials, IMEI,
 * `ANDROID_ID`, Wi-Fi SSID/BSSID, and private IP addresses.
 */
class AndroidSystemToolsGateway(
    context: Context,
    private val foregroundActivityProvider: ForegroundActivityProvider = ForegroundActivityProvider { null },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : SystemToolsGateway {

    private val appContext = context.applicationContext

    override suspend fun readDeviceInfo(): SystemReadResult<DeviceInfoSnapshot> =
        withContext(ioDispatcher) {
            ensureActive()
            try {
                val manufacturer = Build.MANUFACTURER.orEmpty().trim()
                val brand = Build.BRAND.orEmpty().trim()
                val model = Build.MODEL.orEmpty().trim()
                val androidVersion = Build.VERSION.RELEASE.orEmpty().trim()
                if (model.isEmpty() && androidVersion.isEmpty()) {
                    return@withContext SystemReadResult.Unavailable(
                        "Device build information is unavailable."
                    )
                }

                val memoryInfo = runCatching {
                    val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                        ?: return@runCatching null
                    ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
                }.getOrNull()

                val storageStats = runCatching {
                    StatFs(appContext.filesDir.absolutePath)
                }.getOrNull()

                val securityPatch = Build.VERSION.SECURITY_PATCH
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }

                SystemReadResult.Success(
                    DeviceInfoSnapshot(
                        manufacturer = manufacturer.ifEmpty { "Unknown" },
                        brand = brand.ifEmpty { "Unknown" },
                        model = model.ifEmpty { "Unknown" },
                        androidVersion = androidVersion.ifEmpty { "Unknown" },
                        sdkInt = Build.VERSION.SDK_INT,
                        securityPatch = securityPatch,
                        supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
                        totalRamBytes = memoryInfo?.totalMem?.takeIf { it > 0L },
                        availableRamBytes = memoryInfo?.availMem?.takeIf { it >= 0L },
                        lowMemory = memoryInfo?.lowMemory,
                        internalStorageTotalBytes = storageStats?.totalBytes?.takeIf { it > 0L },
                        internalStorageAvailableBytes = storageStats?.availableBytes?.takeIf { it >= 0L },
                        cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
                    )
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                SystemReadResult.Unavailable("Unable to read device information from Android.")
            }
        }

    override suspend fun readBatteryStatus(): SystemReadResult<BatteryStatusSnapshot> =
        withContext(ioDispatcher) {
            ensureActive()
            try {
                @Suppress("DEPRECATION")
                val batteryIntent = appContext.registerReceiver(
                    null,
                    IntentFilter(Intent.ACTION_BATTERY_CHANGED)
                ) ?: return@withContext SystemReadResult.Unavailable(
                    "Battery status broadcast is unavailable on this device."
                )

                val levelPercent = resolveBatteryPercentage(batteryIntent)
                    ?: return@withContext SystemReadResult.Unavailable(
                        "Battery percentage reading is unavailable."
                    )

                val chargeState = when (
                    batteryIntent.getIntExtra(
                        BatteryManager.EXTRA_STATUS,
                        BatteryManager.BATTERY_STATUS_UNKNOWN
                    )
                ) {
                    BatteryManager.BATTERY_STATUS_CHARGING -> BatteryChargeState.CHARGING
                    BatteryManager.BATTERY_STATUS_DISCHARGING -> BatteryChargeState.DISCHARGING
                    BatteryManager.BATTERY_STATUS_FULL -> BatteryChargeState.FULL
                    BatteryManager.BATTERY_STATUS_NOT_CHARGING -> BatteryChargeState.NOT_CHARGING
                    else -> BatteryChargeState.UNKNOWN
                }

                val powerSource = when (batteryIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)) {
                    0 -> PowerSource.BATTERY
                    BatteryManager.BATTERY_PLUGGED_AC -> PowerSource.AC
                    BatteryManager.BATTERY_PLUGGED_USB -> PowerSource.USB
                    BatteryManager.BATTERY_PLUGGED_WIRELESS -> PowerSource.WIRELESS
                    else -> PowerSource.UNKNOWN
                }

                val health = when (
                    batteryIntent.getIntExtra(
                        BatteryManager.EXTRA_HEALTH,
                        BatteryManager.BATTERY_HEALTH_UNKNOWN
                    )
                ) {
                    BatteryManager.BATTERY_HEALTH_GOOD -> BatteryHealthStatus.GOOD
                    BatteryManager.BATTERY_HEALTH_OVERHEAT -> BatteryHealthStatus.OVERHEAT
                    BatteryManager.BATTERY_HEALTH_DEAD -> BatteryHealthStatus.DEAD
                    BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> BatteryHealthStatus.OVER_VOLTAGE
                    BatteryManager.BATTERY_HEALTH_COLD -> BatteryHealthStatus.COLD
                    else -> BatteryHealthStatus.UNKNOWN
                }

                val rawTempTenths = batteryIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                val tempCelsius = if (rawTempTenths != Int.MIN_VALUE && rawTempTenths > -1000) {
                    rawTempTenths / 10.0
                } else {
                    null
                }

                val isPowerSave = runCatching {
                    (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isPowerSaveMode
                }.getOrNull()

                SystemReadResult.Success(
                    BatteryStatusSnapshot(
                        levelPercent = levelPercent,
                        chargeState = chargeState,
                        powerSource = powerSource,
                        isPowerSaveMode = isPowerSave,
                        temperatureCelsius = tempCelsius,
                        health = health,
                    )
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                SystemReadResult.Unavailable("Unable to read battery status from Android.")
            }
        }

    override suspend fun readNetworkStatus(): SystemReadResult<NetworkStatusSnapshot> =
        withContext(ioDispatcher) {
            ensureActive()
            try {
                val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return@withContext SystemReadResult.Unavailable(
                        "Connectivity service is unavailable."
                    )

                val activeNetwork = cm.activeNetwork
                    ?: return@withContext SystemReadResult.Success(disconnectedNetworkSnapshot())
                val capabilities = cm.getNetworkCapabilities(activeNetwork)
                    ?: return@withContext SystemReadResult.Success(disconnectedNetworkSnapshot())

                val isVpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                val transport = when {
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkTransportKind.WIFI
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkTransportKind.CELLULAR
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkTransportKind.ETHERNET
                    isVpn -> NetworkTransportKind.VPN
                    else -> NetworkTransportKind.OTHER
                }

                SystemReadResult.Success(
                    NetworkStatusSnapshot(
                        isConnected = true,
                        activeTransport = transport,
                        hasInternetCapability = capabilities.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_INTERNET
                        ),
                        isValidated = capabilities.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_VALIDATED
                        ),
                        isMetered = !capabilities.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_NOT_METERED
                        ),
                        isVpnActive = isVpn,
                    )
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                SystemReadResult.Unavailable("Unable to read network status from Android.")
            }
        }

    override suspend fun listInstalledApps(): SystemReadResult<List<InstalledAppSummary>> =
        withContext(ioDispatcher) {
            ensureActive()
            try {
                val packageManager = appContext.packageManager
                val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val resolveInfos = queryLauncherActivities(packageManager, launcherIntent)
                val selfPackage = appContext.packageName

                val apps = resolveInfos
                    .asSequence()
                    .mapNotNull { info ->
                        val activityInfo = info.activityInfo ?: return@mapNotNull null
                        val packageName = activityInfo.packageName?.trim().orEmpty()
                        val activityName = activityInfo.name?.trim().orEmpty()
                        if (packageName.isEmpty() || activityName.isEmpty() || packageName == selfPackage) {
                            return@mapNotNull null
                        }
                        if (!activityInfo.enabled || !activityInfo.exported) {
                            return@mapNotNull null
                        }
                        val label = info.loadLabel(packageManager)?.toString()?.trim().orEmpty()
                        InstalledAppSummary(
                            displayName = label.ifEmpty { packageName },
                            packageName = packageName,
                            activityName = activityName,
                        )
                    }
                    .distinctBy { it.packageName to it.activityName }
                    .sortedWith(
                        compareBy<InstalledAppSummary>(
                            { it.displayName.lowercase(Locale.US) },
                            { it.packageName.lowercase(Locale.US) },
                        )
                    )
                    .take(MAX_DISCOVERED_APPS)
                    .toList()

                SystemReadResult.Success(apps)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                SystemReadResult.Unavailable("Unable to query installed applications from Android.")
            }
        }

    override suspend fun launchApplication(
        packageName: String,
        activityName: String,
    ): AppLaunchOutcome {
        val cleanPackage = packageName.trim()
        val cleanActivity = activityName.trim()
        if (cleanPackage.isEmpty() || cleanActivity.isEmpty()) {
            return AppLaunchOutcome.Failed("Launch target package and activity are required.")
        }

        val verifiedTarget = withContext(ioDispatcher) {
            ensureActive()
            try {
                val packageManager = appContext.packageManager
                val scopedIntent = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setPackage(cleanPackage)
                val matches = queryLauncherActivities(packageManager, scopedIntent)
                val resolveInfo = matches.firstOrNull { info ->
                    val act = info.activityInfo
                    act != null &&
                        act.packageName == cleanPackage &&
                        act.name == cleanActivity &&
                        act.enabled &&
                        act.exported
                } ?: return@withContext null

                val label = resolveInfo.loadLabel(packageManager)?.toString()?.trim().orEmpty()
                InstalledAppSummary(
                    displayName = label.ifEmpty { cleanPackage },
                    packageName = cleanPackage,
                    activityName = cleanActivity,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        } ?: return AppLaunchOutcome.Failed(
            "The requested application ($cleanPackage) does not have an active launcher activity."
        )

        return withContext(mainDispatcher) {
            ensureActive()
            val activity = foregroundActivityProvider.currentForegroundActivity()
                ?: return@withContext AppLaunchOutcome.Failed(
                    "HELIOS must be open in the foreground to launch ${verifiedTarget.displayName}."
                )

            val launchIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                component = ComponentName(verifiedTarget.packageName, verifiedTarget.activityName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }

            try {
                activity.startActivity(launchIntent)
                AppLaunchOutcome.Launched(verifiedTarget)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ActivityNotFoundException) {
                AppLaunchOutcome.Failed(
                    "Unable to start ${verifiedTarget.displayName}: launcher activity not found."
                )
            } catch (_: SecurityException) {
                AppLaunchOutcome.Failed(
                    "Android blocked launching ${verifiedTarget.displayName}."
                )
            } catch (_: Exception) {
                AppLaunchOutcome.Failed(
                    "Failed to launch ${verifiedTarget.displayName}."
                )
            }
        }
    }

    override suspend fun writeToClipboard(text: String): ClipboardWriteOutcome {
        if (text.isBlank()) {
            return ClipboardWriteOutcome.Failed("Clipboard text must not be blank.")
        }
        if (text.length > ClipboardWriteTool.MAX_TEXT_LENGTH) {
            return ClipboardWriteOutcome.Failed(
                "Clipboard text exceeds the maximum allowed length of ${ClipboardWriteTool.MAX_TEXT_LENGTH} characters."
            )
        }

        return withContext(mainDispatcher) {
            ensureActive()
            try {
                val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return@withContext ClipboardWriteOutcome.Failed("Clipboard service is unavailable.")
                clipboard.setPrimaryClip(ClipData.newPlainText("HELIOS", text))
                ClipboardWriteOutcome.Copied(characterCount = text.length)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                ClipboardWriteOutcome.Failed("Android denied write access to the clipboard.")
            } catch (_: Exception) {
                ClipboardWriteOutcome.Failed("Unable to copy text to the Android clipboard.")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun queryLauncherActivities(
        packageManager: PackageManager,
        intent: Intent,
    ) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.queryIntentActivities(
            intent,
            PackageManager.ResolveInfoFlags.of(0L),
        )
    } else {
        packageManager.queryIntentActivities(intent, 0)
    }

    private companion object {
        const val MAX_DISCOVERED_APPS = 300
    }

    private fun resolveBatteryPercentage(batteryIntent: Intent): Int? {
        val level = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level >= 0 && scale > 0) {
            return ((level * 100f) / scale).toInt().coerceIn(0, 100)
        }
        val propertyCapacity = runCatching {
            (appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager)
                ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        }.getOrNull()
        return propertyCapacity?.takeIf { it in 0..100 }
    }

    private fun disconnectedNetworkSnapshot(): NetworkStatusSnapshot =
        NetworkStatusSnapshot(
            isConnected = false,
            activeTransport = NetworkTransportKind.NONE,
            hasInternetCapability = false,
            isValidated = false,
            isMetered = false,
            isVpnActive = false,
        )
}
