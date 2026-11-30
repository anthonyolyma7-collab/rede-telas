package br.redetelas.player

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.Toast

/** Tela cheia na TV Box: passa a programação da central, guardada no próprio aparelho. */
class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var player: Player
    private lateinit var server: LocalServer
    private val ui = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("player", Context.MODE_PRIVATE) }
    private var wake: PowerManager.WakeLock? = null
    private val inicio = "http://127.0.0.1:${LocalServer.PORTA}/inicio"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!CelularActivity.ehTela(this)) { startActivity(Intent(this, CelularActivity::class.java)); finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
        player = Player(applicationContext)
        server = LocalServer(applicationContext, player)
        server.start(); player.iniciar()
        Descoberta.responder(applicationContext, player) // o celular acha esta tela pelo Wi-Fi
        @Suppress("DEPRECATION")
        wake = (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE, "telas:tela").apply { setReferenceCounted(false); acquire() }

        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
        }
        web.webViewClient = object : WebViewClient() {
            override fun onReceivedError(v: WebView, req: WebResourceRequest, err: WebResourceError) {
                if (req.isForMainFrame) ui.postDelayed({ web.loadUrl(inicio) }, 2000) // servidor ainda subindo
            }
        }
        setContentView(web)
        esconderBarras()
        ui.postDelayed({ web.loadUrl(inicio) }, 400)
        ui.postDelayed({ talvezPedirAbrirSozinho() }, 4000)
    }

    private fun esconderBarras() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::player.isInitialized) esconderBarras()
    }

    /** para abrir sozinho quando a TV Box liga, o Android pede "sobrepor a outros apps" */
    private fun talvezPedirAbrirSozinho(forcar: Boolean = false) {
        if (Settings.canDrawOverlays(this)) { if (forcar) Toast.makeText(this, "Já está ativado.", Toast.LENGTH_SHORT).show(); return }
        if (!forcar && prefs.getBoolean("perguntouAuto", false)) return
        prefs.edit().putBoolean("perguntouAuto", true).apply()
        AlertDialog.Builder(this)
            .setTitle("Abrir sozinho quando a TV Box ligar?")
            .setMessage("Na próxima tela, ative \"${getString(R.string.app_name)}\" (permitir sobrepor a outros apps). Depois aperte Voltar.")
            .setPositiveButton("Sim") { _, _ ->
                try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
                catch (_: Exception) { try { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)) } catch (_: Exception) {} }
            }
            .setNegativeButton("Agora não", null)
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (!::player.isInitialized) { super.onBackPressed(); return }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.app_name))
            .setItems(arrayOf("Continuar mostrando", "Atualizar agora", "Abrir sozinho ao ligar", "Endereço da central", "Desconectar esta tela", "Usar este aparelho como controle (celular)", "Sair")) { _, w ->
                when (w) {
                    1 -> { player.agora(); Toast.makeText(this, "Buscando a programação…", Toast.LENGTH_SHORT).show() }
                    2 -> talvezPedirAbrirSozinho(true)
                    3 -> {
                        val e = EditText(this).apply { setText(player.central); setSingleLine() }
                        AlertDialog.Builder(this).setTitle("Endereço da central").setView(e)
                            .setPositiveButton("Salvar") { _, _ -> player.trocarCentral(e.text.toString()); web.loadUrl(inicio) }
                            .setNegativeButton("Cancelar", null).show()
                    }
                    4 -> AlertDialog.Builder(this).setTitle("Desconectar esta tela?")
                        .setMessage("Ela para de passar a programação e mostra um código novo para cadastrar de novo.")
                        .setPositiveButton("Desconectar") { _, _ -> player.desconectar(); web.loadUrl(inicio) }
                        .setNegativeButton("Cancelar", null).show()
                    5 -> { CelularActivity.usarComo(this, "celular"); startActivity(Intent(this, CelularActivity::class.java)); finish() }
                    6 -> finish()
                }
            }
            .show()
    }

    override fun onDestroy() {
        if (!::player.isInitialized) { super.onDestroy(); return }
        player.parar(); server.stop(); Descoberta.parar()
        wake?.release()
        web.destroy()
        super.onDestroy()
    }
}
