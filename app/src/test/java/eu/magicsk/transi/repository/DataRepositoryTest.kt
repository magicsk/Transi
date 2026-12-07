package eu.magicsk.transi.repository

import com.google.gson.stream.MalformedJsonException
import eu.magicsk.transi.data.models.ServerTripAnswer
import eu.magicsk.transi.data.models.TimetableShape
import eu.magicsk.transi.data.remote.ApiRequests
import eu.magicsk.transi.data.remote.GithubRequests
import eu.magicsk.transi.data.remote.responses.ReleaseInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.create
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class DataRepositoryTest {
    @Test
    fun cancelledCallPropagatesCancellation(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val github = object : GithubRequests {
            override suspend fun getReleaseInfo(): ReleaseInfo {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        // Never called; Retrofit only builds their proxies.
        val unused = Retrofit.Builder().baseUrl("http://localhost/").build()
        val repository = DataRepository(unused.create(), unused.create(), unused.create(), github)

        var continued = false
        val caller = launch {
            repository.getReleaseInfo()
            continued = true
        }
        started.await()
        caller.cancelAndJoin()
        assertFalse("a cancelled call returned instead of throwing CancellationException", continued)
    }

    @Test
    fun rideShapesAreAskedForAgainOnceBackOnline(): Unit = runBlocking {
        val shape = TimetableShape(listOf(listOf(listOf(48.1, 17.1), listOf(48.2, 17.2))))
        val unused = Retrofit.Builder().baseUrl("http://localhost/").build()
        fun repository(vararg failures: Exception): Pair<DataRepository, () -> Int> {
            val answers = ArrayDeque(failures.toList())
            var requests = 0
            val api = object : ApiRequests by unused.create<ApiRequests>() {
                override suspend fun getTimetableShape(endpoint: String): TimetableShape {
                    requests++
                    throw answers.removeFirstOrNull() ?: return shape
                }
            }
            return DataRepository(api, unused.create(), unused.create(), unused.create()) to { requests }
        }

        val (backOnline, backOnlineRequests) = repository(UnknownHostException(), SocketTimeoutException())
        assertEquals(shape, backOnline.getTimetableShape("timetable/shape", retryDelayMs = 1))
        assertEquals("asks again while offline or timed out", 3, backOnlineRequests())

        val serverError = HttpException(Response.error<TimetableShape>(500, "".toResponseBody()))
        val (failed, failedRequests) = repository(serverError)
        assertNull("the server's error is final", failed.getTimetableShape("timetable/shape", retryDelayMs = 1))
        assertEquals(1, failedRequests())

        // An IOException too, so it must be caught before the ones asked again.
        val (malformed, malformedRequests) = repository(MalformedJsonException("<html>"))
        assertNull("a malformed answer is final", malformed.getTimetableShape("timetable/shape", retryDelayMs = 1))
        assertEquals(1, malformedRequests())
    }

    /** Our planner through Retrofit, answering [status] with [body], or failing with [failure]; the last URL asked. */
    private fun serverPlanner(status: Int = 200, body: String = "", failure: IOException? = null): Pair<DataRepository, () -> HttpUrl?> {
        var asked: HttpUrl? = null
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            asked = chain.request().url
            failure?.let { throw it }
            okhttp3.Response.Builder()
                .request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val retrofit = Retrofit.Builder().baseUrl("https://api.magicsk.eu/").client(client)
            .addConverterFactory(GsonConverterFactory.create()).build()
        return DataRepository(retrofit.create(), retrofit.create(), retrofit.create(), retrofit.create()) to { asked }
    }

    @Test
    fun ourPlannersAnswersTellJourneysFromUnplannableFromUnreachable(): Unit = runBlocking {
        val (planner, asked) = serverPlanner(body = """{"journeys":[]}""")
        assertEquals(ServerTripAnswer.Journeys(emptyList()), planner.planTripOnServer(mapOf("date" to "2026-12-07T18:00:00+01:00")))
        assertTrue("a + is sent as %2B, not read as a space", asked()?.encodedQuery.orEmpty().contains("%2B01"))
        assertEquals("2026-12-07T18:00:00+01:00", asked()?.queryParameter("date"))
        assertEquals("/timetable/trip", asked()?.encodedPath)

        assertEquals(ServerTripAnswer.Unplannable, serverPlanner(404, """{"error":"Unknown stop: X"}""").first.planTripOnServer(emptyMap()))
        assertEquals(ServerTripAnswer.Unplannable, serverPlanner(body = "<html>").first.planTripOnServer(emptyMap()))
        assertEquals(ServerTripAnswer.Unreachable, serverPlanner(failure = UnknownHostException()).first.planTripOnServer(emptyMap()))
        assertEquals(ServerTripAnswer.Unreachable, serverPlanner(failure = SocketTimeoutException()).first.planTripOnServer(emptyMap()))
    }
}
