package com.example.trashcompass

import android.location.Location
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.cos
import kotlin.math.max

/**
 * Talks to Geofabrik's Postpass service: the same OpenStreetMap data as
 * Overpass, kept in a PostGIS database and queried with SQL.
 *
 * The public Overpass servers are often at capacity, so a search there can
 * take 10-30 s or fail. Postpass usually answers the same search in under a
 * second, so it is asked first (see [AmenitySource]).
 *
 * Query shape matters a lot for speed. Every query filters with
 * "geom && <bounding box>", which lets the database use its spatial index;
 * ST_DWithin then trims the box to the real circle, matching Overpass
 * "around" (an object counts if any part of it is inside the radius).
 * Without the bounding box the same query takes 10+ seconds.
 */
object PostpassClient {

    private const val SERVER = "https://postpass.geofabrik.de/api/interpreter"
    private const val USER_AGENT = "TrashCompass/3.10 (https://github.com/Unpiloted0852/TrashCompass)"

    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(28, TimeUnit.SECONDS)
        .build()

    /**
     * SQL for [target] around a point. Accepts exactly what
     * [OverpassClient.buildQuery] accepts, so both return the same things.
     */
    fun buildQuery(target: String, lat: Double, lon: Double, radiusMeters: Int): String {
        val conditions = ArrayList<String>()

        val spec = TagRepository.mapping[target]
        when {
            spec != null -> addClauses(conditions, spec)
            target.contains("=") -> addClauses(conditions, target)
            else -> {
                val text = target.trim()
                conditions.add("tags->>'name' ILIKE '%${escapeLike(text)}%'")
                val snake = text.lowercase(Locale.US).replace(Regex("\\s+"), "_")
                    .replace("\"", "").replace("\\", "")
                if (snake.isNotEmpty()) {
                    val v = sqlString(snake)
                    for (k in NAME_FALLBACK_KEYS) conditions.add("tags->>${sqlString(k)}=$v")
                }
            }
        }
        if (conditions.isEmpty()) conditions.add("false")
        val where = conditions.joinToString(" OR ") { "($it)" }
        return "SELECT osm_type, osm_id, tags, ST_PointOnSurface(geom) AS geom " +
            "FROM postpass_pointlinepolygon WHERE ($where) AND ${within(lat, lon, radiusMeters)}"
    }

    /** SQL twin of [OverpassClient.buildNearbyQuery] for "What's around me?". */
    fun buildNearbyQuery(lat: Double, lon: Double, radiusMeters: Int): String {
        val anyKeys = OverpassClient.NEARBY_KEYS.joinToString(",") { sqlString(it) }
        val nodeKeys = OverpassClient.NEARBY_NODE_KEYS.joinToString(",") { sqlString(it) }
        return "SELECT osm_type, osm_id, tags, ST_PointOnSurface(geom) AS geom " +
            "FROM postpass_pointlinepolygon " +
            "WHERE (tags ?| ARRAY[$anyKeys] OR (osm_type='N' AND tags ?| ARRAY[$nodeKeys])) " +
            "AND ${within(lat, lon, radiusMeters)} LIMIT 1500"
    }

    /** Index-friendly "within [radiusMeters] of this point". */
    private fun within(lat: Double, lon: Double, radiusMeters: Int): String {
        // A box a little larger than the circle; longitude degrees shrink with latitude.
        val dLat = radiusMeters / 111_320.0 * 1.05
        val dLon = radiusMeters / (111_320.0 * max(cos(Math.toRadians(lat)), 0.01)) * 1.05
        return String.format(
            Locale.US,
            "geom && ST_MakeEnvelope(%.7f,%.7f,%.7f,%.7f,4326) AND " +
                "ST_DWithin(geom::geography, ST_SetSRID(ST_MakePoint(%.7f,%.7f),4326)::geography, %d)",
            lon - dLon, lat - dLat, lon + dLon, lat + dLat, lon, lat, radiusMeters
        )
    }

    private val NAME_FALLBACK_KEYS = listOf(
        "amenity", "shop", "leisure", "tourism", "natural", "historic",
        "highway", "emergency", "man_made", "craft", "office", "sport",
        "building", "healthcare"
    )

    /** Adds one condition per " OR " clause of a spec like "k=v&k2~re OR k3=*". */
    private fun addClauses(out: MutableList<String>, spec: String) {
        for (clause in spec.split(" OR ")) clauseSql(clause.trim())?.let { out.add(it) }
    }

    private fun clauseSql(clause: String): String? {
        if (clause.isEmpty()) return null
        val parts = ArrayList<String>()
        for (part in clause.split("&")) {
            val p = part.trim()
            when {
                p.contains("~") -> {
                    val key = sanitizeKey(p.substringBefore("~"))
                    val regex = p.substringAfter("~").replace("\"", "")
                    parts.add("tags->>${sqlString(key)} ~ ${sqlString(regex)}")
                }
                p.contains("=") -> {
                    val key = sanitizeKey(p.substringBefore("="))
                    val value = p.substringAfter("=").trim().replace("\"", "").replace("\\", "")
                    if (value == "*" || value.isEmpty()) parts.add("tags ? ${sqlString(key)}")
                    else parts.add("tags->>${sqlString(key)}=${sqlString(value)}")
                }
            }
        }
        return if (parts.isEmpty()) null else parts.joinToString(" AND ")
    }

    private fun sanitizeKey(raw: String): String =
        raw.trim().replace("\"", "").replace("\\", "")

    /** A SQL string literal; doubling quotes keeps user text from breaking out. */
    private fun sqlString(raw: String): String =
        "'" + raw.replace("\u0000", "").replace("'", "''") + "'"

    /** Text for inside ILIKE '%...%': wildcards made literal, quotes doubled. */
    private fun escapeLike(raw: String): String =
        raw.replace("\u0000", "")
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
            .replace("'", "''")

    /** The server answered but is overloaded or rate limiting us. */
    class BusyException(code: Int) : IOException("HTTP $code from Postpass")

    /** Runs [sql]. Cancellable: cancelling the coroutine cancels the request. */
    suspend fun fetch(sql: String): List<Amenity> =
        suspendCancellableCoroutine { cont ->
            val request = Request.Builder()
                .url(SERVER)
                .header("User-Agent", USER_AGENT)
                .post(FormBody.Builder().add("data", sql).build())
                .build()
            val call = http.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            if (!it.isSuccessful) {
                                if (it.code == 429 || it.code == 503 || it.code == 504) throw BusyException(it.code)
                                throw IOException("HTTP ${it.code} from Postpass")
                            }
                            val body = it.body?.string() ?: throw IOException("Empty body from Postpass")
                            val parsed = parseFeatures(body)
                            if (cont.isActive) cont.resume(parsed)
                        }
                    } catch (e: Exception) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }
                }
            })
        }

    /** Postpass GeoJSON to the same [Amenity] shape Overpass gives ("node/123" keys). */
    private fun parseFeatures(jsonString: String): List<Amenity> {
        val features = JSONObject(jsonString).optJSONArray("features")
            ?: throw IOException("Unexpected Postpass response")
        val result = ArrayList<Amenity>(features.length())
        for (i in 0 until features.length()) {
            val f = features.optJSONObject(i) ?: continue
            val props = f.optJSONObject("properties") ?: continue
            val coords = f.optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
            if (coords.length() < 2) continue
            val type = when (props.optString("osm_type")) {
                "N" -> "node"
                "W" -> "way"
                "R" -> "relation"
                else -> continue
            }
            val id = props.optLong("osm_id", -1L)
            if (id < 0) continue
            val loc = Location("osm")
            loc.longitude = coords.getDouble(0)
            loc.latitude = coords.getDouble(1)
            result.add(Amenity("$type/$id", loc, props.optJSONObject("tags")))
        }
        return result
    }
}
