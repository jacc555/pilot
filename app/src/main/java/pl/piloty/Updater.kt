package pl.piloty

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** Aktualizacje z GitHub Releases: sprawdza, pobiera APK i instaluje przez PackageInstaller. */
class Updater(private val ctx: Context, private val emit: (String) -> Unit) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    @Volatile private var url = ""
    @Volatile private var size = 0L
    @Volatile private var busy = false
    @Volatile private var lastCheck = 0L

    private fun msg(state: String, extra: JSONObject.() -> Unit = {}) =
        emit(JSONObject().put("state", state).apply(extra).toString())

    fun check(manual: Boolean) {
        val repo = BuildConfig.GH_REPO
        if (repo.isEmpty()) { if (manual) msg("error") { put("msg", "Ta wersja nie zna repozytorium – zbuduj ją przez GitHub Actions") }; return }
        val now = System.currentTimeMillis()
        if (!manual && now - lastCheck < 3600_000) return
        lastCheck = now
        Thread {
            try {
                val req = Request.Builder().url("https://api.github.com/repos/$repo/releases/latest")
                    .header("Accept", "application/vnd.github+json").build()
                http.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) { if (manual) msg("error") { put("msg", "Nie znaleziono wydania (repo musi być publiczne)") }; return@use }
                    val o = JSONObject(r.body?.string() ?: "{}")
                    val n = o.optString("tag_name").removePrefix("build-").toIntOrNull() ?: 0
                    val assets = o.optJSONArray("assets")
                    var dl = ""; var sz = 0L
                    if (assets != null) for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.optString("name").endsWith(".apk")) { dl = a.optString("browser_download_url"); sz = a.optLong("size"); break }
                    }
                    if (n > BuildConfig.VERSION_CODE && dl.isNotEmpty()) {
                        url = dl; size = sz
                        msg("new") { put("ver", "1.$n"); put("size", sz) }
                    } else if (manual) msg("none")
                }
            } catch (e: Exception) {
                if (manual) msg("error") { put("msg", "Brak połączenia z GitHub") }
            }
        }.start()
    }

    fun start() {
        if (url.isEmpty() || busy) return
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            try {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.packageName))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) {}
            msg("perm"); return
        }
        busy = true
        Thread {
            try {
                val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
                val f = File(dir, "Piloty.apk")
                http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    if (!r.isSuccessful) throw RuntimeException("http " + r.code)
                    val total = if ((r.body?.contentLength() ?: -1) > 0) r.body!!.contentLength() else size
                    var done = 0L; var last = -1
                    r.body!!.byteStream().use { inp ->
                        f.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = inp.read(buf); if (n < 0) break
                                out.write(buf, 0, n); done += n
                                val pct = if (total > 0) (done * 100 / total).toInt() else 0
                                if (pct != last) { last = pct; msg("dl") { put("pct", pct) } }
                            }
                        }
                    }
                }
                msg("installing")
                install(f)
            } catch (e: Exception) {
                msg("error") { put("msg", "Pobieranie nie powiodło się") }
            } finally { busy = false }
        }.start()
    }

    private fun install(f: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("piloty", 0, f.length()).use { out ->
                f.inputStream().use { it.copyTo(out) }
                s.fsync(out)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pend = PendingIntent.getBroadcast(ctx, id, Intent(ctx, InstallReceiver::class.java), flags)
            s.commit(pend.intentSender)
        }
    }
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val a: Intent? = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                                 else i.getParcelableExtra(Intent.EXTRA_INTENT)
                a?.let { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); c.startActivity(it) }
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            else -> Toast.makeText(c, "Aktualizacja nie powiodła się: " + (i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""), Toast.LENGTH_LONG).show()
        }
    }
}
