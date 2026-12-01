package com.asciimatrixcam.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.util.concurrent.Executors

private val PALETTES = listOf<Pair<String, FloatArray?>>(
    "Source colour" to null,
    "Green phosphor" to floatArrayOf(0.25f, 1.0f, 0.4f),
    "White" to floatArrayOf(1f, 1f, 1f),
    "Amber" to floatArrayOf(1.0f, 0.7f, 0.15f),
    "Cyan" to floatArrayOf(0.3f, 0.9f, 1.0f),
)
private val ACCENT = Color(0xFF3DFF74)
private val PILL = Color(0x99000000)

class MainActivity : ComponentActivity() {

    private lateinit var renderer: AsciiRenderer
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }
    private val io = Executors.newSingleThreadExecutor()

    // UI state
    private var mode by mutableStateOf(AsciiRenderer.Mode.ASCII)
    private var palette by mutableIntStateOf(0)
    private var cols by mutableIntStateOf(60)
    private var edges by mutableStateOf(true)
    private var invert by mutableStateOf(false)
    private var front by mutableStateOf(false)
    private var videoMode by mutableStateOf(false)
    private var hasCamera by mutableStateOf(false)
    private var recorder: VideoRecorder? = null
    private var recordingSince by mutableLongStateOf(0L)   // 0 = not recording
    private var lastCapture by mutableStateOf<Pair<Uri, Bitmap>?>(null)
    private var lastIsVideo = false
    private var flash by mutableIntStateOf(0)
    private var outputSize: Size? = null

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: androidx.camera.core.Camera? = null
    private var zoom by mutableFloatStateOf(1f)
    private var zoomShownAt by mutableLongStateOf(0L)

    private fun pinch(factor: Float) {
        val cam = camera ?: return
        val state = cam.cameraInfo.zoomState.value ?: return
        zoom = (zoom * factor).coerceIn(state.minZoomRatio, state.maxZoomRatio)
        cam.cameraControl.setZoomRatio(zoom)
        zoomShownAt = SystemClock.elapsedRealtime()
    }

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        askedCameraOnce = true
        hasCamera = ok
        if (ok) startCamera() else toast("ASCII Cam needs the camera to work")
    }
    private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        renderer = AsciiRenderer(applicationContext)
        renderer.onOutputSize = { outputSize = it }

        mode = AsciiRenderer.Mode.entries[prefs.getInt("mode", 0).coerceIn(0, 2)]
        palette = prefs.getInt("palette", 0).coerceIn(0, PALETTES.lastIndex)
        cols = prefs.getInt("cols", 60).coerceIn(20, 100)
        edges = prefs.getBoolean("edges", true)
        invert = prefs.getBoolean("invert", false)
        front = prefs.getBoolean("front", false)
        videoMode = prefs.getBoolean("video", false)
        applySettings()

        setContent { Screen() }

        hasCamera = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (hasCamera) startCamera() else askCamera.launch(Manifest.permission.CAMERA)
    }

    override fun onStop() {
        super.onStop()
        if (recorder != null) stopRecording()
    }

    override fun onDestroy() {
        super.onDestroy()
        renderer.release()
        io.shutdown()
    }

    private fun applySettings() {
        renderer.mode = mode
        renderer.tint = PALETTES[palette].second
        renderer.cols = cols
        renderer.edges = edges
        renderer.invert = invert
        renderer.mirror = front          // selfie view, like a mirror
        prefs.edit().putInt("mode", mode.ordinal).putInt("palette", palette).putInt("cols", cols)
            .putBoolean("edges", edges).putBoolean("invert", invert).putBoolean("front", front)
            .putBoolean("video", videoMode).apply()
    }

    // ---- camera ----------------------------------------------------------------------------

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            cameraProvider = future.get()
            bindCamera()
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera() {
        val provider = cameraProvider ?: return
        val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        if (!provider.hasCamera(selector)) {
            if (front) { front = false; applySettings(); bindCamera() }
            return
        }
        val builder = Preview.Builder()
        // Video: a steady 30 fps. Otherwise phones drop to ~15 fps in dim light to expose longer,
        // and the video stutters. (Photos keep the camera's own choice: brighter in the dark.)
        if (videoMode) {
            val steady = android.util.Range(30, 30)
            val info = provider.availableCameraInfos.firstOrNull { selector.filter(listOf(it)).isNotEmpty() }
            if (info?.supportedFrameRateRanges?.contains(steady) == true) builder.setTargetFrameRate(steady)
        }
        val preview = builder
            .setResolutionSelector(ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy(Size(1920, 1080),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .build())
            .build()
        val main = ContextCompat.getMainExecutor(this)
        preview.setSurfaceProvider(main) { request ->
            request.setTransformationInfoListener(main) { renderer.setRotation(it.rotationDegrees) }
            renderer.newInput(request.resolution) { surface ->
                request.provideSurface(surface, main) { renderer.releaseInput(it.surface) }
            }
        }
        provider.unbindAll()
        try {
            camera = provider.bindToLifecycle(this, selector, preview)
            zoom = 1f
        } catch (e: Exception) {
            Log.e("AsciiCam", "bind", e)
            toast("Couldn't open the camera")
        }
    }

    // ---- capture ---------------------------------------------------------------------------

    private fun takePhoto() {
        flash++
        renderer.capture { bmp ->
            io.execute {
                val uri = Gallery.savePhoto(this, bmp)
                val thumb = Bitmap.createScaledBitmap(bmp, bmp.width / 6, bmp.height / 6, true)
                bmp.recycle()
                runOnUiThread {
                    if (uri != null) {
                        lastCapture = uri to thumb
                        lastIsVideo = false
                    } else {
                        toast("Couldn't save the photo")
                    }
                }
            }
        }
    }

    private fun startRecording() {
        val size = outputSize ?: return
        val audio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val rec = try {
            VideoRecorder(this, size.width, size.height, audio)
        } catch (e: Exception) {
            Log.e("AsciiCam", "recorder", e)
            toast("Couldn't start recording")
            return
        }
        rec.start()
        renderer.startEncoder(rec.surface)
        recorder = rec
        recordingSince = SystemClock.elapsedRealtime()
        renderer.capture { bmp ->
            val thumb = Bitmap.createScaledBitmap(bmp, bmp.width / 6, bmp.height / 6, true)
            bmp.recycle()
            runOnUiThread { pendingThumb = thumb }
        }
    }

    private var pendingThumb: Bitmap? = null

    private fun stopRecording() {
        val rec = recorder ?: return
        recorder = null
        recordingSince = 0L
        renderer.stopEncoder()
        val uri = rec.stop()
        val thumb = pendingThumb
        if (uri != null && thumb != null) {
            lastCapture = uri to thumb
            lastIsVideo = true
        } else if (uri == null) {
            toast("The video was too short")
        }
    }

    private fun openLast() {
        val (uri, _) = lastCapture ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, if (lastIsVideo) "video/mp4" else "image/png")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            toast("No app to open it")
        }
    }

    /** After "Don't allow" twice Android stops showing the prompt, so send the user to the app's settings. */
    private fun requestCameraOrOpenSettings() {
        if (askedCameraOnce && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null)))
        } else {
            askCamera.launch(Manifest.permission.CAMERA)
        }
    }

    private var askedCameraOnce = false

    override fun onResume() {
        super.onResume()
        // Back from Settings with the permission granted
        if (!hasCamera && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED) {
            hasCamera = true
            startCamera()
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    // ---- UI --------------------------------------------------------------------------------

    @Composable
    private fun Screen() {
        val recording = recordingSince != 0L
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(h: SurfaceHolder) {}
                        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) =
                            renderer.setScreen(h.surface, w, hh)
                        override fun surfaceDestroyed(h: SurfaceHolder) = renderer.setScreen(null, 0, 0)
                    })
                }
            }, modifier = Modifier.fillMaxSize())

            // Pinch to zoom, anywhere on the picture (the controls sit on top and keep their taps)
            Box(Modifier.fillMaxSize().pointerInput(Unit) {
                detectTransformGestures { _, _, factor, _ -> if (factor != 1f) pinch(factor) }
            })
            ZoomLabel()

            if (!hasCamera) {
                Text("ASCII Cam needs the camera.\nTap to allow it.", color = Color.White, fontSize = 16.sp,
                    textAlign = TextAlign.Center, modifier = Modifier.align(Alignment.Center)
                        .clickable { requestCameraOrOpenSettings() }.padding(24.dp))
            }

            // Shutter flash
            val flashAlpha = remember { Animatable(0f) }
            LaunchedEffect(flash) {
                if (flash > 0) {
                    flashAlpha.snapTo(0.8f)
                    flashAlpha.animateTo(0f, tween(250))
                }
            }
            Box(Modifier.fillMaxSize().alpha(flashAlpha.value).background(Color.White))

            // Dark shading behind the controls, so they stay readable on bright pictures 
            Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(170.dp)
                .background(Brush.verticalGradient(listOf(Color(0xB0000000), Color.Transparent))))
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(300.dp)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x99000000), Color(0xD0000000)))))

            // Top: mode, colour, toggles
            Column(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (recording) {
                    RecordingTimer()
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Segmented(listOf("ASCII", "Blocks", "Matrix"), mode.ordinal) {
                            mode = AsciiRenderer.Mode.entries[it]
                            // Matrix rain looks right in green, like the desktop app
                            if (mode == AsciiRenderer.Mode.MATRIX && palette == 0) palette = 1
                            applySettings()
                        }
                        Spacer(Modifier.width(10.dp))
                        Swatch(palette) { palette = (palette + 1) % PALETTES.size; applySettings() }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row {
                    if (mode == AsciiRenderer.Mode.ASCII) {
                        Toggle("Edges", edges) { edges = it; applySettings() }
                        Spacer(Modifier.width(8.dp))
                    }
                    Toggle("Invert", invert) { invert = it; applySettings() }
                }
            }

            // Bottom: detail, photo/video, shutter
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding()
                .padding(bottom = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.padding(horizontal = 24.dp).clip(RoundedCornerShape(20.dp)).background(PILL)
                    .padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Detail", color = Color.White, fontSize = 13.sp)
                    Slider(value = cols.toFloat(), onValueChange = { cols = it.toInt(); applySettings() },
                        valueRange = 20f..100f, modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                        colors = SliderDefaults.colors(thumbColor = ACCENT, activeTrackColor = ACCENT,
                            inactiveTrackColor = Color(0x55FFFFFF)))
                    Text("$cols", color = Color.White, fontSize = 13.sp, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.width(32.dp))
                }
                Spacer(Modifier.height(14.dp))
                Row(Modifier.alpha(if (recording) 0.3f else 1f)) {
                    listOf("PHOTO", "VIDEO").forEachIndexed { i, label ->
                        val sel = videoMode == (i == 1)
                        Text(label, color = if (sel) ACCENT else Color.White, fontWeight = FontWeight.Bold,
                            fontSize = 14.sp, modifier = Modifier.clip(RoundedCornerShape(12.dp))
                                .clickable(enabled = !recording) {
                                    val changed = videoMode != (i == 1)
                                    videoMode = i == 1
                                    applySettings()
                                    if (changed) bindCamera()
                                    if (videoMode && ContextCompat.checkSelfPermission(this@MainActivity,
                                            Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                                        askMic.launch(Manifest.permission.RECORD_AUDIO)
                                }.padding(horizontal = 16.dp, vertical = 6.dp))
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically) {
                    Thumbnail()
                    Shutter(recording) {
                        when {
                            !videoMode -> takePhoto()
                            recording -> stopRecording()
                            else -> startRecording()
                        }
                    }
                    FlipButton(enabled = !recording) { front = !front; applySettings(); bindCamera() }
                }
            }
        }
    }

    @Composable
    private fun BoxScope.ZoomLabel() {
        var visible by remember { mutableStateOf(false) }
        LaunchedEffect(zoomShownAt) {
            if (zoomShownAt == 0L) return@LaunchedEffect
            visible = true
            delay(1200)
            visible = false
        }
        if (visible) {
            Text("%.1f×".format(zoom), color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace, modifier = Modifier.align(Alignment.Center)
                    .clip(RoundedCornerShape(18.dp)).background(PILL).padding(horizontal = 16.dp, vertical = 8.dp))
        }
    }

    @Composable
    private fun RecordingTimer() {
        var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
        LaunchedEffect(Unit) {
            while (true) { now = SystemClock.elapsedRealtime(); delay(250) }
        }
        val s = ((now - recordingSince) / 1000).coerceAtLeast(0)
        Row(Modifier.clip(RoundedCornerShape(16.dp)).background(Color(0xCCD32F2F))
            .padding(horizontal = 14.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(Color.White))
            Spacer(Modifier.width(8.dp))
            Text("%02d:%02d".format(s / 60, s % 60), color = Color.White, fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold)
        }
    }

    @Composable
    private fun Segmented(items: List<String>, selected: Int, onSelect: (Int) -> Unit) {
        Row(Modifier.clip(RoundedCornerShape(20.dp)).background(PILL).padding(3.dp)) {
            items.forEachIndexed { i, label ->
                val sel = i == selected
                Text(label, color = if (sel) Color.Black else Color.White, fontSize = 14.sp,
                    fontWeight = FontWeight.Medium, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.clip(RoundedCornerShape(17.dp))
                        .background(if (sel) ACCENT else Color.Transparent)
                        .clickable { onSelect(i) }.padding(horizontal = 14.dp, vertical = 7.dp))
            }
        }
    }

    @Composable
    private fun Swatch(index: Int, onClick: () -> Unit) {
        val rgb = PALETTES[index].second
        val brush = if (rgb == null) {
            Brush.sweepGradient(listOf(Color.Red, Color.Yellow, Color.Green, Color.Cyan, Color.Blue,
                Color.Magenta, Color.Red))
        } else {
            Brush.linearGradient(listOf(Color(rgb[0], rgb[1], rgb[2]), Color(rgb[0], rgb[1], rgb[2])))
        }
        Box(Modifier.size(38.dp).clip(CircleShape).background(PILL).clickable(onClick = onClick),
            contentAlignment = Alignment.Center) {
            Box(Modifier.size(24.dp).clip(CircleShape).background(brush))
        }
    }

    @Composable
    private fun Toggle(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
        Text(label, color = if (on) Color.Black else Color.White, fontSize = 12.sp,
            modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(if (on) Color(0xDDFFFFFF) else PILL)
                .clickable { onChange(!on) }.padding(horizontal = 12.dp, vertical = 5.dp))
    }

    @Composable
    private fun Shutter(recording: Boolean, onClick: () -> Unit) {
        Box(Modifier.size(78.dp).clip(CircleShape).border(4.dp, Color.White, CircleShape).clickable(onClick = onClick),
            contentAlignment = Alignment.Center) {
            when {
                recording -> Box(Modifier.size(28.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFFE53935)))
                videoMode -> Box(Modifier.size(60.dp).clip(CircleShape).background(Color(0xFFE53935)))
                else -> Box(Modifier.size(62.dp).clip(CircleShape).background(Color.White))
            }
        }
    }

    @Composable
    private fun Thumbnail() {
        val last = lastCapture
        Box(Modifier.size(54.dp).clip(RoundedCornerShape(12.dp)).background(PILL)
            .border(2.dp, Color(0x88FFFFFF), RoundedCornerShape(12.dp))
            .clickable(enabled = last != null) { openLast() }) {
            if (last != null) {
                Image(last.second.asImageBitmap(), "Last capture", contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize())
            }
        }
    }

    @Composable
    private fun FlipButton(enabled: Boolean, onClick: () -> Unit) {
        Box(Modifier.size(54.dp).alpha(if (enabled) 1f else 0.3f).clip(CircleShape).background(PILL)
            .clickable(enabled = enabled, onClick = onClick), contentAlignment = Alignment.Center) {
            // Two arrows chasing each other round a circle
            Canvas(Modifier.size(26.dp)) {
                val r = size.minDimension / 2 - 2.dp.toPx()
                val c = center
                val stroke = Stroke(2.5.dp.toPx())
                drawArc(Color.White, 200f, 140f, false, topLeft = Offset(c.x - r, c.y - r),
                    size = androidx.compose.ui.geometry.Size(2 * r, 2 * r), style = stroke)
                drawArc(Color.White, 20f, 140f, false, topLeft = Offset(c.x - r, c.y - r),
                    size = androidx.compose.ui.geometry.Size(2 * r, 2 * r), style = stroke)
                val a = 5.dp.toPx()
                // arrowheads at the ends of the arcs (340° and 160°)
                for (deg in listOf(340.0, 160.0)) {
                    val t = Math.toRadians(deg)
                    val p = Offset(c.x + r * kotlin.math.cos(t).toFloat(), c.y + r * kotlin.math.sin(t).toFloat())
                    val dir = Offset(-kotlin.math.sin(t).toFloat(), kotlin.math.cos(t).toFloat())  // clockwise tangent
                    val n = Offset(kotlin.math.cos(t).toFloat(), kotlin.math.sin(t).toFloat())
                    drawLine(Color.White, p, p - dir * a + n * a, 2.5.dp.toPx())
                    drawLine(Color.White, p, p - dir * a - n * a, 2.5.dp.toPx())
                }
            }
        }
    }
}
