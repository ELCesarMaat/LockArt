package com.elcesarmaat.lockart

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/** Una versión publicada en GitHub Releases. */
data class Release(val version: String, val url: String)

/**
 * Busca la última versión en los releases del repositorio. Los tags son "v4.8"; se comparan por números con el
 * versionName instalado, así que un release con un tag más alto se considera actualización.
 */
object Updates {
    private const val API = "https://api.github.com/repos/ELCesarMaat/LockArt/releases/latest"
    const val RELEASES = "https://github.com/ELCesarMaat/LockArt/releases"
    private const val PREFS = "updates"
    private const val CHANNEL = "updates"
    private const val JOB_ID = 1
    private const val NOTIFICATION_ID = 1

    fun installed(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"

    /** null si no hay red o GitHub no responde; si no, el último release (sea o no más nuevo). */
    suspend fun fetchLatest(): Release? = withContext(Dispatchers.IO) {
        runCatching {
            val conn = URL(API).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                if (conn.responseCode != HttpURLConnection.HTTP_OK) return@runCatching null
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                Release(json.getString("tag_name").removePrefix("v"), json.getString("html_url"))
            } finally {
                conn.disconnect()
            }
        }.onFailure { Log.w("LockArt", "No se pudo buscar actualizaciones", it) }.getOrNull()
    }

    fun isNewer(latest: String, current: String): Boolean {
        val a = latest.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val b = current.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }
            if (d != 0) return d > 0
        }
        return false
    }

    /** Busca y, si hay una versión más nueva, la recuerda para mostrarla al abrir la app sin esperar a la red. */
    suspend fun check(context: Context): Release? = fetchLatest()?.let { remember(context, it) } ?: cached(context)

    /** Guarda el resultado de una búsqueda; devuelve el release solo si es más nuevo que el instalado. */
    fun remember(context: Context, latest: Release): Release? {
        val newer = latest.takeIf { isNewer(it.version, installed(context)) }
        prefs(context).edit().apply {
            if (newer != null) putString("version", newer.version).putString("url", newer.url)
            else remove("version").remove("url")
        }.apply()
        return newer
    }

    /** Última actualización encontrada que sigue siendo más nueva que la instalada. */
    fun cached(context: Context): Release? {
        val p = prefs(context)
        val version = p.getString("version", null) ?: return null
        val url = p.getString("url", null) ?: return null
        return Release(version, url).takeIf { isNewer(version, installed(context)) }
    }

    fun open(context: Context, release: Release?) {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(release?.url ?: RELEASES)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /**
     * Revisión diaria con red; JobScheduler la mantiene tras reiniciar. Es opcional: si el sistema rechaza el
     * trabajo, la app abre igual (la revisión al abrirla sigue funcionando).
     */
    fun schedule(context: Context) {
        runCatching {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(JOB_ID) != null) return
            scheduler.schedule(
                JobInfo.Builder(JOB_ID, ComponentName(context, UpdateJob::class.java))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(TimeUnit.HOURS.toMillis(24))
                    .setPersisted(true)
                    .build()
            )
        }.onFailure { Log.w("LockArt", "no se pudo programar la revisión de actualizaciones", it) }
    }

    /** Un aviso por versión: tocarlo abre su release en GitHub. */
    fun notify(context: Context, release: Release) {
        val p = prefs(context)
        if (p.getString("notified", null) == release.version) return
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.update_channel), NotificationManager.IMPORTANCE_DEFAULT)
        )
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(Intent.ACTION_VIEW, Uri.parse(release.url)),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        nm.notify(
            NOTIFICATION_ID,
            android.app.Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_update)
                .setContentTitle(context.getString(R.string.update_title, release.version))
                .setContentText(context.getString(R.string.update_body))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
        )
        p.edit().putString("notified", release.version).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

class UpdateJob : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = CoroutineScope(Dispatchers.Default).launch {
            Updates.check(this@UpdateJob)?.let { Updates.notify(this@UpdateJob, it) }
            jobFinished(params, false)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
    }
}
