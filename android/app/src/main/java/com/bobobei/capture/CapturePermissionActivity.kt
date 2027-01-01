// BoboBei Console · Android 声控实现署名：epiphanyovo-1
// 签名清单见 assets/audio/provenance.json
// SPDX-License-Identifier: MIT
package com.bobobei.capture

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.ContextCompat

/**
 * 透明中转 Activity：向系统申请一次 MediaProjection 授权（每次采集都要重新授权），
 * 拿到 resultCode / data 后启动前台采集服务，然后立刻结束自己。
 */
class CapturePermissionActivity : Activity() {

    companion object {
        const val EXTRA_MODE = "mode"
        private const val REQUEST_PROJECTION = 2001
    }

    private var asked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            finish()
            return
        }
        val mode = intent.getStringExtra(EXTRA_MODE) ?: CaptureMode.SYSTEM.name
        if (mode != CaptureMode.SYSTEM.name) {
            finish()
            return
        }
        askProjection()
    }

    private fun askProjection() {
        if (asked) return
        asked = true
        try {
            val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(mgr.createScreenCaptureIntent(), REQUEST_PROJECTION)
        } catch (e: Exception) {
            Toast.makeText(this, "无法申请系统音频采集授权：${e.message}", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PROJECTION) return
        if (resultCode == RESULT_OK && data != null) {
            val service = Intent(this, AudioCaptureService::class.java)
                .setAction(AudioCaptureService.ACTION_START_SYSTEM)
                .putExtra(AudioCaptureService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(AudioCaptureService.EXTRA_RESULT_DATA, data)
            try {
                ContextCompat.startForegroundService(this, service)
            } catch (e: Exception) {
                Toast.makeText(this, "无法启动采集服务：${e.message}", Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, "已取消系统音频采集授权", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
