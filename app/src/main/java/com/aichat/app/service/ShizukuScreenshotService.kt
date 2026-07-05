package com.aichat.app.service

import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

class ShizukuScreenshotService : IShizukuScreenshotService.Stub() {
    override fun takeScreenshot(): ByteArray {
        val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", "screencap -p"))
        val bytes = process.inputStream.use { input ->
            ByteArrayOutputStream().use { output ->
                input.copyTo(output)
                output.toByteArray()
            }
        }
        val finished = process.waitFor(5, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            throw IllegalStateException("Shizuku screenshot timed out")
        }
        if (process.exitValue() != 0 || bytes.isEmpty()) {
            throw IllegalStateException("Shizuku screenshot failed")
        }
        return bytes
    }
}
