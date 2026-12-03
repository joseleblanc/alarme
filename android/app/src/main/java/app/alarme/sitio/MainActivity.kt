package app.alarme.sitio

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient

class Bridge(private val ctx: Context) {
    @JavascriptInterface fun start(user: String, pass: String, pin: String) {
        Prefs.get(ctx).edit().putString("u", user).putString("p", pass).putString("n", pin).apply()
        AlarmService.start(ctx)
    }
    @JavascriptInterface fun stop() {
        Prefs.get(ctx).edit().remove("u").remove("p").remove("n").apply()
        ctx.stopService(Intent(ctx, AlarmService::class.java))
    }
}

class MainActivity : Activity() {
    private lateinit var wv: WebView

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = Color.parseColor("#0a101c")
        window.navigationBarColor = Color.parseColor("#0a101c")
        wv = WebView(this)
        setContentView(wv)
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.addJavascriptInterface(Bridge(applicationContext), "AndroidBridge")
        wv.webViewClient = WebViewClient()
        wv.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(v: WebView?, url: String?, msg: String?, r: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity).setMessage(msg)
                    .setPositiveButton("OK") { _, _ -> r?.confirm() }
                    .setOnCancelListener { r?.cancel() }.show()
                return true
            }
            override fun onJsConfirm(v: WebView?, url: String?, msg: String?, r: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity).setMessage(msg)
                    .setPositiveButton("OK") { _, _ -> r?.confirm() }
                    .setNegativeButton("Cancelar") { _, _ -> r?.cancel() }
                    .setOnCancelListener { r?.cancel() }.show()
                return true
            }
        }
        wv.loadUrl("file:///android_asset/index.html")

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        askBattery()
    }

    override fun onResume() {
        super.onResume()
        // ao abrir o app: garante que o servico esta rodando e reconecta se estiver caido
        if (Prefs.get(this).contains("u")) AlarmService.start(this)
    }

    private fun askBattery() {
        val pm = getSystemService(PowerManager::class.java)
        val sp = Prefs.get(this)
        if (!pm.isIgnoringBatteryOptimizations(packageName) && !sp.getBoolean("asked", false)) {
            sp.edit().putBoolean("asked", true).apply()
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")))
            } catch (e: Exception) {}
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (wv.canGoBack()) wv.goBack() else moveTaskToBack(true)
    }
}
