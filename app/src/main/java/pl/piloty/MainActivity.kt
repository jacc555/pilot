package pl.piloty

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var remote: Remote
    private lateinit var updater: Updater

    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }
    private fun q(s: String) = JSONObject.quote(s)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.setBackgroundColor(0xFF14161A.toInt())
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        setContentView(web)

        remote = Remote(
            this,
            { dev, cls, text -> js("window.onStatus&&window.onStatus(${q(dev)},${q(cls)},${q(text)})") },
            { js("window.onCfg&&window.onCfg(${q(remote.getCfg())})") }
        )
        updater = Updater(this) { j -> js("window.onUpdate&&window.onUpdate($j)") }
        web.addJavascriptInterface(Bridge(), "Android")
        web.loadUrl("file:///android_asset/index.html")
    }

    override fun onResume() { super.onResume(); remote.onResume(); updater.check(false) }
    override fun onPause() { super.onPause(); remote.onPause() }
    override fun onDestroy() { super.onDestroy(); remote.shutdown() }

    inner class Bridge {
        @JavascriptInterface fun version(): String = BuildConfig.VERSION_NAME
        @JavascriptInterface fun checkUpdate(manual: Boolean) { updater.check(manual) }
        @JavascriptInterface fun startUpdate() { updater.start() }
        @JavascriptInterface fun ready() { remote.replay() }
        @JavascriptInterface fun getCfg(): String = remote.getCfg()
        @JavascriptInterface fun setCfg(j: String) { remote.setCfg(j) }
        @JavascriptInterface fun hasIr(): Boolean = remote.hasIr()
        @JavascriptInterface fun irPower(): Boolean = remote.irPower()
        @JavascriptInterface fun haptic() { web.post { web.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY) } }
        @JavascriptInterface fun tvKey(k: String) { remote.tvKey(k) }
        @JavascriptInterface fun tvApp(n: String) { remote.tvApp(n) }
        @JavascriptInterface fun tvPower() { remote.tvPower() }
        @JavascriptInterface fun tvWake() { remote.wake() }
        @JavascriptInterface fun tvConnect() { remote.close(); remote.connect(true) }
        @JavascriptInterface fun decKey(c: String) { remote.decKey(c) }
        @JavascriptInterface fun decPower() { remote.decPower() }
        @JavascriptInterface fun allPower() { remote.allPower() }
        @JavascriptInterface fun decPing() { remote.decPing() }
    }
}
