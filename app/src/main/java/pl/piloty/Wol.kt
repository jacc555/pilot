package pl.piloty

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface

/** Wake-on-LAN: pakiet "magic" wysyłany broadcastem na wszystkich interfejsach + kierowany do IP urządzenia. */
object Wol {
    fun parseMac(s: String): ByteArray? {
        val h = s.filter { it.isLetterOrDigit() }
        if (h.length != 12) return null
        return try {
            ByteArray(6) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        } catch (e: Exception) {
            null
        }
    }

    fun send(mac: String, deviceIp: String): Boolean {
        val m = parseMac(mac) ?: return false
        val pkt = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) pkt[i] = 0xFF.toByte()
        for (i in 0 until 16) System.arraycopy(m, 0, pkt, 6 + i * 6, 6)

        val targets = LinkedHashSet<InetAddress>()
        try { targets.add(InetAddress.getByName("255.255.255.255")) } catch (e: Exception) {}
        try {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { ni ->
                if (ni.isUp && !ni.isLoopback) {
                    ni.interfaceAddresses.forEach { ia -> ia.broadcast?.let { targets.add(it) } }
                }
            }
        } catch (e: Exception) {}
        val p = deviceIp.trim().split('.')
        if (p.size == 4) {
            try { targets.add(InetAddress.getByName("${p[0]}.${p[1]}.${p[2]}.255")) } catch (e: Exception) {}
            try { targets.add(InetAddress.getByName(deviceIp.trim())) } catch (e: Exception) {}
        }

        var ok = false
        try {
            DatagramSocket().use { s ->
                s.broadcast = true
                for (t in targets) for (port in intArrayOf(9, 7)) {
                    try {
                        s.send(DatagramPacket(pkt, pkt.size, t, port))
                        ok = true
                    } catch (e: Exception) {}
                }
            }
        } catch (e: Exception) {}
        return ok
    }
}
