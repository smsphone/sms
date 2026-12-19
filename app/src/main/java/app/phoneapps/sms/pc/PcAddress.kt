package app.phoneapps.sms.pc

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL

/**
 * Адрес сервера «Компьютер»: только домашняя сеть или VPN. Публичные адреса не принимаются —
 * переписка не должна уходить в интернет мимо воли владельца.
 *
 * При вводе (normalize): частные IPv4 (10/8, 172.16/12, 192.168/16), Tailscale/CGNAT 100.64/10, loopback,
 * имена *.ts.net, *.home.arpa, *.local, *.lan, *.internal. Октеты с ведущими нулями («010») не принимаются:
 * их по-разному понимают разные разборщики адресов.
 *
 * Перед каждым соединением (checkResolved): имя разрешается, и все его адреса должны быть из тех же сетей
 * (для IPv6 — loopback и ULA fc00::/7, в ней адреса Tailscale). Так имя *.local с публичным адресом не пройдёт.
 */
object PcAddress {
    private val NAMES = listOf(".ts.net", ".home.arpa", ".local", ".lan", ".internal")

    /** «192.168.0.10:8790» → «http://192.168.0.10:8790»; null — адрес не подходит. */
    fun normalize(input: String): String? {
        var s = input.trim().trimEnd('/')
        if (s.isEmpty()) return null
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://$s"
        val scheme = s.substringBefore("://")
        val rest = s.substringAfter("://")
        if ('/' in rest || '@' in rest || '?' in rest || '#' in rest || '\\' in rest) return null
        val host = rest.substringBefore(':').lowercase()
        val port = rest.substringAfter(':', "").takeIf { it.isNotEmpty() }
        if (port != null && (port.toIntOrNull() ?: 0) !in 1..65535) return null
        if (!allowedHost(host)) return null
        return "$scheme://$host" + (port?.let { ":$it" } ?: "")
    }

    fun allowedHost(h: String): Boolean {
        ipv4(h)?.let { return allowedIp(it) }
        if (h.isNotEmpty() && h.all { it.isDigit() || it == '.' }) return false // похоже на IPv4, но не он
        return h.length > 1 && h.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' } &&
            NAMES.any { h.endsWith(it) && h.length > it.length }
    }

    /** Четыре октета 0..255 без ведущих нулей, иначе null. */
    fun ipv4(h: String): ByteArray? {
        val p = h.split('.')
        if (p.size != 4) return null
        val out = ByteArray(4)
        for ((i, o) in p.withIndex()) {
            if (o.isEmpty() || o.length > 3 || !o.all(Char::isDigit) || (o.length > 1 && o[0] == '0')) return null
            val v = o.toInt()
            if (v > 255) return null
            out[i] = v.toByte()
        }
        return out
    }

    /** Адрес из разрешённых сетей: частные IPv4, CGNAT/Tailscale, loopback, для IPv6 — loopback и ULA. */
    fun allowedIp(b: ByteArray): Boolean = when (b.size) {
        4 -> {
            val a = b[0].toInt() and 0xFF; val c = b[1].toInt() and 0xFF
            a == 10 || (a == 172 && c in 16..31) || (a == 192 && c == 168) || (a == 100 && c in 64..127) || a == 127
        }
        16 -> isLoopback6(b) || (b[0].toInt() and 0xFE) == 0xFC
        else -> false
    }

    private fun isLoopback6(b: ByteArray) = (0 until 15).all { b[it] == 0.toByte() } && b[15] == 1.toByte()

    /**
     * Перед соединением: имя из адреса разрешено, и каждый его адрес — из разрешённых сетей.
     * Иначе исключение с текстом для человека. resolve подменяется в тестах.
     */
    fun checkResolved(url: String, resolve: (String) -> Array<InetAddress> = InetAddress::getAllByName) {
        val host = URL(url).host.trim('[', ']')
        if (!allowedHost(host.lowercase())) throw IllegalStateException("Адрес не из домашней сети или VPN: $host")
        val all = resolve(host)
        if (all.isEmpty() || all.any { !(it is Inet4Address || it is Inet6Address) || !allowedIp(it.address) })
            throw IllegalStateException("Имя $host указывает не на домашнюю сеть или VPN: соединение запрещено")
    }
}
