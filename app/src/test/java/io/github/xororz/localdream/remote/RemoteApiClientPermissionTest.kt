package io.github.xororz.localdream.remote

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Android 17 blocks LAN traffic without ACCESS_LOCAL_NETWORK. The repository
 * supplies this predicate so no control/health request leaves the device while
 * the permission is missing.
 */
class RemoteApiClientPermissionTest {
    private val denied = RemoteApiClient(
        host = "192.0.2.1",
        port = RemoteProtocol.CONTROL_PORT,
        localNetworkAllowed = { false },
    )

    @Test
    fun deniedClientSkipsEveryRequest() = runBlocking {
        assertNull(denied.fetchInfo())
        assertNull(denied.fetchCatalog())
        assertNull(denied.fetchStatus())
        assertFalse(denied.selectModel("model", 512, 512))
        assertFalse(denied.stopBackend("model"))
        assertFalse(denied.checkGenerationHealth())
    }
}
