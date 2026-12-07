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
import java.util.concurrent.Callable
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
    private val tvQuick: OkHttpClient by lazy {
        tvHttp.newBuilder().readTimeout(4, TimeUnit.SECONDS).callTimeout(5, TimeUnit.SECONDS).build()
    }
    private val decHttp = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()
    private val probeHttp = decHttp.newBuilder()
        .connectTimeout(1200, TimeUnit.MILLISECONDS).readTimeout(1500, TimeUnit.MILLISECONDS).build()

    init {
        loop.scheduleWithFixedDelay({ try { tick() } catch (e: Exception) {} }, 1, 1, TimeUnit.SECONDS)
    }

    // ---------- ustawienia ----------
    private val keys = listOf("tvIp", "tvMac", "decHome", "decZt", "decMac", "decMode", "tvClean")
    private fun tvIp(): String = (prefs.getString("tvIp", "") ?: "").trim().substringBefore(':')
    private fun cfg(k: String): String = prefs.getString(k, if (k == "decMode") "auto" else "") ?: ""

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
    private fun fetchInfo(): String? {
        val ip = tvIp()
        return try {
            val r = tvQuick.newCall(Request.Builder().url("http://$ip:8001/api/v2/").build()).execute()
            r.use {
                val d = JSONObject(it.body?.string() ?: "{}").optJSONObject("device") ?: return ""
                val mac = d.optString("wifiMac")
                if (mac.isNotEmpty() && cfg("tvMac").isEmpty()) {
                    prefs.edit().putString("tvMac", mac).apply()
                    cfgChanged()
                }
                d.optString("PowerState")
            }
        } catch (e: Exception) { null }
    }

    private fun tvIsOn(): Boolean {
        val p = fetchInfo() ?: return false
        return p == "on" || (p.isEmpty() && connected)
    }

    private fun afterConnect() {
        val power = fetchInfo()
        val woke = wakeUntil > 0
        if (woke) {
            wakeUntil = 0
            if (power == "standby") tvKey("KEY_POWER")
            if (cfg("tvClean") != "0") scheduleClean()
        }
        pending?.let { pending = null; sendRaw(it) }
    }

    private fun sendRaw(s: String): Boolean {
        val w = ws
        return if (connected && w != null) w.send(s) else false
    }

    private fun keyJson(k: String): String = JSONObject().put("method", "ms.remote.control").put(
        "params", JSONObject().put("Cmd", "Click").put("DataOfCmd", k)
            .put("Option", "false").put("TypeOfRemote", "SendRemoteKey")
    ).toString()

    fun tvKey(k: String) {
        val m = keyJson(k)
        if (!sendRaw(m)) { pending = m; connect(true) }
    }

    /** Po obudzeniu TV: kilka razy "Wyjście" w odstępach, żeby zamknąć okno błędu i pasek Smart Hub. */
    private fun scheduleClean() {
        for (sec in listOf(2L, 5L, 8L, 11L, 15L)) {
            loop.schedule({ if (connected) sendRaw(keyJson("KEY_EXIT")) }, sec, TimeUnit.SECONDS)
        }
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
    @Volatile private var decCache = ""
    @Volatile private var decCacheAt = 0L

    private fun probe(ip: String): Boolean = try {
        probeHttp.newCall(Request.Builder().url("http://$ip/api/about").build()).execute().use { true }
    } catch (e: Exception) { false }

    /** Tryb "auto": najpierw adres domowy, potem ZeroTier; wynik pamiętany 30 s. */
    private fun decIp(): String {
        val mode = cfg("decMode")
        val home = cfg("decHome").trim(); val zt = cfg("decZt").trim()
        if (mode == "home") return home
        if (mode == "zt") return zt
        val now = System.currentTimeMillis()
        if (decCache.isNotEmpty() && now - decCacheAt < 30000) return decCache
        val cands = listOf(home, zt).filter { it.isNotEmpty() }
        for (c in cands) if (probe(c)) { decCache = c; decCacheAt = now; return c }
        return cands.firstOrNull() ?: ""
    }

    private fun decLabel(ip: String): String = when {
        ip.isEmpty() -> ""
        ip == cfg("decHome").trim() -> " (domowa)"
        ip == cfg("decZt").trim() -> " (ZeroTier)"
        else -> ""
    }

    private fun decConfigured() = cfg("decHome").isNotBlank() || cfg("decZt").isNotBlank()

    /** Zwraca treść odpowiedzi albo null, gdy dekoder nie odpowiada. Przy błędzie próbuje jeszcze raz z ponownym wyborem sieci. */
    private fun decCall(path: String): String? {
        repeat(2) {
            val ip = decIp()
            if (ip.isEmpty()) { setDec("bad", "Podaj adres IP dekodera w ustawieniach"); return null }
            try {
                decHttp.newCall(Request.Builder().url("http://$ip$path").build()).execute().use { r ->
                    if (r.code == 401) { setDec("bad", "Dekoder wymaga hasła (OpenWebif)"); return null }
                    val body = r.body?.string() ?: ""
                    setDec("ok", "Dekoder odpowiada" + decLabel(ip))
                    return body
                }
            } catch (e: Exception) { decCache = "" }
        }
        setDec("bad", "Brak połączenia z dekoderem")
        return null
    }

    private fun decIsOn(): Boolean {
        val b = decCall("/api/powerstate") ?: return false
        return try { !JSONObject(b).optBoolean("instandby", false) } catch (e: Exception) { true }
    }

    private fun decWoLFallback() {
        val mac = cfg("decMac")
        if (mac.isNotEmpty()) { Wol.send(mac, decIp()); setDec("wait", "Wysłano sygnał WoL do dekodera") }
    }

    private fun decWakeUp() { if (decCall("/api/powerstate?newstate=4") == null) decWoLFallback() }
    private fun decStandby() { decCall("/api/powerstate?newstate=5") }

    fun decKey(code: String) { exec.execute { decCall("/api/remotecontrol?command=$code") } }

    fun decPower() { exec.execute { if (decCall("/api/remotecontrol?command=116") == null) decWoLFallback() } }

    fun decPing() { exec.execute { decCall("/api/about") } }

    /**
     * Jeden przycisk dla obu urządzeń: sprawdza, co jest włączone.
     * Jeśli któreś jest wyłączone – włącza tylko to (działające zostawia). Jeśli oba działają – wyłącza oba.
     */
    fun allPower() {
        exec.execute {
            val useTv = tvIp().isNotEmpty()
            val useDec = decConfigured()
            if (!useTv && !useDec) { notify("all", "", "Podaj adresy IP w ustawieniach"); return@execute }
            notify("all", "", "Sprawdzam, co jest włączone…")
            val f1 = exec.submit(Callable { !useTv || tvIsOn() })
            val f2 = exec.submit(Callable { !useDec || decIsOn() })
            val tvOn = f1.get(); val decOn = f2.get()
            if (tvOn && decOn) {
                notify("all", "", "Wyłączam " + listOfNotNull(if (useTv) "TV" else null, if (useDec) "dekoder" else null).joinToString(" i "))
                if (useTv) tvKey("KEY_POWER")
                if (useDec) decStandby()
            } else {
                val what = listOfNotNull(if (!tvOn) "TV" else null, if (!decOn) "dekoder" else null).joinToString(" i ")
                val rest = if (useTv && useDec && (tvOn || decOn)) (if (tvOn) " (TV już działa)" else " (dekoder już działa)") else ""
                notify("all", "", "Włączam $what$rest")
                if (!tvOn) wake()
                if (!decOn) decWakeUp()
            }
        }
    }

    fun irPower(): Boolean = Ir.samsungPower(ctx)
    fun hasIr(): Boolean = Ir.has(ctx)
}
