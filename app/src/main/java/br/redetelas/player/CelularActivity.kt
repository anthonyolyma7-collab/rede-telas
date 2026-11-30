package br.redetelas.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.app.UiModeManager
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

/** No celular: o painel da central, com o botão que acha a TV LG no Wi-Fi e abre a tela nela. */
class CelularActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var lg: LgRemote
    private var fileCb: ValueCallback<Array<Uri>>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#0E1220")
        window.navigationBarColor = Color.parseColor("#0B0F1C")
        lg = LgRemote(applicationContext)
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#0E1220"))
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
        }
        CookieManager.getInstance().setAcceptCookie(true)
        web.addJavascriptInterface(Ponte(), "TelasApp")
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, url: String): Boolean {
                // links de WhatsApp e relatórios abrem fora do app
                if (url.startsWith(Player(applicationContext).central)) return false
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCb?.onReceiveValue(null); fileCb = cb
                val i = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                    .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
                return try { startActivityForResult(Intent.createChooser(i, "Escolher foto ou vídeo"), 42); true }
                catch (_: Exception) { fileCb = null; false }
            }
        }
        setContentView(web)
        web.loadUrl(Player(applicationContext).central + "/painel")
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 42) return
        val u = if (resultCode == RESULT_OK) data?.data else null
        fileCb?.onReceiveValue(if (u != null) arrayOf(u) else null); fileCb = null
    }

    override fun onPause() { super.onPause(); CookieManager.getInstance().flush() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("window.voltar?window.voltar():false") { r ->
            if (r != "true") { if (web.canGoBack()) web.goBack() else finish() }
        }
    }

    private fun js(fn: String, o: Any) = runOnUiThread { web.evaluateJavascript("window.$fn && window.$fn(${o})", null) }

    inner class Ponte {
        @JavascriptInterface fun buscarTvs() { Thread { js("tvsAchadas", Descoberta.buscar(applicationContext, lg).toString()) }.start() }
        @JavascriptInterface fun abrirNaLg(ip: String, url: String) { Thread { js("lgAbriu", lg.open(ip, url).toString()) }.start() }
        @JavascriptInterface fun versao(): String = BuildConfig.VERSION_NAME
        @JavascriptInterface fun usarComoTela() = runOnUiThread {
            usarComo(this@CelularActivity, "tela"); startActivity(Intent(this@CelularActivity, MainActivity::class.java)); finish()
        }
    }

    companion object {
        /** TV Box / TV: passa a programação. Celular: mostra o painel. */
        fun ehTela(ctx: Context): Boolean {
            ctx.getSharedPreferences("player", Context.MODE_PRIVATE).getString("modo", null)?.let { return it == "tela" }
            val um = ctx.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager
            return um.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
                    !ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)
        }
        fun usarComo(ctx: Context, modo: String) = ctx.getSharedPreferences("player", Context.MODE_PRIVATE).edit().putString("modo", modo).apply()
    }
}
