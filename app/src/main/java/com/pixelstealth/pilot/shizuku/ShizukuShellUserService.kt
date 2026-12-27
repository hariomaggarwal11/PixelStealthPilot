package com.pixelstealth.pilot.shizuku

import android.content.Context
import android.os.Process
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

@Keep
class ShizukuShellUserService : IShizukuShellService.Stub {

    @Keep
    constructor() : super()

    @Keep
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : super()

    override fun destroy() {
        exitProcess(0)
    }

    override fun getUid(): Int = Process.myUid()

    override fun exec(command: String?): String {
        if (command.isNullOrBlank()) return "EXIT:0\n"
        return try {
            val pb = ProcessBuilder("sh", "-c", command)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val finished = proc.waitFor(8, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return "EXIT:124\nTIMEOUT"
            }
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }
            "EXIT:${proc.exitValue()}\n$out"
        } catch (e: Throwable) {
            "EXIT:1\n${e.message ?: "exec_error"}"
        }
    }
}
