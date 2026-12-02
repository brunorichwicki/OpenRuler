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
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.PixelCopy
import android.view.Surface
import android.view.WindowManager
import com.google.ar.core.Anchor
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.DepthPoint
import com.google.ar.core.Frame
import com.google.ar.core.HitResult
import com.google.ar.core.Plane
import com.google.ar.core.Point
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.Trackable
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

class ArRenderer(private val context: Context) : GLSurfaceView.Renderer {

    private val settings = AppSettings(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density: Float = context.resources.displayMetrics.density
    private val ptBr: Locale = Locale.forLanguageTag("pt-BR")

    // Estado de medição (acessado apenas na thread GL, via commandQueue)
    private var currentMode: MeasureMode = settings.mode
    private var currentUnit: MeasureUnit = settings.unit
    private var calibration: Float = settings.calibrationFactor

    private val _uiState = MutableStateFlow(
        ArUiSnapshot(
            mode = currentMode,
            unit = currentUnit,
            calibrationFactor = calibration
        )
    )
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

    // Buffer reutilizável para formas (evita alocar um buffer direto por desenho/quadro)
    private var scratchBuffer: FloatBuffer = allocateDirectFloatBuffer(SCRATCH_INITIAL_FLOATS)

    private val anchors = mutableListOf<Anchor>()
    private var isPolygonClosed = false

    @Volatile
    private var isTorchOn = false

    // Mira: posição filtrada (antes do snap) e posição exibida (depois do snap)
    private var filteredReticlePos: FloatArray? = null
    private var smoothedReticlePos: FloatArray? = null
    private var currentReticlePose: Pose? = null
    private var reticleTrackable: Trackable? = null
    private var reticleDistance = 0f
    private var reticleStable = false
    private var hasSurfaceHit = false
    private var isSnapped = false
    private var snappedAnchorIndex = -1
    private var lastFrameTimestampNs = 0L
    private val reticleHistory = mutableListOf<TimedPoint>()

    @Volatile
    private var hideReticleForCapture = false

    // Ajuste fino arrastando ponto
    @Volatile
    private var draggingAnchorIndex: Int? = null

    // Pontos ancorados projetados em pixels: [x0, y0, x1, y1, ...] (NaN = fora da tela)
    @Volatile
    private var projectedAnchorsXY: FloatArray = FloatArray(0)

    @Volatile
    private var errorMessage: String? = null

    private var lastErrorLogMs = 0L

    // Fila thread-safe UI -> GL
    private val commandQueue = ConcurrentLinkedQueue<() -> Unit>()

    @Volatile
    private var latestFrame: Frame? = null

    // ---------------------------------------------------------------------------------------
    // Ciclo de vida (AGENTS.md #3)
    // onPause: glSurfaceView.onPause() ANTES de session.pause()
    // onResume: session.resume() ANTES de glSurfaceView.onResume()
    // ---------------------------------------------------------------------------------------

    fun onResume() {
        if (sessionResumed) return
        try {
            if (session == null) {
                val newSession = Session(context)
                try {
                    configureSessionForS25Ultra(newSession)
                } catch (e: Exception) {
                    newSession.close()
                    throw e
                }
                session = newSession
            }
            session?.resume()
            sessionResumed = true
            glSurfaceView?.onResume()
        } catch (e: Exception) {
            Log.e(TAG, "Falha ao retomar a sessão ARCore", e)
            reportError("Falha ao iniciar o ARCore: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun onPause() {
        if (!sessionResumed) return
        sessionResumed = false
        glSurfaceView?.onPause()
        try {
            session?.pause()
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao pausar a sessão ARCore", e)
        }
        if (isTorchOn) {
            applyTorch(false)
            isTorchOn = false
            _uiState.value = _uiState.value.copy(isTorchOn = false)
        }
    }

    /** Libera a sessão ARCore. Chamar somente após [onPause] (por exemplo em Activity.onDestroy). */
    fun release() {
        sessionResumed = false
        try {
            session?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao fechar a sessão ARCore", e)
        }
        session = null
    }

    fun reportError(message: String) {
        errorMessage = message
        _uiState.value = _uiState.value.copy(statusMessage = message)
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
            // A estimativa de luz não é usada para medir; desativá-la libera CPU para o rastreamento.
            lightEstimationMode = Config.LightEstimationMode.DISABLED
            updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
            if (s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)) {
                depthMode = Config.DepthMode.AUTOMATIC
            }
        }
        s.configure(config)
    }

    // ---------------------------------------------------------------------------------------
    // Comandos da UI
    // ---------------------------------------------------------------------------------------

    fun setMode(mode: MeasureMode) {
        commandQueue.add {
            if (currentMode != mode) {
                clearAnchorsInternal()
                currentMode = mode
                settings.mode = mode
            }
        }
    }

    fun setUnit(unit: MeasureUnit) {
        commandQueue.add {
            currentUnit = unit
            settings.unit = unit
        }
    }

    fun toggleTorch(onFeedback: (String) -> Unit) {
        val nextState = !isTorchOn
        if (applyTorch(nextState)) {
            isTorchOn = nextState
            _uiState.value = _uiState.value.copy(isTorchOn = isTorchOn)
        } else {
            onFeedback("O Android bloqueia o flash enquanto o ARCore está ativo neste dispositivo")
        }
    }

    /** Controle de lanterna via CameraManager (AGENTS.md #5): sempre protegido por try/catch. */
    private fun applyTorch(enabled: Boolean): Boolean {
        return try {
            val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val camId = session?.cameraConfig?.cameraId
                ?: cameraManager.cameraIdList.firstOrNull { id ->
                    val chars = cameraManager.getCameraCharacteristics(id)
                    chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                        chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }
            if (camId != null) {
                cameraManager.setTorchMode(camId, enabled)
                true
            } else {
                false
            }
        } catch (e: Exception) {
            Log.w(TAG, "setTorchMode falhou", e)
            false
        }
    }

    fun addPointAtReticle() {
        commandQueue.add {
            val pose = currentReticlePose ?: return@add
            if (!hasSurfaceHit || currentMode == MeasureMode.LEVEL) return@add
            // Posição média do reticle ANTES do tremor do toque (quando a mira estava parada)
            val pos = stabilizedReticlePosition() ?: return@add

            when (currentMode) {
                MeasureMode.LINEAR, MeasureMode.HEIGHT -> {
                    if (anchors.size >= 2) clearAnchorsInternal()
                    if (placeAnchor(pos, pose)) triggerHaptic(HapticFeedbackConstants.KEYBOARD_TAP)
                }
                MeasureMode.CHAIN -> {
                    if (placeAnchor(pos, pose)) triggerHaptic(HapticFeedbackConstants.KEYBOARD_TAP)
                }
                MeasureMode.AREA -> {
                    if (isPolygonClosed) clearAnchorsInternal()
                    if (anchors.size >= 3 && snappedAnchorIndex == 0) {
                        isPolygonClosed = true
                        triggerHaptic(HapticFeedbackConstants.LONG_PRESS)
                    } else if (placeAnchor(pos, pose)) {
                        triggerHaptic(HapticFeedbackConstants.KEYBOARD_TAP)
                    }
                }
                MeasureMode.ANGLE -> {
                    if (anchors.size >= 3) clearAnchorsInternal()
                    if (placeAnchor(pos, pose)) triggerHaptic(HapticFeedbackConstants.KEYBOARD_TAP)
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
        snappedAnchorIndex = -1
    }

    /**
     * Calibra a escala: compara o comprimento Linear medido (2 pontos) com um comprimento real
     * conhecido. O fator é persistido e aplicado a todas as distâncias e áreas.
     */
    fun calibrateWithKnownLength(realMeters: Float, onResult: (String) -> Unit) {
        commandQueue.add {
            val raw = rawLinearMeters()
            val message = if (raw == null) {
                "Faça uma medição no modo Linear com 2 pontos antes de calibrar"
            } else {
                val factor = MeasurementEngine.calibrationFactorFor(raw, realMeters)
                if (factor == null) {
                    "Calibração recusada: o fator precisa ficar entre 0,80 e 1,25"
                } else {
                    calibration = factor
                    settings.calibrationFactor = factor
                    "Calibração aplicada: fator " + String.format(ptBr, "%.4f", factor)
                }
            }
            mainHandler.post { onResult(message) }
        }
    }

    fun resetCalibration(onResult: (String) -> Unit) {
        commandQueue.add {
            calibration = 1f
            settings.calibrationFactor = 1f
            mainHandler.post { onResult("Calibração removida (fator 1,0000)") }
        }
    }

    private fun rawLinearMeters(): Float? {
        if (currentMode != MeasureMode.LINEAR || anchors.size != 2) return null
        return MeasurementEngine.distance3D(poseToArray(anchors[0].pose), poseToArray(anchors[1].pose))
    }

    // ---------------------------------------------------------------------------------------
    // Toque: arrastar pontos existentes
    // ---------------------------------------------------------------------------------------

    fun onTouchDown(x: Float, y: Float): Boolean {
        val arr = projectedAnchorsXY
        val radius = TOUCH_RADIUS_DP * density
        var bestIdx = -1
        var bestDist = Float.MAX_VALUE
        var i = 0
        while (i * 2 + 1 < arr.size) {
            val px = arr[i * 2]
            val py = arr[i * 2 + 1]
            if (!px.isNaN() && !py.isNaN()) {
                val d = hypot(px - x, py - y)
                if (d < radius && d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            i++
        }
        if (bestIdx >= 0) {
            val idx = bestIdx
            commandQueue.add {
                draggingAnchorIndex = idx
                triggerHaptic(HapticFeedbackConstants.LONG_PRESS)
            }
            return true
        }
        return false
    }

    fun onTouchMove(x: Float, y: Float) {
        if (draggingAnchorIndex == null) return
        commandQueue.add {
            val idx = draggingAnchorIndex ?: return@add
            val frame = latestFrame ?: return@add
            if (idx !in anchors.indices) return@add
            // Hit test acima do dedo, para que o dedo não cubra o ponto arrastado
            val sample = performBestHitTest(frame, x, y - DRAG_Y_OFFSET_DP * density) ?: return@add
            val newAnchor = createAnchorFromSample(sample) ?: return@add
            anchors[idx].detach()
            anchors[idx] = newAnchor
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

    // ---------------------------------------------------------------------------------------
    // Foto limpa (sem mira) com etiquetas
    // ---------------------------------------------------------------------------------------

    fun captureCleanPhoto(onResult: (Boolean, String) -> Unit) {
        val view = glSurfaceView ?: run {
            onResult(false, "Visualização indisponível")
            return
        }
        val labelsSnapshot = _uiState.value.labels
        hideReticleForCapture = true
        mainHandler.postDelayed({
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
                        // Compressão JPEG fora da thread principal
                        Thread {
                            drawLabelsOnBitmap(bitmap, labelsSnapshot)
                            val saved = saveBitmapToGallery(bitmap)
                            bitmap.recycle()
                            mainHandler.post {
                                if (saved) {
                                    onResult(true, "Foto salva em Pictures/OpenRuler")
                                } else {
                                    onResult(false, "Falha ao salvar na galeria")
                                }
                            }
                        }.start()
                    } else {
                        onResult(false, "Erro ao capturar quadro AR")
                    }
                },
                mainHandler
            )
        }, 120L)
    }

    private fun drawLabelsOnBitmap(bitmap: Bitmap, labels: List<ScreenLabel>) {
        val canvas = Canvas(bitmap)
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
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val filename = "OpenRuler_$stamp.jpg"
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
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao salvar foto", e)
            false
        }
    }

    private fun triggerHaptic(constant: Int) {
        glSurfaceView?.post {
            glSurfaceView?.performHapticFeedback(constant)
        }
    }

    // ---------------------------------------------------------------------------------------
    // GLSurfaceView.Renderer
    // ---------------------------------------------------------------------------------------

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
            lastFrameTimestampNs = frame.timestamp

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
                hasSurfaceHit = false
                isSnapped = false
                snappedAnchorIndex = -1
                reticleHistory.clear()
                projectedAnchorsXY = FloatArray(0)
                _uiState.value = _uiState.value.copy(
                    isTracking = false,
                    hasSurfaceHit = false,
                    isSnapped = false,
                    mode = currentMode,
                    unit = currentUnit,
                    isTorchOn = isTorchOn,
                    primaryReadout = "Mapeando o ambiente…",
                    statusMessage = errorMessage ?: trackingMessage(camera.trackingFailureReason),
                    labels = emptyList(),
                    accuracyHint = AccuracyHint.GOOD,
                    reticleDistanceMeters = 0f,
                    calibrationFactor = calibration,
                    rawLinearMeters = null
                )
                return
            }
            errorMessage = null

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

            updateReticle(frame, camPos, camForward, vpMatrix)

            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST)

            renderMeasurementsAndUpdateUi(vpMatrix, camPos)

            GLES20.glDisable(GLES20.GL_BLEND)
        } catch (e: Exception) {
            val now = System.currentTimeMillis()
            if (now - lastErrorLogMs > 2000L) {
                lastErrorLogMs = now
                Log.w(TAG, "Erro em onDrawFrame", e)
            }
        }
    }

    private fun trackingMessage(reason: TrackingFailureReason): String = when (reason) {
        TrackingFailureReason.NONE -> "Mova o celular lentamente para mapear o ambiente"
        TrackingFailureReason.BAD_STATE -> "Rastreamento em estado inválido: reinicie o app"
        TrackingFailureReason.INSUFFICIENT_LIGHT -> "Pouca luz: acenda a iluminação do ambiente"
        TrackingFailureReason.EXCESSIVE_MOTION -> "Movimento excessivo: mova o celular mais devagar"
        TrackingFailureReason.INSUFFICIENT_FEATURES -> "Pouca textura visível: aponte para uma superfície com detalhes"
        TrackingFailureReason.CAMERA_UNAVAILABLE -> "Câmera indisponível: feche outros apps que usam a câmera"
        else -> "Mova o celular lentamente para mapear o ambiente"
    }

    // ---------------------------------------------------------------------------------------
    // Mira, hit-test e snap
    // ---------------------------------------------------------------------------------------

    private class HitSample(
        val pose: Pose,
        val trackable: Trackable,
        val distance: Float,
        val isPlane: Boolean
    )

    private fun poseToArray(p: Pose): FloatArray = floatArrayOf(p.tx(), p.ty(), p.tz())

    private fun updateReticle(
        frame: Frame,
        camPos: FloatArray,
        camForward: FloatArray,
        vpMatrix: FloatArray
    ) {
        if (currentMode == MeasureMode.LEVEL) {
            hasSurfaceHit = false
            isSnapped = false
            snappedAnchorIndex = -1
            reticleHistory.clear()
            return
        }

        val nowNs = frame.timestamp

        // No modo Altura com 1 ponto já fixado, a mira sobe verticalmente pelo eixo Y
        if (currentMode == MeasureMode.HEIGHT && anchors.size == 1) {
            val basePos = poseToArray(anchors[0].pose)
            val topPos = MeasurementEngine.computeVerticalTopPoint(basePos, camPos, camForward)
            filteredReticlePos = topPos
            smoothedReticlePos = topPos
            currentReticlePose = Pose.makeTranslation(topPos[0], topPos[1], topPos[2])
            reticleTrackable = null
            reticleDistance = 0f
            hasSurfaceHit = true
            isSnapped = false
            snappedAnchorIndex = -1
            pushReticleHistory(nowNs, topPos)
            return
        }

        val cx = viewportWidth * 0.5f
        val cy = viewportHeight * 0.5f
        val center = performBestHitTest(frame, cx, cy)
        if (center == null) {
            hasSurfaceHit = false
            isSnapped = false
            snappedAnchorIndex = -1
            reticleHistory.clear()
            return
        }

        // Em pontos de profundidade (ruidosos), média com amostras vizinhas da mesma superfície
        val rawPos = if (center.isPlane) {
            poseToArray(center.pose)
        } else {
            refineDepthPosition(frame, center, cx, cy)
        }

        // Filtro adaptativo: suaviza bastante parado (tremor) e acompanha rápido em movimento
        val prev = filteredReticlePos
        val filteredPos = if (prev == null || MeasurementEngine.distance3D(prev, rawPos) > 0.25f) {
            rawPos
        } else {
            val step = MeasurementEngine.distance3D(prev, rawPos)
            val alpha = (SMOOTH_ALPHA_MIN + step * SMOOTH_ALPHA_GAIN).coerceIn(SMOOTH_ALPHA_MIN, SMOOTH_ALPHA_MAX)
            floatArrayOf(
                prev[0] + alpha * (rawPos[0] - prev[0]),
                prev[1] + alpha * (rawPos[1] - prev[1]),
                prev[2] + alpha * (rawPos[2] - prev[2])
            )
        }
        filteredReticlePos = filteredPos
        pushReticleHistory(nowNs, filteredPos)

        // Snap magnético em espaço de tela: ponto existente próximo do centro da mira
        var snappedPos = filteredPos
        var snapIdx = -1
        if (anchors.isNotEmpty()) {
            val snapPx = SNAP_RADIUS_DP * density
            var bestPx = Float.MAX_VALUE
            for (i in anchors.indices) {
                val aPos = poseToArray(anchors[i].pose)
                if (MeasurementEngine.distance3D(filteredPos, aPos) > SNAP_MAX_3D_M) continue
                val proj = MeasurementEngine.projectToScreen(aPos, vpMatrix, viewportWidth, viewportHeight)
                    ?: continue
                val dpx = hypot(proj.first - cx, proj.second - cy)
                if (dpx < snapPx && dpx < bestPx) {
                    bestPx = dpx
                    snapIdx = i
                    snappedPos = aPos
                }
            }
        }
        val snappedFlag = snapIdx >= 0
        if (snappedFlag && snapIdx != snappedAnchorIndex) {
            triggerHaptic(HapticFeedbackConstants.CLOCK_TICK)
        }
        snappedAnchorIndex = snapIdx
        isSnapped = snappedFlag

        smoothedReticlePos = snappedPos
        hasSurfaceHit = true
        currentReticlePose = Pose(snappedPos, center.pose.rotationQuaternion)
        reticleTrackable = center.trackable
        reticleDistance = MeasurementEngine.distance3D(camPos, snappedPos)
    }

    private fun pushReticleHistory(nowNs: Long, pos: FloatArray) {
        reticleHistory.add(TimedPoint(nowNs, pos.copyOf()))
        while (reticleHistory.isNotEmpty() && nowNs - reticleHistory[0].timeNs > HISTORY_WINDOW_NS) {
            reticleHistory.removeAt(0)
        }
        reticleStable = MeasurementEngine.steadyAverage(
            reticleHistory,
            nowNs - STABLE_WINDOW_NS,
            nowNs,
            STABLE_MAX_SPREAD_M,
            5
        ) != null
    }

    /** Posição para fixar o ponto: média da mira parada antes do toque, ou a posição atual. */
    private fun stabilizedReticlePosition(): FloatArray? {
        val current = smoothedReticlePos ?: return null
        if (isSnapped) return current
        val now = lastFrameTimestampNs
        return MeasurementEngine.steadyAverage(
            reticleHistory,
            now - TAP_WINDOW_START_NS,
            now - TAP_WINDOW_END_NS,
            TAP_MAX_SPREAD_M,
            3
        ) ?: current
    }

    private fun refineDepthPosition(frame: Frame, center: HitSample, cx: Float, cy: Float): FloatArray {
        val c = poseToArray(center.pose)
        var sx = c[0]
        var sy = c[1]
        var sz = c[2]
        var n = 1
        val step = NEIGHBOR_STEP_DP * density
        for (o in NEIGHBOR_OFFSETS) {
            val s = performBestHitTest(frame, cx + o[0] * step, cy + o[1] * step) ?: continue
            val p = poseToArray(s.pose)
            if (MeasurementEngine.distance3D(p, c) < NEIGHBOR_MAX_DELTA_M) {
                sx += p[0]
                sy += p[1]
                sz += p[2]
                n++
            }
        }
        return floatArrayOf(sx / n, sy / n, sz / n)
    }

    private fun toSample(hit: HitResult): HitSample? {
        val t = hit.trackable
        if (t.trackingState != TrackingState.TRACKING) return null
        return when (t) {
            is Plane -> {
                if (t.subsumedBy != null || !t.isPoseInPolygon(hit.hitPose)) {
                    null
                } else {
                    HitSample(hit.hitPose, t, hit.distance, true)
                }
            }
            is DepthPoint -> HitSample(hit.hitPose, t, hit.distance, false)
            is Point -> {
                if (t.orientationMode == Point.OrientationMode.ESTIMATED_SURFACE_NORMAL) {
                    HitSample(hit.hitPose, t, hit.distance, false)
                } else {
                    null
                }
            }
            else -> null
        }
    }

    /**
     * O resultado mais próximo da câmera vence (respeita oclusão por profundidade). Se esse
     * resultado for um ponto de profundidade/nuvem de pontos e existir um plano consolidado
     * praticamente na mesma distância, o plano é preferido por ser mais estável.
     */
    private fun performBestHitTest(frame: Frame, x: Float, y: Float): HitSample? {
        val hits = frame.hitTest(x, y)
        val valid = ArrayList<HitSample>(4)
        for (hit in hits) {
            val sample = toSample(hit) ?: continue
            valid.add(sample)
            if (valid.size >= 4) break
        }
        val first = valid.firstOrNull() ?: return null
        if (!first.isPlane) {
            val plane = valid.firstOrNull {
                it.isPlane && it.distance - first.distance < PLANE_PREFERENCE_MARGIN_M
            }
            if (plane != null) return plane
        }
        return first
    }

    // ---------------------------------------------------------------------------------------
    // Âncoras
    // ---------------------------------------------------------------------------------------

    private fun placeAnchor(pos: FloatArray, template: Pose): Boolean {
        val trackable = if (isSnapped) null else reticleTrackable
        val anchor = createAnchorAt(Pose(pos, template.rotationQuaternion), trackable) ?: return false
        anchors.add(anchor)
        return true
    }

    private fun createAnchorFromSample(sample: HitSample): Anchor? {
        return createAnchorAt(sample.pose, sample.trackable)
    }

    /** Prefere âncoras presas ao trackable (acompanham o refinamento do plano); fallback: sessão. */
    private fun createAnchorAt(pose: Pose, trackable: Trackable?): Anchor? {
        if (trackable != null && trackable.trackingState == TrackingState.TRACKING) {
            try {
                return trackable.createAnchor(pose)
            } catch (e: Exception) {
                Log.w(TAG, "createAnchor no trackable falhou; usando âncora de sessão", e)
            }
        }
        return try {
            session?.createAnchor(pose)
        } catch (e: Exception) {
            Log.w(TAG, "createAnchor falhou", e)
            null
        }
    }

    // ---------------------------------------------------------------------------------------
    // Renderização das medições e atualização da UI
    // ---------------------------------------------------------------------------------------

    private fun renderMeasurementsAndUpdateUi(vpMatrix: FloatArray, camPos: FloatArray) {
        val points3D = anchors.map { poseToArray(it.pose) }

        // Projeção 2D (mesmo índice das âncoras; NaN = fora da tela) para o arraste por toque
        val projected = FloatArray(points3D.size * 2)
        for (i in points3D.indices) {
            val pr = MeasurementEngine.projectToScreen(points3D[i], vpMatrix, viewportWidth, viewportHeight)
            projected[i * 2] = pr?.first ?: Float.NaN
            projected[i * 2 + 1] = pr?.second ?: Float.NaN
        }
        projectedAnchorsXY = projected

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
                                text = fmtDist(dist),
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
                            text = fmtDist(liveDist),
                            x = sx,
                            y = sy,
                            isLive = true
                        )
                    )
                }
            primaryText = fmtDist(liveDist)
            if (currentMode == MeasureMode.CHAIN) {
                secondaryText = "Total: ${fmtDist(totalPerimeter + liveDist)}"
            }
        } else if (points3D.size >= 2) {
            when (currentMode) {
                MeasureMode.LINEAR, MeasureMode.HEIGHT -> {
                    primaryText = fmtDist(totalPerimeter)
                }
                MeasureMode.CHAIN -> {
                    primaryText = "Total: ${fmtDist(totalPerimeter)}"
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
            val areaText = MeasurementEngine.formatArea(area, currentUnit, calibration)
            primaryText = areaText
            secondaryText = "Perímetro: ${fmtDist(totalPerimeter)}"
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
        } else if (currentMode == MeasureMode.AREA && points3D.isNotEmpty()) {
            secondaryText = "Marque ao menos 3 pontos; toque no 1º ponto para fechar"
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
                                y = sy - 16f * density,
                                isLive = points3D.size < 3,
                                isAccent = true
                            )
                        )
                    }
            }
        }

        // Desenha nós/pontos ancorados (raio cresce com a distância para continuar visível)
        for (i in points3D.indices) {
            val isDragging = draggingAnchorIndex == i
            val haloColor = when {
                isDragging -> floatArrayOf(0.98f, 0.80f, 0.08f, 0.55f)
                i == snappedAnchorIndex -> floatArrayOf(0.06f, 0.72f, 0.50f, 0.60f)
                else -> floatArrayOf(1f, 1f, 1f, 0.35f)
            }
            val sizeScale = max(1f, MeasurementEngine.distance3D(points3D[i], camPos))
            drawBillboardCircle(vpMatrix, points3D[i], camPos, 0.012f * sizeScale, haloColor)
            drawBillboardCircle(vpMatrix, points3D[i], camPos, 0.006f * sizeScale, floatArrayOf(1f, 1f, 1f, 1f))
        }

        // Desenha mira dinâmica adaptativa
        val rPose = currentReticlePose
        if (!hideReticleForCapture && hasSurfaceHit && rPose != null && currentMode != MeasureMode.LEVEL) {
            val ringColor = when {
                isSnapped -> floatArrayOf(0.06f, 0.72f, 0.50f, 0.95f)
                reticleStable -> floatArrayOf(1f, 1f, 1f, 0.95f)
                else -> floatArrayOf(1f, 1f, 1f, 0.55f)
            }
            val ringScale = max(1f, MeasurementEngine.distance3D(camPos, floatArrayOf(rPose.tx(), rPose.ty(), rPose.tz())) * 0.8f)
            drawReticleRing(vpMatrix, rPose, ringColor, ringScale)
        }

        // Orientação ao usuário (distância fora da faixa de maior precisão)
        val heightSecondStage = currentMode == MeasureMode.HEIGHT && anchors.size == 1
        val accuracy = if (hasSurfaceHit && !heightSecondStage && currentMode != MeasureMode.LEVEL) {
            MeasurementEngine.accuracyHintFor(reticleDistance)
        } else {
            AccuracyHint.GOOD
        }
        val hintText = when (accuracy) {
            AccuracyHint.TOO_CLOSE -> "Muito perto: afaste o celular (mínimo 20 cm)"
            AccuracyHint.FAR -> "Distante: aproxime-se para melhorar a precisão"
            AccuracyHint.GOOD -> ""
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
            draggingAnchorIndex = draggingAnchorIndex,
            statusMessage = errorMessage ?: hintText,
            accuracyHint = accuracy,
            reticleDistanceMeters = if (hasSurfaceHit) reticleDistance else 0f,
            calibrationFactor = calibration,
            rawLinearMeters = rawLinearMeters()
        )
    }

    private fun fmtDist(meters: Float): String =
        MeasurementEngine.formatDistance(meters, currentUnit, calibration)

    // ---------------------------------------------------------------------------------------
    // Desenho OpenGL
    // ---------------------------------------------------------------------------------------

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
        val ry = 0f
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

    private fun drawReticleRing(vpMatrix: FloatArray, pose: Pose, color: FloatArray, scale: Float) {
        val modelMatrix = FloatArray(16)
        val mvpMatrix = FloatArray(16)
        pose.toMatrix(modelMatrix, 0)
        Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, modelMatrix, 0)

        val segments = 48
        val innerR = 0.022f * scale
        val outerR = 0.027f * scale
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
        val dotR = 0.004f * scale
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
        val buffer = obtainScratchBuffer(vertices)
        GLES20.glUseProgram(shapeProgram)
        GLES20.glUniformMatrix4fv(shapeMvpUniform, 1, false, mvp, 0)
        GLES20.glUniform4fv(shapeColorUniform, 1, color, 0)
        GLES20.glVertexAttribPointer(shapePosAttrib, 3, GLES20.GL_FLOAT, false, 0, buffer)
        GLES20.glEnableVertexAttribArray(shapePosAttrib)
        GLES20.glDrawArrays(drawMode, 0, vertices.size / 3)
        GLES20.glDisableVertexAttribArray(shapePosAttrib)
    }

    private fun obtainScratchBuffer(data: FloatArray): FloatBuffer {
        if (scratchBuffer.capacity() < data.size) {
            scratchBuffer = allocateDirectFloatBuffer(data.size * 2)
        }
        scratchBuffer.clear()
        scratchBuffer.put(data)
        scratchBuffer.position(0)
        return scratchBuffer
    }

    @Suppress("DEPRECATION")
    private fun getDisplayRotation(): Int {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return wm.defaultDisplay?.rotation ?: Surface.ROTATION_0
    }

    private fun allocateDirectFloatBuffer(floatCount: Int): FloatBuffer {
        return ByteBuffer.allocateDirect(floatCount * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
    }

    private fun createFloatBuffer(data: FloatArray): FloatBuffer {
        return allocateDirectFloatBuffer(data.size).apply {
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
        private const val TAG = "OpenRuler"

        private const val SCRATCH_INITIAL_FLOATS = 1024

        // Toque e arraste
        private const val TOUCH_RADIUS_DP = 30f
        private const val DRAG_Y_OFFSET_DP = 44f

        // Snap magnético
        private const val SNAP_RADIUS_DP = 22f
        private const val SNAP_MAX_3D_M = 0.10f

        // Filtro adaptativo da mira
        private const val SMOOTH_ALPHA_MIN = 0.12f
        private const val SMOOTH_ALPHA_MAX = 0.85f
        private const val SMOOTH_ALPHA_GAIN = 40f

        // Hit-test
        private const val PLANE_PREFERENCE_MARGIN_M = 0.03f
        private const val NEIGHBOR_STEP_DP = 4f
        private const val NEIGHBOR_MAX_DELTA_M = 0.02f
        private val NEIGHBOR_OFFSETS = arrayOf(
            floatArrayOf(1f, 0f),
            floatArrayOf(-1f, 0f),
            floatArrayOf(0f, 1f),
            floatArrayOf(0f, -1f)
        )

        // Estabilização da posição no toque (carimbos em ns)
        private const val HISTORY_WINDOW_NS = 700_000_000L
        private const val STABLE_WINDOW_NS = 300_000_000L
        private const val STABLE_MAX_SPREAD_M = 0.004f
        private const val TAP_WINDOW_START_NS = 450_000_000L
        private const val TAP_WINDOW_END_NS = 130_000_000L
        private const val TAP_MAX_SPREAD_M = 0.010f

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
