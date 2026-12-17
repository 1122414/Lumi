package com.lumi.camera

import android.app.Application
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import com.lumi.camera.camera.CapturePipeline
import com.lumi.camera.camera.CaptureQueueState
import java.util.concurrent.Executors
import com.lumi.camera.observability.LumiCrashGuard
import com.lumi.camera.observability.LumiTelemetry

class LumiApplication : Application() {
    internal val jpegCopyExecutor = Executors.newSingleThreadExecutor { Thread(it, "LumiJpegCopy") }
    internal val galleryChange = MutableLiveData<android.net.Uri>()
    internal val saveQueueState = MutableLiveData(CaptureQueueState())
    internal val capturePipeline by lazy {
        CapturePipeline(callbackExecutor = ContextCompat.getMainExecutor(this),
            onStateChanged = { saveQueueState.value = it },
            onError = { Log.e("LumiCamera", "Post-capture processing failed", it) })
    }

    override fun onCreate() {
        super.onCreate()
        LumiTelemetry.markProcessStart()
        LumiCrashGuard.install(this)
    }
}
