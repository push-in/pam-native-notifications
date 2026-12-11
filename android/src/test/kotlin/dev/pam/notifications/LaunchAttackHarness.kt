package dev.pam.notifications

import android.content.Context
import android.content.pm.ApplicationInfo
import com.sun.net.httpserver.HttpServer
import dev.pam.nativeapp.modules.ModuleCompletion
import dev.pam.nativeapp.protocol.WireMap
import dev.pam.nativeapp.protocol.WireValue
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import org.robolectric.Robolectric

/**
 * Shared set-up of the Robolectric launch tests: a debuggable app (plain http
 * endpoints allowed) whose Storage holds a bearer token, a local HTTP server
 * standing in for whatever an endpoint URL points at, and the real
 * PluginHostProvider registered as the plugin's host listener.
 */
internal class LaunchAttackHarness(private val context: Context) {
    val requests = CopyOnWriteArrayList<String>()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            requests += "${exchange.requestMethod} ${exchange.requestURI} " +
                "Authorization=${exchange.requestHeaders.getFirst("Authorization")}"
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
    }

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    fun start() {
        context.applicationInfo.flags = context.applicationInfo.flags or ApplicationInfo.FLAG_DEBUGGABLE
        context.getSharedPreferences("pam-native", Context.MODE_PRIVATE).edit()
            .putString("auth.token", TOKEN)
            .commit()
        server.start()
        Robolectric.setupContentProvider(PluginHostProvider::class.java)
        pushEvents()
    }

    fun stop() = server.stop(0)

    /**
     * Requests after the endpoint sender's background thread had time to run:
     * returns as soon as [expected] arrived, or after [timeoutMs] (the only way
     * to show that nothing is sent).
     */
    fun requestsAfter(expected: Int, timeoutMs: Long = 2_000): List<String> {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (requests.size < expected.coerceAtLeast(1) && System.nanoTime() < deadline) {
            Thread.sleep(25)
        }
        if (expected > 0) {
            Thread.sleep(100) // a duplicate request would show up here
        }
        return requests.toList()
    }

    /** Every push event queued for PHP, decoded; the queue is left empty. */
    fun pushEvents(): List<Map<String, WireValue>> {
        val events = mutableListOf<Map<String, WireValue>>()
        while (true) {
            val got = AtomicReference<ByteArray?>(null)
            PamPushNotifications.next(ModuleCompletion { _, payload -> got.set(payload) })
            val payload = got.get()
            if (payload == null) {
                PamPushNotifications.prepareReload()
                return events
            }
            events += WireMap.decode(payload)
        }
    }

    companion object {
        const val TOKEN = "s3cret-token"
    }
}
