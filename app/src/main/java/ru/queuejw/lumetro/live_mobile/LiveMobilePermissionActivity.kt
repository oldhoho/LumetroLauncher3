package ru.queuejw.lumetro.live_mobile

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle

/** 按需请求一次屏幕共享授权；平时不挂 capture surface（与 a13n-go 一致）。 */
class LiveMobilePermissionActivity : Activity() {
    companion object {
        private const val REQUEST = 2027
        fun hasProjection(): Boolean = LiveMobileController.peek()?.hasProjection() == true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) { finish(); return }
        try {
            startActivityForResult(manager.createScreenCaptureIntent(), REQUEST)
        } catch (_: Exception) {
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST) {
            if (resultCode == RESULT_OK && data != null) {
                val manager = getSystemService(MediaProjectionManager::class.java)
                val projection = manager?.getMediaProjection(resultCode, data)
                if (projection != null) {
                    LiveMobileController.get(this).attachProjection(projection)
                }
            }
        }
        finish()
    }
}
