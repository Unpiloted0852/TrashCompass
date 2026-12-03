package com.example.trashcompass

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * Where map data comes from.
 *
 * Postpass is asked first because it is usually much faster. If it fails,
 * or has not answered after [FALLBACK_DELAY_MS], the Overpass servers are
 * asked as well and whichever answers first wins. While Postpass is healthy
 * that means a single request and no load on the Overpass servers.
 */
object AmenitySource {

    private const val FALLBACK_DELAY_MS = 4000L

    /** Things matching [target] (see [OverpassClient.buildQuery]) around a point. */
    suspend fun fetch(target: String, lat: Double, lon: Double, radiusMeters: Int): List<Amenity> =
        fetch(
            PostpassClient.buildQuery(target, lat, lon, radiusMeters),
            OverpassClient.buildQuery(target, lat, lon, radiusMeters)
        )

    /** Everything worth listing around a point, for "What's around me?". */
    suspend fun fetchNearby(lat: Double, lon: Double, radiusMeters: Int): List<Amenity> =
        fetch(
            PostpassClient.buildNearbyQuery(lat, lon, radiusMeters),
            OverpassClient.buildNearbyQuery(lat, lon, radiusMeters)
        )

    /**
     * @throws OverpassClient.ServerBusyException if the servers were reachable but too busy.
     * @throws IOException if nothing could be reached at all.
     */
    private suspend fun fetch(sql: String, overpassQuery: String): List<Amenity> = coroutineScope {
        val results = Channel<Result<List<Amenity>>>(capacity = 2)
        val postpassFailed = CompletableDeferred<Unit>()

        val postpass = launch {
            val r = try {
                Result.success(PostpassClient.fetch(sql))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("TrashCompass", "Postpass failed: $e")
                Result.failure(e)
            }
            if (r.isFailure) postpassFailed.complete(Unit)
            results.send(r)
        }
        val overpass = launch {
            withTimeoutOrNull(FALLBACK_DELAY_MS) { postpassFailed.await() }
            val r = try {
                Result.success(OverpassClient.fetch(overpassQuery))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            results.send(r)
        }

        var answer: List<Amenity>? = null
        var busy = false
        var lastError: Throwable? = null
        var received = 0
        while (received < 2 && answer == null) {
            val r = results.receive()
            received++
            r.fold(
                onSuccess = { answer = it },
                onFailure = {
                    lastError = it
                    if (it is OverpassClient.ServerBusyException || it is PostpassClient.BusyException) busy = true
                }
            )
        }
        postpass.cancel()
        overpass.cancel()
        answer ?: if (busy) throw OverpassClient.ServerBusyException("Map servers are busy", lastError)
        else throw IOException("All map servers failed", lastError)
    }
}
