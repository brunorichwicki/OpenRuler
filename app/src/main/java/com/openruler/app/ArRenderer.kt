package com.openruler.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.HapticFeedbackConstants
import android.view.PixelCopy
import android.view.Surface
import android.view.WindowManager
import com.google.ar.core.Anchor
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Point
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

class ArRenderer(private val context: Context) : GLSurfaceView.Renderer {

    private val _uiState = MutableStateFlow(ArUiSnapshot())
    val uiState: StateFlow<ArUiSnapshot> = _uiState.asStateFlow()

    var glSurfaceView: GLSurfaceView? = null

    private var session: Session? = null
    @Volatile
    private var sessionResumed = false
    private var viewportWidth = 1
    private var viewportHeight = 1
    private var cameraTextureId = -1
    private var uvInitialized = false

    // OpenGL Programs
    private var bgProgram = 0
    private var bgPosAttrib = 0
    private var bgTexAttrib = 0
    private var bgTexUniform = 0

    private var shapeProgram = 0
    private var shapePosAttrib = 0
    private var shapeMvpUniform = 0
    private var shapeColorUniform = 0

    private val quadCoordsBuffer: FloatBuffer = createFloatBuffer(
        floatArrayOf(-1f, -1f, -1f, 1f, 1f, -1f, 1f, 1f)
    )
    private val quadTexCoordsBuffer: FloatBuffer = createFloatBuffer(FloatArray(8))

    // Estado de medição
    private val anchors = mutableListOf<Anchor>()
    private var currentMode = MeasureMode.LINEAR
    private var currentUnit = MeasureUnit.CM
    private var isTorchOn = false
    private var isPolygonClosed = false

    // Mira suavizada (EMA)
    private var smoothedReticlePos: FloatArray? = null
    private var currentReticlePose: Pose? = null
    private var hasSurfaceHit = false
    private var isSnapped = false
    @Volatile
    private var hideReticleForCapture = false

    // Ajuste fino arrastando ponto
    @Volatile
    private var draggingAnchorIndex: Int? = null
    private val projectedAnchors2D = mutableListOf<Pair<Float, Float>>()

    // Fila thread-safe UI -> GL
    private val commandQueue = ConcurrentLinkedQueue<() -> Unit>()

    @Volatile
    private var latestFrame: Frame? = null

    fun onResume() {
        if (sessionResumed) return
        try {
            if (session == null) {
                val newSession = Session(context)
                configureSessionForS25Ultra(newSession)
                session = newSession
            }
            session?.resume()
            sessionResumed = true
            glSurfaceView?.onResume()
        } catch (_: Exception) {
        }
    }

    fun onPause() {
        if (!sessionResumed) return
        sessionResumed = false
        glSurfaceView?.onPause()
        try {
            session?.pause()
        } catch (_: Exception) {
        }
    }

    private fun configureSessionForS25Ultra(s: Session) {
        // Trava na câmera traseira primária (evita troca automática para ultrawide macro)
        val filter = CameraConfigFilter(s).apply {
            facingDirection = CameraConfig.FacingDirection.BACK
        }
        val configs = s.getSupportedCameraConfigs(filter)
        val preferredConfig = configs.minByOrNull { cfg ->
            if (cfg.fpsRange.upper >= 60) 0 else 10
        } ?: configs.firstOrNull()
        if (preferredConfig != null) {
            s.cameraConfig = preferredConfig
        }

        val config = s.config.apply {
            focusMode = Config.FocusMode.AUTO
            planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
            lightEstimationMode = Config.LightEstimationMode.ENVIRONMENTAL_HDR
            updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
            if (s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
                depthMode = Config.DepthMode.AUTOMATIC
            }
        }
        s.configure(config)
    }

    fun setMode(mode: MeasureMode) {
        commandQueue.add {
            if (currentMode != mode) {
                clearAnchorsInternal()
                currentMode = mode
            }
        }
    }

    fun setUnit(unit: MeasureUnit) {
        commandQueue.add {
            currentUnit = unit
        }
    }

    fun toggleTorch(onFeedback: (String) -> Unit) {
        val nextState = !isTorchOn
        try {
            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val camId = session?.cameraConfig?.cameraId ?: cameraManager.cameraIdList.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                    chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (camId != null) {
                cameraManager.setTorchMode(camId, nextState)
                isTorchOn = nextState
                _uiState.value = _uiState.value.copy(isTorchOn = isTorchOn)
            } else {
                onFeedback("Flash traseiro indisponível")
            }
        } catch (_: Exception) {
            onFeedback("O Android bloqueia o flash enquanto o ARCore está ativo neste dispositivo")
        }
    }

    fun addPointAtReticle() {
        commandQueue.add {
            val s = session ?: return@add
            val pose = currentReticlePose ?: return@add
            if (!hasSurfaceHit) return@add

            when (currentMode) {
                MeasureMode.LINEAR -> {
                    if (anchors.size >= 2) {
                        clearAnchorsInternal()
                    }
                    anchors.add(s.createAnchor(pose))
                    triggerHaptic(HapticFeedbackConstants.KEYBOARD_TAP)
                }

                MeasureMode.CHAIN -> {
                    anchors.add(s.createAnchor(pose))
                    triggerHaptic(HapticFeedbackConstants.KEYBOARD_TAP)
                }

                MeasureMode.AREA -> {
                    if (isPolygonClosed) {
                        clearAnchorsInternal()
                    }
                    if (anchors.size >= 3 && isSnapped) {
                        isPolygonClosed = true
                        triggerHaptic(HapticFeedbackConstants.LONG_PRESS)
                    } else {
                        anchors.add(s.createAnchor(pose))
                        triggerHaptic(HapticFeedbackConstants.KEYBOARD_TAP)
                    }
                }

                MeasureMode.HEIGHT -> {
                    if (anchors.size >= 2) {
                        clearAnchorsInternal()
                    }
                    anchors.add(s.createAnchor(pose))
                    triggerHaptic(HapticFeedbackConstants.KEYBOARD_TAP)
                }

                MeasureMode.ANGLE -> {
                    if (anchors.size >= 3) {
                        clearAnchorsInternal()
                    }
                    anchors.add(s.createAnchor(pose))
                    triggerHaptic(HapticFeedbackConstants.KEYBOARD_TAP)
                }

                MeasureMode.LEVEL -> Unit
            }
        }
    }

    fun closePolygon() {
        commandQueue.add {
            if (currentMode == MeasureMode.AREA && anchors.size >= 3 && !isPolygonClosed) {
                isPolygonClosed = true
                triggerHaptic(HapticFeedbackConstants.LONG_PRESS)
            }
        }
    }

    fun undoLastPoint() {
        commandQueue.add {
            if (isPolygonClosed) {
                isPolygonClosed = false
                triggerHaptic(HapticFeedbackConstants.CLOCK_TICK)
                return@add
            }
            if (anchors.isNotEmpty()) {
                val removed = anchors.removeAt(anchors.lastIndex)
                removed.detach()
                triggerHaptic(HapticFeedbackConstants.CLOCK_TICK)
            }
        }
    }

    fun clearAll() {
        commandQueue.add {
            clearAnchorsInternal()
            triggerHaptic(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    private fun clearAnchorsInternal() {
        for (a in anchors) {
            a.detach()
        }
        anchors.clear()
        isPolygonClosed = false
        draggingAnchorIndex = null
    }

    fun onTouchDown(x: Float, y: Float): Boolean {
        val hitIdx = synchronized(projectedAnchors2D) {
            projectedAnchors2D.indexOfFirst { (px, py) ->
                val dx = px - x
                val dy = py - y
                sqrt(dx * dx + dy * dy) < 68f
            }
        }
        if (hitIdx >= 0) {
            commandQueue.add {
                draggingAnchorIndex = hitIdx
                triggerHaptic(HapticFeedbackConstants.LONG_PRESS)
            }
            return true
        }
        return false
    }

    fun onTouchMove(x: Float, y: Float) {
        val idx = draggingAnchorIndex ?: return
        commandQueue.add {
            val s = session ?: return@add
            val frame = latestFrame ?: return@add
            if (idx !in anchors.indices) return@add
            val hitPose = performBestHitTest(frame, x, y) ?: return@add
            anchors[idx].detach()
            anchors[idx] = s.createAnchor(hitPose)
        }
    }

    fun onTouchUp() {
        if (draggingAnchorIndex != null) {
            commandQueue.add {
                draggingAnchorIndex = null
                triggerHaptic(HapticFeedbackConstants.CLOCK_TICK)
            }
        }
    }

    fun captureCleanPhoto(onResult: (Boolean, String) -> Unit) {
        val view = glSurfaceView ?: run {
            onResult(false, "Visualização indisponível")
            return
        }
        val labelsSnapshot = _uiState.value.labels
        hideReticleForCapture = true

        Handler(Looper.getMainLooper()).postDelayed({
            val bitmap = Bitmap.createBitmap(
                max(1, view.width),
                max(1, view.height),
                Bitmap.Config.ARGB_8888
            )
            PixelCopy.request(
                view,
                bitmap,
                { copyResult ->
                    hideReticleForCapture = false
                    if (copyResult == PixelCopy.SUCCESS) {
                        drawLabelsOnBitmap(bitmap, labelsSnapshot)
                        val saved = saveBitmapToGallery(bitmap)
                        if (saved) {
                            onResult(true, "Foto salva em Pictures/OpenRuler")
                        } else {
                            onResult(false, "Falha ao salvar na galeria")
                        }
                    } else {
                        onResult(false, "Erro ao capturar quadro AR")
                    }
                },
                Handler(Looper.getMainLooper())
            )
        }, 60L)
    }

    private fun drawLabelsOnBitmap(bitmap: Bitmap, labels: List<ScreenLabel>) {
        val canvas = Canvas(bitmap)
        val density = context.resources.displayMetrics.density

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = 14f * density
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }

        for (label in labels) {
            val textWidth = textPaint.measureText(label.text)
            val padH = 12f * density
            val padV = 7f * density
            val rect = RectF(
                label.x - textWidth * 0.5f - padH,
                label.y - textPaint.textSize * 0.85f - padV,
                label.x + textWidth * 0.5f + padH,
                label.y + textPaint.textSize * 0.35f + padV
            )
            bgPaint.color = when {
                label.isAccent -> android.graphics.Color.argb(235, 16, 185, 129)
                label.isLive -> android.graphics.Color.argb(210, 30, 41, 59)
                else -> android.graphics.Color.argb(230, 15, 23, 42)
            }
            canvas.drawRoundRect(rect, 16f * density, 16f * density, bgPaint)
            canvas.drawText(label.text, label.x, label.y, textPaint)
        }
    }

    private fun saveBitmapToGallery(bitmap: Bitmap): Boolean {
        return try {
            val filename = "OpenRuler_${System.currentTimeMillis()}.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/OpenRuler"
                )
            }
            val uri = context.contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                values
            ) ?: return false

            context.contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun triggerHaptic(constant: Int) {
        glSurfaceView?.post {
            glSurfaceView?.performHapticFeedback(constant)
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0.05f, 0.06f, 0.08f, 1.0f)

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        cameraTextureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )

        bgProgram = createProgram(BG_VERTEX_SHADER, BG_FRAGMENT_SHADER)
        bgPosAttrib = GLES20.glGetAttribLocation(bgProgram, "a_Position")
        bgTexAttrib = GLES20.glGetAttribLocation(bgProgram, "a_TexCoord")
        bgTexUniform = GLES20.glGetUniformLocation(bgProgram, "s_Texture")

        shapeProgram = createProgram(SHAPE_VERTEX_SHADER, SHAPE_FRAGMENT_SHADER)
        shapePosAttrib = GLES20.glGetAttribLocation(shapeProgram, "a_Position")
        shapeMvpUniform = GLES20.glGetUniformLocation(shapeProgram, "u_MVP")
        shapeColorUniform = GLES20.glGetUniformLocation(shapeProgram, "u_Color")
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = max(1, width)
        viewportHeight = max(1, height)
        GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
        uvInitialized = false
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)

        val s = session ?: return
        if (!sessionResumed) return

        try {
            s.setCameraTextureName(cameraTextureId)
            val rotation = getDisplayRotation()
            s.setDisplayGeometry(rotation, viewportWidth, viewportHeight)

            val frame = s.update()
            latestFrame = frame

            while (true) {
                val cmd = commandQueue.poll() ?: break
                cmd.invoke()
            }

            if (!uvInitialized || frame.hasDisplayGeometryChanged()) {
                frame.transformCoordinates2d(
                    Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                    quadCoordsBuffer,
                    Coordinates2d.TEXTURE_NORMALIZED,
                    quadTexCoordsBuffer
                )
                uvInitialized = true
            }

            drawCameraBackground()

            val camera = frame.camera
            if (camera.trackingState != TrackingState.TRACKING) {
                _uiState.value = _uiState.value.copy(
                    isTracking = false,
                    hasSurfaceHit = false,
                    mode = currentMode,
                    unit = currentUnit,
                    isTorchOn = isTorchOn,
                    primaryReadout = "Mova o S25 Ultra lentamente para mapear o ambiente",
                    labels = emptyList()
                )
                return
            }

            val viewMatrix = FloatArray(16)
            val projMatrix = FloatArray(16)
            val vpMatrix = FloatArray(16)
            camera.getViewMatrix(viewMatrix, 0)
            camera.getProjectionMatrix(projMatrix, 0, 0.05f, 100f)
            Matrix.multiplyMM(vpMatrix, 0, projMatrix, 0, viewMatrix, 0)

            val camPose = camera.displayOrientedPose
            val camPos = floatArrayOf(camPose.tx(), camPose.ty(), camPose.tz())
            val zAxis = camPose.zAxis
            val camForward = floatArrayOf(-zAxis[0], -zAxis[1], -zAxis[2])

            updateReticle(frame, camPos, camForward)

            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)

            renderMeasurementsAndUpdateUi(vpMatrix, camPos)

            GLES20.glDisable(GLES20.GL_BLEND)
        } catch (_: Exception) {
        }
    }

    private fun updateReticle(frame: Frame, camPos: FloatArray, camForward: FloatArray) {
        // No modo Altura com 1 ponto já fixado, a mira sobe verticalmente pelo eixo Y
        if (currentMode == MeasureMode.HEIGHT && anchors.size == 1) {
            val basePose = anchors[0].pose
            val basePos = floatArrayOf(basePose.tx(), basePose.ty(), basePose.tz())
            val topPos = MeasurementEngine.computeVerticalTopPoint(basePos, camPos, camForward)
            smoothedReticlePos = topPos
            currentReticlePose = Pose.makeTranslation(topPos[0], topPos[1], topPos[2])
            hasSurfaceHit = true
            isSnapped = false
            return
        }

        val cx = viewportWidth * 0.5f
        val cy = viewportHeight * 0.5f
        val rawHit = performBestHitTest(frame, cx, cy)
        if (rawHit == null) {
            hasSurfaceHit = false
            isSnapped = false
            return
        }

        val rawPos = floatArrayOf(rawHit.tx(), rawHit.ty(), rawHit.tz())
        val prev = smoothedReticlePos
        val filteredPos = if (prev == null || MeasurementEngine.distance3D(prev, rawPos) > 0.25f) {
            rawPos
        } else {
            val alpha = 0.35f
            floatArrayOf(
                prev[0] + alpha * (rawPos[0] - prev[0]),
                prev[1] + alpha * (rawPos[1] - prev[1]),
                prev[2] + alpha * (rawPos[2] - prev[2])
            )
        }

        // Snap magnético (< 2,0 cm) para pontos existentes
        var snappedPos = filteredPos
        var snappedFlag = false
        for (anchor in anchors) {
            val aPos = floatArrayOf(anchor.pose.tx(), anchor.pose.ty(), anchor.pose.tz())
            if (MeasurementEngine.distance3D(filteredPos, aPos) < 0.02f) {
                snappedPos = aPos
                snappedFlag = true
                break
            }
        }

        if (snappedFlag && !isSnapped) {
            triggerHaptic(HapticFeedbackConstants.CLOCK_TICK)
        }

        smoothedReticlePos = snappedPos
        isSnapped = snappedFlag
        hasSurfaceHit = true
        currentReticlePose = Pose(snappedPos, rawHit.rotationQuaternion)
    }

    private fun performBestHitTest(frame: Frame, x: Float, y: Float): Pose? {
        val hits = frame.hitTest(x, y)
        // 1. Prioriza planos consolidados dentro do polígono
        for (hit in hits) {
            val trackable = hit.trackable
            if (trackable is Plane &&
                trackable.trackingState == TrackingState.TRACKING &&
                trackable.isPoseInPolygon(hit.hitPose)
            ) {
                return hit.hitPose
            }
        }
        // 2. Fallback para nuvem de pontos com normal estimada
        for (hit in hits) {
            val trackable = hit.trackable
            if (trackable is Point &&
                trackable.trackingState == TrackingState.TRACKING &&
                trackable.orientationMode == Point.OrientationMode.ESTIMATED_SURFACE_NORMAL
            ) {
                return hit.hitPose
            }
        }
        return null
    }

    private fun renderMeasurementsAndUpdateUi(vpMatrix: FloatArray, camPos: FloatArray) {
        val points3D = anchors.map {
            val p = it.pose
            floatArrayOf(p.tx(), p.ty(), p.tz())
        }

        synchronized(projectedAnchors2D) {
            projectedAnchors2D.clear()
            for (pt in points3D) {
                val proj = MeasurementEngine.projectToScreen(pt, vpMatrix, viewportWidth, viewportHeight)
                if (proj != null) projectedAnchors2D.add(proj)
            }
        }

        val labels = mutableListOf<ScreenLabel>()
        var primaryText = if (hasSurfaceHit) "Toque em + para fixar ponto" else "Aponte para uma superfície texturizada"
        var secondaryText = ""

        // Desenha preenchimento translúcido do polígono no modo Área
        if (currentMode == MeasureMode.AREA && points3D.size >= 3) {
            drawPolygonFan(vpMatrix, points3D, floatArrayOf(0.06f, 0.72f, 0.50f, 0.22f))
        }

        // Desenha segmentos fixados
        var totalPerimeter = 0f
        if (points3D.size >= 2) {
            val segmentCount = if (isPolygonClosed) points3D.size else points3D.size - 1
            for (i in 0 until segmentCount) {
                val a = points3D[i]
                val b = points3D[(i + 1) % points3D.size]
                val dist = MeasurementEngine.distance3D(a, b)
                totalPerimeter += dist

                drawLine3D(vpMatrix, a, b, camPos, floatArrayOf(1f, 1f, 1f, 0.95f))

                val mid = MeasurementEngine.midpoint3D(a, b)
                MeasurementEngine.projectToScreen(mid, vpMatrix, viewportWidth, viewportHeight)
                    ?.let { (sx, sy) ->
                        labels.add(
                            ScreenLabel(
                                text = MeasurementEngine.formatDistance(dist, currentUnit),
                                x = sx,
                                y = sy,
                                isLive = false,
                                isAccent = currentMode == MeasureMode.HEIGHT
                            )
                        )
                    }
            }
        }

        // Linha ao vivo entre o último ponto e a mira atual
        val reticlePos = smoothedReticlePos
        val showLiveSegment = hasSurfaceHit && reticlePos != null && !isPolygonClosed && when (currentMode) {
            MeasureMode.LINEAR -> points3D.size == 1
            MeasureMode.CHAIN -> points3D.isNotEmpty()
            MeasureMode.AREA -> points3D.isNotEmpty()
            MeasureMode.HEIGHT -> points3D.size == 1
            MeasureMode.ANGLE -> points3D.size in 1..2
            MeasureMode.LEVEL -> false
        }

        if (showLiveSegment && reticlePos != null) {
            val lastPt = points3D.last()
            val liveDist = MeasurementEngine.distance3D(lastPt, reticlePos)
            val liveColor = if (currentMode == MeasureMode.HEIGHT) {
                floatArrayOf(0.22f, 0.74f, 0.97f, 0.92f)
            } else {
                floatArrayOf(0.98f, 0.80f, 0.08f, 0.92f)
            }
            drawLine3D(vpMatrix, lastPt, reticlePos, camPos, liveColor)

            val mid = MeasurementEngine.midpoint3D(lastPt, reticlePos)
            MeasurementEngine.projectToScreen(mid, vpMatrix, viewportWidth, viewportHeight)
                ?.let { (sx, sy) ->
                    labels.add(
                        ScreenLabel(
                            text = MeasurementEngine.formatDistance(liveDist, currentUnit),
                            x = sx,
                            y = sy,
                            isLive = true
                        )
                    )
                }

            primaryText = MeasurementEngine.formatDistance(liveDist, currentUnit)
            if (currentMode == MeasureMode.CHAIN) {
                secondaryText = "Total: ${MeasurementEngine.formatDistance(totalPerimeter + liveDist, currentUnit)}"
            }
        } else if (points3D.size >= 2) {
            when (currentMode) {
                MeasureMode.LINEAR, MeasureMode.HEIGHT -> {
                    primaryText = MeasurementEngine.formatDistance(totalPerimeter, currentUnit)
                }
                MeasureMode.CHAIN -> {
                    primaryText = "Total: ${MeasurementEngine.formatDistance(totalPerimeter, currentUnit)}"
                }
                else -> Unit
            }
        }

        // Cálculos específicos de Área
        if (currentMode == MeasureMode.AREA && points3D.size >= 3) {
            val previewList = if (!isPolygonClosed && hasSurfaceHit && reticlePos != null) {
                points3D + listOf(reticlePos)
            } else {
                points3D
            }
            val area = MeasurementEngine.polygonArea3D(previewList)
            val areaText = MeasurementEngine.formatArea(area, currentUnit)
            primaryText = areaText
            secondaryText = "Perímetro: ${MeasurementEngine.formatDistance(totalPerimeter, currentUnit)}"

            val center = MeasurementEngine.centroid3D(previewList)
            MeasurementEngine.projectToScreen(center, vpMatrix, viewportWidth, viewportHeight)
                ?.let { (sx, sy) ->
                    labels.add(
                        ScreenLabel(
                            text = areaText,
                            x = sx,
                            y = sy,
                            isLive = !isPolygonClosed,
                            isAccent = true
                        )
                    )
                }
        }

        // Cálculos específicos de Ângulo 3D
        if (currentMode == MeasureMode.ANGLE && points3D.size >= 2) {
            val cPt = if (points3D.size >= 3) points3D[2] else reticlePos
            if (cPt != null) {
                val deg = MeasurementEngine.angleDegrees3D(points3D[0], points3D[1], cPt)
                val degText = MeasurementEngine.formatAngle(deg)
                primaryText = degText
                MeasurementEngine.projectToScreen(points3D[1], vpMatrix, viewportWidth, viewportHeight)
                    ?.let { (sx, sy) ->
                        labels.add(
                            ScreenLabel(
                                text = degText,
                                x = sx,
                                y = sy - 42f,
                                isLive = points3D.size < 3,
                                isAccent = true
                            )
                        )
                    }
            }
        }

        // Desenha nós/pontos ancorados
        for (i in points3D.indices) {
            val isDragging = draggingAnchorIndex == i
            val haloColor = if (isDragging) {
                floatArrayOf(0.98f, 0.80f, 0.08f, 0.55f)
            } else {
                floatArrayOf(1f, 1f, 1f, 0.35f)
            }
            drawBillboardCircle(vpMatrix, points3D[i], camPos, 0.012f, haloColor)
            drawBillboardCircle(vpMatrix, points3D[i], camPos, 0.006f, floatArrayOf(1f, 1f, 1f, 1f))
        }

        // Desenha mira dinâmica adaptativa
        val rPose = currentReticlePose
        if (!hideReticleForCapture && hasSurfaceHit && rPose != null && currentMode != MeasureMode.LEVEL) {
            val ringColor = when {
                isSnapped -> floatArrayOf(0.06f, 0.72f, 0.50f, 0.95f)
                else -> floatArrayOf(1f, 1f, 1f, 0.90f)
            }
            drawReticleRing(vpMatrix, rPose, ringColor)
        }

        _uiState.value = ArUiSnapshot(
            isTracking = true,
            hasSurfaceHit = hasSurfaceHit,
            isSnapped = isSnapped,
            mode = currentMode,
            unit = currentUnit,
            isTorchOn = isTorchOn,
            pointCount = points3D.size,
            isPolygonClosed = isPolygonClosed,
            primaryReadout = primaryText,
            secondaryReadout = secondaryText,
            labels = labels,
            draggingAnchorIndex = draggingAnchorIndex
        )
    }

    private fun drawCameraBackground() {
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthMask(false)

        GLES20.glUseProgram(bgProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTextureId)
        GLES20.glUniform1i(bgTexUniform, 0)

        quadCoordsBuffer.position(0)
        GLES20.glVertexAttribPointer(bgPosAttrib, 2, GLES20.GL_FLOAT, false, 0, quadCoordsBuffer)
        GLES20.glEnableVertexAttribArray(bgPosAttrib)

        quadTexCoordsBuffer.position(0)
        GLES20.glVertexAttribPointer(bgTexAttrib, 2, GLES20.GL_FLOAT, false, 0, quadTexCoordsBuffer)
        GLES20.glEnableVertexAttribArray(bgTexAttrib)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(bgPosAttrib)
        GLES20.glDisableVertexAttribArray(bgTexAttrib)
        GLES20.glDepthMask(true)
    }

    private fun drawLine3D(
        vpMatrix: FloatArray,
        a: FloatArray,
        b: FloatArray,
        camPos: FloatArray,
        color: FloatArray
    ) {
        val sx = b[0] - a[0]
        val sy = b[1] - a[1]
        val sz = b[2] - a[2]

        val mx = (a[0] + b[0]) * 0.5f
        val my = (a[1] + b[1]) * 0.5f
        val mz = (a[2] + b[2]) * 0.5f

        val vx = camPos[0] - mx
        val vy = camPos[1] - my
        val vz = camPos[2] - mz
        val camDist = sqrt(vx * vx + vy * vy + vz * vz)

        // Produto vetorial s x v para largura orientada à câmera
        var wx = sy * vz - sz * vy
        var wy = sz * vx - sx * vz
        var wz = sx * vy - sy * vx
        val wLen = sqrt(wx * wx + wy * wy + wz * wz)
        if (wLen < 1e-6f) return

        val halfWidth = max(0.0022f, camDist * 0.0026f)
        wx = (wx / wLen) * halfWidth
        wy = (wy / wLen) * halfWidth
        wz = (wz / wLen) * halfWidth

        val verts = floatArrayOf(
            a[0] - wx, a[1] - wy, a[2] - wz,
            a[0] + wx, a[1] + wy, a[2] + wz,
            b[0] - wx, b[1] - wy, b[2] - wz,
            b[0] + wx, b[1] + wy, b[2] + wz
        )
        drawTriangles(vpMatrix, verts, GLES20.GL_TRIANGLE_STRIP, color)
    }

    private fun drawPolygonFan(
        vpMatrix: FloatArray,
        points: List<FloatArray>,
        color: FloatArray
    ) {
        val verts = FloatArray(points.size * 3)
        for (i in points.indices) {
            verts[i * 3] = points[i][0]
            verts[i * 3 + 1] = points[i][1]
            verts[i * 3 + 2] = points[i][2]
        }
        drawTriangles(vpMatrix, verts, GLES20.GL_TRIANGLE_FAN, color)
    }

    private fun drawBillboardCircle(
        vpMatrix: FloatArray,
        center: FloatArray,
        camPos: FloatArray,
        radius: Float,
        color: FloatArray
    ) {
        val vx = camPos[0] - center[0]
        val vy = camPos[1] - center[1]
        val vz = camPos[2] - center[2]
        val vLen = sqrt(vx * vx + vy * vy + vz * vz)
        if (vLen < 1e-5f) return

        val nx = vx / vLen
        val ny = vy / vLen
        val nz = vz / vLen

        // Vetor direita = up x normal
        var rx = nz
        var ry = 0f
        var rz = -nx
        val rLen = sqrt(rx * rx + rz * rz)
        if (rLen < 1e-4f) {
            rx = 1f
            rz = 0f
        } else {
            rx /= rLen
            rz /= rLen
        }

        // Vetor cima local = normal x direita
        val ux = ny * rz - nz * ry
        val uy = nz * rx - nx * rz
        val uz = nx * ry - ny * rx

        val segments = 24
        val verts = FloatArray((segments + 2) * 3)
        verts[0] = center[0]
        verts[1] = center[1]
        verts[2] = center[2]

        for (i in 0..segments) {
            val theta = (2.0 * PI * i / segments).toFloat()
            val c = cos(theta) * radius
            val s = sin(theta) * radius
            val idx = (i + 1) * 3
            verts[idx] = center[0] + rx * c + ux * s
            verts[idx + 1] = center[1] + ry * c + uy * s
            verts[idx + 2] = center[2] + rz * c + uz * s
        }
        drawTriangles(vpMatrix, verts, GLES20.GL_TRIANGLE_FAN, color)
    }

    private fun drawReticleRing(vpMatrix: FloatArray, pose: Pose, color: FloatArray) {
        val modelMatrix = FloatArray(16)
        val mvpMatrix = FloatArray(16)
        pose.toMatrix(modelMatrix, 0)
        Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, modelMatrix, 0)

        val segments = 48
        val innerR = 0.022f
        val outerR = 0.027f
        val ringVerts = FloatArray((segments + 1) * 2 * 3)

        for (i in 0..segments) {
            val theta = (2.0 * PI * i / segments).toFloat()
            val c = cos(theta)
            val s = sin(theta)
            val baseIdx = i * 6
            ringVerts[baseIdx] = c * innerR
            ringVerts[baseIdx + 1] = 0.001f
            ringVerts[baseIdx + 2] = s * innerR

            ringVerts[baseIdx + 3] = c * outerR
            ringVerts[baseIdx + 4] = 0.001f
            ringVerts[baseIdx + 5] = s * outerR
        }
        drawTriangles(mvpMatrix, ringVerts, GLES20.GL_TRIANGLE_STRIP, color)

        // Ponto central da mira
        val dotSegs = 20
        val dotR = 0.004f
        val dotVerts = FloatArray((dotSegs + 2) * 3)
        dotVerts[0] = 0f
        dotVerts[1] = 0.001f
        dotVerts[2] = 0f
        for (i in 0..dotSegs) {
            val theta = (2.0 * PI * i / dotSegs).toFloat()
            val idx = (i + 1) * 3
            dotVerts[idx] = cos(theta) * dotR
            dotVerts[idx + 1] = 0.001f
            dotVerts[idx + 2] = sin(theta) * dotR
        }
        drawTriangles(mvpMatrix, dotVerts, GLES20.GL_TRIANGLE_FAN, color)
    }

    private fun drawTriangles(
        mvp: FloatArray,
        vertices: FloatArray,
        drawMode: Int,
        color: FloatArray
    ) {
        val buffer = createFloatBuffer(vertices)
        GLES20.glUseProgram(shapeProgram)
        GLES20.glUniformMatrix4fv(shapeMvpUniform, 1, false, mvp, 0)
        GLES20.glUniform4fv(shapeColorUniform, 1, color, 0)

        GLES20.glVertexAttribPointer(shapePosAttrib, 3, GLES20.GL_FLOAT, false, 0, buffer)
        GLES20.glEnableVertexAttribArray(shapePosAttrib)
        GLES20.glDrawArrays(drawMode, 0, vertices.size / 3)
        GLES20.glDisableVertexAttribArray(shapePosAttrib)
    }

    @Suppress("DEPRECATION")
    private fun getDisplayRotation(): Int {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return wm.defaultDisplay?.rotation ?: Surface.ROTATION_0
    }

    private fun createFloatBuffer(data: FloatArray): FloatBuffer {
        return ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(data)
                position(0)
            }
    }

    private fun createProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        return GLES20.glCreateProgram().also { program ->
            GLES20.glAttachShader(program, vShader)
            GLES20.glAttachShader(program, fShader)
            GLES20.glLinkProgram(program)
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        return GLES20.glCreateShader(type).also { shader ->
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
        }
    }

    companion object {
        private const val BG_VERTEX_SHADER = """
            attribute vec4 a_Position;
            attribute vec2 a_TexCoord;
            varying vec2 v_TexCoord;
            void main() {
                gl_Position = a_Position;
                v_TexCoord = a_TexCoord;
            }
        """

        private const val BG_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 v_TexCoord;
            uniform samplerExternalOES s_Texture;
            void main() {
                gl_FragColor = texture2D(s_Texture, v_TexCoord);
            }
        """

        private const val SHAPE_VERTEX_SHADER = """
            uniform mat4 u_MVP;
            attribute vec4 a_Position;
            void main() {
                gl_Position = u_MVP * a_Position;
            }
        """

        private const val SHAPE_FRAGMENT_SHADER = """
            precision mediump float;
            uniform vec4 u_Color;
            void main() {
                gl_FragColor = u_Color;
            }
        """
    }
}
