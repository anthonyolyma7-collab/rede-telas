package br.redetelas.player

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/** Servidor só dentro do aparelho: a tela (WebView) lê a programação e os arquivos guardados daqui. */
class LocalServer(private val ctx: Context, private val p: Player) {
    companion object { const val PORTA = 8770 }
    private var ss: ServerSocket? = null
    private val pool = Executors.newFixedThreadPool(6)

    fun start() {
        Thread {
            try {
                val s = ServerSocket(); s.reuseAddress = true
                s.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORTA)); ss = s
                while (!s.isClosed) { val c = s.accept(); pool.execute { atender(c) } }
            } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }
    }

    fun stop() { try { ss?.close() } catch (_: Exception) {}; pool.shutdownNow() }

    private fun linha(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = i.read(); if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar()); if (sb.length > 8192) return null
        }
    }

    private fun atender(c: Socket) {
        try {
            c.soTimeout = 20_000
            val i = BufferedInputStream(c.getInputStream()); val o = c.getOutputStream()
            val req = linha(i) ?: return
            val partes = req.split(" "); if (partes.size < 2) return
            val metodo = partes[0]; val alvo = partes[1]
            val h = mutableMapOf<String, String>()
            while (true) { val l = linha(i) ?: break; if (l.isEmpty()) break; val k = l.indexOf(':'); if (k > 0) h[l.substring(0, k).trim().lowercase()] = l.substring(k + 1).trim() }
            val caminho = alvo.substringBefore('?')
            val corpo = h["content-length"]?.toIntOrNull()?.takeIf { it in 1..2_000_000 }?.let { n ->
                val b = ByteArray(n); var lido = 0
                while (lido < n) { val r = i.read(b, lido, n - lido); if (r < 0) break; lido += r }
                String(b, 0, lido, Charsets.UTF_8)
            }
            when {
                caminho == "/" || caminho == "/inicio" -> enviar(o, 200, "text/html; charset=utf-8", paginaInicio().toByteArray())
                caminho == "/tv" -> if (!p.pronto) redirecionar(o, "/inicio")
                    else enviar(o, 200, "text/html; charset=utf-8", ctx.assets.open("tv.html").use { it.readBytes() })
                caminho == "/api/local" -> json(o, """{"pareado":${p.pareado},"pronto":${p.pronto},"codigo":"${p.codigo}","erro":${p.erro?.let { "\"" + it.replace("\"", "'") + "\"" } ?: "null"},"baixando":${p.baixando != null}}""")
                caminho == "/api/version" -> json(o, """{"v":"${p.versao}","app":"${BuildConfig.VERSION_NAME}${if (p.pronto) "" else "-x"}"}""")
                caminho == "/api/state" -> json(o, p.estado())
                caminho == "/api/exibicoes" && metodo == "POST" -> { corpo?.let { try { p.guardarExibicoes(it) } catch (_: Exception) {} }; json(o, "{\"ok\":true}") }
                caminho.startsWith("/media/") -> arquivo(o, File(p.dirMidia, java.net.URLDecoder.decode(caminho.substring(7), "UTF-8").replace("/", "")), h["range"])
                else -> enviar(o, 404, "text/plain", "não encontrado".toByteArray())
            }
            o.flush()
        } catch (_: Exception) {
        } finally { try { c.close() } catch (_: Exception) {} }
    }

    private fun json(o: OutputStream, s: String) = enviar(o, 200, "application/json; charset=utf-8", s.toByteArray())
    private fun redirecionar(o: OutputStream, para: String) {
        o.write("HTTP/1.1 302 Found\r\nLocation: $para\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
    }
    private fun enviar(o: OutputStream, code: Int, tipo: String, b: ByteArray) {
        o.write("HTTP/1.1 $code ${if (code == 200) "OK" else "Not Found"}\r\nContent-Type: $tipo\r\nContent-Length: ${b.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n".toByteArray())
        o.write(b)
    }

    private fun arquivo(o: OutputStream, f: File, range: String?) {
        if (!f.exists()) return enviar(o, 404, "text/plain", ByteArray(0))
        val tam = f.length()
        var ini = 0L; var fim = tam - 1; var parcial = false
        Regex("bytes=(\\d*)-(\\d*)").find(range ?: "")?.let { m ->
            val a = m.groupValues[1]; val z = m.groupValues[2]
            if (a.isEmpty() && z.isNotEmpty()) { ini = maxOf(0, tam - z.toLong()) } else if (a.isNotEmpty()) { ini = a.toLong(); if (z.isNotEmpty()) fim = minOf(z.toLong(), tam - 1) }
            parcial = true
        }
        if (ini > fim) { o.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$tam\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()); return }
        val n = fim - ini + 1
        val tipo = when { cabecalho(f).startsWith("ftyp", 4) -> "video/mp4"; cabecalho(f).startsWith("\u0089PNG") -> "image/png"; cabecalho(f).startsWith("RIFF") -> "image/webp"; cabecalho(f).startsWith("GIF") -> "image/gif"; cabecalho(f).startsWith("\u001aEß£") -> "video/webm"; else -> "image/jpeg" }
        val sb = StringBuilder(if (parcial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: $tipo\r\nContent-Length: $n\r\nAccept-Ranges: bytes\r\nConnection: close\r\n")
        if (parcial) sb.append("Content-Range: bytes $ini-$fim/$tam\r\n")
        o.write(sb.append("\r\n").toString().toByteArray(Charsets.ISO_8859_1))
        RandomAccessFile(f, "r").use { r ->
            r.seek(ini); val buf = ByteArray(64 * 1024); var falta = n
            while (falta > 0) { val k = r.read(buf, 0, minOf(buf.size.toLong(), falta).toInt()); if (k < 0) break; o.write(buf, 0, k); falta -= k }
        }
    }

    private fun cabecalho(f: File): String = try {
        f.inputStream().use { val b = ByteArray(12); val n = it.read(b); String(b, 0, maxOf(0, n), Charsets.ISO_8859_1) }
    } catch (_: Exception) { "" }

    /** tela de espera: mostra o código para cadastrar no painel */
    private fun paginaInicio(): String = """<!DOCTYPE html><html lang="pt-BR"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<style>html,body{margin:0;height:100%;background:#0e1220;color:#e9ebf5;font-family:sans-serif;overflow:hidden}
.c{height:100%;display:flex;flex-direction:column;align-items:center;justify-content:center;text-align:center;padding:4%;box-sizing:border-box}
h1{font-size:3.2vw;margin:0 0 1vw;font-weight:600}.cod{font-size:12vw;font-weight:800;letter-spacing:1.5vw;color:#ffb627;margin:1vw 0;font-family:monospace}
p{font-size:2.2vw;color:#a8aecb;max-width:72vw;line-height:1.45;margin:.6vw 0}.e{color:#ff8b82}.n{position:fixed;bottom:3vh;font-size:1.5vw;color:#5d6488}</style></head>
<body><div class="c" id="c"><h1>Carregando…</h1></div><div class="n">${esc(p.aparelho)} · versão ${BuildConfig.VERSION_NAME} · Voltar no controle = opções</div>
<script>
function v(){fetch('/api/local',{cache:'no-store'}).then(function(r){return r.json()}).then(function(j){
  if(j.pronto){location.replace('/tv');return}
  var c=document.getElementById('c');
  if(j.pareado)c.innerHTML='<h1>Tela cadastrada!</h1><p>Baixando a programação…</p>';
  else c.innerHTML='<h1>Cadastre esta tela no painel</h1><div class="cod">'+j.codigo+'</div><p>No painel da central, abra <b>Telas</b> e toque em <b>+ Adicionar tela</b>. Digite este código.</p>'+(j.erro?'<p class="e">'+j.erro+'. Confira a internet desta TV Box.</p>':'');
}).catch(function(){})}
v();setInterval(v,3000);
</script></body></html>"""

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
}
