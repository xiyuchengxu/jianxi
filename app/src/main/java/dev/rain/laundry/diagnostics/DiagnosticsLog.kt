package dev.rain.laundry.diagnostics

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.Executors

/** Local, bounded diagnostics. No free-form request or exception text is accepted. */
object DiagnosticsLog {
    private val lock = Any()
    private val diskLock = Any()
    private val writer = Executors.newSingleThreadExecutor { task ->
        Thread(task, "jianxi-local-diagnostics").apply { isDaemon = true }
    }
    private val activeTrace = ThreadLocal<Int?>()
    private var lastTrace = 0
    private val mutableEntries = MutableStateFlow<List<DiagnosticEntry>>(emptyList())
    private val mutableStorageError = MutableStateFlow(false)
    private var file: AtomicFile? = null
    private var clearGeneration = 0L
    private var dirty = false
    private var writerRunning = false
    val entries = mutableEntries.asStateFlow()
    val storageError = mutableStorageError.asStateFlow()
    const val MAX_ENTRIES = DiagnosticCodec.MAX_ENTRIES

    fun initialize(context: Context) = synchronized(lock) {
        if (file != null) return@synchronized
        // Keep the filename so that upgrades can read and migrate v1 records in place.
        val target = AtomicFile(File(context.applicationContext.noBackupFilesDir, "local-diagnostics-v1.txt"))
        file = target
        val restored = try {
            target.openRead().use { stream ->
                val content = stream.readBytesBounded(DiagnosticCodec.MAX_SERIALIZED_CHARS)
                if (content == null) {
                    mutableStorageError.value = true
                    emptyList()
                } else DiagnosticCodec.decode(content.toString(Charsets.UTF_8))
            }
        } catch (_: FileNotFoundException) {
            emptyList()
        } catch (_: Exception) {
            mutableStorageError.value = true
            emptyList()
        }
        val earlyEntries = mutableEntries.value
        mutableEntries.value = (restored + earlyEntries).takeLast(MAX_ENTRIES)
        lastTrace = maxOf(lastTrace, restored.maxOfOrNull { it.trace ?: 0 } ?: 0)
        if (earlyEntries.isNotEmpty()) scheduleWrite()
    }

    fun nextTrace(): Int = synchronized(lock) {
        // Preserve uniqueness across relaunch and wraparound for traces still in saved history.
        if (lastTrace >= DiagnosticCodec.MAX_TRACE) lastTrace = 0
        do {
            lastTrace++
        } while (mutableEntries.value.any { it.trace == lastTrace })
        lastTrace
    }

    fun currentTrace(): Int? = activeTrace.get()

    suspend fun <T> withTrace(trace: Int = currentTrace() ?: nextTrace(), block: suspend () -> T): T =
        withContext(activeTrace.asContextElement(trace)) { block() }

    fun record(operation: DiagnosticOperation, status: DiagnosticStatus,
        durationMs: Long? = null, errorCode: Int? = null, details: Set<DiagnosticDetail> = emptySet(),
        trace: Int? = currentTrace()) = synchronized(lock) {
        val value = DiagnosticCodec.entry(System.currentTimeMillis(), operation, status, durationMs, errorCode, details, trace)
        mutableEntries.value = DiagnosticCodec.append(mutableEntries.value, value)
        scheduleWrite()
    }

    fun clear() = synchronized(diskLock) {
        synchronized(lock) {
            clearGeneration++
            dirty = false
            mutableEntries.value = emptyList()
            file?.let { target ->
                mutableStorageError.value = runCatching {
                    target.delete()
                    target.baseFile.exists()
                }.getOrDefault(true)
            }
        }
    }

    fun exportText(): String = DiagnosticCodec.export(mutableEntries.value)

    /** Called under lock. One worker coalesces bursts and encodes immutable snapshots off the UI thread. */
    private fun scheduleWrite() {
        val target = file ?: return
        dirty = true
        if (!writerRunning) {
            writerRunning = true
            writer.execute { flush(target) }
        }
    }

    private fun flush(target: AtomicFile) {
        while (true) {
            val (generation, snapshot) = synchronized(lock) {
                if (!dirty) {
                    writerRunning = false
                    return
                }
                dirty = false
                clearGeneration to mutableEntries.value
            }
            val content = DiagnosticCodec.encode(snapshot).toByteArray(Charsets.UTF_8)
            synchronized(diskLock) {
                if (generation == synchronized(lock) { clearGeneration }) {
                    var stream: java.io.FileOutputStream? = null
                    try {
                        stream = target.startWrite()
                        stream.write(content)
                        target.finishWrite(stream)
                        mutableStorageError.value = false
                    } catch (_: Exception) {
                        if (stream != null) runCatching { target.failWrite(stream) }
                        mutableStorageError.value = true
                    }
                }
            }
        }
    }

    private fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray? {
        val buffer = ByteArray(8192)
        val bytes = java.io.ByteArrayOutputStream()
        while (true) {
            val count = read(buffer)
            if (count == -1) return bytes.toByteArray()
            if (count == 0 || bytes.size() + count > limit) return null
            bytes.write(buffer, 0, count)
        }
    }
}
