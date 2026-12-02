package app.canonlv.transport

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import javax.net.SocketFactory

/**
 * Finds the camera by probing the camera's UPnP port (TCP 49152) across the /24 of every local Wi-Fi-like interface. Works the same whether the
 * camera is the access point, joined our Wi-Fi, or joined the phone's hotspot (the hotspot interface shows up locally).
 */
object PtpIpDiscovery {
    // Probe the UPnP port Camera Connect also uses for discovery; a bare connect to 15740 makes the camera treat us as a pairing attempt.
    private const val UPNP_PORT = 49152

    // shortcut: assumes /24 subnets, which is what camera APs and phone hotspots use; wider LANs need a different strategy
    private fun candidates(): List<String> = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && listOf("rmnet", "ccmni", "tun", "dummy", "v4-").none { p -> it.name.startsWith(p) } }
        .flatMap { it.interfaceAddresses }
        .mapNotNull { it.address as? Inet4Address }
        .filter { it.isSiteLocalAddress }
        .flatMap { own ->
            val b = own.address
            (1..254).filter { it != (b[3].toInt() and 0xFF) }.map { "${b[0].toInt() and 0xFF}.${b[1].toInt() and 0xFF}.${b[2].toInt() and 0xFF}.$it" }
        }.distinct()

    /** [factoryFor] picks the socket route per host: the camera may sit on the phone's hotspot subnet, not on the Wi-Fi network we are a client of. */
    suspend fun find(factoryFor: (String) -> SocketFactory): String? = coroutineScope {
        val hosts = candidates()
        val found = CompletableDeferred<String?>()
        val sem = Semaphore(64)
        val jobs = hosts.map { h ->
            launch(Dispatchers.IO) {
                sem.withPermit {
                    val ok = try { factoryFor(h).createSocket().use { it.connect(InetSocketAddress(h, UPNP_PORT), 400) }; true } catch (_: Exception) { false }
                    if (ok) found.complete(h)
                }
            }
        }
        launch { jobs.joinAll(); found.complete(null) }
        found.await().also { coroutineContext[Job]!!.children.forEach { it.cancel() } }
    }
}
