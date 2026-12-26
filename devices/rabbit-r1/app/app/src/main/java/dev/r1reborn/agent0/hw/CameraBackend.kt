package dev.r1reborn.agent0.hw

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.arch.core.util.Function
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.video.impl.VideoCaptureConfig
import androidx.camera.video.internal.encoder.InvalidConfigException
import androidx.camera.video.internal.encoder.VideoEncoderConfig
import androidx.camera.video.internal.encoder.VideoEncoderInfo
import androidx.camera.video.internal.encoder.VideoEncoderInfoImpl
import androidx.camera.video.internal.workaround.VideoEncoderInfoWrapper
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import dev.r1reborn.agent0.R
import dev.r1reborn.agent0.core.Finder
import java.io.File
import java.io.FileOutputStream
import androidx.camera.core.Camera as XCamera
import androidx.camera.video.Recorder as XRecorder

/** What the camera is bound for. */
enum class CameraMode { PHOTO, VIDEO, STILL_NO_PREVIEW }

/** The one physical camera (always reported as facing back), whichever way the arm points. */
interface CameraBackend {
    interface Listener {
        /** Ready to shoot, or an error text while it recovers. */
        fun onCameraState(ready: Boolean, error: String?)
    }

    interface VideoListener {
        fun onVideoStarted()
        fun onVideoProgress(ms: Long)

        /** [sourceLost]: the camera dropped out mid-part; the file holds what came before. */
        fun onVideoFinished(file: File, durationMs: Long, ok: Boolean, sourceLost: Boolean, error: String?)
    }

    val ready: Boolean

    /** "1080p" or "720p" once video is bound. */
    val videoLabel: String

    /**
     * What a photo or clip will be, upright (width x height), as the camera chose it once bound:
     * the finder takes its shape from this and shows it ("3:4 · 1080×1440"). Null until known.
     */
    val pictureSize: Pair<Int, Int>?

    fun bind(owner: LifecycleOwner, preview: PreviewView?, mode: CameraMode, lens: Lens, listener: Listener)

    fun unbind()

    /** Sets output orientation for [lens]: facing the user, the image is turned by 180 degrees. */
    fun setLens(lens: Lens)

    fun takePhoto(file: File, done: (ok: Boolean, error: String?) -> Unit)

    fun startVideo(file: File, maxMs: Long, withAudio: Boolean, listener: VideoListener): Boolean

    fun stopVideo()
}

/** Orientation rule shared by photos and videos. */
object LensRotation {
    /** Target rotation for CameraX: the self-facing arm adds 180 degrees to the display rotation. */
    fun targetRotation(displayRotation: Int, lens: Lens): Int =
        if (lens == Lens.SELF) (displayRotation + 2) % 4 else displayRotation

    /** The live preview's turn: facing the user the sensor image is upside down. */
    fun previewDegrees(lens: Lens): Float = if (lens == Lens.SELF) 180f else 0f

    /**
     * The live preview's horizontal scale: -1 facing the user, so the preview looks like a mirror
     * (as phones do). Preview only: photos, clips and key frames are not mirrored, so text in them
     * stays readable.
     */
    fun previewScaleX(lens: Lens): Float = if (lens == Lens.SELF) -1f else 1f
}

/**
 * CameraX. Handles the two R1 camera quirks: the first open after boot can fail, and the stream
 * can drop mid-session. Both are met by rebinding after a short wait.
 *
 * 0.4.0: everything is 4:3 from the full sensor (spec 0.4.0 section 4): photos at the largest 4:3
 * size, clips asked for as 4:3 at 1080 lines (1440×1080, upright 1080×1440), and the preview in the
 * same shape, so the finder shows exactly what is recorded. If the camera has no 4:3 clip size it
 * falls back to 16:9 and the preview follows, so nothing is shown that is not recorded. The sizes
 * really chosen are logged and reported ([pictureSize]); nothing is assumed.
 */
class CameraXBackend(private val context: Context, private val use720p: () -> Boolean) : CameraBackend {
    private val main = Handler(Looper.getMainLooper())
    private var provider: ProcessCameraProvider? = null
    private var owner: LifecycleOwner? = null
    private var previewView: PreviewView? = null
    private var mode = CameraMode.PHOTO
    private var lens = Lens.OUT
    private var listener: CameraBackend.Listener? = null
    private var camera: XCamera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<XRecorder>? = null
    private var recording: Recording? = null
    private var rebindTries = 0
    private var bound = false

    override var ready = false
        private set

    override var videoLabel = "1080p"
        private set

    override var pictureSize: Pair<Int, Int>? = null
        private set

    /** The shape asked for; a clip size of another shape (no 4:3 one) switches it once to 16:9. */
    private var aspect = AspectRatio.RATIO_4_3

    override fun bind(owner: LifecycleOwner, preview: PreviewView?, mode: CameraMode, lens: Lens, listener: CameraBackend.Listener) {
        this.owner = owner
        this.previewView = preview
        this.mode = mode
        this.lens = lens
        this.listener = listener
        this.bound = true
        rebindTries = 0
        aspect = AspectRatio.RATIO_4_3
        pictureSize = null
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                provider = future.get()
                bindUseCases()
            } catch (e: Exception) {
                Log.w(TAG, "camera provider", e)
                retry(context.getString(R.string.cam_unavailable))
            }
        }, context.mainExecutor)
    }

    override fun unbind() {
        bound = false
        main.removeCallbacksAndMessages(null)
        stopVideo()
        runCatching { provider?.unbindAll() }
        camera = null
        imageCapture = null
        videoCapture = null
        ready = false
        owner = null
        previewView = null
        listener = null
    }

    private fun bindUseCases() {
        val p = provider ?: return
        val o = owner ?: return
        if (!bound) return
        p.unbindAll()
        ready = false
        val rotation = rotation()
        val cases = mutableListOf<UseCase>()
        val shape = ResolutionSelector.Builder()
            .setAspectRatioStrategy(if (aspect == AspectRatio.RATIO_4_3) AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY else AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .build()
        var preview: Preview? = null
        previewView?.let { pv ->
            preview = Preview.Builder().setResolutionSelector(shape).build().also { it.setSurfaceProvider(pv.surfaceProvider) }
            cases += preview!!
        }
        imageCapture = null
        videoCapture = null
        when (mode) {
            CameraMode.PHOTO, CameraMode.STILL_NO_PREVIEW -> {
                imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setJpegQuality(92)
                    .setTargetRotation(rotation)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                            .build(),
                    )
                    .build()
                cases += imageCapture!!
            }
            CameraMode.VIDEO -> {
                val selector = if (use720p()) {
                    QualitySelector.from(Quality.HD, FallbackStrategy.lowerQualityThan(Quality.HD))
                } else {
                    QualitySelector.fromOrderedList(listOf(Quality.FHD, Quality.HD), FallbackStrategy.lowerQualityThan(Quality.HD))
                }
                val recorder = XRecorder.Builder()
                    .setQualitySelector(selector)
                    .setAspectRatio(aspect)
                    .setTargetVideoEncodingBitRate(VIDEO_BITRATE)
                    .build()
                videoCapture = VideoCapture.Builder(recorder)
                    .setTargetFrameRate(Range(VIDEO_FPS, VIDEO_FPS))
                    .setTargetRotation(rotation)
                    .also { allowFullHeight(it) }
                    .build()
                cases += videoCapture!!
            }
        }
        try {
            if (!p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                retry(context.getString(R.string.cam_not_found))
                return
            }
            val cam = p.bindToLifecycle(o, CameraSelector.DEFAULT_BACK_CAMERA, *cases.toTypedArray())
            camera = cam
            if (mode == CameraMode.VIDEO) videoLabel = labelFor(cam)
            if (!readSizes(cam, preview)) return
            cam.cameraInfo.cameraState.observe(o) { st -> onState(st) }
        } catch (e: Exception) {
            Log.w(TAG, "bind failed", e)
            retry(context.getString(R.string.cam_open_retry))
        }
    }

    /**
     * Reads the sizes the camera chose and logs them. A clip that is not 4:3 (no such size) turns
     * the preview to its shape with one more bind; returns false while that bind is under way.
     */
    @SuppressLint("RestrictedApi") // VideoCapture has no public ResolutionInfo; this is the size bound to its surface
    private fun readSizes(cam: XCamera, preview: Preview?): Boolean {
        val pv = preview?.resolutionInfo?.let { it.resolution.width to it.resolution.height }
        val size = when (mode) {
            CameraMode.VIDEO -> videoCapture?.attachedSurfaceResolution?.let {
                // The clip is written as the sensor gives it and turned by a rotation tag.
                val deg = cam.cameraInfo.getSensorRotationDegrees(videoCapture?.targetRotation ?: Surface.ROTATION_0)
                Finder.upright(it.width, it.height, deg)
            }
            else -> imageCapture?.resolutionInfo?.let { Finder.upright(it.resolution.width, it.resolution.height, it.rotationDegrees) }
        }
        pictureSize = size
        Log.i(TAG, "camera sizes ($mode, ${if (aspect == AspectRatio.RATIO_4_3) "4:3" else "16:9"}): preview ${pv?.first}x${pv?.second}, ${if (mode == CameraMode.VIDEO) "clip" else "photo"} ${size?.first}x${size?.second}")
        if (mode == CameraMode.VIDEO && aspect == AspectRatio.RATIO_4_3 && size != null && Finder.shape(size.first, size.second) != "3:4") {
            Log.w(TAG, "no 4:3 clip size: falling back to 16:9, the preview follows")
            aspect = AspectRatio.RATIO_16_9
            main.post { bindUseCases() }
            return false
        }
        return true
    }

    /**
     * The R1's H.264 encoder says sizes must be multiples of 16, so CameraX drops 1440x1080 and
     * would film 4:3 at 960x720. The encoder does take 1080 lines (1920x1080 always worked, and
     * 1440x1080 was tried on the device): this names 1440x1080 as a size that works, the way
     * CameraX itself does for 1920x1080. Without an encoder to ask, CameraX's own choice stays.
     */
    @SuppressLint("RestrictedApi") // the finder has no public setter
    private fun allowFullHeight(b: VideoCapture.Builder<XRecorder>) {
        val finder = Function<VideoEncoderConfig, VideoEncoderInfo?> { cfg ->
            try {
                VideoEncoderInfoWrapper.from(VideoEncoderInfoImpl.from(cfg), CLIP_4_3)
            } catch (e: InvalidConfigException) {
                Log.w(TAG, "no encoder to ask about clip sizes", e)
                null
            }
        }
        b.mutableConfig.insertOption(VideoCaptureConfig.OPTION_VIDEO_ENCODER_INFO_FINDER, finder)
    }

    private fun labelFor(cam: XCamera): String {
        // Which quality the selector will land on: the first one this camera supports.
        val caps = androidx.camera.video.Recorder.getVideoCapabilities(cam.cameraInfo)
        val supported = caps.getSupportedQualities(androidx.camera.core.DynamicRange.SDR)
        return when {
            !use720p() && Quality.FHD in supported -> "1080p"
            Quality.HD in supported -> "720p"
            else -> context.getString(R.string.cam_low_res)
        }
    }

    private fun onState(st: CameraState) {
        val err = st.error
        when {
            st.type == CameraState.Type.OPEN && err == null -> {
                rebindTries = 0
                ready = true
                listener?.onCameraState(true, null)
            }
            err != null && st.type == CameraState.Type.CLOSED -> {
                ready = false
                Log.w(TAG, "camera closed with error ${err.code}")
                retry(context.getString(R.string.cam_lost))
            }
            err != null -> {
                // CameraX retries recoverable errors itself (PENDING_OPEN / OPENING).
                ready = false
                listener?.onCameraState(false, context.getString(R.string.cam_reconnecting))
            }
            st.type == CameraState.Type.CLOSED -> ready = false
        }
    }

    private fun retry(text: String) {
        ready = false
        listener?.onCameraState(false, text)
        if (!bound) return
        if (++rebindTries > MAX_REBINDS) {
            listener?.onCameraState(false, context.getString(R.string.cam_give_up))
            return
        }
        main.postDelayed({ bindUseCases() }, 800L * rebindTries)
    }

    override fun setLens(lens: Lens) {
        this.lens = lens
        val r = rotation()
        imageCapture?.targetRotation = r
        videoCapture?.targetRotation = r
    }

    private fun rotation(): Int {
        val display = previewView?.display?.rotation ?: Surface.ROTATION_0
        return LensRotation.targetRotation(display, lens)
    }

    override fun takePhoto(file: File, done: (Boolean, String?) -> Unit) {
        val ic = imageCapture ?: return done(false, context.getString(R.string.cam_not_ready))
        val opts = ImageCapture.OutputFileOptions.Builder(file).build()
        ic.takePicture(opts, context.mainExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) = done(true, null)

            override fun onError(exception: ImageCaptureException) {
                Log.w(TAG, "photo failed", exception)
                done(false, exception.message)
            }
        })
    }

    @SuppressLint("MissingPermission") // checked right before withAudioEnabled()
    override fun startVideo(file: File, maxMs: Long, withAudio: Boolean, listener: CameraBackend.VideoListener): Boolean {
        val vc = videoCapture ?: return false
        if (recording != null) return false
        val opts = FileOutputOptions.Builder(file).setDurationLimitMillis(maxMs.coerceAtLeast(1)).build()
        var pending = vc.output.prepareRecording(context, opts)
        if (withAudio && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            pending = pending.withAudioEnabled()
        }
        recording = pending.start(context.mainExecutor) { ev ->
            when (ev) {
                is VideoRecordEvent.Start -> listener.onVideoStarted()
                is VideoRecordEvent.Status -> listener.onVideoProgress(ev.recordingStats.recordedDurationNanos / 1_000_000)
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    val ms = ev.recordingStats.recordedDurationNanos / 1_000_000
                    val code = ev.error
                    val okCodes = setOf(
                        VideoRecordEvent.Finalize.ERROR_NONE,
                        VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED,
                        VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
                    )
                    val lost = code == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE
                    val usable = file.length() > 0 && (code in okCodes || lost)
                    if (code !in okCodes) Log.w(TAG, "video finalize error $code", ev.cause)
                    listener.onVideoFinished(file, ms, usable, lost, if (usable) null else context.getString(R.string.cam_record_failed, code))
                }
                else -> Unit
            }
        }
        return true
    }

    override fun stopVideo() {
        recording?.stop()
    }

    private companion object {
        const val TAG = "agent0"
        const val VIDEO_BITRATE = 5_000_000
        const val VIDEO_FPS = 30

        /** The full sensor's shape at 1080 lines. */
        val CLIP_4_3 = Size(1440, 1080)
        const val MAX_REBINDS = 6
    }
}

/** No camera (some emulator images): writes a generated test picture; video is not available. */
class FakeCameraBackend(context: Context) : CameraBackend {
    override var ready = false
        private set
    override val videoLabel: String = context.getString(R.string.cam_none)
    override val pictureSize: Pair<Int, Int> = 640 to 480
    private var lens = Lens.OUT

    override fun bind(owner: LifecycleOwner, preview: PreviewView?, mode: CameraMode, lens: Lens, listener: CameraBackend.Listener) {
        this.lens = lens
        ready = true
        listener.onCameraState(true, null)
    }

    override fun unbind() {
        ready = false
    }

    override fun setLens(lens: Lens) {
        this.lens = lens
    }

    override fun takePhoto(file: File, done: (Boolean, String?) -> Unit) {
        val bmp = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(if (lens == Lens.SELF) Color.rgb(51, 65, 74) else Color.rgb(38, 43, 47))
        c.drawText("FAKE ${lens.name}", 40f, 240f, Paint().apply { color = Color.WHITE; textSize = 64f })
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        bmp.recycle()
        done(true, null)
    }

    override fun startVideo(file: File, maxMs: Long, withAudio: Boolean, listener: CameraBackend.VideoListener) = false

    override fun stopVideo() = Unit
}
