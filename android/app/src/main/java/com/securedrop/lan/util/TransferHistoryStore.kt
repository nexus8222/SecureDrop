package com.securedrop.lan.util

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class TransferHistoryEntry(
    val id: String,
    val direction: String, // UPLOAD / DOWNLOAD
    val engine: String,    // Turbo v3, Live Pipe, 6x Range, LAN Swarm, E2EE Share
    val filename: String,
    val sizeBytes: Long,
    val avgSpeedBps: Long,
    val verified: Boolean,
    val timestampMs: Long,
)

class TransferHistoryStore(context: Context) {
    private val file = File(context.applicationContext.filesDir, "transfer_history_v1.json")

    @Synchronized
    fun load(): List<TransferHistoryEntry> {
        if (!file.exists()) return emptyList()
        return try {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                TransferHistoryEntry(
                    id = o.optString("id"),
                    direction = o.optString("direction", "TRANSFER"),
                    engine = o.optString("engine", "Turbo"),
                    filename = o.optString("filename"),
                    sizeBytes = o.optLong("sizeBytes"),
                    avgSpeedBps = o.optLong("avgSpeedBps"),
                    verified = o.optBoolean("verified", true),
                    timestampMs = o.optLong("timestampMs"),
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    @Synchronized
    fun record(
        direction: String,
        engine: String,
        filename: String,
        sizeBytes: Long,
        avgSpeedBps: Long,
        verified: Boolean = true,
    ) {
        try {
            val entry = TransferHistoryEntry(
                id = "${System.currentTimeMillis()}_${filename.hashCode()}",
                direction = direction,
                engine = engine,
                filename = filename,
                sizeBytes = sizeBytes,
                avgSpeedBps = avgSpeedBps,
                verified = verified,
                timestampMs = System.currentTimeMillis(),
            )
            val all = (listOf(entry) + load()).take(100)
            val arr = JSONArray()
            all.forEach { e ->
                arr.put(JSONObject().apply {
                    put("id", e.id)
                    put("direction", e.direction)
                    put("engine", e.engine)
                    put("filename", e.filename)
                    put("sizeBytes", e.sizeBytes)
                    put("avgSpeedBps", e.avgSpeedBps)
                    put("verified", e.verified)
                    put("timestampMs", e.timestampMs)
                })
            }
            file.writeText(arr.toString())
        } catch (_: Throwable) {
        }
    }

    @Synchronized
    fun clear() {
        try {
            file.delete()
        } catch (_: Throwable) {
        }
    }
}
