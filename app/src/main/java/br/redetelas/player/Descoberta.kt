package br.redetelas.player

import android.content.Context
import android.net.wifi.WifiManager
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Achar aparelhos no Wi-Fi.
 *  - Na TV / TV Box / projetor com o app aberto: responde "estou aqui, meu código é X".
 *  - No celular: procura TVs LG, aparelhos com o app e outras TVs do Wi-Fi.
 */
object Descoberta {
    const val ST = "urn:redetelas:tela:1"
    private const val GRUPO = "239.255.255.250"

    /* ---------- lado da tela ---------- */
    @Volatile private var sock: MulticastSocket? = null
    private var lock: WifiManager.MulticastLock? = null

    fun responder(ctx: Context, p: Player) {
        if (sock != null) return
        Thread {
            try {
                val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                lock = wifi.createMulticastLock("telas-tela").apply { setReferenceCounted(false); acquire() }
                val ms = MulticastSocket(null); ms.reuseAddress = true; ms.bind(InetSocketAddress(1900)); sock = ms
                @Suppress("DEPRECATION") ms.joinGroup(InetAddress.getByName(GRUPO))
                val buf = ByteArray(2048)
                DatagramSocket().use { out ->
                    while (!ms.isClosed) {
                        val pk = DatagramPacket(buf, buf.size); ms.receive(pk)
                        val t = String(pk.data, 0, pk.length)
                        if (!t.startsWith("M-SEARCH", true)) continue
                        if (!t.contains(ST, true) && !t.contains("ssdp:all", true)) continue
                        val r = ("HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=60\r\nST: $ST\r\nUSN: uuid:telas-${p.codigo}::$ST\r\n" +
                                "X-NOME: ${URLEncoder.encode(p.aparelho, "UTF-8")}\r\nX-CODIGO: ${if (p.pareado) "" else p.codigo}\r\n" +
                                "X-PAREADO: ${if (p.pareado) 1 else 0}\r\nX-CENTRAL: ${p.central}\r\n\r\n").toByteArray()
                        out.send(DatagramPacket(r, r.size, pk.socketAddress))
                    }
                }
            } catch (_: Exception) {
            } finally { parar() }
        }.apply { isDaemon = true; start() }
    }

    fun parar() {
        try { sock?.close() } catch (_: Exception) {}
        sock = null
        try { lock?.release() } catch (_: Exception) {}
        lock = null
    }

    /* ---------- lado do celular ---------- */
    private val http = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS).readTimeout(2, TimeUnit.SECONDS).build()

    fun buscar(ctx: Context, lg: LgRemote): JSONArray {
        val achados = ConcurrentHashMap<String, JSONObject>() // ip -> aparelho
        val locais = ConcurrentHashMap<String, String>()     // ip -> LOCATION (para pegar o nome)
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val ml = wifi.createMulticastLock("telas-busca").apply { setReferenceCounted(false); acquire() }
        try {
            DatagramSocket().use { s ->
                s.soTimeout = 500
                val sts = listOf(ST, "urn:lge-com:service:webos-second-screen:1", "roku:ecp",
                    "urn:dial-multiscreen-org:service:dial:1", "urn:schemas-upnp-org:device:MediaRenderer:1")
                val g = InetAddress.getByName(GRUPO)
                val fim = System.currentTimeMillis() + 4000
                var rodada = 0
                val buf = ByteArray(4096)
                while (System.currentTimeMillis() < fim) {
                    if (rodada < 3) {
                        for (st in sts) {
                            val m = "M-SEARCH * HTTP/1.1\r\nHOST: $GRUPO:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n\r\n".toByteArray()
                            s.send(DatagramPacket(m, m.size, g, 1900))
                        }
                        rodada++
                    }
                    try {
                        val pk = DatagramPacket(buf, buf.size); s.receive(pk)
                        val ip = pk.address.hostAddress ?: continue
                        val t = String(pk.data, 0, pk.length)
                        val atual = achados[ip]
                        when {
                            t.contains(ST, true) -> achados[ip] = JSONObject().put("ip", ip).put("tipo", "app")
                                .put("nome", h(t, "X-NOME")?.let { URLDecoder.decode(it, "UTF-8") } ?: "Aparelho com o app")
                                .put("codigo", h(t, "X-CODIGO") ?: "").put("pareada", h(t, "X-PAREADO") == "1")
                                .put("central", h(t, "X-CENTRAL") ?: "")
                            atual?.optString("tipo") == "app" -> {}
                            t.contains("webos-second-screen", true) -> achados[ip] = JSONObject().put("ip", ip).put("tipo", "lg")
                                .put("nome", h(t, "DLNADeviceName.lge.com")?.let { URLDecoder.decode(it, "UTF-8") } ?: "TV LG")
                            atual?.optString("tipo") == "lg" -> {}
                            t.contains("roku:ecp", true) -> { achados[ip] = JSONObject().put("ip", ip).put("tipo", "roku").put("nome", "Roku"); h(t, "LOCATION")?.let { locais[ip] = it } }
                            atual?.optString("tipo") == "roku" -> {}
                            else -> { if (atual == null) achados[ip] = JSONObject().put("ip", ip).put("tipo", "outro").put("nome", ""); h(t, "LOCATION")?.let { locais.putIfAbsent(ip, it) } }
                        }
                    } catch (_: java.net.SocketTimeoutException) {}
                }
            }
        } catch (_: Exception) {
        } finally { ml.release() }

        // nomes das TVs que não são LG nem têm o app (busca em paralelo, rápido)
        val ths = achados.values.filter { (it.optString("tipo") == "outro" || it.optString("tipo") == "roku") && locais.containsKey(it.optString("ip")) }.map { o ->
            Thread {
                try {
                    http.newCall(Request.Builder().url(locais[o.optString("ip")]!!).build()).execute().use { r ->
                        val x = r.body?.string() ?: ""
                        Regex("<friendlyName>(.*?)</friendlyName>", RegexOption.DOT_MATCHES_ALL).find(x)?.groupValues?.get(1)?.trim()?.let { if (it.isNotEmpty()) o.put("nome", it) }
                        Regex("<manufacturer>(.*?)</manufacturer>").find(x)?.groupValues?.get(1)?.let { o.put("marca", it.trim()) }
                        Regex("<deviceType>(.*?)</deviceType>").find(x)?.groupValues?.get(1)?.let { o.put("dtipo", it.trim()) }
                    }
                } catch (_: Exception) {}
            }.apply { start() }
        }
        ths.forEach { it.join(3000) }

        val arr = JSONArray()
        val ordem = mapOf("app" to 0, "lg" to 1, "roku" to 2, "outro" to 3)
        achados.values
            // tira roteador e aparelhos sem nome que não são tela
            .filter { it.optString("tipo") != "outro" || (it.optString("nome").isNotEmpty() && !it.optString("dtipo").contains("InternetGateway", true)) }
            .sortedBy { ordem[it.optString("tipo")] ?: 9 }
            .forEach { arr.put(it.put("ja_lg", it.optString("tipo") == "lg" && lg.conhece(it.optString("ip")))) }
        return arr
    }

    private fun h(t: String, nome: String): String? =
        t.split("\r\n").firstOrNull { it.startsWith("$nome:", ignoreCase = true) }?.substringAfter(':')?.trim()?.takeIf { it.isNotEmpty() }
}
