package ru.queuejw.lumetro.components.core.ai

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger

/**
 * v8.59: 询问悬浮窗语音输入专用的瞬时透明权限申请页。
 *
 * 悬浮窗是 TYPE_APPLICATION_OVERLAY，无法直接弹运行时权限框；用户主动点
 * 🎤 时才拉起本页，系统授权结果回调 PendingStickyBar 后立刻 finish，
 * 不进入最近任务、不改动启动/权限引导流程、零 token。
 */
class VoicePermissionActivity : Activity() {
    companion object {
        private const val REQ_RECORD_AUDIO = 8301
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            PendingStickyBar.onVoicePermissionResult(true)
            if (intent.getBooleanExtra("auto_start_live", false)) VoiceLiveService.start(this)
            if (intent.getBooleanExtra("auto_start_selftest", false)) VoiceSelfTest.run(this)
            finish()
            return
        }
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityCompat.requestPermissions(
            this, perms.toTypedArray(), REQ_RECORD_AUDIO
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = requestCode == REQ_RECORD_AUDIO &&
            grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        PendingStickyBar.onVoicePermissionResult(granted)
        if (granted && intent.getBooleanExtra("auto_start_live", false)) VoiceLiveService.start(this)
        if (granted && intent.getBooleanExtra("auto_start_selftest", false)) VoiceSelfTest.run(this)
        if (!granted && intent.getBooleanExtra("auto_start_selftest", false)) {
            ExternalLogger.log("VoiceSelfTest", "permission denied", force = true)
        }
        finish()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        finish()
    }
}
