package dev.fharamir.keepinmind

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.VideoView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory
import java.io.File
import java.io.FileOutputStream

class MainActivity : FlutterActivity() {
    private val shareChannelName = "dev.fharamir.keepinmind/share"
    private val shareStreamName = "dev.fharamir.keepinmind/share_stream"
    private val widgetChannelName = "dev.fharamir.keepinmind/widget"
    private val mediaChannelName = "dev.fharamir.keepinmind/media"

    private var initialPayload: Map<String, Any?>? = null
    private var eventSink: EventChannel.EventSink? = null

    private val reqCameraPerm = 2001
    private val reqAudioPerm = 2002
    private val reqImageCapture = 2003

    private var pendingMediaResult: MethodChannel.Result? = null
    private var currentPhotoFile: File? = null
    private var mediaRecorder: MediaRecorder? = null
    private var currentAudioFile: File? = null
    private var mediaPlayer: MediaPlayer? = null
    private var currentPlayingPath: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            initialPayload = extractPayloadFromIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) {
            return
        }

        val payload = extractPayloadFromIntent(intent)
        if (payload != null) {
            eventSink?.success(payload)
        }
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, shareChannelName)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "getInitialSharedPayload" -> {
                        val payload = initialPayload
                        initialPayload = null
                        result.success(payload)
                    }
                    "shareBackupFile" -> {
                        val filePath = call.argument<String>("filePath")
                        val subject = call.argument<String>("subject") ?: "Keep in Mind Backup"
                        val chooserTitle = call.argument<String>("chooserTitle") ?: subject
                        handleShareBackupFile(filePath, subject, chooserTitle, result)
                    }
                    else -> result.notImplemented()
                }
            }

        EventChannel(flutterEngine.dartExecutor.binaryMessenger, shareStreamName)
            .setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    eventSink = events
                }

                override fun onCancel(arguments: Any?) {
                    eventSink = null
                }
            })

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, widgetChannelName)
            .setMethodCallHandler { call, result ->
                if (call.method == "updateWidget") {
                    val json = call.argument<String>("payloadJson")
                    val prefs = getSharedPreferences(
                        KeepInMindWidgetProvider.PREFS_NAME,
                        Context.MODE_PRIVATE
                    )
                    prefs.edit().putString(KeepInMindWidgetProvider.KEY_PAYLOAD, json).apply()
                    KeepInMindWidgetProvider.updateAllWidgets(applicationContext)
                    result.success(true)
                } else {
                    result.notImplemented()
                }
            }

        MethodChannel(flutterEngine.dartExecutor.binaryMessenger, mediaChannelName)
            .setMethodCallHandler { call, result ->
                when (call.method) {
                    "capturePhoto" -> handleCapturePhoto(result)
                    "startAudioRecording" -> handleStartAudioRecording(result)
                    "stopAudioRecording" -> handleStopAudioRecording(result)
                    "closeToHomeScreen" -> {
                        moveTaskToBack(true)
                        result.success(true)
                    }
                    "audioPlay" -> {
                        val path = call.argument<String>("filePath")
                        handleAudioPlay(path, result)
                    }
                    "audioPause" -> {
                        try {
                            if (mediaPlayer?.isPlaying == true) {
                                mediaPlayer?.pause()
                            }
                            result.success(true)
                        } catch (e: Exception) {
                            result.error("AUDIO_PAUSE_ERR", e.message, null)
                        }
                    }
                    "audioStop" -> {
                        stopAndReleasePlayer()
                        result.success(true)
                    }
                    "audioSeek" -> {
                        val positionMs = call.argument<Int>("positionMs") ?: 0
                        try {
                            mediaPlayer?.seekTo(positionMs)
                            result.success(true)
                        } catch (e: Exception) {
                            result.error("AUDIO_SEEK_ERR", e.message, null)
                        }
                    }
                    "audioGetStatus" -> {
                        try {
                            val mp = mediaPlayer
                            if (mp != null) {
                                result.success(
                                    mapOf(
                                        "isPlaying" to mp.isPlaying,
                                        "positionMs" to mp.currentPosition,
                                        "durationMs" to mp.duration.coerceAtLeast(0)
                                    )
                                )
                            } else {
                                result.success(
                                    mapOf(
                                        "isPlaying" to false,
                                        "positionMs" to 0,
                                        "durationMs" to 0
                                    )
                                )
                            }
                        } catch (_: Exception) {
                            result.success(
                                mapOf(
                                    "isPlaying" to false,
                                    "positionMs" to 0,
                                    "durationMs" to 0
                                )
                            )
                        }
                    }
                    else -> result.notImplemented()
                }
            }

        flutterEngine
            .platformViewsController
            .registry
            .registerViewFactory(
                "keep_in_mind_video_view",
                LocalVideoViewFactory()
            )
    }

    private fun handleShareBackupFile(
        filePath: String?,
        subject: String,
        chooserTitle: String,
        result: MethodChannel.Result
    ) {
        if (filePath.isNullOrEmpty()) {
            result.error("INVALID_PATH", "Backup file path is empty", null)
            return
        }
        try {
            val file = File(filePath)
            if (!file.exists()) {
                result.error("FILE_NOT_FOUND", "Backup file does not exist", null)
                return
            }
            val uri = FileProvider.getUriForFile(
                this,
                "${packageName}.fileprovider",
                file
            )
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, subject)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(sendIntent, chooserTitle).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    putExtra(
                        Intent.EXTRA_EXCLUDE_COMPONENTS,
                        arrayOf(ComponentName(this@MainActivity, ShareReceiverActivity::class.java))
                    )
                }
            }
            startActivity(chooser)
            result.success(true)
        } catch (e: Exception) {
            result.error("SHARE_ERROR", e.message, null)
        }
    }

    private fun handleAudioPlay(filePath: String?, result: MethodChannel.Result) {
        if (filePath.isNullOrEmpty()) {
            result.error("INVALID_PATH", "Percorso audio vuoto", null)
            return
        }
        try {
            if (mediaPlayer != null && currentPlayingPath == filePath) {
                mediaPlayer?.start()
                result.success(
                    mapOf(
                        "isPlaying" to true,
                        "positionMs" to (mediaPlayer?.currentPosition ?: 0),
                        "durationMs" to (mediaPlayer?.duration ?: 0)
                    )
                )
                return
            }
            stopAndReleasePlayer()
            val mp = MediaPlayer()
            mp.setDataSource(filePath)
            mp.prepare()
            mp.start()
            mp.setOnCompletionListener {
                it.seekTo(0)
            }
            mediaPlayer = mp
            currentPlayingPath = filePath
            result.success(
                mapOf(
                    "isPlaying" to true,
                    "positionMs" to mp.currentPosition,
                    "durationMs" to mp.duration.coerceAtLeast(0)
                )
            )
        } catch (e: Exception) {
            stopAndReleasePlayer()
            result.error("AUDIO_PLAY_ERR", e.message, null)
        }
    }

    private fun stopAndReleasePlayer() {
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
        currentPlayingPath = null
    }

    private fun handleCapturePhoto(result: MethodChannel.Result) {
        pendingMediaResult?.error("CANCELLED", "Operazione annullata", null)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingMediaResult = result
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.CAMERA),
                reqCameraPerm
            )
            return
        }
        launchCameraIntent(result)
    }

    private fun launchCameraIntent(result: MethodChannel.Result) {
        try {
            pendingMediaResult = result
            val attachmentsDir = File(filesDir, "keep_in_mind_attachments")
            if (!attachmentsDir.exists()) attachmentsDir.mkdirs()
            val fileName = "foto_${System.currentTimeMillis()}.jpg"
            val photoFile = File(attachmentsDir, fileName)
            currentPhotoFile = photoFile
            val photoUri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", photoFile)

            val takePictureIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, photoUri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivityForResult(takePictureIntent, reqImageCapture)
        } catch (e: Exception) {
            pendingMediaResult = null
            result.error("CAMERA_ERROR", e.message, null)
        }
    }

    private fun handleStartAudioRecording(result: MethodChannel.Result) {
        pendingMediaResult?.error("CANCELLED", "Operazione annullata", null)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingMediaResult = result
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.RECORD_AUDIO),
                reqAudioPerm
            )
            return
        }
        startRecorderNow(result)
    }

    private fun startRecorderNow(result: MethodChannel.Result) {
        try {
            stopAndReleaseRecorder()
            val attachmentsDir = File(filesDir, "keep_in_mind_attachments")
            if (!attachmentsDir.exists()) {
                attachmentsDir.mkdirs()
            }
            val outFile = File(attachmentsDir, "audio_${System.currentTimeMillis()}.m4a")
            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioSamplingRate(44100)
            recorder.setAudioEncodingBitRate(96000)
            recorder.setOutputFile(outFile.absolutePath)

            val prefs = getSharedPreferences("FlutterSharedPreferences", Context.MODE_PRIVATE)
            val maxSeconds = try {
                prefs.getLong("flutter.kim_max_audio_seconds_v1", 300L).toInt()
            } catch (_: Exception) {
                try { prefs.getInt("flutter.kim_max_audio_seconds_v1", 300) } catch (_: Exception) { 300 }
            }
            if (maxSeconds > 0) {
                // Add a 2-second safety buffer so Dart's timer can stop recording cleanly first
                recorder.setMaxDuration((maxSeconds + 2) * 1000)
                recorder.setOnInfoListener { _, what, _ ->
                    if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                        try {
                            mediaRecorder?.stop()
                        } catch (_: Exception) {
                        }
                        stopAndReleaseRecorder()
                    }
                }
            }

            recorder.prepare()
            recorder.start()

            mediaRecorder = recorder
            currentAudioFile = outFile
            result.success(true)
        } catch (e: Exception) {
            stopAndReleaseRecorder()
            result.error("AUDIO_ERROR", e.message, null)
        }
    }

    private fun handleStopAudioRecording(result: MethodChannel.Result) {
        val outFile = currentAudioFile
        try {
            mediaRecorder?.stop()
        } catch (_: Exception) {
        } finally {
            stopAndReleaseRecorder()
        }

        if (outFile != null && outFile.exists()) {
            result.success(
                mapOf(
                    "filePath" to outFile.absolutePath,
                    "fileName" to outFile.name,
                    "mimeType" to "audio/mp4",
                    "fileSizeBytes" to outFile.length()
                )
            )
        } else {
            result.error("NO_AUDIO_FILE", "Nessun file audio registrato", null)
        }
    }

    private fun stopAndReleaseRecorder() {
        try {
            mediaRecorder?.release()
        } catch (_: Exception) {
        }
        mediaRecorder = null
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (requestCode == reqCameraPerm) {
            val res = pendingMediaResult ?: return
            pendingMediaResult = null
            if (granted) {
                launchCameraIntent(res)
            } else {
                res.error("PERMISSION_DENIED", "Permesso fotocamera negato", null)
            }
        } else if (requestCode == reqAudioPerm) {
            val res = pendingMediaResult ?: return
            pendingMediaResult = null
            if (granted) {
                startRecorderNow(res)
            } else {
                res.error("PERMISSION_DENIED", "Permesso microfono negato", null)
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqImageCapture) {
            val res = pendingMediaResult ?: return
            pendingMediaResult = null
            if (resultCode == Activity.RESULT_OK) {
                val photoFile = currentPhotoFile
                if (photoFile != null && photoFile.exists() && photoFile.length() > 0) {
                    res.success(
                        mapOf(
                            "filePath" to photoFile.absolutePath,
                            "fileName" to photoFile.name,
                            "mimeType" to "image/jpeg",
                            "fileSizeBytes" to photoFile.length()
                        )
                    )
                    currentPhotoFile = null
                    return
                }

                // Fallback: thumbnail from Intent data if camera didn't write to EXTRA_OUTPUT
                val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    data?.extras?.getParcelable("data", Bitmap::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    data?.extras?.getParcelable("data") as? Bitmap
                }
                if (bitmap != null) {
                    try {
                        val attachmentsDir = File(filesDir, "keep_in_mind_attachments")
                        if (!attachmentsDir.exists()) attachmentsDir.mkdirs()
                        val fileName = "foto_${System.currentTimeMillis()}.jpg"
                        val destFile = File(attachmentsDir, fileName)
                        FileOutputStream(destFile).use { out ->
                            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                        }
                        res.success(
                            mapOf(
                                "filePath" to destFile.absolutePath,
                                "fileName" to fileName,
                                "mimeType" to "image/jpeg",
                                "fileSizeBytes" to destFile.length()
                            )
                        )
                    } catch (e: Exception) {
                        res.error("SAVE_ERROR", e.message, null)
                    }
                } else {
                    res.success(null)
                }
            } else {
                currentPhotoFile?.delete()
                currentPhotoFile = null
                res.success(null)
            }
        }
    }

    private fun extractPayloadFromIntent(intent: Intent?): Map<String, Any?>? {
        if (intent == null) return null
        val action = intent.action ?: return null

        if (action == KeepInMindWidgetProvider.ACTION_QUICK_ADD) {
            return mapOf("quickAdd" to true, "source" to "Widget Home")
        }

        if (action == KeepInMindWidgetProvider.ACTION_OPEN_ITEM) {
            val itemId = intent.getStringExtra(KeepInMindWidgetProvider.EXTRA_ITEM_ID)
            if (!itemId.isNullOrEmpty()) {
                return mapOf("openItemId" to itemId, "source" to "Widget Home")
            }
        }

        return null
    }

    override fun onDestroy() {
        stopAndReleasePlayer()
        stopAndReleaseRecorder()
        super.onDestroy()
    }
}

class LocalVideoViewFactory : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
    override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
        @Suppress("UNCHECKED_CAST")
        val creationParams = args as? Map<String, Any?>
        val filePath = creationParams?.get("filePath") as? String ?: ""
        return LocalVideoPlatformView(context, filePath)
    }
}

class LocalVideoPlatformView(context: Context, filePath: String) : PlatformView {
    private val container = FrameLayout(context)
    private val videoView = VideoView(context)
    private var mediaController: MediaController? = null

    init {
        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        )
        videoView.layoutParams = params
        container.addView(videoView)

        if (filePath.isNotEmpty()) {
            try {
                val controller = MediaController(context)
                controller.setAnchorView(videoView)
                mediaController = controller
                videoView.setMediaController(controller)
                videoView.setVideoURI(Uri.fromFile(File(filePath)))
                videoView.setOnPreparedListener { mp ->
                    mp.isLooping = false
                    videoView.seekTo(1)
                }
            } catch (_: Exception) {
            }
        }
    }

    override fun getView(): View = container

    override fun dispose() {
        try {
            mediaController?.hide()
            videoView.setMediaController(null)
            videoView.stopPlayback()
        } catch (_: Exception) {
        }
    }
}


