package br.redetelas.player

import android.content.Context
import android.net.wifi.WifiManager
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URLDecoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Conversa com TVs LG (webOS) na rede local:
 *  - scan(): acha as TVs pelo Wi-Fi
 *  - open(): pede para a TV abrir o navegador já na página da tela
 * Na primeira vez a TV mostra um aviso: é só aceitar no controle. Depois ela lembra.
 */
class LgRemote(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("lg", Context.MODE_PRIVATE)
    private val registerMsg: String by lazy {
        ctx.assets.open("lg_register.json").use { it.readBytes().toString(Charsets.UTF_8) }
    }

    // A TV usa um certificado próprio (autoassinado) na rede local.
    private val trust = object : X509TrustManager {
        override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
        override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }
    private val client: OkHttpClient by lazy {
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), SecureRandom()) }
        OkHttpClient.Builder()
            .sslSocketFactory(ssl.socketFactory, trust)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    fun conhece(ip: String) = prefs.contains("key_$ip")

    fun scan(): JSONArray {
        val found = LinkedHashMap<String, String>()
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mlock = wifi.createMulticastLock("telas").apply { setReferenceCounted(false); acquire() }
        try {
            DatagramSocket().use { s ->
                s.soTimeout = 600
                val msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\n" +
                        "MX: 2\r\nST: urn:lge-com:service:webos-second-screen:1\r\n\r\n").toByteArray()
                val group = InetAddress.getByName("239.255.255.250")
                val end = System.currentTimeMillis() + 3500
                var sent = 0
                val buf = ByteArray(4096)
                while (System.currentTimeMillis() < end) {
                    if (sent < 3) { s.send(DatagramPacket(msg, msg.size, group, 1900)); sent++ }
                    try {
                        val pk = DatagramPacket(buf, buf.size)
                        s.receive(pk)
                        val ip = pk.address.hostAddress ?: continue
                        if (found.containsKey(ip)) continue
                        val text = String(pk.data, 0, pk.length)
                        var name = header(text, "DLNADeviceName.lge.com")?.let { URLDecoder.decode(it, "UTF-8") }
                        if (name.isNullOrBlank()) name = header(text, "LOCATION")?.let { friendlyName(it) }
                        found[ip] = if (name.isNullOrBlank()) "TV LG" else name
                    } catch (_: java.net.SocketTimeoutException) {}
                }
            }
        } catch (_: Exception) {
        } finally { mlock.release() }
        val arr = JSONArray()
        found.forEach { (ip, n) -> arr.put(JSONObject().put("ip", ip).put("nome", n).put("pareada", prefs.contains("key_$ip"))) }
        return arr
    }

    private fun header(t: String, name: String): String? =
        t.split("\r\n").firstOrNull { it.startsWith("$name:", ignoreCase = true) }?.substringAfter(':')?.trim()

    private fun friendlyName(url: String): String? = try {
        val c = client.newBuilder().readTimeout(2, TimeUnit.SECONDS).build()
        c.newCall(Request.Builder().url(url).build()).execute().use { r ->
            Regex("<friendlyName>(.*?)</friendlyName>").find(r.body?.string() ?: "")?.groupValues?.get(1)
        }
    } catch (_: Exception) { null }

    fun open(ip: String, url: String): JSONObject {
        if (!Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(ip)) return res(false, "IP inválido.")
        if (!url.startsWith("http://") && !url.startsWith("https://")) return res(false, "Endereço da tela inválido.")
        var last = res(false, "Não consegui falar com a TV.")
        for (uri in listOf("wss://$ip:3001", "ws://$ip:3000")) {
            val r = attempt(uri, ip, url)
            if (r.optBoolean("ok") || r.optBoolean("final")) return r
            last = r
        }
        last.put("msg", last.optString("msg") + " Confira se a TV está ligada, no mesmo Wi-Fi, e com “LG Connect Apps” / “Ligar via Wi-Fi” ativado.")
        return last
    }

    private fun regMsg(signed: Boolean, key: String?): String {
        val reg = JSONObject(registerMsg)
        val payload = reg.getJSONObject("payload")
        if (!signed) {
            val man = payload.getJSONObject("manifest")
            man.remove("signatures")
            val perms = LinkedHashSet<String>()
            val a = man.getJSONArray("permissions")
            for (i in 0 until a.length()) perms.add(a.getString(i))
            val s = man.getJSONObject("signed").getJSONArray("permissions")
            for (i in 0 until s.length()) perms.add(s.getString(i))
            man.remove("signed")
            man.put("permissions", JSONArray(perms.sorted()))
        }
        if (key != null) payload.put("client-key", key)
        return reg.toString()
    }

    private fun res(ok: Boolean, msg: String, final: Boolean = false) =
        JSONObject().put("ok", ok).put("msg", msg).put("final", final)

    private fun attempt(uri: String, ip: String, url: String): JSONObject {
        val q = LinkedBlockingQueue<String>()
        val key = prefs.getString("key_$ip", null)
        // TVs novas (2023+) recusam o manifesto assinado ("blacklisted certificate"): aí vai sem assinatura.
        var signed = !prefs.getBoolean("unsigned_$ip", false)
        val ws = client.newWebSocket(Request.Builder().url(uri).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send(regMsg(signed, key)) }
            override fun onMessage(webSocket: WebSocket, text: String) { q.put(text) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { q.put("__falha__") }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { q.put("__falha__") }
        })
        try {
            val deadline = System.currentTimeMillis() + 70_000
            var registered = false
            while (true) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return res(false, "A TV não respondeu a tempo. Aceite o aviso que aparece na TV e tente de novo.", true)
                val m = q.poll(left, TimeUnit.MILLISECONDS) ?: continue
                if (m == "__falha__") {
                    return if (registered) res(false, "A conexão com a TV caiu. Tente de novo.", true)
                    else res(false, "Não conectou.")
                }
                val j = try { JSONObject(m) } catch (_: Exception) { continue }
                when (j.optString("type")) {
                    "registered" -> {
                        registered = true
                        j.optJSONObject("payload")?.optString("client-key")?.takeIf { it.isNotEmpty() }?.let {
                            prefs.edit().putString("key_$ip", it).apply()
                        }
                        val req = JSONObject().put("type", "request").put("id", "abrir_1")
                            .put("uri", "ssap://system.launcher/open")
                            .put("payload", JSONObject().put("target", url))
                        ws.send(req.toString())
                    }
                    "response" -> if (j.optString("id") == "abrir_1") {
                        val ok = j.optJSONObject("payload")?.optBoolean("returnValue", true) ?: true
                        return if (ok) res(true, "Abrindo na TV…", true)
                        else res(false, "A TV não abriu o navegador.", true)
                    }
                    "error" -> {
                        if (!registered && signed) {
                            signed = false
                            prefs.edit().putBoolean("unsigned_$ip", true).apply()
                            ws.send(regMsg(false, key))
                            continue
                        }
                        if (!registered && key != null) prefs.edit().remove("key_$ip").apply()
                        return res(false, "A TV recusou: ${j.optString("error")}. Tente de novo e aceite o aviso na TV.", true)
                    }
                }
            }
        } finally {
            try { ws.close(1000, null) } catch (_: Exception) { ws.cancel() }
        }
    }
}
