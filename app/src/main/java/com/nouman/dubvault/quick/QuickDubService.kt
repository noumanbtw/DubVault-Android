package com.nouman.dubvault.quick

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import com.nouman.dubvault.R
import java.io.File
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Quick Mode's pipeline host (Phase 11) — a foreground service in
 * its OWN process (`android:process=":dub"`, type mediaProcessing).
 *
 * Why a separate process: in v0.2.0–v0.3.0 the pipeline ran in the
 * UI process, so when the media stack died natively the whole app
 * died with it and no error could ever be shown. Now:
 *  - the pipeline (FFmpeg + sherpa + ONNX — all native-heavy) lives
 *    and, if it must, DIES in :dub;
 *  - this service keeps a foreground notification with the live
 *    stage + progress, so the work is visible and the process is
 *    foreground-priority while it runs;
 *  - every stage change + a 5 s heartbeat go to the DubState file;
 *    the UI polls it — a stale heartbeat with status "running" is
 *    how the UI knows the pipeline process died, and at which stage;
 *  - the finished MP4 is saved to Downloads/DubVault from HERE, so
 *    even if the UI is closed the dub completes and the result
 *    notification (tap to open) still lands.
 */
class QuickDubService : Service() {

    private var worker: java.util.concurrent.ExecutorService? = null
    @Volatile private var heartbeat: ScheduledExecutorService? = null
    @Volatile private var lastStage = "Starting"
    @Volatile private var lastProgress = 0
    @Volatile private var pairCode = ""
    @Volatile private var sourceName = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Phase 12: channels + startForeground are the VERY FIRST
        // statements — before intent parsing, before any file IO,
        // before anything that could block or throw. In v0.4.0 the
        // foreground notification was posted only after setup and on
        // a LOW-importance channel, and the owner (permission
        // granted!) never saw any notification at all.
        ensureChannels()
        startForegroundCompat(progressNotification("Starting…", 0, true))
        val uriStr = intent?.getStringExtra(EXTRA_URI) ?: ""
        pairCode = intent?.getStringExtra(EXTRA_PAIR) ?: "en-es"
        sourceName = intent?.getStringExtra(EXTRA_NAME) ?: "video.mp4"
        val testOnly = intent?.getBooleanExtra(EXTRA_TEST_ONLY, false) ?: false
        if (!testOnly && uriStr.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }
        updateNotification()
        DubState.write(this, "running", "Starting", 0, pairCode, sourceName)
        startHeartbeat()
        val pair = QuickModels.pair(pairCode)
        val exec = Executors.newSingleThreadExecutor()
        worker = exec
        if (testOnly) {
            exec.execute { runEngineTestJob(pair) }
        } else {
            val uri = Uri.parse(uriStr)
            exec.execute { runJob(uri, pair) }
        }
        return START_NOT_STICKY
    }

    /** The engine self-test callbacks shared by the job gate and
     *  the manual test: a crumb BEFORE each engine (a native death
     *  leaves the engine's name as the last stage) and the running
     *  summary persisted into DubState AFTER each engine. */
    private fun engineCrumb(): (String) -> Unit = { st ->
        lastStage = st
        DubState.write(this, "running", st, lastProgress, pairCode, sourceName)
    }

    private fun engineResults(): (List<EngineTest.Result>) -> Unit = { rs ->
        DubState.write(this, "running", lastStage, lastProgress, pairCode, sourceName,
            engines = EngineTest.summary(rs))
    }

    /** Manual 'Test speech engines' job (Phase 13): run the three
     *  engine tests and land on a terminal "tested" state the UI
     *  renders as the Engines line + per-engine detail. No video,
     *  no History entry, no result notification — it is a
     *  diagnostic, not a dub. */
    private fun runEngineTestJob(pair: QuickModels.PairPack) {
        try {
            val results = EngineTest.runAll(this, pair, engineCrumb(), engineResults())
            DubState.write(this, "tested", "Engine check complete", 100, pairCode, sourceName,
                engines = EngineTest.summary(results),
                detail = EngineTest.detailLines(results))
        } catch (e: Throwable) {
            val detail = "${e.javaClass.simpleName}: ${e.message}"
            DubState.write(this, "failed", "Engine check", lastProgress, pairCode, sourceName,
                error = "Engine check", detail = detail)
            notifyFailure("Engine check")
        } finally {
            heartbeat?.shutdownNow()
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (e: Exception) {}
            stopSelf()
        }
    }

    private fun runJob(uri: Uri, pair: QuickModels.PairPack) {
        val workDir = File(cacheDir, "quickwork")
        try {
            // Phase 13 pre-flight gate: exercise Whisper / Translate
            // / Voice in this process BEFORE staging or decoding
            // anything (cached after the first all-pass — see
            // EngineTest). A caught failure stops the job here with
            // the engine named; a native death leaves the engine's
            // name as the last crumb for the UI's stale-heartbeat
            // report. If the models are not downloaded yet this is
            // skipped and QuickDub.run raises the Models error as
            // before.
            if (QuickModels.ready(this, pair)) {
                val results = EngineTest.ensure(this, pair, engineCrumb(), engineResults())
                val failed = results.firstOrNull { !it.ok }
                if (failed != null) throw QuickDub.QuickException(
                    "Engine check",
                    "The ${failed.engine} engine failed its pre-flight self-test: ${failed.detail}\n\n" +
                        "The dub was stopped before wasting time on it — this engine cannot run " +
                        "on this phone as currently built, and the stage name above says exactly " +
                        "which one it is.")
            }
            // Stage the picked video as a plain file: FFmpeg cannot
            // open content:// URIs, and a local copy also survives
            // the picker grant expiring mid-job.
            DubState.write(this, "running", "Reading the video", 1, pairCode, sourceName)
            val local = FfmpegMedia.copyUriToFile(this, uri, File(cacheDir, "quick_input.mp4"))
            val out = QuickDub(this).run(
                videoUri = uri,
                pair = pair,
                workDir = workDir,
                onStage = { s ->
                    lastStage = s.removeSuffix("…")
                    DubState.write(this, "running", lastStage, lastProgress, pairCode, sourceName)
                    updateNotification()
                },
                onProgress = { p ->
                    lastProgress = p
                    DubState.write(this, "running", lastStage, p, pairCode, sourceName)
                    updateNotification()
                },
                crumb = { st ->
                    lastStage = st
                    DubState.write(this, "running", st, lastProgress, pairCode, sourceName)
                },
                localFile = local
            )
            val name = "DubVault_${pair.tgt.uppercase()}_quick_" +
                sourceName.substringBeforeLast('.') + ".mp4"
            val savedUri = out.inputStream().use { saveToDownloads(name, it) }
            out.delete()
            try { local.delete() } catch (e: Exception) {}
            try { workDir.deleteRecursively() } catch (e: Exception) {}
            DubState.write(this, "done", "Done", 100, pairCode, sourceName,
                resultUri = savedUri.toString(), resultName = name)
            notifyResult("$sourceName → ${QuickModels.langName(pair.tgt)} (Quick Mode)", savedUri)
        } catch (e: QuickDub.QuickException) {
            val detail = (e.message ?: "failed") +
                (e.cause?.let { "\n\nUnderlying error: ${it.javaClass.simpleName}: ${it.message}" } ?: "")
            DubState.write(this, "failed", e.stage, lastProgress, pairCode, sourceName,
                error = e.stage, detail = detail)
            notifyFailure(e.stage)
            try { workDir.deleteRecursively() } catch (ignored: Exception) {}
        } catch (e: Throwable) {
            val detail = "${e.javaClass.simpleName}: ${e.message}"
            DubState.write(this, "failed", lastStage, lastProgress, pairCode, sourceName,
                error = lastStage, detail = detail)
            notifyFailure(lastStage)
            try { workDir.deleteRecursively() } catch (ignored: Exception) {}
        } finally {
            heartbeat?.shutdownNow()
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (e: Exception) {}
            stopSelf()
        }
    }

    // ---------------- heartbeat ----------------

    private fun startHeartbeat() {
        heartbeat?.shutdownNow()
        val hb = Executors.newSingleThreadScheduledExecutor()
        heartbeat = hb
        hb.scheduleWithFixedDelay({
            // Only the timestamp changes — that is the point: the UI
            // distinguishes "long stage" from "process is gone".
            DubState.write(this, "running", lastStage, lastProgress, pairCode, sourceName)
        }, 5, 5, TimeUnit.SECONDS)
    }

    // ---------------- notifications ----------------

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // Phase 12: NEW channel ids (…_v2). A channel's importance
            // is frozen at first creation — v0.4.0 created the progress
            // channel as IMPORTANCE_LOW (silent section of the shade,
            // effectively invisible), and no later version could have
            // raised it under the same id. Fresh ids make the new
            // importance actually take effect on upgrade.
            if (nm.getNotificationChannel(CHANNEL_PROGRESS) == null) {
                nm.createNotificationChannel(NotificationChannel(
                    CHANNEL_PROGRESS, "Dub in progress", NotificationManager.IMPORTANCE_DEFAULT
                ).apply { description = "Live stage + progress while Quick Mode dubs on this phone." })
            }
            if (nm.getNotificationChannel(CHANNEL_RESULTS) == null) {
                nm.createNotificationChannel(NotificationChannel(
                    CHANNEL_RESULTS, "Dub results", NotificationManager.IMPORTANCE_HIGH
                ).apply { description = "Tells you when a dub is finished and ready to open." })
            }
        }
    }

    /** Re-read the grant state at POST time (Phase 12): the owner
     *  granted POST_NOTIFICATIONS mid-run in v0.4.0, so a permission
     *  check cached at start would be wrong in both directions. */
    private fun notificationsAllowed(): Boolean {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED) return false
        return true
    }

    private fun progressNotification(stage: String, progress: Int, indeterminate: Boolean): Notification {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val pi = if (launch != null) PendingIntent.getActivity(
            this, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE) else null
        val b = Notification.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle("DubVault — dubbing on this phone")
            .setContentText("$stage · $sourceName")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (pi != null) b.setContentIntent(pi)
        if (indeterminate) b.setProgress(0, 0, true) else b.setProgress(100, progress, false)
        return b.build()
    }

    private fun updateNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_PROGRESS, progressNotification(lastStage, lastProgress, false))
        } catch (e: Exception) { /* a failed notification update must not fail the dub */ }
    }

    private fun notifyResult(title: String, uri: Uri) {
        try {
            ensureChannels()
            if (!notificationsAllowed()) return
            val intent = Intent(Intent.ACTION_VIEW)
            intent.setDataAndType(uri, "video/mp4")
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            val pi = PendingIntent.getActivity(this, uri.hashCode(), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = Notification.Builder(this, CHANNEL_RESULTS)
                .setSmallIcon(R.drawable.ic_stat_notify)
                .setContentTitle("DubVault — dub finished")
                .setContentText(title)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(uri.hashCode(), n)
        } catch (e: Exception) { /* optional by design */ }
    }

    private fun notifyFailure(stage: String) {
        try {
            ensureChannels()
            if (!notificationsAllowed()) return
            val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return
            val pi = PendingIntent.getActivity(this, 1, launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val n = Notification.Builder(this, CHANNEL_RESULTS)
                .setSmallIcon(R.drawable.ic_stat_notify)
                .setContentTitle("DubVault — dub stopped")
                .setContentText("Stopped at $stage — open DubVault for details and Resume.")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIF_FAILURE, n)
        } catch (e: Exception) { /* optional by design */ }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 35) {
            // mediaProcessing is the Android 15 type made for exactly
            // this (time-consuming media conversion, 6 h/day budget).
            startForeground(NOTIF_PROGRESS, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
        } else {
            @Suppress("DEPRECATION")
            startForeground(NOTIF_PROGRESS, notification)
        }
    }

    /** Android 15 calls this if the mediaProcessing budget runs
     *  out — record it as a clean failure instead of dying. */
    override fun onTimeout(startId: Int) {
        DubState.write(this, "failed", lastStage, lastProgress, pairCode, sourceName,
            error = "Timed out",
            detail = "Android stopped the dub service (media-processing time budget). " +
                "The video and settings are saved — reopen DubVault and tap Resume.")
        notifyFailure("Timed out")
        heartbeat?.shutdownNow()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (e: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        heartbeat?.shutdownNow()
        worker?.shutdownNow()
        super.onDestroy()
    }

    /** Save a stream into Downloads/DubVault via MediaStore (API 29+);
     *  older devices fall back to the app folder. Same behaviour the
     *  UI used in v0.3.0 — now done by the pipeline process itself. */
    private fun saveToDownloads(name: String, input: InputStream): Uri {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/DubVault")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert failed")
            val out = contentResolver.openOutputStream(uri)
                ?: throw IllegalStateException("cannot open Downloads file")
            input.copyTo(out)
            out.close()
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            return uri
        }
        val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES)
        val f = File(dir, name)
        val out = java.io.FileOutputStream(f)
        input.copyTo(out)
        out.close()
        return Uri.fromFile(f)
    }

    companion object {
        // Phase 12: _v2 ids — see ensureChannels() for why the ids
        // themselves had to change (frozen importance on upgrade).
        // MainActivity creates/posts on these SAME ids for its
        // UI-process backup notifications.
        private const val CHANNEL_PROGRESS = "dubvault_jobs_v2"
        private const val CHANNEL_RESULTS = "dubvault_results_v2"
        private const val NOTIF_PROGRESS = 4101
        private const val NOTIF_FAILURE = 4102
        const val EXTRA_URI = "uri"
        const val EXTRA_PAIR = "pair"
        const val EXTRA_NAME = "name"
        const val EXTRA_TEST_ONLY = "test_only"

        /** Start a test-only run of the engine self-test (Phase 13)
         *  for [pairCode] — no video involved. */
        fun startTest(context: Context, pairCode: String) {
            val i = Intent(context, QuickDubService::class.java)
            i.putExtra(EXTRA_TEST_ONLY, true)
            i.putExtra(EXTRA_PAIR, pairCode)
            i.putExtra(EXTRA_NAME, "engine self-test")
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i)
            else context.startService(i)
        }

        fun start(context: Context, uri: Uri, pairCode: String, sourceName: String) {
            val i = Intent(context, QuickDubService::class.java)
            i.putExtra(EXTRA_URI, uri.toString())
            i.putExtra(EXTRA_PAIR, pairCode)
            i.putExtra(EXTRA_NAME, sourceName)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i)
            else context.startService(i)
        }
    }
}
