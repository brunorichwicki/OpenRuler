package com.openruler.app

import android.opengl.Matrix
import java.util.Locale
import kotlin.math.acos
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
    val draggingAnchorIndex: Int? = null
)

object MeasurementEngine {

    private val ptBr: Locale = Locale.forLanguageTag("pt-BR")

    fun formatDistance(meters: Float, unit: MeasureUnit): String {
        val value = meters * unit.factorFromMeters
        val pattern = "%.${unit.decimals}f %s"
        return String.format(ptBr, pattern, value, unit.label)
    }

    fun formatArea(sqMeters: Float, unit: MeasureUnit): String {
        val factorSq = unit.factorFromMeters * unit.factorFromMeters
        val value = sqMeters * factorSq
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
}
