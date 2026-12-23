package com.local.fitdashboard

import android.content.Context
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseRouteResult
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.ExerciseSessionRecord.Companion as Ex
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.PowerRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.StepsCadenceRecord
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.io.File
import java.time.Instant
import java.util.TreeMap
import kotlin.reflect.KClass
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Writes Health Connect sessions as hc-<id>.tcx into fit-files for the Rust sync; ids ledgered in hc-exported.txt. */
object HcExport {
  private const val TAG = "HcExport"
  private val routeStats = mutableMapOf<String, Int>()
  private val lock = Mutex() // onResume can fire again while an export is still running

  val PERMISSIONS = setOf(
    HealthPermission.getReadPermission(ExerciseSessionRecord::class),
    HealthPermission.getReadPermission(HeartRateRecord::class),
    HealthPermission.getReadPermission(DistanceRecord::class),
    HealthPermission.getReadPermission(SpeedRecord::class),
    HealthPermission.getReadPermission(StepsCadenceRecord::class),
    HealthPermission.getReadPermission(PowerRecord::class),
    "android.permission.health.READ_EXERCISE_ROUTES",
    "android.permission.health.READ_HEALTH_DATA_HISTORY",
    "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND", // other apps' data is foreground-only without it
  )

  private class Point {
    var lat: Double? = null
    var lon: Double? = null
    var alt: Double? = null
    var dist: Double? = null
    var hr: Long? = null
    var cadence: Long? = null
    var speed: Double? = null
    var watts: Double? = null
  }

  fun available(context: Context) =
    HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE

  /** Returns the number of sessions written. */
  suspend fun export(context: Context): Int = lock.withLock { exportLocked(context) }

  private suspend fun exportLocked(context: Context): Int {
    val client = HealthConnectClient.getOrCreate(context)
    val granted = client.permissionController.getGrantedPermissions()
    if (!granted.contains(HealthPermission.getReadPermission(ExerciseSessionRecord::class))) return 0

    val dir = File(context.filesDir, "fit-files").apply { mkdirs() }
    val ledger = File(context.filesDir, "hc-exported.txt")
    val done = if (ledger.exists()) ledger.readLines().toMutableSet() else mutableSetOf()
    var written = 0
    routeStats.clear()
    for (session in readAll(client, ExerciseSessionRecord::class, TimeRangeFilter.after(Instant.EPOCH))) {
      val id = session.metadata.id
      if (id in done || session.metadata.dataOrigin.packageName == context.packageName) continue
      val out = File(dir, "hc-$id.tcx")
      try {
        val tmp = File(dir, out.name + ".part")
        tmp.writeText(buildTcx(client, session))
        tmp.renameTo(out)
        ledger.appendText(id + "\n")
        done += id
        written++
      } catch (e: Exception) {
        Log.w(TAG, "failed exporting session ${session.metadata.id}", e)
      }
    }
    Log.i(TAG, "exported $written new Health Connect sessions, routes: $routeStats")
    return written
  }

  private suspend fun <T : Record> readAll(
    client: HealthConnectClient, type: KClass<T>, range: TimeRangeFilter, origins: Set<DataOrigin> = emptySet(),
  ): List<T> {
    val all = mutableListOf<T>()
    var token: String? = null
    do {
      val resp = client.readRecords(ReadRecordsRequest(type, range, dataOriginFilter = origins, pageToken = token))
      all += resp.records
      token = resp.pageToken
    } while (token != null)
    return all
  }

  // Several apps often write the same metric for one workout; summing them doubles distance.
  private suspend fun <T : Record> readSession(client: HealthConnectClient, type: KClass<T>, s: ExerciseSessionRecord): List<T> {
    val range = TimeRangeFilter.between(s.startTime, s.endTime)
    return readAll(client, type, range, setOf(s.metadata.dataOrigin)).ifEmpty { readAll(client, type, range) }
  }

  private suspend fun buildTcx(client: HealthConnectClient, s: ExerciseSessionRecord): String {
    val pts = TreeMap<Instant, Point>()
    fun at(t: Instant) = pts.getOrPut(t) { Point() }
    at(s.startTime); at(s.endTime) // pin activity start/end to the session bounds

    // Route needs a single-record read; with READ_EXERCISE_ROUTES granted it returns Data in the foreground.
    val route = client.readRecord(ExerciseSessionRecord::class, s.metadata.id).record.exerciseRouteResult
    routeStats.merge(route::class.simpleName ?: "?", 1, Int::plus)
    if (route is ExerciseRouteResult.Data) {
      for (l in route.exerciseRoute.route) at(l.time).apply { lat = l.latitude; lon = l.longitude; alt = l.altitude?.inMeters }
    }
    for (r in readSession(client, HeartRateRecord::class, s)) for (x in r.samples) at(x.time).hr = x.beatsPerMinute
    for (r in readSession(client, SpeedRecord::class, s)) for (x in r.samples) at(x.time).speed = x.speed.inMetersPerSecond
    // FIT running cadence is strides/min (half of steps/min); match it so charts line up with Garmin files.
    for (r in readSession(client, StepsCadenceRecord::class, s)) for (x in r.samples) at(x.time).cadence = Math.round(x.rate / 2)
    for (r in readSession(client, PowerRecord::class, s)) for (x in r.samples) at(x.time).watts = x.power.inWatts
    var cum = 0.0
    var covered = Instant.MIN
    for (r in readSession(client, DistanceRecord::class, s).sortedBy { it.startTime }) {
      if (r.startTime < covered) continue // overlaps a record already counted
      covered = r.endTime
      cum += r.distance.inMeters
      at(minOf(r.endTime, s.endTime)).dist = cum
    }

    val creator = s.metadata.device?.model ?: s.metadata.dataOrigin.packageName
    val sb = StringBuilder()
    sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
    sb.append("<TrainingCenterDatabase xmlns=\"http://www.garmin.com/xmlschemas/TrainingCenterDatabase/v2\">\n")
    sb.append("<Activities><Activity Sport=\"${sport(s.exerciseType)}\">\n")
    sb.append("<Id>${s.startTime}</Id>\n<Lap StartTime=\"${s.startTime}\"><Track>\n")
    for ((t, p) in pts) {
      sb.append("<Trackpoint><Time>$t</Time>")
      if (p.lat != null && p.lon != null) sb.append("<Position><LatitudeDegrees>${p.lat}</LatitudeDegrees><LongitudeDegrees>${p.lon}</LongitudeDegrees></Position>")
      p.alt?.let { sb.append("<AltitudeMeters>$it</AltitudeMeters>") }
      p.dist?.let { sb.append("<DistanceMeters>$it</DistanceMeters>") }
      p.hr?.let { sb.append("<HeartRateBpm><Value>$it</Value></HeartRateBpm>") }
      p.cadence?.let { sb.append("<Cadence>$it</Cadence>") }
      if (p.speed != null || p.watts != null) {
        sb.append("<Extensions><TPX>")
        p.speed?.let { sb.append("<Speed>$it</Speed>") }
        p.watts?.let { sb.append("<Watts>${Math.round(it)}</Watts>") }
        sb.append("</TPX></Extensions>")
      }
      sb.append("</Trackpoint>\n")
    }
    sb.append("</Track></Lap>\n")
    s.title?.takeIf { it.isNotBlank() }?.let { sb.append("<Notes>${xml(it)}</Notes>\n") }
    sb.append("<Creator><Name>${xml(creator)}</Name></Creator>\n")
    sb.append("</Activity></Activities>\n</TrainingCenterDatabase>\n")
    return sb.toString()
  }

  private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

  // Sport names match what the FIT importer produces, so filters group HC and Garmin activities together.
  private fun sport(type: Int) = when (type) {
    Ex.EXERCISE_TYPE_RUNNING, Ex.EXERCISE_TYPE_RUNNING_TREADMILL -> "running"
    Ex.EXERCISE_TYPE_WALKING -> "walking"
    Ex.EXERCISE_TYPE_HIKING -> "hiking"
    Ex.EXERCISE_TYPE_BIKING, Ex.EXERCISE_TYPE_BIKING_STATIONARY -> "cycling"
    Ex.EXERCISE_TYPE_SWIMMING_POOL, Ex.EXERCISE_TYPE_SWIMMING_OPEN_WATER -> "swimming"
    Ex.EXERCISE_TYPE_STRENGTH_TRAINING, Ex.EXERCISE_TYPE_WEIGHTLIFTING -> "strength_training"
    Ex.EXERCISE_TYPE_STAIR_CLIMBING, Ex.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE -> "stair_climbing"
    Ex.EXERCISE_TYPE_YOGA -> "yoga"
    Ex.EXERCISE_TYPE_ROWING, Ex.EXERCISE_TYPE_ROWING_MACHINE -> "rowing"
    Ex.EXERCISE_TYPE_ELLIPTICAL -> "elliptical"
    else -> "other"
  }
}
