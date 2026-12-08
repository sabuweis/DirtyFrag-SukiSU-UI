package com.sukisu.nova.dirtyfrag

import android.content.Context
import com.li.CoreSU.ExploitRunner
import com.li.CoreSU.IReporter
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Bridge between the Compose home screen and DirtyFrag's [ExploitRunner].
 *
 * The runner is a blocking Java method that writes progress through an
 * [IReporter], so this holds the output as state and drives the call from IO.
 * The exit codes are the ones [ExploitRunner.run] already documents:
 * 0 success, 2 refused before the payload started, everything else is the
 * dfroot binary's own exit status.
 */
object DirtyFragController {

    enum class Phase { Idle, Running, Success, Failed, Refused }

    /** Trace file in the device-protected store; survives a kernel panic. */
    const val LOG_FILE = "last_run.log"

    /**
     * The run before last. A failed run can reboot the device, and the user can
     * only reopen the dialog by starting another run - which truncates [LOG_FILE].
     * Rotating one generation back keeps the crashed run readable.
     */
    const val PREV_LOG_FILE = "prev_run.log"

    data class RunOutcome(val code: Int, val message: String?)

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    private val _phase = MutableStateFlow(Phase.Idle)
    val phase: StateFlow<Phase> = _phase.asStateFlow()

    private val _outcome = MutableStateFlow<RunOutcome?>(null)
    val outcome: StateFlow<RunOutcome?> = _outcome.asStateFlow()

    private var job: Job? = null

    fun isRunning(): Boolean = _phase.value == Phase.Running

    fun clearLog() {
        _log.value = emptyList()
        _outcome.value = null
        if (_phase.value != Phase.Running) _phase.value = Phase.Idle
    }

    /** Write and force the bytes onto the physical device before returning.
     *
     *  A failed run reboots the machine while the exploit sits inside init, so
     *  anything left in the page cache is lost: the file keeps its new length
     *  from the metadata update but its data area reads back as zeros. flush()
     *  only reaches the kernel; fd.sync() is what actually commits it, which is
     *  the difference between a trace we can read after the reboot and an empty
     *  file full of 0x00. */
    private fun hardWrite(file: File?, text: String, append: Boolean) {
        if (file == null) return
        runCatching {
            FileOutputStream(file, append).use { out ->
                out.write(text.toByteArray())
                out.flush()
                out.fd.sync()
            }
        }
    }

    /**
     * Runs the payload. No-op while a run is already in flight; the kernel
     * write primitive is not something to fire twice concurrently.
     */
    fun run(context: Context, scope: CoroutineScope) {
        if (isRunning()) return

        // bootstrap.c reads its preferences straight out of the device-protected
        // store (/data/user_de/0/<applicationId>/shared_prefs/dfroot.xml), so the
        // context handed to ExploitRunner must be the DE one or the payload sees
        // an empty su_manager and refuses to start.
        val deContext = context.applicationContext.createDeviceProtectedStorageContext()
        _log.value = emptyList()
        _outcome.value = null
        _phase.value = Phase.Running

        job = scope.launch(Dispatchers.IO) {
            // A failed run can take the whole machine down with it (the shellcode
            // executes inside init), so the trace must reach disk as it is
            // produced - anything only in memory is gone once the device reboots.
            val logFile = File(deContext.filesDir, LOG_FILE)
            // Mirror into the app's external media dir: the private dirs are
            // 0700, so a failed run could not be inspected by anything except the
            // app itself; getExternalMediaDirs needs no permission.
            val mirrorFile = runCatching {
                context.getExternalMediaDirs()?.firstOrNull()?.let {
                    it.mkdirs()
                    File(it, LOG_FILE)
                }
            }.getOrNull()
            runCatching {
                // Rotate before truncating: the previous run may be the one that
                // rebooted the device, and it is the only evidence of why.
                val prevFile = File(deContext.filesDir, PREV_LOG_FILE)
                if (logFile.exists() && logFile.length() > 0L) {
                    logFile.copyTo(prevFile, overwrite = true)
                }
                // First line is written before anything else can block: if the
                // trace ends here, the run never reached ExploitRunner, which is
                // a completely different failure from the exploit dying inside
                // init.
                val banner = "=== dfroot run start " + System.currentTimeMillis() + " ===\n"
                hardWrite(logFile, banner, append = false)
                hardWrite(mirrorFile, banner, append = false)
            }

            val reporter = IReporter { msg ->
                hardWrite(logFile, msg, append = true)
                hardWrite(mirrorFile, msg, append = true)
                // The runner emits fragments without trailing newlines in some
                // paths; split so each reported chunk becomes its own line.
                val parts = msg.split('\n')
                _log.update { current ->
                    val next = current.toMutableList()
                    for ((index, part) in parts.withIndex()) {
                        val isLast = index == parts.lastIndex
                        if (part.isEmpty() && !isLast) continue
                        next.add(part)
                    }
                    next
                }
            }

            // Crash-surviving markers written by the shellcode. /dev is tmpfs
            // and a panic wipes it before this process can read anything, so
            // progress is mirrored into the app's own device-protected dir.
            runCatching {
                val survivors = listOf(
                    File(deContext.filesDir.parentFile, "dfi_pre") to
                        "insmod: reached execve (clone+attr/exec ok)",
                    File(deContext.filesDir.parentFile, "dfi_fail") to
                        "insmod: ERROR - execve failed",
                )
                for ((f, desc) in survivors) {
                    if (!f.exists()) continue
                    val raw = runCatching { f.readBytes() }.getOrNull()
                    val errnoTxt = if (raw != null && raw.size >= 8) {
                        var v = 0L
                        for (i in 0 until 8) v = v or ((raw[i].toLong() and 0xFF) shl (8 * i))
                        " errno=" + (-v)
                    } else ""
                    reporter.report("prev: " + desc + errnoTxt + "\n")
                    f.delete()
                }
            }

            val code: Int = try {
                // bootstrap.c reads soft_reboot directly; mirror the persisted
                // auto choice into the key it actually reads.
                DirtyFragSettings.mirrorSoftReboot(deContext)
                ExploitRunner.run(deContext, reporter)
            } catch (t: Throwable) {
                reporter.report("run failed: ${t.javaClass.simpleName}: ${t.message}\n")
                -1
            }

            val message = when (code) {
                0 -> null
                2 -> "payload refused to start"
                -1 -> "unexpected failure"
                else -> "dfroot exited with $code"
            }
            _outcome.value = RunOutcome(code, message)
            _phase.value = when (code) {
                0 -> Phase.Success
                2 -> Phase.Refused
                else -> Phase.Failed
            }
            job = null
        }
    }

    /** Cancels the pending coroutine; the native process keeps its own lifetime. */
    fun cancel() {
        job?.cancel()
        job = null
        if (_phase.value == Phase.Running) _phase.value = Phase.Failed
    }
}
