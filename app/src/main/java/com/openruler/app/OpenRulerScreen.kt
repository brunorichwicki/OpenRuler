package com.openruler.app

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.GLSurfaceView
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.FlashlightOff
import androidx.compose.material.icons.filled.FlashlightOn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

@SuppressLint("ClickableViewAccessibility")
@Composable
fun OpenRulerScreen(renderer: ArRenderer) {
    val context = LocalContext.current
    val view = LocalView.current
    val state by renderer.uiState.collectAsState()

    var pitchDeg by remember { mutableFloatStateOf(0f) }
    var rollDeg by remember { mutableFloatStateOf(0f) }
    var wasLevel by remember { mutableStateOf(false) }

    // Sensor de nível digital ativo quando modo == LEVEL
    DisposableEffect(state.mode) {
        if (state.mode != MeasureMode.LEVEL) {
            return@DisposableEffect onDispose {}
        }
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val rotSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val rotMatrix = FloatArray(9)
                val orientation = FloatArray(3)
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                SensorManager.getOrientation(rotMatrix, orientation)
                val p = Math.toDegrees(orientation[1].toDouble()).toFloat()
                val r = Math.toDegrees(orientation[2].toDouble()).toFloat()
                pitchDeg = p
                rollDeg = r
                val leveled = abs(p) < 0.5f && abs(r) < 0.5f
                if (leveled && !wasLevel) {
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                }
                wasLevel = leveled
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        if (rotSensor != null) {
            sensorManager.registerListener(listener, rotSensor, SensorManager.SENSOR_DELAY_UI)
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

                    setOnTouchListener { _, event ->
                        when (event.action) {
                            MotionEvent.ACTION_DOWN -> renderer.onTouchDown(event.x, event.y)
                            MotionEvent.ACTION_MOVE -> {
                                renderer.onTouchMove(event.x, event.y)
                                true
                            }
                            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                renderer.onTouchUp()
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
            state.labels.forEach { label ->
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

        // Sobreposição do Nível Digital
        if (state.mode == MeasureMode.LEVEL) {
            DigitalLevelOverlay(pitchDeg = pitchDeg, rollDeg = rollDeg)
        }

        // Barra Superior (Status AR + Unidades + Lanterna + Foto Limpa)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.statusBars)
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

            // Controles rápidos: Unidade, Lanterna, Foto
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
            // Leitura principal em destaque
            if (state.mode != MeasureMode.LEVEL) {
                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(22.dp))
                        .background(Color(0xD80F172A))
                        .border(1.dp, Color.White.copy(alpha = 0.15f), RoundedCornerShape(22.dp))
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
                        fontWeight = FontWeight.Bold
                    )
                    if (state.secondaryReadout.isNotEmpty()) {
                        Text(
                            text = state.secondaryReadout,
                            color = Color(0xFF94A3B8),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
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
}

@Composable
private fun DigitalLevelOverlay(pitchDeg: Float, rollDeg: Float) {
    val isLevel = abs(pitchDeg) < 0.5f && abs(rollDeg) < 0.5f
    val accentColor = if (isLevel) Color(0xFF10B981) else Color.White
    val totalTilt = asin(
        (sin(Math.toRadians(pitchDeg.toDouble())).let { it * it } +
            sin(Math.toRadians(rollDeg.toDouble())).let { it * it })
            .coerceIn(0.0, 1.0)
            .let { sqrt(it) }
    ).let { Math.toDegrees(it).toFloat() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(if (isLevel) Color(0x3310B981) else Color(0x44000000)),
        contentAlignment = Alignment.Center
    ) {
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

            // Bolha dinâmica proporcional à inclinação
            val maxShift = outerRadius * 0.75f
            val dx = (rollDeg / 45f).coerceIn(-1f, 1f) * maxShift
            val dy = (-pitchDeg / 45f).coerceIn(-1f, 1f) * maxShift
            drawCircle(
                color = accentColor.copy(alpha = 0.85f),
                radius = 24f,
                center = Offset(center.x + dx, center.y + dy)
            )
        }

        Text(
            text = String.format(Locale.forLanguageTag("pt-BR"), "%.1f°", totalTilt),
            color = accentColor,
            fontSize = 36.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.offset(y = 148.dp)
        )
    }
}
