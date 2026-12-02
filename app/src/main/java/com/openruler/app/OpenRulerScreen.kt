package com.openruler.app

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.GLSurfaceView
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FlashlightOff
import androidx.compose.material.icons.filled.FlashlightOn
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val LEVEL_FILTER_ALPHA = 0.12f
private const val TAP_MAX_DURATION_MS = 350L

private val ptBrLocale: Locale = Locale.forLanguageTag("pt-BR")

@SuppressLint("ClickableViewAccessibility")
@Composable
fun OpenRulerScreen(renderer: ArRenderer) {
    val context = LocalContext.current
    val view = LocalView.current
    val state by renderer.uiState.collectAsState()

    var levelReading by remember {
        mutableStateOf(LevelReading(0f, 0f, 0f, LevelOrientation.NONE, false))
    }
    var wasLevel by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }

    // Sensor de nível digital ativo quando modo == LEVEL (vetor de gravidade filtrado)
    DisposableEffect(state.mode) {
        if (state.mode != MeasureMode.LEVEL) {
            return@DisposableEffect onDispose {}
        }
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        val filtered = FloatArray(3)
        var initialized = false

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (!initialized) {
                    filtered[0] = event.values[0]
                    filtered[1] = event.values[1]
                    filtered[2] = event.values[2]
                    initialized = true
                } else {
                    for (i in 0..2) {
                        filtered[i] += LEVEL_FILTER_ALPHA * (event.values[i] - filtered[i])
                    }
                }
                val reading = MeasurementEngine.computeLevel(filtered[0], filtered[1], filtered[2])
                levelReading = reading
                if (reading.isLevel && !wasLevel) {
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                }
                wasLevel = reading.isLevel
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

        if (sensor != null) {
            sensorManager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
        }

        onDispose {
            sensorManager.unregisterListener(listener)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {

        // Câmera + Renderização 3D ARCore
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                GLSurfaceView(ctx).apply {
                    preserveEGLContextOnPause = true
                    setEGLContextClientVersion(2)
                    setEGLConfigChooser(8, 8, 8, 8, 16, 0)
                    setRenderer(renderer)
                    renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
                    renderer.glSurfaceView = this

                    val slop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
                    var downX = 0f
                    var downY = 0f
                    var downTime = 0L
                    var moved = false
                    var dragging = false

                    // Arraste de pontos existentes (ajuste fino) + toque simples para fixar ponto
                    setOnTouchListener { _, event ->
                        when (event.actionMasked) {
                            MotionEvent.ACTION_DOWN -> {
                                downX = event.x
                                downY = event.y
                                downTime = event.eventTime
                                moved = false
                                dragging = renderer.onTouchDown(event.x, event.y)
                                true
                            }
                            MotionEvent.ACTION_MOVE -> {
                                if (!moved && hypot(event.x - downX, event.y - downY) > slop) {
                                    moved = true
                                }
                                if (dragging) {
                                    renderer.onTouchMove(event.x, event.y)
                                }
                                true
                            }
                            MotionEvent.ACTION_UP -> {
                                if (dragging) {
                                    renderer.onTouchUp()
                                } else if (!moved && event.eventTime - downTime < TAP_MAX_DURATION_MS) {
                                    renderer.addPointAtReticle()
                                }
                                dragging = false
                                true
                            }
                            MotionEvent.ACTION_CANCEL -> {
                                if (dragging) {
                                    renderer.onTouchUp()
                                }
                                dragging = false
                                true
                            }
                            else -> false
                        }
                    }
                }
            }
        )

        // Etiquetas flutuantes nítidas projetadas sobre os pontos 3D
        if (state.mode != MeasureMode.LEVEL) {
            state.labels.forEachIndexed { index, label ->
                key(index) {
                    var pillSize by remember { mutableStateOf(IntSize.Zero) }
                    val bgColor = when {
                        label.isAccent -> Color(0xEB10B981)
                        label.isLive -> Color(0xD41E293B)
                        else -> Color(0xE80F172A)
                    }
                    Box(
                        modifier = Modifier
                            .onSizeChanged { pillSize = it }
                            .offset {
                                IntOffset(
                                    x = (label.x - pillSize.width * 0.5f).roundToInt(),
                                    y = (label.y - pillSize.height * 0.5f).roundToInt()
                                )
                            }
                            .clip(RoundedCornerShape(14.dp))
                            .background(bgColor)
                            .border(1.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(14.dp))
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = label.text,
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        // Sobreposição do Nível Digital
        if (state.mode == MeasureMode.LEVEL) {
            DigitalLevelOverlay(reading = levelReading)
        }

        // Barra Superior (Status AR + Unidades + Lanterna + Foto + Ajustes) e mensagem de orientação
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.statusBars)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Status do rastreamento + Nome do App
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color(0xCC0F172A))
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val dotColor = when {
                        !state.isTracking -> Color(0xFFEF4444)
                        state.hasSurfaceHit -> Color(0xFF10B981)
                        else -> Color(0xFFF59E0B)
                    }
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "OpenRuler",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                // Controles rápidos: Unidade, Lanterna, Foto, Ajustes
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Seletor cíclico de unidades
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(Color(0xCC0F172A))
                            .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(20.dp))
                            .clickable {
                                val allUnits = MeasureUnit.entries
                                val next = allUnits[(state.unit.ordinal + 1) % allUnits.size]
                                renderer.setUnit(next)
                            }
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = state.unit.label.uppercase(),
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    // Lanterna
                    IconButton(
                        onClick = {
                            renderer.toggleTorch { msg ->
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(
                                if (state.isTorchOn) Color(0xFFF59E0B) else Color(0xCC0F172A)
                            )
                    ) {
                        Icon(
                            imageVector = if (state.isTorchOn) {
                                Icons.Default.FlashlightOn
                            } else {
                                Icons.Default.FlashlightOff
                            },
                            contentDescription = "Lanterna",
                            tint = if (state.isTorchOn) Color.Black else Color.White,
                            modifier = Modifier.size(19.dp)
                        )
                    }

                    // Captura de Foto Limpa para Galeria
                    IconButton(
                        onClick = {
                            renderer.captureCleanPhoto { _, msg ->
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(Color(0xCC0F172A))
                    ) {
                        Icon(
                            imageVector = Icons.Default.CameraAlt,
                            contentDescription = "Salvar Foto",
                            tint = Color.White,
                            modifier = Modifier.size(19.dp)
                        )
                    }

                    // Calibração e dicas
                    IconButton(
                        onClick = { showSettings = true },
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(Color(0xCC0F172A))
                    ) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Calibração e dicas",
                            tint = if (state.calibrationFactor != 1f) Color(0xFF10B981) else Color.White,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }
            }

            // Mensagem de orientação (falha de rastreamento, distância fora da faixa, erro)
            if (state.statusMessage.isNotEmpty() && state.mode != MeasureMode.LEVEL) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(horizontal = 24.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xE6F59E0B))
                        .padding(horizontal = 14.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = state.statusMessage,
                        color = Color(0xFF111827),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }

        // Painel Inferior Estilo Apple Measure
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(bottom = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Leitura principal em destaque (toque para copiar o valor)
            if (state.mode != MeasureMode.LEVEL) {
                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(22.dp))
                        .background(Color(0xD80F172A))
                        .border(1.dp, Color.White.copy(alpha = 0.15f), RoundedCornerShape(22.dp))
                        .clickable(enabled = state.pointCount > 0) {
                            copyToClipboard(context, state.primaryReadout)
                        }
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = if (state.draggingAnchorIndex != null) {
                            "Arraste para ajuste fino"
                        } else {
                            state.primaryReadout
                        },
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center
                    )
                    if (state.secondaryReadout.isNotEmpty()) {
                        Text(
                            text = state.secondaryReadout,
                            color = Color(0xFF94A3B8),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            textAlign = TextAlign.Center
                        )
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
            }

            // Carrossel de Modos
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
            ) {
                MeasureMode.entries.forEach { mode ->
                    val selected = state.mode == mode
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(18.dp))
                            .background(
                                if (selected) Color.White else Color(0xB80F172A)
                            )
                            .clickable { renderer.setMode(mode) }
                            .padding(horizontal = 14.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = mode.label,
                            color = if (selected) Color(0xFF0F172A) else Color.White,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Botões de Ação (Desfazer | Adicionar Ponto + | Fechar/Limpar)
            if (state.mode != MeasureMode.LEVEL) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 32.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    // Desfazer último ponto
                    IconButton(
                        onClick = { renderer.undoLastPoint() },
                        enabled = state.pointCount > 0,
                        modifier = Modifier
                            .size(50.dp)
                            .clip(CircleShape)
                            .background(Color(0xCC0F172A))
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Undo,
                            contentDescription = "Desfazer",
                            tint = if (state.pointCount > 0) Color.White else Color.Gray
                        )
                    }

                    // Botão Central de Fixar Ponto (+)
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(
                                if (state.hasSurfaceHit) Color.White else Color.White.copy(alpha = 0.35f)
                            )
                            .border(4.dp, Color(0x660F172A), CircleShape)
                            .clickable(enabled = state.hasSurfaceHit) {
                                renderer.addPointAtReticle()
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = "Adicionar Ponto",
                            tint = Color(0xFF0F172A),
                            modifier = Modifier.size(34.dp)
                        )
                    }

                    // Fechar Polígono (no modo Área com >=3 pontos) ou Limpar Tudo
                    if (state.mode == MeasureMode.AREA && state.pointCount >= 3 && !state.isPolygonClosed) {
                        IconButton(
                            onClick = { renderer.closePolygon() },
                            modifier = Modifier
                                .size(50.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF10B981))
                        ) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = "Fechar Área",
                                tint = Color.White
                            )
                        }
                    } else {
                        IconButton(
                            onClick = { renderer.clearAll() },
                            enabled = state.pointCount > 0,
                            modifier = Modifier
                                .size(50.dp)
                                .clip(CircleShape)
                                .background(Color(0xCC0F172A))
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeleteOutline,
                                contentDescription = "Limpar",
                                tint = if (state.pointCount > 0) Color(0xFFF87171) else Color.Gray
                            )
                        }
                    }
                }
            }
        }
    }

    if (showSettings) {
        SettingsDialog(
            state = state,
            onDismiss = { showSettings = false },
            onApplyCalibration = { realMeters ->
                renderer.calibrateWithKnownLength(realMeters) { msg ->
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }
                showSettings = false
            },
            onResetCalibration = {
                renderer.resetCalibration { msg ->
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
                showSettings = false
            }
        )
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("OpenRuler", text))
    // A partir do Android 13 o sistema já exibe a confirmação de cópia
    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
        Toast.makeText(context, "Copiado: $text", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun SettingsDialog(
    state: ArUiSnapshot,
    onDismiss: () -> Unit,
    onApplyCalibration: (Float) -> Unit,
    onResetCalibration: () -> Unit
) {
    var realCmText by remember { mutableStateOf("") }
    val rawMeters = state.rawLinearMeters
    val realCm = realCmText.replace(',', '.').toFloatOrNull()
    val canApply = rawMeters != null && realCm != null && realCm > 0f

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Calibração e dicas") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = "Calibração de escala",
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "1. Apoie um objeto de comprimento conhecido (por exemplo, uma régua de 30 cm) " +
                        "a 0,5–1 m do celular.\n" +
                        "2. No modo Linear, marque as duas extremidades.\n" +
                        "3. Volte aqui, informe o comprimento real em cm e toque em Aplicar.",
                    fontSize = 13.sp
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (rawMeters != null) {
                        "Medição atual (sem calibração): " +
                            MeasurementEngine.formatDistance(rawMeters, MeasureUnit.CM)
                    } else {
                        "Nenhuma medição Linear com 2 pontos no momento."
                    },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    text = "Fator ativo: " + String.format(ptBrLocale, "%.4f", state.calibrationFactor),
                    fontSize = 13.sp
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = realCmText,
                    onValueChange = { realCmText = it },
                    label = { Text("Comprimento real (cm)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "O fator corrige erro de escala proporcional (aceita de 0,80 a 1,25). " +
                        "Ele não elimina o ruído de posicionamento de cada ponto.",
                    fontSize = 12.sp,
                    color = Color(0xFF94A3B8)
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "Dicas de uso",
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "• Toque na tela ou no botão + para fixar o ponto sob a mira.\n" +
                        "• Arraste um ponto para ajuste fino; o ponto sobe acima do dedo.\n" +
                        "• Toque na leitura inferior para copiar o valor.\n" +
                        "• Mantenha de 0,2 m a 3 m da superfície e mova o celular devagar antes de medir.\n" +
                        "• No modo Área, toque no 1º ponto (a mira fica verde) ou em ✓ para fechar.",
                    fontSize = 13.sp
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val cm = realCm
                    if (cm != null) onApplyCalibration(cm / 100f)
                },
                enabled = canApply
            ) {
                Text("Aplicar")
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onResetCalibration) { Text("Restaurar") }
                TextButton(onClick = onDismiss) { Text("Fechar") }
            }
        }
    )
}

@Composable
private fun DigitalLevelOverlay(reading: LevelReading) {
    val hasReading = reading.orientation != LevelOrientation.NONE
    val isLevel = hasReading && reading.isLevel
    val accentColor = if (isLevel) Color(0xFF10B981) else Color.White

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(if (isLevel) Color(0x3310B981) else Color(0x44000000)),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Canvas(modifier = Modifier.size(240.dp)) {
                val center = Offset(size.width * 0.5f, size.height * 0.5f)
                val outerRadius = size.minDimension * 0.44f

                drawCircle(
                    color = accentColor.copy(alpha = 0.5f),
                    radius = outerRadius,
                    center = center,
                    style = Stroke(width = 4f)
                )
                drawCircle(
                    color = accentColor,
                    radius = 28f,
                    center = center,
                    style = Stroke(width = 3f)
                )

                if (hasReading) {
                    // A bolha se desloca para o lado mais alto, como em um nível real
                    val maxShift = outerRadius * 0.75f
                    val dx = reading.bubbleX * maxShift
                    val dy = -reading.bubbleY * maxShift
                    drawCircle(
                        color = accentColor.copy(alpha = 0.85f),
                        radius = 24f,
                        center = Offset(center.x + dx, center.y + dy)
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            Text(
                text = if (hasReading) {
                    String.format(ptBrLocale, "%.1f°", reading.tiltDegrees)
                } else {
                    "—"
                },
                color = accentColor,
                fontSize = 36.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = reading.orientation.hint,
                color = Color(0xFFCBD5E1),
                fontSize = 13.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp)
            )
        }
    }
}
