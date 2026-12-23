package com.healthconnectreporter.manager

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.reflect.KClass

class HealthConnectManager(
    private val context: Context,
    private val client: HealthConnectClient?,
) : MethodChannel.MethodCallHandler {

    var activity: Activity? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /**
     * Set by the plugin: launches the Health Connect permission contract for
     * the given permissions and completes [result] with the grant outcome.
     */
    var onRequestPermissions: ((Set<String>, MethodChannel.Result) -> Unit)? = null

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "getSdkStatus"          -> getSdkStatus(result)
            "requestPermissions"    -> requireClient(result) { requestPermissions(call, result) }
            "hasPermissions"        -> requireClient(result) { hasPermissions(call, result) }
            "getGrantedPermissions" -> requireClient(result) { getGrantedPermissions(result) }
            "revokeAllPermissions"  -> requireClient(result) { revokeAllPermissions(result) }
            "openHealthApp"         -> openHealthApp(result)
            "installHealthConnect"  -> installHealthConnect(result)
            "getDeviceInfo"         -> getDeviceInfo(result)
            else                    -> result.notImplemented()
        }
    }

    private inline fun requireClient(result: MethodChannel.Result, block: () -> Unit) {
        if (client == null) {
            result.error("UNAVAILABLE", "Health Connect is not available on this device", null)
        } else {
            block()
        }
    }

    // ── SDK availability ────────────────────────────────────────
    private fun getSdkStatus(result: MethodChannel.Result) {
        val status = HealthConnectClient.getSdkStatus(
            context,
            "com.google.android.apps.healthdata"
        )
        val statusStr = when (status) {
            HealthConnectClient.SDK_AVAILABLE -> "available"
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> "notInstalled"
            else -> "unavailable"
        }
        result.success(statusStr)
    }

    // ── Permission request ──────────────────────────────────────
    private fun requestPermissions(call: MethodCall, result: MethodChannel.Result) {
        val readTypes = call.argument<List<String>>("readTypes") ?: emptyList()
        val writeTypes = call.argument<List<String>>("writeTypes") ?: emptyList()

        val permissions = mutableSetOf<String>()
        readTypes.forEach { t -> permissionForType(t, read = true)?.let { permissions.add(it) } }
        writeTypes.forEach { t -> permissionForType(t, read = false)?.let { permissions.add(it) } }

        scope.launch(Dispatchers.Main) {
            try {
                val granted = client!!.permissionController.getGrantedPermissions()
                val missing = permissions - granted

                if (missing.isEmpty()) {
                    result.success(true)
                    return@launch
                }

                val launch = onRequestPermissions
                if (launch == null) {
                    result.error("NO_ACTIVITY", "No foreground Activity to request permissions", null)
                    return@launch
                }

                // Delegate to the plugin, which owns the Activity and the
                // ActivityResult callback that resolves [result].
                launch(missing, result)
            } catch (e: Exception) {
                result.error("PERMISSION_ERROR", e.message, null)
            }
        }
    }

    // ── Check permissions ───────────────────────────────────────
    private fun hasPermissions(call: MethodCall, result: MethodChannel.Result) {
        val readTypes = call.argument<List<String>>("readTypes") ?: emptyList()
        val writeTypes = call.argument<List<String>>("writeTypes") ?: emptyList()

        scope.launch {
            try {
                val granted = client!!.permissionController.getGrantedPermissions()
                val required = mutableSetOf<String>()
                readTypes.forEach { t -> permissionForType(t, true)?.let { required.add(it) } }
                writeTypes.forEach { t -> permissionForType(t, false)?.let { required.add(it) } }

                val hasAll = required.all { it in granted }
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    result.success(hasAll)
                }
            } catch (e: Exception) {
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    result.error("PERMISSION_ERROR", e.message, null)
                }
            }
        }
    }

    // ── Get all granted ─────────────────────────────────────────
    private fun getGrantedPermissions(result: MethodChannel.Result) {
        scope.launch {
            try {
                val granted = client!!.permissionController.getGrantedPermissions()
                val readableNames = granted.mapNotNull { typeNames[it] }.distinct()
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    result.success(readableNames)
                }
            } catch (e: Exception) {
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    result.error("PERMISSION_ERROR", e.message, null)
                }
            }
        }
    }

    // ── Revoke all ──────────────────────────────────────────────
    private fun revokeAllPermissions(result: MethodChannel.Result) {
        scope.launch {
            try {
                client!!.permissionController.revokeAllPermissions()
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    result.success(true)
                }
            } catch (e: Exception) {
                kotlinx.coroutines.withContext(Dispatchers.Main) {
                    result.error("REVOKE_ERROR", e.message, null)
                }
            }
        }
    }

    // ── Open Health Connect app ──────────────────────────────────
    private fun openHealthApp(result: MethodChannel.Result) {
        val act = activity
        if (act == null) {
            result.error("NO_ACTIVITY", "Activity not available", null)
            return
        }
        try {
            // Android's own Health Connect screen from Android 14 on, the app's before that.
            act.startActivity(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS))
            result.success(true)
        } catch (e: ActivityNotFoundException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Part of the system there, so there is nothing to install.
                result.success(false)
            } else {
                installHealthConnect(result)
            }
        } catch (e: Exception) {
            result.error("OPEN_ERROR", e.message, null)
        }
    }

    // ── Install Health Connect from Play Store ─────────────────
    private fun installHealthConnect(result: MethodChannel.Result) {
        val act = activity
        if (act == null) {
            result.error("NO_ACTIVITY", "Activity not available", null)
            return
        }
        try {
            val playStoreIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("market://details?id=com.google.android.apps.healthdata")
            ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            act.startActivity(playStoreIntent)
            result.success(true)
        } catch (e: Exception) {
            // Play Store not available — try browser
            try {
                val browserIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.apps.healthdata")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                act.startActivity(browserIntent)
                result.success(true)
            } catch (e2: Exception) {
                result.error("INSTALL_ERROR", "Could not open Play Store or browser", null)
            }
        }
    }

    // ── Device info for health app suggestions ─────────────────
    private fun getDeviceInfo(result: MethodChannel.Result) {
        result.success(mapOf(
            "manufacturer" to Build.MANUFACTURER.lowercase(),
            "brand"        to Build.BRAND.lowercase(),
            "model"        to Build.MODEL,
            "sdkVersion"   to Build.VERSION.SDK_INT,
        ))
    }

    // ── Permission type mapping ──────────────────────────────────
    private val recordClasses: Map<String, KClass<out Record>> = mapOf(
        "steps"                to StepsRecord::class,
        "distance"             to DistanceRecord::class,
        "floors"               to FloorsClimbedRecord::class,
        "activeCalories"       to ActiveCaloriesBurnedRecord::class,
        "totalCalories"        to TotalCaloriesBurnedRecord::class,
        "exercise"             to ExerciseSessionRecord::class,
        "speed"                to SpeedRecord::class,
        "power"                to PowerRecord::class,
        "sleep"                to SleepSessionRecord::class,
        "heartRate"            to HeartRateRecord::class,
        "restingHeartRate"     to RestingHeartRateRecord::class,
        "heartRateVariability" to HeartRateVariabilityRmssdRecord::class,
        "oxygenSaturation"     to OxygenSaturationRecord::class,
        "bloodPressure"        to BloodPressureRecord::class,
        "bloodGlucose"         to BloodGlucoseRecord::class,
        "respiratoryRate"      to RespiratoryRateRecord::class,
        "vo2Max"               to Vo2MaxRecord::class,
        "bodyTemperature"      to BodyTemperatureRecord::class,
        "height"               to HeightRecord::class,
        "weight"               to WeightRecord::class,
        "bodyFat"              to BodyFatRecord::class,
        "leanBodyMass"         to LeanBodyMassRecord::class,
        "boneMass"             to BoneMassRecord::class,
        "basalMetabolicRate"   to BasalMetabolicRateRecord::class,
        "nutrition"            to NutritionRecord::class,
        "hydration"            to HydrationRecord::class,
    )

    private fun permissionForType(typeName: String, read: Boolean): String? {
        val recordClass = recordClasses[typeName] ?: return null
        return if (read) HealthPermission.getReadPermission(recordClass)
        else HealthPermission.getWritePermission(recordClass)
    }

    /** Type names by permission, read and write alike: READ_STEPS and WRITE_STEPS are "steps". */
    private val typeNames: Map<String, String> by lazy {
        recordClasses.keys.flatMap { name ->
            listOf(true, false).mapNotNull { read -> permissionForType(name, read)?.let { it to name } }
        }.toMap()
    }
}
