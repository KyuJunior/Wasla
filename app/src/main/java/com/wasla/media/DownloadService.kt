package com.wasla.media

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class DownloadJob(val id: String, val url: String, val title: String, val kind: String, val quality: String,
                  val artist: String = "", val genre: String = "") {
    enum class State { QUEUED, RUNNING, PAUSED, DONE, FAILED, CANCELED }
    @Volatile var state = State.QUEUED
    @Volatile var percent = 0
    @Volatile var message = ""
    val active get() = state == State.QUEUED || state == State.RUNNING
    /** Partial files are kept, so yt-dlp continues from where it stopped. */
    val resumable get() = state == State.PAUSED || state == State.FAILED

    fun toJson(): JSONObject = JSONObject().put("id", id).put("url", url).put("title", title).put("kind", kind)
        .put("quality", quality).put("artist", artist).put("genre", genre)
        .put("state", state.name).put("percent", percent).put("message", message)

    companion object {
        fun fromJson(o: JSONObject) = DownloadJob(o.getString("id"), o.getString("url"), o.getString("title"),
            o.getString("kind"), o.getString("quality"), o.optString("artist"), o.optString("genre")).apply {
            state = runCatching { State.valueOf(o.getString("state")) }.getOrDefault(State.PAUSED)
            percent = o.optInt("percent")
            message = o.optString("message")
        }
    }
}

/** Download list shown in the "قيد التنزيل" tab, saved to disk so it survives the app being closed or killed. */
object Downloads {
    val jobs = CopyOnWriteArrayList<DownloadJob>()
    private var file: File? = null

    @Synchronized fun init(context: Context) {
        if (file != null) return
        val f = File(context.filesDir, "downloads.json").also { file = it }
        val saved = runCatching { JSONArray(f.readText()) }.getOrNull() ?: return
        for (n in 0 until saved.length()) {
            val job = runCatching { DownloadJob.fromJson(saved.getJSONObject(n)) }.getOrNull() ?: continue
            // The process died while these were waiting or downloading: show them as paused, ready to resume.
            if (job.active) job.state = DownloadJob.State.PAUSED
            if (job.state != DownloadJob.State.CANCELED) jobs.add(job)
        }
    }

    @Synchronized fun save() {
        val f = file ?: return
        val array = JSONArray()
        jobs.filter { it.state != DownloadJob.State.CANCELED }.forEach { array.put(it.toJson()) }
        val tmp = File(f.parentFile, "downloads.tmp")
        tmp.writeText(array.toString())
        if (!tmp.renameTo(f)) { f.writeText(array.toString()); tmp.delete() }
    }

    fun activeCount() = jobs.count { it.active }
    fun hasResumable() = jobs.any { it.resumable }
    fun hasDone() = jobs.any { it.state == DownloadJob.State.DONE }
    fun clearFinished() { jobs.removeAll { it.state == DownloadJob.State.DONE }; save() }
}

class DownloadService : Service() {
    companion object {
        const val ACTION_STATUS = "com.wasla.media.STATUS"
        const val ACTION_CANCEL = "com.wasla.media.CANCEL"
        const val ACTION_PAUSE = "com.wasla.media.PAUSE"
        const val ACTION_RESUME = "com.wasla.media.RESUME" // without EXTRA_ID: resume all
        const val EXTRA_MESSAGE = "message"
        const val EXTRA_LIBRARY_CHANGED = "library_changed"
        const val EXTRA_ID = "id"
        private const val CHANNEL = "wasla_downloads"
        private const val NOTIFICATION_ID = 7

        fun control(context: Context, action: String, id: String?) {
            androidx.core.content.ContextCompat.startForegroundService(context,
                Intent(context, DownloadService::class.java).setAction(action).putExtra(EXTRA_ID, id))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var worker: Thread? = null // touched on the main thread only

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Downloads.init(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "تنزيلات وصلة", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every startForegroundService call must be answered with startForeground.
        startForeground(NOTIFICATION_ID, progressNotification())
        val id = intent?.getStringExtra(EXTRA_ID)
        when (intent?.action) {
            ACTION_CANCEL -> cancel(id)
            ACTION_PAUSE -> pause(id)
            ACTION_RESUME -> resume(id)
            else -> intent?.getStringExtra("url")?.let { url ->
                val job = DownloadJob(UUID.randomUUID().toString(), url,
                    intent.getStringExtra("title") ?: "مقطع جديد",
                    intent.getStringExtra("kind") ?: "video",
                    intent.getStringExtra("quality") ?: "best",
                    intent.getStringExtra("artist").orEmpty(),
                    intent.getStringExtra("genre").orEmpty())
                Downloads.jobs.add(job)
                changed("أضيف إلى قائمة التنزيل: ${job.title}")
            }
        }
        pump()
        return START_NOT_STICKY
    }

    /** Runs on the main thread: start the next queued job, or stop when nothing is left. */
    private fun pump() {
        if (worker != null) return
        val job = Downloads.jobs.firstOrNull { it.state == DownloadJob.State.QUEUED }
        if (job == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        worker = Thread {
            try { run(job) } finally { main.post { worker = null; pump() } }
        }.also { it.start() }
    }

    private fun find(id: String?) = Downloads.jobs.find { it.id == id }

    private fun pause(id: String?) {
        val job = find(id) ?: return
        when (job.state) {
            DownloadJob.State.QUEUED -> { job.state = DownloadJob.State.PAUSED; changed("أُوقف مؤقتاً: ${job.title}") }
            DownloadJob.State.RUNNING -> { job.state = DownloadJob.State.PAUSED; YoutubeDL.getInstance().destroyProcessById(job.id) }
            else -> Unit
        }
    }

    private fun resume(id: String?) {
        val targets = if (id == null) Downloads.jobs.filter { it.resumable } else listOfNotNull(find(id)?.takeIf { it.resumable })
        targets.forEach { it.state = DownloadJob.State.QUEUED; it.message = "" }
        if (targets.isNotEmpty()) changed("سيُكمل التنزيل من حيث توقف")
    }

    private fun cancel(id: String?) {
        val job = find(id) ?: return
        if (job.state == DownloadJob.State.RUNNING) {
            job.state = DownloadJob.State.CANCELED // the worker deletes its files when the process stops
            YoutubeDL.getInstance().destroyProcessById(job.id)
        } else {
            job.state = DownloadJob.State.CANCELED
            discard(job)
            changed("أُلغي: ${job.title}")
        }
    }

    /** Deletes the job's partial files and removes it from the list. */
    private fun discard(job: DownloadJob) {
        val folder = LibraryStore.mediaDir(this)
        folder.listFiles()?.filter { it.name.startsWith("${job.id}.") }?.forEach { it.delete() }
        Downloads.jobs.remove(job)
        Downloads.save()
    }

    private fun stopped(job: DownloadJob) = job.state == DownloadJob.State.PAUSED || job.state == DownloadJob.State.CANCELED

    private fun run(job: DownloadJob) {
        if (job.state != DownloadJob.State.QUEUED) return
        job.state = DownloadJob.State.RUNNING
        changed(if (job.percent > 0) "يكمل التنزيل من ${job.percent}٪: ${job.title}" else "جاري تحضير: ${job.title}")
        val folder = LibraryStore.mediaDir(this)
        val target = File(folder, if (job.kind == "audio") "${job.id}.mp3" else "${job.id}.mp4")
        try {
            ExtractorSetup.ensureCurrent(this)
            FFmpeg.getInstance().init(applicationContext)
            if (stopped(job)) error("stopped")
            val request = YoutubeDLRequest(job.url)
            request.addOption("--no-playlist")
            request.addOption("--no-mtime")
            request.addOption("--restrict-filenames")
            // Same output name on every attempt + kept .part files = yt-dlp resumes instead of starting over.
            request.addOption("--continue")
            request.addOption("-o", File(folder, "${job.id}.%(ext)s").absolutePath)
            if (job.kind == "audio") {
                request.addOption("-f", "bestaudio/best")
                request.addOption("-x")
                request.addOption("--audio-format", "mp3")
                request.addOption("--audio-quality", "${job.quality}K")
                // ID3 tags (title, singer, genre) so music apps can sort by artist and genre too.
                request.addOption("--parse-metadata", "%(artist,creator,uploader,channel|)s:(?P<meta_artist>.+)")
                request.addOption("--embed-metadata")
            } else {
                val limit = if (job.quality == "best") "" else "[height<=${job.quality}]"
                request.addOption("-f", "bv*$limit+ba/b$limit")
                // Prefer H.264/AAC so the file plays on devices without AV1/VP9 decoders.
                request.addOption("-S", "vcodec:h264,res,acodec:m4a")
                request.addOption("--merge-output-format", "mp4")
                request.addOption("--remux-video", "mp4")
            }
            var lastShown = -10
            YoutubeDL.getInstance().execute(request, job.id) { progress, _, _ ->
                val percent = progress.toInt().coerceIn(0, 100)
                if (percent >= lastShown + 5 || percent == 100) {
                    lastShown = percent
                    job.percent = percent
                    changed(null)
                }
            }
            if (stopped(job)) error("stopped")
            if (!target.isFile) error("لم يُعثر على الملف بعد التنزيل")
            val location = publish(target, job)
            LibraryStore.add(this, SavedMedia(job.id, job.title, job.kind, location, job.artist, job.genre))
            job.percent = 100
            job.state = DownloadJob.State.DONE
            // Remove fragments and intermediates; the finished file was moved (or is the library file).
            folder.listFiles()?.filter { it.name.startsWith("${job.id}.") && it != target }?.forEach { it.delete() }
            changed("اكتمل التنزيل: ${job.title}", libraryChanged = true)
            finalNotification(job, "اكتمل التنزيل: ${job.title}")
        } catch (e: Exception) {
            when (job.state) {
                DownloadJob.State.CANCELED -> { discard(job); changed("أُلغي: ${job.title}"); return }
                DownloadJob.State.PAUSED -> { changed("أُوقف مؤقتاً عند ${job.percent}٪: ${job.title}"); return }
                else -> Unit
            }
            val detail = e.message.orEmpty()
            job.message = when {
                detail.contains("HTTP Error 403") -> "تعذّر التنزيل من يوتيوب (403). اضغط «استئناف» لاحقاً."
                else -> "توقف التنزيل: ${detail.lineSequence().firstOrNull { it.isNotBlank() }?.take(140) ?: "خطأ غير معروف"}"
            }
            // Failed jobs keep their partial files so «استئناف» continues where it stopped.
            job.state = DownloadJob.State.FAILED
            changed(job.message)
            finalNotification(job, "توقف التنزيل: ${job.title}")
        }
    }

    /** Moves the finished file into the phone's Music/Wasla or Movies/Wasla folder; returns its library location. */
    private fun publish(temp: File, job: DownloadJob): String {
        val audio = job.kind == "audio"
        val name = safeName(job.title) +
            if (audio) ".mp3" else ".mp4"
        val mime = if (audio) "audio/mpeg" else "video/mp4"
        val publicDir = if (audio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_MOVIES
        // Songs go into one folder per singer: Music/Wasla/<singer>/ or <picked>/Audio/<singer>/.
        val artistDir = if (audio) safeName(job.artist.ifEmpty { Metadata.UNKNOWN_ARTIST }) else null
        SaveLocation.tree(this)?.let { tree ->
            try {
                val uri = SaveLocation.saveToTree(this, tree, temp, name, mime, audio, artistDir)
                temp.delete()
                return uri.toString()
            } catch (e: Exception) {
                // Picked folder unusable (deleted, SD card removed): fall back to the default folders below.
                android.util.Log.w("Wasla", "custom save location failed", e)
            }
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val collection = if (audio) MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                else MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = contentResolver.insert(collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, listOfNotNull(publicDir, "Wasla", artistDir).joinToString("/"))
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }) ?: error("تعذّر حفظ الملف في الهاتف")
            try {
                (contentResolver.openOutputStream(uri) ?: error("تعذّر حفظ الملف في الهاتف")).use { out ->
                    temp.inputStream().use { it.copyTo(out) }
                }
                contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) {
                contentResolver.delete(uri, null, null)
                throw e
            }
            temp.delete()
            return uri.toString()
        }
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            return temp.name // shortcut: Android 8-9 without storage permission keeps the file in app storage
        }
        @Suppress("DEPRECATION")
        val dir = File(File(Environment.getExternalStoragePublicDirectory(publicDir), "Wasla"), artistDir ?: "").apply { mkdirs() }
        var dest = File(dir, name)
        var n = 1
        while (dest.exists()) dest = File(dir, "${name.substringBeforeLast('.')} (${n++}).${name.substringAfterLast('.')}")
        temp.copyTo(dest)
        temp.delete()
        MediaScannerConnection.scanFile(this, arrayOf(dest.path), arrayOf(mime), null)
        return Uri.fromFile(dest).toString()
    }

    private fun safeName(text: String) =
        text.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trim('.').take(80).ifEmpty { "wasla" }

    private fun changed(message: String?, libraryChanged: Boolean = false) {
        Downloads.save()
        sendBroadcast(Intent(ACTION_STATUS).setPackage(packageName)
            .putExtra(EXTRA_MESSAGE, message).putExtra(EXTRA_LIBRARY_CHANGED, libraryChanged))
        if (Downloads.activeCount() > 0)
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, progressNotification())
    }

    private fun openQueue(): PendingIntent = PendingIntent.getActivity(this, 0,
        Intent(this, MainActivity::class.java).putExtra("tab", "queue").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun progressNotification(): Notification {
        val running = Downloads.jobs.firstOrNull { it.state == DownloadJob.State.RUNNING }
        val waiting = Downloads.jobs.count { it.state == DownloadJob.State.QUEUED }
        val text = (running?.let { "${it.title}: ${it.percent}٪" } ?: "جاري تحضير التنزيل") +
            if (waiting > 0) " · $waiting في الانتظار" else ""
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("وصلة")
            .setContentText(text)
            .setContentIntent(openQueue())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, running?.percent ?: 0, running == null || running.percent == 0)
            .build()
    }

    private fun finalNotification(job: DownloadJob, message: String) {
        getSystemService(NotificationManager::class.java).notify(job.id.hashCode(),
            NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(if (job.state == DownloadJob.State.DONE) android.R.drawable.stat_sys_download_done
                    else android.R.drawable.stat_notify_error)
                .setContentTitle("وصلة")
                .setContentText(message)
                .setContentIntent(openQueue())
                .setAutoCancel(true)
                .build())
    }
}
