package io.github.xororz.localdream.remote

import io.github.xororz.localdream.utils.Http
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/** Control API and health probe. Generation itself uses the native backend port. */
class RemoteApiClient(
    private val address: RemoteAddress,
    private val localNetworkAllowed: () -> Boolean,
    private val client: Call.Factory = sharedClient,
) {
    val generationHost: String = "${address.host}:${RemoteProtocol.GENERATION_PORT}"
    val canConnect: Boolean get() = address.isLoopback || localNetworkAllowed()

    // Recheck each request, including polling and stops issued after leaving
    // the screen. A client can outlive the grant it was created with.
    private suspend fun <T> request(block: () -> T): T? = withContext(Dispatchers.IO) {
        if (!canConnect) return@withContext null
        runCatching(block).getOrNull()
    }

    suspend fun fetchInfo(): RemoteHostInfo? = request {
        get(RemoteProtocol.PATH_INFO)?.let { RemoteHostInfo.fromJson(it) }
    }

    suspend fun fetchCatalog(): RemoteCatalog? = request {
        get(RemoteProtocol.PATH_MODELS)?.let { RemoteCatalog.fromJson(it) }
    }

    suspend fun selectModel(modelId: String, width: Int, height: Int): Boolean = request {
        val body = JSONObject().apply {
            put("model_id", modelId)
            put("width", width)
            put("height", height)
        }
        post(RemoteProtocol.PATH_SELECT, body) != null
    } ?: false

    suspend fun fetchStatus(): RemoteHostStatus? = request {
        get(RemoteProtocol.PATH_STATUS)?.let { RemoteHostStatus.fromJson(it) }
    }

    /** A late stop is ignored if the host has already switched to another model. */
    suspend fun stopBackend(modelId: String): Boolean = request {
        post(RemoteProtocol.PATH_STOP, JSONObject().put("model_id", modelId)) != null
    } ?: false

    suspend fun checkGenerationHealth(): Boolean = request {
        val request = Request.Builder().url("http://$generationHost/health").build()
        client.newCall(request).execute().use { it.isSuccessful }
    } ?: false

    private fun get(path: String): JSONObject? = execute(Request.Builder().url("http://$address$path").build())

    private fun post(path: String, body: JSONObject): JSONObject? {
        val request = Request.Builder()
            .url("http://$address$path")
            .post(body.toString().toRequestBody("application/json".toMediaTypeOrNull()))
            .build()
        return execute(request)
    }

    private fun execute(request: Request): JSONObject? = client.newCall(request).execute().use { response ->
        if (!response.isSuccessful) return null
        val payload = response.body?.string() ?: return null
        JSONObject(payload)
    }

    companion object {
        private val sharedClient by lazy {
            Http.client.newBuilder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .build()
        }
    }
}
