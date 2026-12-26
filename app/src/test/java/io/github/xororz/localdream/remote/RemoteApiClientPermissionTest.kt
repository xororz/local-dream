package io.github.xororz.localdream.remote

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteApiClientPermissionTest {
    private val sent = mutableListOf<String>()
    private var granted = false
    private val lan = RemoteAddress("192.0.2.1", 9000)

    // Stop before DNS or a socket, but exercise real request construction for both
    // GET and POST. A failed HTTP request must be distinguishable from no request.
    private fun client(address: RemoteAddress, code: Int = 200): RemoteApiClient {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            sent.add("${request.method} ${request.url}")
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body("""{"app":"localdream","device":"host","models":[]}""".toResponseBody())
                .build()
        }.build()
        return RemoteApiClient(address, { granted }, http)
    }

    @Test
    fun deniedClientSkipsEveryRequest() = runBlocking {
        val denied = client(lan, code = 503)
        assertNull(denied.fetchInfo())
        assertNull(denied.fetchCatalog())
        assertNull(denied.fetchStatus())
        assertFalse(denied.selectModel("model", 512, 512))
        assertFalse(denied.stopBackend("model"))
        assertFalse(denied.checkGenerationHealth())
        assertEquals(emptyList<String>(), sent)
    }

    @Test
    fun allowedClientSendsControlAndHealthRequests() = runBlocking {
        granted = true
        assertAllRequestsSent(lan)
    }

    @Test
    fun loopbackWorksWithoutPermission() = runBlocking {
        assertAllRequestsSent(RemoteAddress("127.0.0.1"))
    }

    @Test
    fun existingClientChecksEachGrantAndRevocation() = runBlocking {
        val client = client(lan)
        assertNull(client.fetchStatus())
        granted = true
        assertNotNull(client.fetchStatus())
        granted = false
        assertNull(client.fetchStatus())
        assertFalse(client.stopBackend("model"))
        assertEquals(listOf("GET http://192.0.2.1:9000/status"), sent)
    }

    private suspend fun assertAllRequestsSent(address: RemoteAddress) {
        val client = client(address)
        assertEquals("host", client.fetchInfo()?.deviceName)
        assertNotNull(client.fetchCatalog())
        assertNotNull(client.fetchStatus())
        assertTrue(client.selectModel("model", 512, 512))
        assertTrue(client.stopBackend("model"))
        assertTrue(client.checkGenerationHealth())
        assertEquals(
            listOf(
                "GET http://$address/info",
                "GET http://$address/models",
                "GET http://$address/status",
                "POST http://$address/select",
                "POST http://$address/stop",
                "GET http://${address.host}:8081/health",
            ),
            sent,
        )
    }
}
