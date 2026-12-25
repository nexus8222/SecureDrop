package com.securedrop.lan.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.securedrop.lan.SecureDropApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Zero-bloat native Android JobScheduler Wi-Fi-Only Background Auto-Sync Service.
 * Periodically backs up new/modified files from a selected phone folder (e.g., Camera / Screenshots)
 * directly to a SecureDrop v3 Delta-Sync folder when on home Wi-Fi (+ optional charging-only).
 */
class AutoSyncJobService : JobService() {

    private var job: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val app = application as? SecureDropApplication ?: return false
        val treeUriStr = app.vault.getPlain(KEY_LOCAL_TREE_URI)
        val remoteFolderId = app.vault.getPlain(KEY_REMOTE_FOLDER_ID)
        if (treeUriStr.isNullOrBlank() || remoteFolderId.isNullOrBlank() || app.api.baseUrl.isBlank()) {
            return false
        }

        job = CoroutineScope(Dispatchers.IO).launch {
            try {
                runSyncOnce(app, Uri.parse(treeUriStr), remoteFolderId)
            } catch (_: Throwable) {
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        job?.cancel()
        return true
    }

    companion object {
        private const val JOB_ID = 3299
        const val KEY_LOCAL_TREE_URI = "autosync_local_tree_uri"
        const val KEY_REMOTE_FOLDER_ID = "autosync_remote_folder_id"
        const val KEY_CHARGING_ONLY = "autosync_charging_only"
        const val KEY_ENABLED = "autosync_enabled"
        const val KEY_LAST_SYNC_SUMMARY = "autosync_last_summary"

        fun schedule(context: Context, chargingOnly: Boolean) {
            val js = context.applicationContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val info = JobInfo.Builder(JOB_ID, ComponentName(context.applicationContext, AutoSyncJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED) // Wi-Fi only!
                .setRequiresCharging(chargingOnly)
                .setPeriodic(30L * 60L * 1000L) // Every 30 min (minimum allowed on API 28+)
                .setPersisted(true)
                .build()
            js.schedule(info)
        }

        fun cancel(context: Context) {
            val js = context.applicationContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            js.cancel(JOB_ID)
        }

        suspend fun runSyncOnce(app: SecureDropApplication, treeUri: Uri, remoteFolderId: String): String {
            val root = DocumentFile.fromTreeUri(app, treeUri) ?: return "Folder inaccessible"
            val manifest = JSONObject()
            val localMap = mutableMapOf<String, DocumentFile>()

            fun walk(dir: DocumentFile, prefix: String) {
                for (child in dir.listFiles()) {
                    val name = child.name ?: continue
                    val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                    if (child.isDirectory) {
                        walk(child, rel)
                    } else if (child.isFile && child.length() <= 64L * 1024L * 1024L) {
                        localMap[rel] = child
                        manifest.put(rel, JSONObject().apply {
                            put("size", child.length())
                            put("mtime", child.lastModified() / 1000L)
                        })
                    }
                }
            }
            walk(root, "")

            // Ask server which files actually need uploading (Delta Diff!)
            val diffReq = Request.Builder()
                .url(app.api.resolveUrl("/api/v3/sync/folders/$remoteFolderId/diff"))
                .post(JSONObject().put("files", manifest).toString().toRequestBody("application/json".toMediaType()))
                .build()
            val needUpload = app.api.httpClient.newCall(diffReq).execute().use { resp ->
                if (!resp.isSuccessful) return "Diff HTTP ${resp.code}"
                val arr = JSONObject(resp.body.string()).optJSONArray("need_upload")
                if (arr == null) emptyList() else (0 until arr.length()).map { arr.getString(it) }
            }

            var uploaded = 0
            val octet = "application/octet-stream".toMediaType()
            for (rel in needUpload) {
                val doc = localMap[rel] ?: continue
                val bytes = app.contentResolver.openInputStream(doc.uri)?.use { it.readBytes() } ?: continue
                val encPath = URLEncoder.encode(rel, "UTF-8")
                val putReq = Request.Builder()
                    .url(app.api.resolveUrl("/api/v3/sync/folders/$remoteFolderId/file?path=$encPath"))
                    .put(bytes.toRequestBody(octet))
                    .build()
                app.api.httpClient.newCall(putReq).execute().use { r ->
                    if (r.isSuccessful) uploaded++
                }
            }
            val summary = "Synced $uploaded new/changed file(s) out of ${localMap.size}"
            app.vault.putPlain(KEY_LAST_SYNC_SUMMARY, summary)
            return summary
        }
    }
}
