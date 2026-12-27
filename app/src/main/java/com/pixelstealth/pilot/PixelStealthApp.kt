package com.pixelstealth.pilot

import android.app.Application
import android.webkit.WebView
import rikka.shizuku.ShizukuProvider

class PixelStealthApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val proc = getProcessName() ?: return
        val colonIdx = proc.indexOf(':')
        if (colonIdx > 0 && colonIdx < proc.length - 1) {
            val suffix = proc.substring(colonIdx + 1).replace(Regex("[^a-zA-Z0-9_]"), "_")
            runCatching { WebView.setDataDirectorySuffix("psp_$suffix") }
        } else {
            runCatching { ShizukuProvider.enableMultiProcessSupport(false) }
        }
    }
}
