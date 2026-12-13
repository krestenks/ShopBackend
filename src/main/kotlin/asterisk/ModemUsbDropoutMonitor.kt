package asterisk

import DataBase
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

/**
 * USB re-enumerations of modems that the backend causes itself: a hub port power cycle, a Prepare
 * that restarts the modem, a firmware update. The dropout monitor does not alert for these.
 */
object ModemUsbExpected {
    private const val ALL = "*"
    private val until = ConcurrentHashMap<String, Long>()

    /** Marks a re-enumeration of [usbPort] (null: every modem) as expected for [durationMs]. */
    fun expect(usbPort: String?, durationMs: Long) {
        until[usbPort ?: ALL] = System.currentTimeMillis() + durationMs
    }

    fun isExpected(usbPort: String, atMs: Long): Boolean =
        atMs <= (until[usbPort] ?: 0L) || atMs <= (until[ALL] ?: 0L)
}

/** One modem that left the USB bus. [downMs] is null when it came back between two polls. */
data class UsbDropout(val usbPort: String, val startedAtMs: Long, val back: Boolean, val downMs: Long?)

/**
 * Finds modem dropouts in successive snapshots of the USB bus (usbPort → kernel device number).
 * A dropout is a modem that disappears, or whose device number changes, which the kernel assigns
 * anew at every enumeration. A modem that stays away for [goneAlertMs] is reported once while away.
 */
class UsbDropoutTracker(private val goneAlertMs: Long = 120_000L) {
    private var devnums: Map<String, Int>? = null
    private val goneSince = HashMap<String, Long>()
    private val goneReported = HashSet<String>()

    fun update(present: Map<String, Int>, nowMs: Long): List<UsbDropout> {
        val previous = devnums
        devnums = present
        if (previous == null) return emptyList()
        val events = mutableListOf<UsbDropout>()
        for (port in previous.keys - present.keys) goneSince.putIfAbsent(port, nowMs)
        for ((port, devnum) in present) {
            val since = goneSince.remove(port)
            val wasReported = goneReported.remove(port)
            when {
                since != null && !wasReported -> events += UsbDropout(port, since, back = true, downMs = nowMs - since)
                since != null -> Unit  // already reported while away
                previous[port] != null && previous[port] != devnum -> events += UsbDropout(port, nowMs, back = true, downMs = null)
            }
        }
        for ((port, since) in goneSince) {
            if (nowMs - since >= goneAlertMs && goneReported.add(port)) {
                events += UsbDropout(port, since, back = false, downMs = nowMs - since)
            }
        }
        return events
    }
}

/**
 * Alerts the administrator when a modem drops off USB without the backend causing it.
 * A modem can come back from such a dropout with its audio dead (only zeros from the modem)
 * while it registers and takes calls, so the alert asks for a test call to that shop.
 */
class ModemUsbDropoutMonitor(
    private val db: DataBase,
    private val amiClient: AmiClient,
    private val alerter: ReliabilityAlerter,
    /** True while a firmware update runs; its re-enumerations are expected. */
    private val firmwareBusy: () -> Boolean = { false },
    private val usbRoot: File = File("/sys/bus/usb/devices"),
) {
    private companion object {
        const val POLL_INTERVAL_MS = 3_000L
        val EC25_NAME = Regex("\\d+-\\d+(\\.\\d+)+")
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM HH:mm:ss").withZone(ZoneId.systemDefault())
    }

    private val tracker = UsbDropoutTracker()

    fun start() {
        if (!usbRoot.isDirectory) {
            println("[UsbDropout] no $usbRoot, monitor not started")
            return
        }
        Thread({
            println("[UsbDropout] started (interval=${POLL_INTERVAL_MS / 1000}s)")
            while (true) {
                try {
                    poll()
                } catch (e: Exception) {
                    println("[UsbDropout] poll failed: ${e.message}")
                }
                Thread.sleep(POLL_INTERVAL_MS)
            }
        }, "modem-usb-dropout").apply { isDaemon = true }.start()
    }

    /** usbPort → kernel device number, for every EC25 on the bus. */
    private fun snapshot(): Map<String, Int> = usbRoot.listFiles().orEmpty()
        .filter { EC25_NAME.matches(it.name) }
        .filter { readText(it, "idVendor") == "2c7c" && readText(it, "idProduct") == "0125" }
        .mapNotNull { dev -> readText(dev, "devnum")?.toIntOrNull()?.let { dev.name to it } }
        .toMap()

    private fun readText(dir: File, name: String): String? = runCatching { File(dir, name).readText().trim() }.getOrNull()

    private fun poll() {
        val now = System.currentTimeMillis()
        for (event in tracker.update(snapshot(), now)) {
            val expected = firmwareBusy() ||
                ModemUsbExpected.isExpected(event.usbPort, event.startedAtMs) ||
                ModemUsbExpected.isExpected(event.usbPort, now)
            if (expected) {
                println("[UsbDropout] ${event.usbPort} re-enumerated, caused by the backend; no alert")
                continue
            }
            report(event)
        }
    }

    private fun report(event: UsbDropout) {
        val trunk = trunkOf(event.usbPort)
        val shopId = trunk?.removePrefix("shop")?.toIntOrNull()
        val shopName = shopId?.let { runCatching { db.getShopById(it)?.name }.getOrNull() }
        val who = when {
            shopId != null -> "Modem of shop $shopId${shopName?.let { " ($it)" } ?: ""}"
            trunk != null -> "Modem of trunk $trunk"
            else -> "A modem with no shop"
        }
        val where = "USB ${event.usbPort}" + (hubPortNumber(event.usbPort)?.let { ", hub port $it" } ?: "")
        val at = TIME.format(Instant.ofEpochMilli(event.startedAtMs))
        val message = if (event.back) {
            val gap = event.downMs?.let { "after ${it / 1000} s" } ?: "within ${POLL_INTERVAL_MS / 1000} s"
            "$who ($where) dropped off USB at $at and came back $gap. The system did not cause it. " +
                "Make a test call to the shop: if there is no sound, power-cycle that hub port. Ignore this if you did it yourself."
        } else {
            "$who ($where) dropped off USB at $at and has not come back. The system did not cause it. " +
                "Calls to that shop fail until the modem is back. Check the cable and power-cycle that hub port."
        }
        alerter.record(
            severity = if (event.back) "warn" else "error",
            category = "modem_usb_dropout",
            shopId = shopId,
            message = message,
            alertAdmin = true,
            dedupeKey = "modem_usb_dropout:${event.usbPort}:${event.back}",
        )
    }

    /** The trunk whose AT port lies on [usbPort], from the device paths that chan_quectel reports. */
    private fun trunkOf(usbPort: String): String? {
        val portPath = usbPort.substringAfter('-')  // 1-1.4.3.3 -> 1.4.3.3
        val states = amiClient.quectelDeviceStatesOrNull() ?: return null
        return states.keys.firstOrNull { trunk ->
            val data = amiClient.quectelDeviceState(trunk)["Data"].orEmpty()
            data.contains("-0:$portPath:")
        }
    }

    /**
     * The number printed on the 16-port hub for a socket 1-1.4.C.P: (4 − C) × 4 + (5 − P).
     * Null for a socket outside that hub.
     */
    private fun hubPortNumber(usbPort: String): Int? {
        val m = Regex("^1-1\\.4\\.([1-4])\\.([1-4])$").find(usbPort) ?: return null
        val (c, p) = m.destructured
        return (4 - c.toInt()) * 4 + (5 - p.toInt())
    }
}
