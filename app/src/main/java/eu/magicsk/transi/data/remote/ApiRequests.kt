package eu.magicsk.transi.data.remote

import eu.magicsk.transi.data.models.TimetableShape
import eu.magicsk.transi.data.remote.responses.Stops
import eu.magicsk.transi.data.remote.responses.StopsVersion
import eu.magicsk.transi.data.remote.responses.TimetableManifest
import eu.magicsk.transi.data.remote.responses.idsbk.Timetable
import eu.magicsk.transi.data.remote.responses.idsbk.TimetableDetails
import eu.magicsk.transi.data.remote.responses.idsbk.TimetableDirections
import eu.magicsk.transi.data.remote.responses.idsbk.Timetables
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Url

interface ApiRequests {
    @GET("stops")
    suspend fun getStops(): Stops

    @GET("stops?v")
    suspend fun getStopsVersion(): StopsVersion

    @GET("timetable/manifest")
    suspend fun getTimetableManifest(): TimetableManifest

    // Transi's own timetables, in the IDS BK API's JSON. Route ids are the server's own; the direction and date
    // (yyyy-MM-dd) are what the offline queries take, and a stop is its GTFS stop id (the trip's stop_code).
    @GET("timetable/routes")
    suspend fun getTimetableRoutes(): Timetables

    @GET("timetable/routes/{route}/directions")
    suspend fun getTimetableRouteDirections(@Path("route") route: Int): TimetableDirections

    @GET("timetable/routes/{route}/departures")
    suspend fun getTimetableRouteDepartures(
        @Path("route") route: Int,
        @Query("direction_id") directionId: Int,
        @Query("direction") direction: String,
        @Query("date") date: String,
    ): Timetable

    @GET("timetable/routes/{route}/stop-departures")
    suspend fun getTimetableRouteStopDepartures(
        @Path("route") route: Int,
        @Query("direction_id") directionId: Int,
        @Query("direction") direction: String,
        @Query("date") date: String,
        @Query("stop_id") stopId: String,
    ): TimetableDetails

    /** [endpoint] from `timetableShapeEndpoint`, already encoded as iOS sends it. */
    @GET
    suspend fun getTimetableShape(@Url endpoint: String): TimetableShape
}