package br.redetelas.player

import android.content.Context
import android.os.Build
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Busca a programação na central, baixa as fotos e vídeos para o aparelho e guarda tudo.
 * Se a internet cair, a tela continua passando o que já tem guardado.
 */
class Player(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("player", Context.MODE_PRIVATE)
    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    val dirMidia = File(ctx.filesDir, "midia").apply { mkdirs() }
    private val arqEstado = File(ctx.filesDir, "estado.json")
    private val arqExib = File(ctx.filesDir, "exibicoes.json")
    private val lockExib = Any()

    @Volatile var versao: String = prefs.getString("versao", "0")!!
    @Volatile var erro: String? = null
    @Volatile var baixando: String? = null
    @Volatile private var rodando = false
    private var thread: Thread? = null
    private val acordar = Object()

    val central: String get() = (prefs.getString("central", null) ?: BuildConfig.CENTRAL).trimEnd('/')
    val token: String? get() = prefs.getString("token", null)
    val pareado: Boolean get() = token != null
    val pronto: Boolean get() = pareado && arqEstado.exists()
    val codigo: String get() = prefs.getString("codigo", null) ?: novoCodigo()
    val aparelho: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    private fun novoCodigo(): String {
        val c = (100000 + Random.nextInt(900000)).toString()
        prefs.edit().putString("codigo", c).apply()
        return c
    }

    fun trocarCentral(url: String) {
        prefs.edit().putString("central", url.trim()).remove("token").apply()
        limpar(); agora()
    }

    fun desconectar() {
        prefs.edit().remove("token").apply()
        novoCodigo(); limpar(); agora()
    }

    private fun limpar() {
        arqEstado.delete()
        dirMidia.listFiles()?.forEach { it.delete() }
        mudouVersao()
    }

    fun estado(): String = if (arqEstado.exists()) arqEstado.readText() else "{\"telas\":{}}"

    fun iniciar() {
        if (rodando) return
        rodando = true
        thread = Thread {
            while (rodando) {
                val espera = try { ciclo() } catch (e: Exception) { erro = "Sem conexão com a central"; 30_000L }
                if (espera > 0) synchronized(acordar) { try { acordar.wait(espera) } catch (_: InterruptedException) {} }
            }
        }.apply { isDaemon = true; start() }
    }

    fun parar() { rodando = false; agora() }
    fun agora() { synchronized(acordar) { acordar.notifyAll() } }

    /** uma volta de sincronização; devolve quanto esperar até a próxima */
    private fun ciclo(): Long {
        val tk = token ?: return parear()
        val url = "$central/api/state?k=$tk&ap=${enc(aparelho)}&va=${BuildConfig.VERSION_NAME}"
        val (code, body) = get(url)
        if (code == 404) { // tela removida no painel: volta a mostrar um código
            prefs.edit().remove("token").apply(); novoCodigo(); limpar(); return 1000
        }
        if (code != 200) { erro = "Central respondeu $code"; return 30_000 }
        val st = JSONObject(body)
        val assets = mutableSetOf<String>()
        val telas = st.optJSONObject("telas") ?: JSONObject()
        telas.keys().forEach { k ->
            val items = telas.getJSONObject(k).optJSONArray("items")
            if (items != null) for (i in 0 until items.length()) items.getJSONObject(i).optString("asset").takeIf { it.isNotEmpty() }?.let { assets.add(it) }
        }
        // baixa primeiro o que falta; só troca a programação quando tudo chegou
        for (a in assets) {
            val f = File(dirMidia, a)
            if (f.exists() && f.length() > 0) continue
            baixando = a
            if (!baixar("$central/media/${enc(a)}?k=$tk", f)) { baixando = null; erro = "Falha ao baixar um arquivo, tentando de novo"; enviarExibicoes(tk); return 20_000 }
        }
        baixando = null
        val novo = st.toString()
        if (!arqEstado.exists() || arqEstado.readText() != novo) {
            val tmp = File(ctx.filesDir, "estado.tmp"); tmp.writeText(novo); tmp.renameTo(arqEstado)
            mudouVersao()
        }
        dirMidia.listFiles()?.forEach { if (it.name !in assets && !it.name.endsWith(".part")) it.delete() }
        erro = null
        enviarExibicoes(tk)
        return 60_000
    }

    private fun parear(): Long {
        val c = codigo
        // avisa a central que este código está esperando (de 2 em 2 minutos, para gastar pouco do plano grátis)
        if (System.currentTimeMillis() - ultimoAviso > 120_000 || c != codigoAvisado) {
            if (post("$central/api/parear", JSONObject().put("codigo", c).put("aparelho", aparelho).toString()) == 200) { ultimoAviso = System.currentTimeMillis(); codigoAvisado = c }
        }
        val (code, body) = get("$central/api/parear?codigo=$c")
        if (code != 200) { erro = "Sem conexão com a central"; return 15_000 }
        erro = null
        val tk = JSONObject(body).optString("token")
        if (tk.isNotEmpty()) { prefs.edit().putString("token", tk).apply(); return 0 }
        return 8_000
    }
    private var ultimoAviso = 0L
    private var codigoAvisado = ""
    private var ultimoEnvio = 0L

    private fun mudouVersao() {
        versao = System.currentTimeMillis().toString()
        prefs.edit().putString("versao", versao).apply()
    }

    /* ----- exibições: a tela conta, o aparelho guarda e manda para a central ----- */
    fun guardarExibicoes(json: String) = synchronized(lockExib) {
        val novo = JSONObject(json)
        val atual = if (arqExib.exists()) try { JSONObject(arqExib.readText()) } catch (_: Exception) { JSONObject() } else JSONObject()
        novo.keys().forEach { dia ->
            val d = atual.optJSONObject(dia) ?: JSONObject().also { atual.put(dia, it) }
            val p = novo.getJSONObject(dia)
            p.keys().forEach { id ->
                val v = p.getJSONArray(id)
                val a = d.optJSONArray(id)
                d.put(id, org.json.JSONArray().put((a?.optInt(0) ?: 0) + v.optInt(0)).put((a?.optInt(1) ?: 0) + v.optInt(1)))
            }
        }
        arqExib.writeText(atual.toString())
    }

    private fun enviarExibicoes(tk: String) {
        if (System.currentTimeMillis() - ultimoEnvio < 10 * 60_000) return
        ultimoEnvio = System.currentTimeMillis()
        val lote = synchronized(lockExib) {
            if (!arqExib.exists()) return
            val t = arqExib.readText(); arqExib.delete(); t
        }
        if (lote.length < 5) return
        val ok = try { post("$central/api/exibicoes?k=$tk", lote) == 200 } catch (_: Exception) { false }
        if (!ok) guardarExibicoes(lote) // devolve para tentar depois
    }

    /* ----- rede ----- */
    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
    private fun get(u: String): Pair<Int, String> =
        http.newCall(Request.Builder().url(u).build()).execute().use { it.code to (it.body?.string() ?: "") }
    private fun post(u: String, json: String): Int =
        http.newCall(Request.Builder().url(u).post(json.toRequestBody("application/json".toMediaType())).build()).execute().use { it.code }
    private fun baixar(u: String, destino: File): Boolean = try {
        http.newCall(Request.Builder().url(u).build()).execute().use { r ->
            if (!r.isSuccessful) return false
            val part = File(destino.path + ".part")
            r.body!!.byteStream().use { i -> part.outputStream().use { o -> i.copyTo(o, 64 * 1024) } }
            part.renameTo(destino)
        }
    } catch (_: Exception) { false }
}
