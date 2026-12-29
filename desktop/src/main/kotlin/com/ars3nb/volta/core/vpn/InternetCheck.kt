package com.ars3nb.volta.core.vpn

import com.ars3nb.volta.desktop.platform.WinApi
import com.ars3nb.volta.desktop.platform.WindowsTun
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/**
 * Is there a network under the tunnel at all? The Android app's InternetCheck on
 * Windows: read from the computer's own network adapters in a moment, no request goes
 * out, so the answer is there before the user presses the disc.
 *
 * The Windows routing table and captive portal hint take precedence. An adapter counts
 * when it is up and has an address that leads outside this computer; loopback,
 * link-local addresses (169.254.x.x, what Windows gives an adapter it got nothing for)
 * and Windows' own tunnel stubs don't. Anything unreadable counts as fine: never a false
 * alarm.
 */
object InternetCheck {

    enum class Status {
        OK,
        PORTAL,

        /** No network at all. */
        NO_NETWORK;

        /** Connecting can only spin: say so instead. */
        val blocksConnect: Boolean get() = this != OK
    }

    /** One adapter as Windows reports it, as plain values, so [decide] can be tested. */
    data class Adapter(
        val name: String,
        val displayName: String,
        val up: Boolean,
        val loopback: Boolean,
        val virtual: Boolean,
        val addresses: List<InetAddress>,
        val index: Int = 0
    )

    /**
     * Adapters Windows keeps that never carry the internet themselves. Hyper-V's and
     * other virtual switches are not on the list: with an external switch the host's
     * internet goes through one, and a false "no internet" would stop a connect that works.
     */
    private val VIRTUAL = listOf(
        "loopback", "pseudo-interface", "teredo", "isatap", "6to4", "wan miniport", "kernel debug", "volta"
    )

    fun decide(adapters: List<Adapter>): Status {
        if (adapters.isEmpty()) return Status.OK
        val usable = adapters.any { a ->
            a.up && !a.loopback && !a.virtual &&
                VIRTUAL.none { a.displayName.lowercase().contains(it) || a.name.lowercase().contains(it) } &&
                a.addresses.any(::leadsOutside)
        }
        return if (usable) Status.OK else Status.NO_NETWORK
    }

    private fun leadsOutside(address: InetAddress): Boolean = when {
        address.isLoopbackAddress || address.isAnyLocalAddress || address.isLinkLocalAddress || address.isMulticastAddress -> false
        address is Inet4Address -> true
        address is Inet6Address -> !address.isSiteLocalAddress
        else -> false
    }

    fun read(): List<Adapter> = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().map { ni ->
        Adapter(
            name = ni.name.orEmpty(),
            displayName = ni.displayName.orEmpty(),
            up = runCatching { ni.isUp }.getOrDefault(false),
            loopback = runCatching { ni.isLoopback }.getOrDefault(false),
            virtual = runCatching { ni.isVirtual }.getOrDefault(false),
            addresses = ni.inetAddresses.toList(),
            index = ni.index
        )
    }

    /** Process-local equality keys only. Never persist or log adapter or route details. */
    internal data class Path(val status: Status, val ipv4: Int?, val ipv6: Int?)
    internal data class Event(val path: Path, val generation: Long)

    internal class Tracker {
        private var previous: Event? = null
        private var tick = 0L
        private var wall = 0L

        fun observe(path: Path, nowMs: Long, wallMs: Long): Event {
            // Some Windows clocks pause during sleep. Wall time is only a wake hint.
            val old = previous
            val wake = nowMs - tick > 8_000 || wallMs - wall > 8_000
            tick = nowMs
            wall = wallMs
            if (old != null && path == old.path && !wake) return old
            return Event(path, (old?.generation ?: 0) + 1).also { previous = it }
        }
    }

    private interface IpHelper : StdCallLibrary {
        fun GetBestInterfaceEx(destination: Pointer, index: IntByReference): Int
        fun GetBestRoute2(luid: Pointer?, index: Int, source: Pointer?, destination: Pointer,
                          options: Int, row: Pointer, address: Pointer): Int
        fun GetNetworkConnectivityHint(hint: Pointer): Int
    }

    private val helper by lazy {
        if (!WinApi.isWindows) null else runCatching { Native.load("iphlpapi", IpHelper::class.java) }.getOrNull()
    }

    // IP Helper only consults the local route table. No DNS, sockets or packets to these documentation addresses.
    private fun IpHelper.route(v6: Boolean, underlying: List<Adapter>?): Int? {
        val dest = Memory(28).apply {
            clear()
            setShort(0, if (v6) 23 else 2) // SOCKADDR_INET: AF_INET6 / AF_INET
            if (v6) {
                write(8, byteArrayOf(0x20, 1, 0x0d, 0xb8.toByte()), 0, 4)
                setByte(23, 1)
            } else write(4, byteArrayOf(192.toByte(), 0, 2, 1), 0, 4)
        }
        // A TUN default route must never become its own upstream. Query only the
        // eligible interfaces, both before the inbound starts and while it runs.
        if (underlying != null) {
            val routes = underlying.mapNotNull { adapter ->
                if (adapter.index <= 0 || !adapter.addresses.any { (it is Inet6Address) == v6 && leadsOutside(it) })
                    return@mapNotNull null
                val row = Memory(128).apply { clear() }
                val source = Memory(28).apply { clear() }
                if (GetBestRoute2(null, adapter.index, null, dest, 0, row, source) != 0 || row.getInt(8) != adapter.index)
                    return@mapNotNull null
                (adapter.index * 31 + row.getByteArray(44, 28).contentHashCode()) * 31 + source.getByteArray(0, 28).contentHashCode()
            }
            return routes.takeIf { it.isNotEmpty() }?.sorted()?.hashCode()
        }
        val index = IntByReference()
        when (GetBestInterfaceEx(dest, index)) {
            0 -> Unit
            50, 1168, 1231, 1232 -> return null // stack unavailable, no route, network/host unreachable
            else -> error("Cannot read route")
        }
        val row = Memory(128).apply { clear() }
        val source = Memory(28).apply { clear() }
        if (GetBestRoute2(null, index.value, null, dest, 0, row, source) != 0) return index.value
        // MIB_IPFORWARD_ROW2: LUID (8), index (4), prefix (32), NextHop (28). Ignore metric and age.
        val gateway = row.getByteArray(44, 28).contentHashCode()
        return (index.value * 31 + gateway) * 31 + source.getByteArray(0, 28).contentHashCode()
    }

    private val tunAddresses by lazy {
        setOf(InetAddress.getByName(WindowsTun.V4), InetAddress.getByName(WindowsTun.V6))
    }

    internal fun underlying(adapter: Adapter): Boolean = decide(listOf(adapter)) == Status.OK &&
        !adapter.displayName.contains("wintun", true) && !adapter.name.contains("wintun", true) &&
        adapter.addresses.none { it in tunAddresses }

    internal fun path(underTun: Boolean = false): Path {
        val api = helper
        if (api != null) {
            // Available since Windows 10 2004. Local-only or unknown NCSI is not proof of a portal.
            val portal = runCatching {
                val hint = Memory(16)
                api.GetNetworkConnectivityHint(hint) == 0 && hint.getInt(0) == 4
            }.getOrDefault(false)
            if (portal) return Path(Status.PORTAL, null, null)
            runCatching {
                val underlying = if (!underTun) null else read().filter(::underlying)
                val v4 = api.route(false, underlying)
                val v6 = api.route(true, underlying)
                return Path(if (v4 == null && v6 == null) Status.NO_NETWORK else Status.OK, v4, v6)
            }
        }
        val adapters = runCatching { read() }.getOrDefault(emptyList())
        val active = adapters.filter { if (underTun) underlying(it) else decide(listOf(it)) == Status.OK }
        val status = if (underTun && active.isEmpty()) Status.NO_NETWORK else decide(adapters)
        return Path(status, active.map { it.name.hashCode() to it.addresses.toSet() }.toSet().hashCode(), null)
    }

    fun status(): Status = path().status

    internal fun watchPaths(everyMs: Long = 2_000L, sample: () -> Path = { path() }): Flow<Event> = flow {
        val tracker = Tracker()
        while (true) {
            emit(tracker.observe(sample(), System.nanoTime() / 1_000_000, System.currentTimeMillis()))
            delay(everyMs)
        }
    }.distinctUntilChanged()

    fun watch(everyMs: Long = 4_000L): Flow<Status> = watchPaths(everyMs).map { it.path.status }.distinctUntilChanged()
}
