package com.sdm.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class State { QUEUED, RUNNING, PAUSING, WAITING, PAUSED, FAILED, COMPLETE }

class Transfer(
    val id: Long, val url: String, val customName: String, val folder: String, val connections: Int,
    val stream: String = "", val referrer: String = "", val wifiOnly: Boolean = false
) {
    @Volatile var name = customName.ifEmpty { urlName(url) }
    @Volatile var total = -1L
    @Volatile var estimatedTotal = -1L
    @Volatile var exactEstimate = false
    @Volatile var thumbUrl = ""
    @Volatile var durationMs = 0L
    @Volatile var status = ""
    val bytes = AtomicLong()
    val live = AtomicInteger()
    @Volatile var connectionCap = 0
    var uri = ""
    var mime = ""
    var validator = ""
    var recovery = ""
    var finished = 0L
    var error = ""

    // Only the main thread changes scheduling state. Transfer workers own recovery data.
    @Volatile var resumeOnWifi = false
    var state = State.QUEUED
    var saved = false
    var queueRevision = 0
    var speed = 0L
    internal var meter: SpeedMeter? = null
    @Volatile internal var parts: StreamProgress? = null
    internal var savedFraction = -1.0

    internal fun fraction(): Double {
        val length = total
        if (length > 0) return (bytes.get().toDouble() / length).coerceIn(0.0, 1.0)
        // Use linear byte progress when we have an accurate byte estimate (e.g. YouTube HLS clen),
        // so a tiny audio track's segments don't jump the progress bar to ~50% immediately.
        val est = estimatedTotal
        if (est > 0 && !exporting) {
            val done = bytes.get()
            if (done > 0) return (done.toDouble() / est).coerceIn(0.0, 0.99)
        }
        val fraction = segmentFraction(active)
        if (fraction < 0 && active && stream.isNotEmpty() && !exporting) return 0.0
        // Receiving the last part still leaves assembly and possibly an MP4 merge.
        return fraction.coerceAtMost(0.99)
    }

    internal fun segmentFraction(live: Boolean): Double {
        val value = parts?.fraction(live) ?: -1.0
        return if (value < 0) savedFraction else value
    }

    @Volatile var merging = false
    val exporting get() = merging || stream.startsWith("audio:") || stream.startsWith("mux:")
    val active get() = state == State.RUNNING || state == State.PAUSING
    val scheduled get() = state == State.WAITING || state == State.QUEUED
    fun queuedState(wifi: Boolean) = if (wifiOnly && !wifi) State.WAITING else State.QUEUED
    val complete get() = state == State.COMPLETE

    fun encode(committed: Long): String = JSONObject().apply {
        // Don't retain source links or referrers once a download completes.
        if (finished == 0L) {
            put("url", url)
            put("referrer", referrer)
            if (thumbUrl.isNotBlank()) put("thumbUrl", thumbUrl)
        }
        if (durationMs > 0L) put("durationMs", durationMs)
        put("stream", stream)
        put("custom", customName)
        put("folder", folder)
        put("connections", connections)
        if (wifiOnly) {
            put("wifi", true)
            if (resumeOnWifi && finished == 0L && error.isEmpty()) put("resumeWifi", true)
        }
        put("name", name)
        put("total", total)
        put("bytes", committed)
        if (total < 0) {
            if (estimatedTotal > 0L) {
                put("estimatedTotal", estimatedTotal)
                put("exactEstimate", exactEstimate)
            }
            val fraction = segmentFraction(false)
            if (fraction >= 0) put("partFraction", fraction)
        }
        put("uri", uri)
        put("mime", mime)
        put("validator", validator)
        put("recovery", recovery)
        put("finished", finished)
        put("error", error)
    }.toString()
}

class History(context: Context) : SQLiteOpenHelper(context, "history.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE downloads (id INTEGER PRIMARY KEY, data TEXT NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    // Serialize encoding and writing for this file so a checkpoint that read
    // the old resume flag cannot commit after a manual pause.
    fun save(t: Transfer, committed: Long = t.bytes.get()) = synchronized(t) {
        writableDatabase.execSQL("INSERT OR REPLACE INTO downloads VALUES (?,?)", arrayOf<Any>(t.id, t.encode(committed)))
    }

    fun pauseWifi(t: Transfer) = synchronized(t) {
        // The worker still owns live offsets. Edit only its last durable snapshot.
        val db = writableDatabase
        val row = db.rawQuery("SELECT data FROM downloads WHERE id=?", arrayOf(t.id.toString())).use {
            if (!it.moveToFirst()) return
            JSONObject(it.getString(0))
        }
        if (row.remove("resumeWifi") != null) {
            db.execSQL("UPDATE downloads SET data=? WHERE id=?", arrayOf<Any>(row.toString(), t.id))
        }
    }

    fun remove(id: Long) {
        writableDatabase.delete("downloads", "id=?", arrayOf(id.toString()))
    }

    fun load(): ArrayList<Transfer> {
        val list = ArrayList<Transfer>()
        readableDatabase.rawQuery("SELECT id,data FROM downloads ORDER BY id DESC", null).use { c ->
            while (c.moveToNext()) {
                val o = JSONObject(c.getString(1))
                val doneAt = o.optLong("finished")
                list.add(Transfer(
                    c.getLong(0),
                    if (doneAt > 0L) "" else o.optString("url"),
                    o.optString("custom"),
                    o.optString("folder"),
                    o.getInt("connections").coerceIn(1, 32),
                    o.optString("stream"),
                    if (doneAt > 0L) "" else o.optString("referrer"),
                    o.optBoolean("wifi")
                ).apply {
                    name = o.getString("name")
                    saved = true
                    total = o.getLong("total")
                    estimatedTotal = o.optLong("estimatedTotal", -1L)
                    exactEstimate = o.optBoolean("exactEstimate", false)
                    thumbUrl = if (doneAt > 0L) "" else o.optString("thumbUrl")
                    durationMs = o.optLong("durationMs", 0L)
                    bytes.set(o.getLong("bytes"))
                    savedFraction = o.optDouble("partFraction", -1.0).coerceIn(-1.0, 0.99)
                    uri = o.optString("uri")
                    mime = o.optString("mime")
                    validator = o.optString("validator")
                    recovery = o.optString("recovery")
                    finished = o.optLong("finished")
                    error = o.optString("error")
                    resumeOnWifi = wifiOnly && o.optBoolean("resumeWifi") && finished == 0L && error.isEmpty()
                    state = when {
                        finished > 0 -> State.COMPLETE
                        error.isNotEmpty() -> State.FAILED
                        resumeOnWifi -> State.WAITING
                        else -> State.PAUSED
                    }
                })
            }
        }
        return list
    }
}

fun safeName(raw: String): String {
    // Limit the UTF-8 length as well as stripping path components and control characters.
    val s = raw.substringAfterLast('/').substringAfterLast('\\').trim(' ', '.')
    var length = 0
    val out = StringBuilder()
    for (c in s) {
        length += if (c < '\u0080') 1 else if (c < '\u0800') 2 else 3
        if (length > 220) break
        out.append(if (c < ' ' || c in ":*\"<>?|\u007f" || c in '\u202a'..'\u202e') '_' else c)
    }
    return out.toString().trimEnd(' ', '.')
}

fun urlName(url: String) = safeName(Uri.parse(url).lastPathSegment.orEmpty()).ifEmpty { "download" }

internal fun treeId(tree: Uri): String? {
    if (tree.scheme != "content" || tree.authority.isNullOrBlank()) return null
    return try {
        DocumentsContract.getTreeDocumentId(tree)?.takeIf { it.isNotBlank() }
    } catch (_: IllegalArgumentException) { null }
}

fun documentRoot(folder: String): Uri {
    val tree = Uri.parse(folder)
    val id = treeId(tree) ?: throw IOException("Choose a valid download folder in Settings")
    return DocumentsContract.buildDocumentUriUsingTree(tree, id)
}

class Destination(context: Context, private val t: Transfer) {
    private val resolver = context.contentResolver

    fun open(): ParcelFileDescriptor {
        if (t.uri.isEmpty()) {
            t.mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(t.name.substringAfterLast('.', "").lowercase())
                ?: t.mime.ifBlank { "application/octet-stream" }
            val created = if (t.folder.isNotEmpty()) {
                DocumentsContract.createDocument(resolver, documentRoot(t.folder), t.mime, t.name)
            } else if (Build.VERSION.SDK_INT >= 29) {
                resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, t.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, t.mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                })
            } else null
            t.uri = created?.toString() ?: throw IOException("Choose a writable download folder")
        }
        return resolver.openFileDescriptor(Uri.parse(t.uri), "rw")
            ?: throw IOException("Cannot open the download file")
    }

    fun publish() {
        val uri = Uri.parse(t.uri)
        if (Build.VERSION.SDK_INT >= 29 && t.folder.isEmpty()) {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(uri, values, null, null) != 1) throw IOException("Could not publish file")
        }
        // Providers choose a unique name when the requested name already exists.
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) t.name = it.getString(0) ?: t.name
            }
        }
    }

    fun delete() {
        if (t.uri.isEmpty()) return
        val uri = Uri.parse(t.uri)
        if (t.folder.isEmpty()) resolver.delete(uri, null, null)
        else try {
            if (!DocumentsContract.deleteDocument(resolver, uri)) {
                // Some providers return false for both a missing document and a denied delete.
                val missing = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { !it.moveToFirst() } == true
                if (!missing) throw IOException("Could not remove file")
            }
        } catch (_: java.io.FileNotFoundException) {
            // The user already removed the file outside SDM.
        } catch (e: SecurityException) {
            throw IOException("Folder access lost. Choose the folder again or remove only the history entry.", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("Folder unavailable. Check the folder or remove only the history entry.", e)
        }
    }
}
