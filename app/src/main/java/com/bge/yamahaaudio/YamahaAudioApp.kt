package com.bge.yamahaaudio

import android.app.Application
import com.bge.yamahaaudio.data.AppLog

class YamahaAudioApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
    }
}
