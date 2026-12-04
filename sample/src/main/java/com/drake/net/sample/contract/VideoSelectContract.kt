package com.drake.net.sample.contract

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.result.contract.ActivityResultContract

class VideoSelectContract : ActivityResultContract<Unit?, VideoSelectContract.VideoSelectResult>() {

    override fun createIntent(context: Context, input: Unit?): Intent {
        val intent = Intent(Intent.ACTION_PICK)
        intent.setDataAndType(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video/*")
        return intent
    }

    class VideoSelectResult(val code: Int, val uri: Uri?)

    override fun parseResult(resultCode: Int, intent: Intent?): VideoSelectResult {
        return VideoSelectResult(resultCode, intent?.data)
    }
}