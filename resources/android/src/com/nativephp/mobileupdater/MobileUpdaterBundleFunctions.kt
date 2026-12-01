package com.nativephp.mobileupdater

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.fragment.app.FragmentActivity
import com.nativephp.mobile.bridge.BridgeFunction
import com.nativephp.mobile.bridge.BridgeResponse
import com.nativephp.mobile.utils.NativeActionCoordinator
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.lang.ref.WeakReference
import java.security.MessageDigest

/**
 * Bundle updates: a new copy of the app's Laravel files (a zip of what NativePHP bakes into the APK as
 * laravel_bundle.zip), with no new APK.
 *
 * NativePHP Mobile 4's core applies `{storage}/updates/pending.zip` on a cold start: it replaces the laravel/ tree, keeps
 * the installed .env and the shell's version, and never touches persisted_data. A store/APK update with a new version
 * code throws a queued or applied bundle away, so a bundle only ever runs on the APK it was built for. This file supplies
 * what core leaves to a client: the download (DownloadManager, in the background, checked against its SHA-256 before it
 * is queued), a restart into it, and a way back to the APK's own files.
 *
 * Independent of the APK download in MobileUpdaterFunctions (its own DownloadManager id, file and preferences).
 */
object MobileUpdaterBundleFunctions {

    private const val TAG = "MobileUpdaterBundle"
    private const val DOWNLOAD_FILE = "update_bundle.zip"
    private const val DIR_LARAVEL = "laravel"
    private const val DIR_UPDATES = "updates"
    private const val PENDING_ZIP = "pending.zip"
    private const val VERSION_FILE = ".version"
    private const val PREFS_NAME = "mobileupdater_bundle"
    private const val PREF_QUEUED_BUNDLE = "queued_bundle"
    private const val EVENT = "Native\\Mobile\\Events\\MobileUpdater\\"

    @Volatile private var downloadId: Long = -1L
    @Volatile private var downloadBundle: Int = 0
    @Volatile private var receiver: BroadcastReceiver? = null
    @Volatile private var activityRef: WeakReference<FragmentActivity>? = null
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var progress: Runnable? = null

    private fun storage(context: Context): File = context.getDir("storage", Context.MODE_PRIVATE)
    private fun pendingZip(context: Context): File = File(File(storage(context), DIR_UPDATES), PENDING_ZIP)
    private fun downloadFile(context: Context): File = File(context.getExternalFilesDir(null), DOWNLOAD_FILE)
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** The bundle number waiting in pending.zip, or 0 when nothing is queued (core deletes the zip once applied). */
    private fun queuedBundle(context: Context): Int =
        if (pendingZip(context).isFile) prefs(context).getInt(PREF_QUEUED_BUNDLE, 0) else 0

    // ── CheckBundleStatus ────────────────────────────────────────────────────

    /** { queued: number (0 = none), ready: bool (queued == the bundle asked about), inProgress: bool, downloading: number } */
    class CheckBundleStatus(private val context: Context) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val asked = (parameters["bundle"] as? Number)?.toInt() ?: 0
            val queued = queuedBundle(context)
            return BridgeResponse.success(mapOf(
                "queued" to queued,
                "ready" to (asked > 0 && queued == asked),
                "inProgress" to (downloadId != -1L),
                "downloading" to downloadBundle,
            ))
        }
    }

    // ── DownloadBundle ───────────────────────────────────────────────────────

    /**
     * JS params: { url: string, sha256: string, bundle: number, size?: number }
     * Events: BundleProgress { percent, bytesDownloaded, totalBytes }, BundleReady { bundle, size }, BundleFailed { error }.
     * The zip is checked against sha256 BEFORE it becomes pending.zip: a wrong or cut file never reaches core.
     */
    class DownloadBundle(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val url = parameters["url"] as? String ?: return BridgeResponse.error("MISSING_URL", "url is required")
            val sha256 = (parameters["sha256"] as? String)?.takeIf { it.isNotBlank() }
                ?: return BridgeResponse.error("MISSING_SHA256", "sha256 is required for a bundle")
            val bundle = (parameters["bundle"] as? Number)?.toInt()?.takeIf { it > 0 }
                ?: return BridgeResponse.error("MISSING_BUNDLE", "bundle (a number above 0) is required")
            val appContext = activity.applicationContext

            if (queuedBundle(appContext) == bundle) {
                Log.d(TAG, "Bundle $bundle already queued")
                return BridgeResponse.success(mapOf("status" to "ready"))
            }
            activityRef = WeakReference(activity)
            if (downloadId != -1L && downloadBundle == bundle) {
                return BridgeResponse.success(mapOf("status" to "downloading"))
            }

            val dm = appContext.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            stop(appContext, dm)
            activityRef = WeakReference(activity)

            val request = DownloadManager.Request(Uri.parse(url)).apply {
                setTitle(activity.applicationInfo.loadLabel(activity.packageManager).toString())
                setDescription("Downloading update…")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE) // HIDDEN needs DOWNLOAD_WITHOUT_NOTIFICATION
                setDestinationUri(Uri.fromFile(downloadFile(appContext)))
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)
            }
            downloadBundle = bundle
            downloadId = dm.enqueue(request)
            Log.d(TAG, "Bundle $bundle download enqueued, id=$downloadId")
            listen(appContext, dm, sha256, bundle)
            poll(dm)
            return BridgeResponse.success(mapOf("status" to "downloading"))
        }
    }

    // ── Restart ──────────────────────────────────────────────────────────────

    /**
     * Restarts the app in a new process, so the next start is cold and core applies a queued bundle (a live process skips
     * it). The launch intent is handed to Android before this process ends.
     */
    /**
     * Tells the app's own log (blutrixx/nativephp-device-utils 1.11+) that this end of the process is planned, so its next
     * start does not report "closed unexpectedly": the process ends before Android records the screen stopping. The
     * contract is a file, so this plugin does not depend on that one: filesDir/applog/planned-exit.marker with the reason.
     */
    private fun plannedExit(activity: FragmentActivity, why: String) {
        try {
            java.io.File(java.io.File(activity.applicationContext.filesDir, "applog").apply { mkdirs() }, "planned-exit.marker").writeText(why.take(120))
        } catch (e: Exception) {
            Log.w(TAG, "planned-exit marker not written: ${e.javaClass.simpleName}")
        }
    }

    class Restart(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val launch = activity.packageManager.getLaunchIntentForPackage(activity.packageName)
                ?: return BridgeResponse.error("NO_LAUNCH_INTENT", "The app has no launch intent")
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            Log.d(TAG, "Restart: relaunching into a new process (queued bundle ${queuedBundle(activity)})")
            handler.postDelayed({
                plannedExit(activity, "restart to apply update ${queuedBundle(activity)}")
                activity.startActivity(launch)
                activity.finishAffinity()
                Runtime.getRuntime().exit(0)
            }, 150) // the bridge answers first
            return BridgeResponse.success(mapOf("status" to "restarting"))
        }
    }

    // ── ResetBundle ──────────────────────────────────────────────────────────

    /**
     * Back to the APK's own files at the next cold start: drops a queued bundle and marks the extracted tree as not this
     * APK's. Core then re-extracts laravel_bundle.zip. (.version must hold a value that cannot match: without the file core
     * recomputes the id from .env, which a bundle leaves carrying the APK's version, and would keep the bundle.)
     */
    class ResetBundle(private val context: Context) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val app = context.applicationContext
            val dm = app.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            stop(app, dm)
            pendingZip(app).delete()
            prefs(app).edit().remove(PREF_QUEUED_BUNDLE).apply()
            val laravel = File(storage(app), DIR_LARAVEL)
            if (laravel.isDirectory) File(laravel, VERSION_FILE).writeText("reset")
            Log.d(TAG, "ResetBundle: the APK's own files return at the next cold start")
            return BridgeResponse.success(mapOf("status" to "reset"))
        }
    }

    // ── Private ──────────────────────────────────────────────────────────────

    private fun stop(context: Context, dm: DownloadManager) {
        progress?.let { handler.removeCallbacks(it) }
        progress = null
        if (downloadId != -1L) dm.remove(downloadId)
        downloadId = -1L
        downloadBundle = 0
        receiver?.let { try { context.unregisterReceiver(it) } catch (_: Exception) {} }
        receiver = null
        downloadFile(context).delete()
    }

    private fun poll(dm: DownloadManager) {
        val r = object : Runnable {
            override fun run() {
                val id = downloadId
                if (id == -1L) return
                val c = dm.query(DownloadManager.Query().setFilterById(id))
                if (!c.moveToFirst()) { c.close(); return }
                val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                c.close()
                val percent = if (total > 0) ((done.toDouble() / total) * 100).toInt() else 0
                dispatch("BundleProgress", JSONObject().put("percent", percent).put("bytesDownloaded", done).put("totalBytes", total))
                if (status == DownloadManager.STATUS_RUNNING || status == DownloadManager.STATUS_PENDING || status == DownloadManager.STATUS_PAUSED) {
                    handler.postDelayed(this, 1000)
                }
            }
        }
        progress = r
        handler.postDelayed(r, 1000)
    }

    private fun listen(appContext: Context, dm: DownloadManager, sha256: String, bundle: Int) {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                if (id != downloadId) return
                progress?.let { handler.removeCallbacks(it) }
                progress = null
                downloadId = -1L
                receiver = null
                try { context.unregisterReceiver(this) } catch (_: Exception) {}

                val c = dm.query(DownloadManager.Query().setFilterById(id))
                val ok = c.moveToFirst() && c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) == DownloadManager.STATUS_SUCCESSFUL
                c.close()
                if (!ok) {
                    dm.remove(id) // also deletes what was written
                    downloadFile(appContext).delete()
                    downloadBundle = 0
                    return fail("Download failed")
                }
                // checksum and copy off the main thread: the zip is ~10 MB
                Thread {
                    val file = downloadFile(appContext)
                    try {
                        if (!file.isFile) return@Thread fail("The downloaded file is missing")
                        val actual = sha256Of(file)
                        if (!actual.equals(sha256, ignoreCase = true)) {
                            file.delete()
                            return@Thread fail("SHA-256 mismatch: expected $sha256, got $actual")
                        }
                        val pending = pendingZip(appContext)
                        pending.parentFile?.mkdirs()
                        val part = File(pending.parentFile, "$PENDING_ZIP.part")
                        file.copyTo(part, overwrite = true)
                        if (!part.renameTo(pending)) {
                            part.delete()
                            return@Thread fail("Could not queue the bundle")
                        }
                        prefs(appContext).edit().putInt(PREF_QUEUED_BUNDLE, bundle).apply()
                        Log.d(TAG, "Bundle $bundle queued (${pending.length() / 1024} KB): applies at the next cold start")
                        dispatch("BundleReady", JSONObject().put("bundle", bundle).put("size", pending.length()))
                    } catch (e: Exception) {
                        Log.e(TAG, "Queueing bundle $bundle failed", e)
                        fail(e.message ?: "Could not queue the bundle")
                    } finally {
                        dm.remove(id) // DownloadManager's record, and its file: pending.zip is a copy
                        file.delete()
                        downloadBundle = 0
                    }
                }.start()
            }
        }
        receiver = r
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(r, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            appContext.registerReceiver(r, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE))
        }
    }

    private fun fail(error: String) {
        Log.w(TAG, "Bundle failed: $error")
        dispatch("BundleFailed", JSONObject().put("error", error))
    }

    private fun dispatch(event: String, payload: JSONObject) {
        val activity = activityRef?.get()?.takeIf { !it.isDestroyed && !it.isFinishing } ?: return
        activity.runOnUiThread { NativeActionCoordinator.dispatchEvent(activity, EVENT + event, payload.toString()) }
    }

    private fun sha256Of(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        FileInputStream(file).use { s -> var n: Int; while (s.read(buf).also { n = it } != -1) md.update(buf, 0, n) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
