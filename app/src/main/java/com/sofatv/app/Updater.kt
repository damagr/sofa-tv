package com.sofatv.app

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException

data class Update(val version: String, val url: String)

/** Versiones nuevas publicadas en GitHub. Android solo instala el APK si lleva la misma firma que la app. */
object Updater {
    private const val REPO = "damagr/sofa-tv"

    fun current(ctx: Context): String = ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty()

    fun newer(a: String, than: String): Boolean {
        val x = parts(a); val y = parts(than)
        for (i in 0 until maxOf(x.size, y.size)) (x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }).let { if (it != 0) return it > 0 }
        return false
    }
    private fun parts(v: String) = v.removePrefix("v").split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }

    /** La última versión si es más nueva que la instalada. */
    fun check(ctx: Context): Update? = get("https://api.github.com/repos/$REPO/releases/latest") { r ->
        val o = try { JSONObject(r.string()) } catch (e: org.json.JSONException) { throw IOException("GitHub ha dado una respuesta no válida") }
        val v = o.optString("tag_name").removePrefix("v")
        val apks = o.optJSONArray("assets")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).optString("browser_download_url") } }.orEmpty()
        val url = apks.firstOrNull { it.startsWith("https://github.com/$REPO/") && it.endsWith(".apk") }
        if (url != null && newer(v, current(ctx))) Update(v, url) else null
    }

    fun download(ctx: Context, u: Update, progress: (Int) -> Unit): File = get(u.url) { b ->
        val f = File(File(ctx.cacheDir, "update").apply { mkdirs() }, "SofaTV.apk")
        val total = b.contentLength(); var done = 0L; var last = -1
        b.byteStream().use { i -> f.outputStream().use { o ->
            val buf = ByteArray(65536)
            while (true) {
                val n = i.read(buf); if (n < 0) break
                o.write(buf, 0, n); done += n
                if (total > 0) (done * 100 / total).toInt().let { if (it != last) { last = it; progress(it) } }
            }
        } }
        f
    }

    /** Abre el instalador del sistema, que pide confirmación (y permiso la primera vez). */
    fun install(ctx: Context, f: File) = ctx.startActivity(Intent(Intent.ACTION_VIEW)
        .setDataAndType(FileProvider.getUriForFile(ctx, "${ctx.packageName}.update", f), "application/vnd.android.package-archive")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))

    private fun <T> get(url: String, read: (okhttp3.ResponseBody) -> T): T = try {
        Xtream.http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("GitHub respondió ${r.code}")
            read(r.body)
        }
    } catch (e: IOException) { throw IOException("No se puede actualizar: ${NetError.text(e)}") }
}
