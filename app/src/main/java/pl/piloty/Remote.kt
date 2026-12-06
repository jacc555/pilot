package pl.piloty

import android.content.Context
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Cała logika pilotów w jednym miejscu:
 *  - TV Samsung: stałe połączenie WebSocket (wss :8002), token zapamiętany, WoL do budzenia.
 *  - Dekoder (Enigma2/OpenWebif): proste żądania HTTP, opcjonalnie WoL.
 */
class Remote(
    private val ctx: Context,
    private val notify: (dev: String, cls: String, text: String) -> Unit,
    private val cfgChanged: () -> Unit
) {
    private val prefs = ctx.getSharedPreferences("piloty", Context.MODE_PRIVATE)
    private val exec = Executors.newCachedThreadPool()
    private val loop = Executors.newSingleThreadScheduledExecutor()

    @Volatile var visible = false
    @Volatile private var ws: WebSocket? = null
    @Volatile private var connected = false
    @Volatile private var connecting = false
    @Volatile private var wakeUntil = 0L
    @Volatile private var lastWol = 0L
    @Volatile private var lastAttempt = 0L
    @Volatile private var pending: String? = null
    private var tvState = Pair("", "Nie połączono")
    private var decState = Pair("", "Nie sprawdzono")

    private val trustAll = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    // TV ma certyfikat self-signed – akceptujemy go (tylko w tym kliencie, tylko do adresu TV z ustawień).
    private val tvHttp: OkHttpClient by lazy {
        val sc = SSLContext.getInstance("TLS")
        sc.init(null, arrayOf(trustAll), SecureRandom())
        OkHttpClient.Builder()
            .sslSocketFactory(sc.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }
    private val decHttp = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    init {
        loop.scheduleWithFixedDelay({ try { tick() } catch (e: Exception) {} }, 1, 1, TimeUnit.SECONDS)
    }

    // ---------- ustawienia ----------
    private val keys = listOf("tvIp", "tvMac", "decHome", "decZt", "decMac", "decMode")
    private fun tvIp(): String = (prefs.getString("tvIp", "") ?: "").trim().substringBefore(':')
    private fun cfg(k: String): String = prefs.getString(k, if (k == "decMode") "home" else "") ?: ""

    fun getCfg(): String {
        val o = JSONObject()
        keys.forEach { o.put(it, cfg(it)) }
        return o.toString()
    }

    fun setCfg(json: String) {
        val o = try { JSONObject(json) } catch (e: Exception) { return }
        val oldIp = tvIp()
        val ed = prefs.edit()
        keys.forEach { if (o.has(it)) ed.putString(it, o.optString(it).trim()) }
        ed.apply()
        if (oldIp != tvIp()) {
            prefs.edit().remove("tvToken").apply()
            close()
            if (visible) connect(true)
        }
    }

    // ---------- stan ----------
    private fun setTv(cls: String, text: String) { tvState = Pair(cls, text); notify("tv", cls, text) }
    private fun setDec(cls: String, text: String) { decState = Pair(cls, text); notify("dec", cls, text) }
    fun replay() { notify("tv", tvState.first, tvState.second); notify("dec", decState.first, decState.second) }

    fun onResume() { visible = true; connect(true) }
    fun onPause() { visible = false; close() }
    fun shutdown() { close(); loop.shutdownNow(); exec.shutdownNow() }

    // ---------- TV Samsung ----------
    @Synchronized
    fun connect(manual: Boolean) {
        val ip = tvIp()
        if (ip.isEmpty()) { setTv("bad", "Podaj adres IP TV w ustawieniach"); return }
        if (connected || connecting) return
        connecting = true
        lastAttempt = System.currentTimeMillis()
        val tok = prefs.getString("tvToken", "") ?: ""
        val name = Base64.encodeToString("Pilot".toByteArray(), Base64.NO_WRAP)
        val url = "wss://$ip:8002/api/v2/channels/samsung.remote.control?name=$name" +
            (if (tok.isEmpty()) "" else "&token=$tok")
        if (manual || wakeUntil > System.currentTimeMillis()) {
            setTv("wait", if (wakeUntil > System.currentTimeMillis()) "Budzenie TV…" else "Łączenie…")
        }
        val req = try { Request.Builder().url(url).build() } catch (e: Exception) {
            connecting = false; setTv("bad", "Zły adres IP TV"); return
        }
        val me = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== ws) return
                val o = try { JSONObject(text) } catch (e: Exception) { return }
                when (o.optString("event")) {
                    "ms.channel.connect" -> {
                        val t = o.optJSONObject("data")?.optString("token") ?: ""
                        if (t.isNotEmpty()) prefs.edit().putString("tvToken", t).apply()
                        connected = true; connecting = false
                        setTv("ok", "Połączono z TV")
                        exec.execute { afterConnect() }
                    }
                    "ms.channel.timeOut" -> {
                        setTv("bad", "Odrzucono na TV – spróbuj ponownie")
                        close()
                    }
                }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(webSocket)
        }
        ws = tvHttp.newWebSocket(req, me)
        val mine = ws
        loop.schedule({
            if (ws === mine && connecting && !connected) setTv("wait", "Zezwól na połączenie na TV…")
        }, 4, TimeUnit.SECONDS)
    }

    private fun lost(w: WebSocket) {
        if (w !== ws) return
        connected = false; connecting = false; ws = null
        if (wakeUntil > System.currentTimeMillis()) setTv("wait", "Budzenie TV…")
        else setTv("", "TV wyłączony lub poza zasięgiem")
    }

    fun close() {
        val w = ws
        ws = null; connected = false; connecting = false
        try { w?.close(1000, null) } catch (e: Exception) {}
    }

    /** Pobiera MAC (zapisuje, jeśli brak) i stan zasilania TV z REST API. */
    private fun fetchInfo(): String {
        val ip = tvIp()
        return try {
            val r = tvHttp.newCall(Request.Builder().url("http://$ip:8001/api/v2/").build()).execute()
            r.use {
                val d = JSONObject(it.body?.string() ?: "{}").optJSONObject("device") ?: return ""
                val mac = d.optString("wifiMac")
                if (mac.isNotEmpty() && cfg("tvMac").isEmpty()) {
                    prefs.edit().putString("tvMac", mac).apply()
                    cfgChanged()
                }
                d.optString("PowerState")
            }
        } catch (e: Exception) { "" }
    }

    private fun afterConnect() {
        val power = fetchInfo()
        if (wakeUntil > 0) {
            wakeUntil = 0
            if (power == "standby") tvKey("KEY_POWER")
        }
        pending?.let { pending = null; sendRaw(it) }
    }

    private fun sendRaw(s: String): Boolean {
        val w = ws
        return if (connected && w != null) w.send(s) else false
    }

    fun tvKey(k: String) {
        val m = JSONObject().put("method", "ms.remote.control").put(
            "params", JSONObject().put("Cmd", "Click").put("DataOfCmd", k)
                .put("Option", "false").put("TypeOfRemote", "SendRemoteKey")
        ).toString()
        if (!sendRaw(m)) { pending = m; connect(true) }
    }

    private val appIds = mapOf(
        "netflix" to listOf("3201907018807", "11101200001"),
        "youtube" to listOf("111299001912")
    )

    fun tvApp(name: String) {
        appIds[name]?.forEachIndexed { i, id ->
            val m = JSONObject().put("method", "ms.channel.emit").put(
                "params", JSONObject().put("event", "ed.apps.launch").put("to", "host").put(
                    "data", JSONObject().put("action_type", "DEEP_LINK").put("appId", id)
                )
            ).toString()
            exec.execute {
                try { Thread.sleep(i * 700L) } catch (e: Exception) {}
                if (!sendRaw(m)) { pending = m; connect(true) }
            }
        }
    }

    fun tvPower() { if (connected) tvKey("KEY_POWER") else wake() }

    fun wake() {
        wakeUntil = System.currentTimeMillis() + 30000
        setTv("wait", "Budzenie TV…")
        burst()
        connect(false)
    }

    private fun burst() {
        lastWol = System.currentTimeMillis()
        val mac = cfg("tvMac"); val ip = tvIp()
        if (mac.isEmpty()) {
            setTv("bad", "Brak adresu MAC TV – połącz raz przy włączonym TV albo wpisz go w ustawieniach")
            return
        }
        exec.execute { repeat(3) { Wol.send(mac, ip); try { Thread.sleep(400) } catch (e: Exception) {} } }
    }

    private fun tick() {
        if (!visible) return
        val now = System.currentTimeMillis()
        val ip = tvIp()
        val gap = if (wakeUntil > now) 1200 else 5000
        if (!connected && !connecting && ip.isNotEmpty() && now - lastAttempt > gap) connect(false)
        if (!connected && wakeUntil > now && now - lastWol > 3500) burst()
        if (wakeUntil in 1..now && !connected) {
            wakeUntil = 0
            setTv("", "TV nie odpowiada – sprawdź w TV opcję włączania z urządzenia mobilnego")
        }
    }

    // ---------- Dekoder ----------
    private fun decIp(): String = (if (cfg("decMode") == "zt") cfg("decZt") else cfg("decHome")).trim()

    private fun decRequest(path: String): Boolean {
        val ip = decIp()
        if (ip.isEmpty()) { setDec("bad", "Podaj adres IP dekodera w ustawieniach"); return false }
        return try {
            decHttp.newCall(Request.Builder().url("http://$ip$path").build()).execute().use { r ->
                if (r.code == 401) { setDec("bad", "Dekoder wymaga hasła (OpenWebif)"); false }
                else { setDec("ok", "Dekoder odpowiada"); true }
            }
        } catch (e: Exception) {
            setDec("bad", "Brak połączenia z dekoderem"); false
        }
    }

    fun decKey(code: String) { exec.execute { decRequest("/api/remotecontrol?command=$code") } }

    fun decPower() {
        exec.execute {
            if (!decRequest("/api/remotecontrol?command=116")) {
                val mac = cfg("decMac")
                if (mac.isNotEmpty()) {
                    Wol.send(mac, decIp())
                    setDec("wait", "Wysłano sygnał WoL do dekodera")
                }
            }
        }
    }

    fun decPing() { exec.execute { decRequest("/api/about") } }

    fun irPower(): Boolean = Ir.samsungPower(ctx)
    fun hasIr(): Boolean = Ir.has(ctx)
}
