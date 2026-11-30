package ar.franciscogrote.pretemporada

import android.content.Intent
import androidx.activity.result.ActivityResult
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import com.getcapacitor.JSArray
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Lee de Health Connect lo que escribe Mi Fitness: sueño, pulso y entrenamientos.
 * Solo lectura: la app nunca escribe nada en Health Connect.
 */
@CapacitorPlugin(name = "HealthBridge")
class HealthBridgePlugin : Plugin() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val permissions = setOf(
        HealthPermission.getReadPermission(SleepSessionRecord::class),
        HealthPermission.getReadPermission(HeartRateRecord::class),
        HealthPermission.getReadPermission(RestingHeartRateRecord::class),
        HealthPermission.getReadPermission(ExerciseSessionRecord::class),
        HealthPermission.getReadPermission(DistanceRecord::class)
    )

    private fun sdkStatus(): Int = HealthConnectClient.getSdkStatus(context)

    private fun client(): HealthConnectClient = HealthConnectClient.getOrCreate(context)

    @PluginMethod
    fun status(call: PluginCall) {
        val st = sdkStatus()
        val out = JSObject()
        out.put("sdkStatus", st)
        out.put("available", st == HealthConnectClient.SDK_AVAILABLE)
        if (st != HealthConnectClient.SDK_AVAILABLE) {
            out.put("granted", JSArray())
            out.put("allGranted", false)
            call.resolve(out)
            return
        }
        scope.launch {
            try {
                val granted = client().permissionController.getGrantedPermissions()
                out.put("granted", JSArray(granted.toList()))
                out.put("allGranted", granted.containsAll(permissions))
                out.put("anyGranted", granted.any { it in permissions })
                call.resolve(out)
            } catch (e: Throwable) {
                call.reject("No pude leer los permisos: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun requestHealthPermissions(call: PluginCall) {
        if (sdkStatus() != HealthConnectClient.SDK_AVAILABLE) {
            call.reject("Health Connect no está disponible en este celular")
            return
        }
        val intent: Intent = PermissionController
            .createRequestPermissionResultContract()
            .createIntent(context, permissions)
        startActivityForResult(call, intent, "onPermissionsResult")
    }

    @ActivityCallback
    fun onPermissionsResult(call: PluginCall?, result: ActivityResult) {
        if (call == null) return
        status(call)
    }

    @PluginMethod
    fun openSettings(call: PluginCall) {
        try {
            val intent = Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            call.resolve()
        } catch (e: Exception) {
            call.reject("No pude abrir Health Connect: ${e.message}")
        }
    }

    /** Datos de un día: el sueño de la noche anterior, el pulso en reposo y los entrenamientos. */
    @PluginMethod
    fun readDay(call: PluginCall) {
        val dateStr = call.getString("date")
        if (dateStr == null) {
            call.reject("Falta la fecha")
            return
        }
        scope.launch {
            try {
                val zone = ZoneId.systemDefault()
                val day = LocalDate.parse(dateStr)
                val dayStart = day.atStartOfDay(zone).toInstant()
                val dayEnd = day.plusDays(1).atStartOfDay(zone).toInstant()
                // La noche que termina esa mañana: de las 15 h del día anterior a las 15 h de ese día.
                val nightFrom = day.minusDays(1).atTime(15, 0).atZone(zone).toInstant()
                val nightTo = day.atTime(15, 0).atZone(zone).toInstant()
                val c = client()
                val granted = c.permissionController.getGrantedPermissions()
                val out = JSObject()
                out.put("date", dateStr)

                // Sueño
                var sleepStart: Instant? = null
                var sleepEnd: Instant? = null
                if (HealthPermission.getReadPermission(SleepSessionRecord::class) in granted) {
                    val sleeps = c.readRecords(
                        ReadRecordsRequest(SleepSessionRecord::class, TimeRangeFilter.between(nightFrom, nightTo))
                    ).records.filter { it.endTime.isAfter(nightFrom) && !it.endTime.isAfter(nightTo) }
                    var minutes = 0L
                    for (s in sleeps) {
                        val awake = s.stages
                            .filter { it.stage == SleepSessionRecord.STAGE_TYPE_AWAKE || it.stage == SleepSessionRecord.STAGE_TYPE_OUT_OF_BED }
                            .sumOf { Duration.between(it.startTime, it.endTime).toMinutes() }
                        minutes += Duration.between(s.startTime, s.endTime).toMinutes() - awake
                        if (sleepStart == null || s.startTime.isBefore(sleepStart)) sleepStart = s.startTime
                        if (sleepEnd == null || s.endTime.isAfter(sleepEnd)) sleepEnd = s.endTime
                    }
                    if (sleeps.isNotEmpty()) {
                        out.put("sleepMin", minutes)
                        out.put("sleepStart", sleepStart.toString())
                        out.put("sleepEnd", sleepEnd.toString())
                    }
                }

                // Pulso en reposo: el que da el reloj, o el promedio de los valores más bajos durmiendo.
                if (HealthPermission.getReadPermission(RestingHeartRateRecord::class) in granted) {
                    val rhr = c.readRecords(
                        ReadRecordsRequest(RestingHeartRateRecord::class, TimeRangeFilter.between(nightFrom, dayEnd))
                    ).records
                    if (rhr.isNotEmpty()) {
                        out.put("restingHR", rhr.last().beatsPerMinute)
                        out.put("restingSource", "reloj")
                    }
                }
                if (!out.has("restingHR") && HealthPermission.getReadPermission(HeartRateRecord::class) in granted) {
                    val from = sleepStart ?: day.atTime(0, 0).atZone(zone).toInstant()
                    val to = sleepEnd ?: day.atTime(8, 0).atZone(zone).toInstant()
                    val bpm = c.readRecords(
                        ReadRecordsRequest(HeartRateRecord::class, TimeRangeFilter.between(from, to))
                    ).records.flatMap { r -> r.samples.map { it.beatsPerMinute } }.filter { it in 30..120 }.sorted()
                    if (bpm.size >= 5) {
                        val n = maxOf(5, bpm.size / 10)
                        out.put("restingHR", Math.round(bpm.take(n).average()))
                        out.put("restingSource", "sueño")
                    }
                }

                // Entrenamientos del día
                val list = JSArray()
                if (HealthPermission.getReadPermission(ExerciseSessionRecord::class) in granted) {
                    val sessions = c.readRecords(
                        ReadRecordsRequest(ExerciseSessionRecord::class, TimeRangeFilter.between(dayStart, dayEnd))
                    ).records
                    for (s in sessions) {
                        val o = JSObject()
                        o.put("start", s.startTime.toString())
                        o.put("end", s.endTime.toString())
                        o.put("min", Duration.between(s.startTime, s.endTime).seconds / 60.0)
                        o.put("type", s.exerciseType)
                        o.put("title", s.title ?: "")
                        val range = TimeRangeFilter.between(s.startTime, s.endTime)
                        val metrics = mutableSetOf<androidx.health.connect.client.aggregate.AggregateMetric<*>>()
                        if (HealthPermission.getReadPermission(DistanceRecord::class) in granted) metrics.add(DistanceRecord.DISTANCE_TOTAL)
                        if (HealthPermission.getReadPermission(HeartRateRecord::class) in granted) {
                            metrics.add(HeartRateRecord.BPM_AVG)
                            metrics.add(HeartRateRecord.BPM_MAX)
                        }
                        if (metrics.isNotEmpty()) {
                            val agg = c.aggregate(AggregateRequest(metrics, range))
                            agg[DistanceRecord.DISTANCE_TOTAL]?.let { o.put("meters", it.inMeters) }
                            agg[HeartRateRecord.BPM_AVG]?.let { o.put("hrAvg", it) }
                            agg[HeartRateRecord.BPM_MAX]?.let { o.put("hrMax", it) }
                        }
                        list.put(o)
                    }
                }
                out.put("exercises", list)
                call.resolve(out)
            } catch (e: Throwable) {
                call.reject("No pude leer Health Connect: ${e.message}")
            }
        }
    }
}
