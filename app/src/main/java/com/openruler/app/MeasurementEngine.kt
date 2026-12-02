package com.openruler.app

import android.opengl.Matrix
import java.util.Locale
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

enum class MeasureMode(val label: String) {
    LINEAR("Linear"),
    CHAIN("Contínuo"),
    AREA("Área"),
    HEIGHT("Altura"),
    ANGLE("Ângulo"),
    LEVEL("Nível")
}

enum class MeasureUnit(
    val label: String,
    val factorFromMeters: Float,
    val decimals: Int
) {
    MM("mm", 1000f, 0),
    CM("cm", 100f, 1),
    M("m", 1f, 2),
    IN("pol", 39.37008f, 1),
    FT("pés", 3.28084f, 2)
}

/** Faixa de distância câmera-superfície usada para orientar o usuário. */
enum class AccuracyHint {
    GOOD,
    TOO_CLOSE,
    FAR
}

data class ScreenLabel(
    val text: String,
    val x: Float,
    val y: Float,
    val isLive: Boolean = false,
    val isAccent: Boolean = false
)

data class ArUiSnapshot(
    val isTracking: Boolean = false,
    val hasSurfaceHit: Boolean = false,
    val isSnapped: Boolean = false,
    val mode: MeasureMode = MeasureMode.LINEAR,
    val unit: MeasureUnit = MeasureUnit.CM,
    val isTorchOn: Boolean = false,
    val pointCount: Int = 0,
    val isPolygonClosed: Boolean = false,
    val primaryReadout: String = "Aponte para uma superfície",
    val secondaryReadout: String = "",
    val labels: List<ScreenLabel> = emptyList(),
    val draggingAnchorIndex: Int? = null,
    /** Mensagem de status/orientação (falha de rastreamento, distância, erro de sessão). */
    val statusMessage: String = "",
    val accuracyHint: AccuracyHint = AccuracyHint.GOOD,
    /** Distância câmera-mira em metros (0 quando não há superfície detectada). */
    val reticleDistanceMeters: Float = 0f,
    /** Fator de calibração de escala ativo (1.0 = sem calibração). */
    val calibrationFactor: Float = 1f,
    /** Comprimento bruto (sem calibração) do modo Linear com 2 pontos; null caso contrário. */
    val rawLinearMeters: Float? = null
)

enum class LevelOrientation(val hint: String) {
    FLAT("Celular deitado (superfície plana)"),
    EDGE_PORTRAIT("Celular em pé (inclinação lateral)"),
    EDGE_LANDSCAPE("Celular de lado (borda longa)"),
    NONE("Deite o celular ou apoie-o em pé sobre a borda")
}

/**
 * Leitura do nível digital.
 * [bubbleX] e [bubbleY] variam de -1 a 1 (X positivo = direita, Y positivo = acima),
 * e a bolha se desloca em direção ao lado MAIS ALTO, como em um nível de bolha real.
 */
data class LevelReading(
    val tiltDegrees: Float,
    val bubbleX: Float,
    val bubbleY: Float,
    val orientation: LevelOrientation,
    val isLevel: Boolean
)

/** Amostra de posição 3D com carimbo de tempo (ns), usada para estabilizar o ponto no toque. */
class TimedPoint(val timeNs: Long, val pos: FloatArray)

object MeasurementEngine {

    private val ptBr: Locale = Locale.forLanguageTag("pt-BR")

    /** Faixa de distância (m) em que o ARCore entrega melhor precisão (heurística, ajustável). */
    const val MIN_RELIABLE_DISTANCE_M = 0.20f
    const val MAX_RELIABLE_DISTANCE_M = 3.0f

    /** Faixa aceita para o fator de calibração de escala. */
    const val MIN_CALIBRATION_FACTOR = 0.80f
    const val MAX_CALIBRATION_FACTOR = 1.25f

    /** Inclinação (graus) correspondente ao deslocamento máximo da bolha. */
    const val LEVEL_FULL_SCALE_DEG = 10f

    fun formatDistance(meters: Float, unit: MeasureUnit, scale: Float = 1f): String {
        val value = meters * scale * unit.factorFromMeters
        val pattern = "%.${unit.decimals}f %s"
        return String.format(ptBr, pattern, value, unit.label)
    }

    fun formatArea(sqMeters: Float, unit: MeasureUnit, scale: Float = 1f): String {
        val factorSq = unit.factorFromMeters * unit.factorFromMeters
        val value = sqMeters * scale * scale * factorSq
        val decimals = if (unit == MeasureUnit.MM) 0 else 2
        val pattern = "%.${decimals}f %s²"
        return String.format(ptBr, pattern, value, unit.label)
    }

    fun formatAngle(degrees: Float): String {
        return String.format(ptBr, "%.1f°", degrees)
    }

    fun distance3D(a: FloatArray, b: FloatArray): Float {
        val dx = a[0] - b[0]
        val dy = a[1] - b[1]
        val dz = a[2] - b[2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    fun midpoint3D(a: FloatArray, b: FloatArray): FloatArray {
        return floatArrayOf(
            (a[0] + b[0]) * 0.5f,
            (a[1] + b[1]) * 0.5f,
            (a[2] + b[2]) * 0.5f
        )
    }

    fun centroid3D(points: List<FloatArray>): FloatArray {
        if (points.isEmpty()) return floatArrayOf(0f, 0f, 0f)
        var sx = 0f
        var sy = 0f
        var sz = 0f
        for (p in points) {
            sx += p[0]
            sy += p[1]
            sz += p[2]
        }
        val n = points.size.toFloat()
        return floatArrayOf(sx / n, sy / n, sz / n)
    }

    /** Perímetro da poligonal; fecha o último ponto no primeiro quando [closed] é verdadeiro. */
    fun polylineLength(points: List<FloatArray>, closed: Boolean): Float {
        if (points.size < 2) return 0f
        var total = 0f
        for (i in 0 until points.size - 1) {
            total += distance3D(points[i], points[i + 1])
        }
        if (closed && points.size > 2) {
            total += distance3D(points.last(), points.first())
        }
        return total
    }

    /**
     * Calcula a área de qualquer polígono planar 3D usando o método vetorial de Newell.
     */
    fun polygonArea3D(points: List<FloatArray>): Float {
        if (points.size < 3) return 0f
        var nx = 0f
        var ny = 0f
        var nz = 0f
        for (i in points.indices) {
            val curr = points[i]
            val next = points[(i + 1) % points.size]
            nx += (curr[1] - next[1]) * (curr[2] + next[2])
            ny += (curr[2] - next[2]) * (curr[0] + next[0])
            nz += (curr[0] - next[0]) * (curr[1] + next[1])
        }
        return 0.5f * sqrt(nx * nx + ny * ny + nz * nz)
    }

    /**
     * Calcula o ângulo interno (em graus) no vértice entre os segmentos (a - vertex) e (c - vertex).
     */
    fun angleDegrees3D(a: FloatArray, vertex: FloatArray, c: FloatArray): Float {
        val ux = a[0] - vertex[0]
        val uy = a[1] - vertex[1]
        val uz = a[2] - vertex[2]
        val vx = c[0] - vertex[0]
        val vy = c[1] - vertex[1]
        val vz = c[2] - vertex[2]
        val magU = sqrt(ux * ux + uy * uy + uz * uz)
        val magV = sqrt(vx * vx + vy * vy + vz * vz)
        if (magU < 1e-5f || magV < 1e-5f) return 0f
        val cosTheta = ((ux * vx + uy * vy + uz * vz) / (magU * magV)).coerceIn(-1f, 1f)
        return Math.toDegrees(acos(cosTheta.toDouble())).toFloat()
    }

    /**
     * Projeta o raio central da câmera sobre o eixo vertical gravitacional Y passando por [base].
     * Permite medir alturas de paredes/portas sem depender de textura no topo.
     * [camForward] deve ser um vetor unitário.
     */
    fun computeVerticalTopPoint(
        base: FloatArray,
        camPos: FloatArray,
        camForward: FloatArray
    ): FloatArray {
        val wx = base[0] - camPos[0]
        val wy = base[1] - camPos[1]
        val wz = base[2] - camPos[2]
        val dy = camForward[1]
        val denom = 1f - dy * dy
        if (denom < 1e-4f) {
            return floatArrayOf(base[0], base[1], base[2])
        }
        val dDotW = camForward[0] * wx + camForward[1] * wy + camForward[2] * wz
        val t = ((dy * dDotW - wy) / denom).coerceAtLeast(0f)
        return floatArrayOf(base[0], base[1] + t, base[2])
    }

    /**
     * Converte coordenadas 3D do mundo ARCore para pixels 2D na tela.
     */
    fun projectToScreen(
        worldPos: FloatArray,
        vpMatrix: FloatArray,
        viewportWidth: Int,
        viewportHeight: Int
    ): Pair<Float, Float>? {
        if (viewportWidth <= 0 || viewportHeight <= 0) return null
        val worldVec = floatArrayOf(worldPos[0], worldPos[1], worldPos[2], 1f)
        val clipVec = FloatArray(4)
        Matrix.multiplyMV(clipVec, 0, vpMatrix, 0, worldVec, 0)
        if (clipVec[3] <= 0.001f) return null
        val ndcX = clipVec[0] / clipVec[3]
        val ndcY = clipVec[1] / clipVec[3]
        if (ndcX < -1.25f || ndcX > 1.25f || ndcY < -1.25f || ndcY > 1.25f) return null
        val sx = (ndcX + 1f) * 0.5f * viewportWidth
        val sy = (1f - ndcY) * 0.5f * viewportHeight
        return Pair(sx, sy)
    }

    // ------------------------------------------------------------------------------------
    // Precisão
    // ------------------------------------------------------------------------------------

    fun accuracyHintFor(distanceMeters: Float): AccuracyHint = when {
        distanceMeters <= 0f -> AccuracyHint.GOOD
        distanceMeters < MIN_RELIABLE_DISTANCE_M -> AccuracyHint.TOO_CLOSE
        distanceMeters > MAX_RELIABLE_DISTANCE_M -> AccuracyHint.FAR
        else -> AccuracyHint.GOOD
    }

    /**
     * Média das amostras no intervalo [fromNs, toNs], aceita apenas se o conjunto estiver
     * estável (maior desvio em relação à média <= [maxSpreadMeters]) e tiver [minSamples] amostras.
     * Usada para capturar a posição ANTES do tremor causado pelo toque no botão.
     */
    fun steadyAverage(
        samples: List<TimedPoint>,
        fromNs: Long,
        toNs: Long,
        maxSpreadMeters: Float,
        minSamples: Int
    ): FloatArray? {
        val window = samples.filter { it.timeNs in fromNs..toNs }
        if (window.size < minSamples) return null
        val mean = centroid3D(window.map { it.pos })
        for (s in window) {
            if (distance3D(mean, s.pos) > maxSpreadMeters) return null
        }
        return mean
    }

    fun isValidCalibrationFactor(factor: Float): Boolean {
        return !factor.isNaN() && factor in MIN_CALIBRATION_FACTOR..MAX_CALIBRATION_FACTOR
    }

    /**
     * Fator = comprimento real / comprimento medido. Retorna null se a medição for curta demais
     * (< 5 cm), se o valor real for inválido ou se o fator ficar fora da faixa aceita.
     */
    fun calibrationFactorFor(measuredMeters: Float, realMeters: Float): Float? {
        if (measuredMeters < 0.05f || realMeters <= 0f) return null
        val factor = realMeters / measuredMeters
        return if (isValidCalibrationFactor(factor)) factor else null
    }

    // ------------------------------------------------------------------------------------
    // Nível digital (vetor de gravidade em coordenadas do aparelho: x direita, y topo, z tela)
    // ------------------------------------------------------------------------------------

    fun computeLevel(gx: Float, gy: Float, gz: Float, toleranceDeg: Float = 0.5f): LevelReading {
        val g = sqrt(gx * gx + gy * gy + gz * gz)
        if (g < 1e-3f) {
            return LevelReading(0f, 0f, 0f, LevelOrientation.NONE, false)
        }
        val nx = (gx / g).coerceIn(-1f, 1f)
        val ny = (gy / g).coerceIn(-1f, 1f)
        val nz = (gz / g).coerceIn(-1f, 1f)

        return when {
            abs(nz) >= 0.8f -> {
                val tilt = Math.toDegrees(acos(abs(nz).toDouble())).toFloat()
                val ax = Math.toDegrees(asin(nx.toDouble())).toFloat()
                val ay = Math.toDegrees(asin(ny.toDouble())).toFloat()
                LevelReading(
                    tiltDegrees = tilt,
                    bubbleX = (ax / LEVEL_FULL_SCALE_DEG).coerceIn(-1f, 1f),
                    bubbleY = (ay / LEVEL_FULL_SCALE_DEG).coerceIn(-1f, 1f),
                    orientation = LevelOrientation.FLAT,
                    isLevel = tilt < toleranceDeg
                )
            }
            abs(ny) >= 0.8f -> {
                val angle = Math.toDegrees(atan2(nx.toDouble(), abs(ny).toDouble())).toFloat()
                LevelReading(
                    tiltDegrees = abs(angle),
                    bubbleX = (angle / LEVEL_FULL_SCALE_DEG).coerceIn(-1f, 1f),
                    bubbleY = 0f,
                    orientation = LevelOrientation.EDGE_PORTRAIT,
                    isLevel = abs(angle) < toleranceDeg
                )
            }
            abs(nx) >= 0.8f -> {
                val angle = Math.toDegrees(asin(ny.toDouble())).toFloat()
                LevelReading(
                    tiltDegrees = abs(angle),
                    bubbleX = 0f,
                    bubbleY = (angle / LEVEL_FULL_SCALE_DEG).coerceIn(-1f, 1f),
                    orientation = LevelOrientation.EDGE_LANDSCAPE,
                    isLevel = abs(angle) < toleranceDeg
                )
            }
            else -> LevelReading(0f, 0f, 0f, LevelOrientation.NONE, false)
        }
    }
}
