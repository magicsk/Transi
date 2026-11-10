package eu.magicsk.transi.repository

import com.google.gson.stream.MalformedJsonException
import eu.magicsk.transi.data.models.TimetableShape
import eu.magicsk.transi.data.remote.ApiRequests
import eu.magicsk.transi.data.remote.GithubRequests
import eu.magicsk.transi.data.remote.responses.ReleaseInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.create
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
}
