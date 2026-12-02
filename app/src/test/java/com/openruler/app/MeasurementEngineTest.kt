package com.openruler.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class MeasurementEngineTest {

    private val delta = 1e-3f

    private fun p(x: Float, y: Float, z: Float) = floatArrayOf(x, y, z)

    private fun rad(deg: Double): Double = deg * PI / 180.0

    @Test
    fun distance3D_pitagoras() {
        assertEquals(5f, MeasurementEngine.distance3D(p(0f, 0f, 0f), p(3f, 4f, 0f)), delta)
    }

    @Test
    fun polylineLength_abertaEFechada() {
        val sq = listOf(p(0f, 0f, 0f), p(1f, 0f, 0f), p(1f, 0f, 1f), p(0f, 0f, 1f))
        assertEquals(3f, MeasurementEngine.polylineLength(sq, closed = false), delta)
        assertEquals(4f, MeasurementEngine.polylineLength(sq, closed = true), delta)
    }

    @Test
    fun polygonArea_quadradoRetanguloETriangulo() {
        val square = listOf(p(0f, 0f, 0f), p(1f, 0f, 0f), p(1f, 0f, 1f), p(0f, 0f, 1f))
        assertEquals(1f, MeasurementEngine.polygonArea3D(square), delta)

        val rect = listOf(p(0f, 1f, 0f), p(2f, 1f, 0f), p(2f, 1f, 3f), p(0f, 1f, 3f))
        assertEquals(6f, MeasurementEngine.polygonArea3D(rect), delta)

        val tri = listOf(p(0f, 0f, 0f), p(1f, 0f, 0f), p(0f, 1f, 0f))
        assertEquals(0.5f, MeasurementEngine.polygonArea3D(tri), delta)
    }

    @Test
    fun angle_90e45graus() {
        val v = p(0f, 0f, 0f)
        assertEquals(90f, MeasurementEngine.angleDegrees3D(p(1f, 0f, 0f), v, p(0f, 1f, 0f)), 0.01f)
        assertEquals(45f, MeasurementEngine.angleDegrees3D(p(1f, 0f, 0f), v, p(1f, 1f, 0f)), 0.01f)
    }

    @Test
    fun verticalTopPoint_encontraTopoSobreABase() {
        val cam = p(0f, 0f, 0f)
        val base = p(0f, -1.5f, -2f)
        val n = sqrt(5.0).toFloat()
        val fwd = p(0f, 1f / n, -2f / n)
        val top = MeasurementEngine.computeVerticalTopPoint(base, cam, fwd)
        assertEquals(0f, top[0], delta)
        assertEquals(1.0f, top[1], delta)
        assertEquals(-2f, top[2], delta)
    }

    @Test
    fun formatacao_ptBr() {
        assertEquals("123,4 cm", MeasurementEngine.formatDistance(1.234f, MeasureUnit.CM))
        assertEquals("500 mm", MeasurementEngine.formatDistance(0.5f, MeasureUnit.MM))
        assertEquals("2,00 m²", MeasurementEngine.formatArea(2f, MeasureUnit.M))
        assertEquals("90,0°", MeasurementEngine.formatAngle(90f))
    }

    @Test
    fun calibracao_aplicaFatorEmDistanciaEArea() {
        assertEquals("200,0 cm", MeasurementEngine.formatDistance(1f, MeasureUnit.CM, 2f))
        assertEquals("4,00 m²", MeasurementEngine.formatArea(1f, MeasureUnit.M, 2f))
    }

    @Test
    fun calibracao_fatorValidoEInvalido() {
        val ok = MeasurementEngine.calibrationFactorFor(0.30f, 0.31f)
        assertNotNull(ok)
        assertEquals(1.0333f, ok!!, 0.001f)
        assertNull(MeasurementEngine.calibrationFactorFor(0.30f, 0.60f))
        assertNull(MeasurementEngine.calibrationFactorFor(0.01f, 0.01f))
        assertNull(MeasurementEngine.calibrationFactorFor(0.30f, 0f))
        assertTrue(MeasurementEngine.isValidCalibrationFactor(1f))
        assertFalse(MeasurementEngine.isValidCalibrationFactor(Float.NaN))
    }

    @Test
    fun accuracyHint_porDistancia() {
        assertEquals(AccuracyHint.TOO_CLOSE, MeasurementEngine.accuracyHintFor(0.10f))
        assertEquals(AccuracyHint.GOOD, MeasurementEngine.accuracyHintFor(1.0f))
        assertEquals(AccuracyHint.FAR, MeasurementEngine.accuracyHintFor(4.0f))
    }

    @Test
    fun steadyAverage_aceitaEstavelERejeitaInstavel() {
        val steady = (0 until 10).map { i ->
            TimedPoint(i * 10_000_000L, p(1f + (i % 2) * 0.001f, 0f, 0f))
        }
        val avg = MeasurementEngine.steadyAverage(steady, 0L, 100_000_000L, 0.01f, 3)
        assertNotNull(avg)
        assertEquals(1.0005f, avg!![0], 0.0006f)

        val moving = (0 until 10).map { i -> TimedPoint(i * 10_000_000L, p(i * 0.05f, 0f, 0f)) }
        assertNull(MeasurementEngine.steadyAverage(moving, 0L, 100_000_000L, 0.01f, 3))

        assertNull(MeasurementEngine.steadyAverage(steady, 0L, 15_000_000L, 0.01f, 5))
    }

    @Test
    fun nivel_celularDeitado() {
        val level = MeasurementEngine.computeLevel(0f, 0f, 9.81f)
        assertEquals(LevelOrientation.FLAT, level.orientation)
        assertTrue(level.isLevel)
        assertEquals(0f, level.tiltDegrees, 0.01f)

        val a = rad(5.0)
        val tilted = MeasurementEngine.computeLevel(0f, (9.81 * sin(a)).toFloat(), (9.81 * cos(a)).toFloat())
        assertEquals(LevelOrientation.FLAT, tilted.orientation)
        assertFalse(tilted.isLevel)
        assertEquals(5f, tilted.tiltDegrees, 0.01f)
        assertEquals(0.5f, tilted.bubbleY, 0.01f)
        assertEquals(0f, tilted.bubbleX, 0.01f)
    }

    @Test
    fun nivel_celularEmPeEDeLado() {
        val portrait = MeasurementEngine.computeLevel(0f, 9.81f, 0f)
        assertEquals(LevelOrientation.EDGE_PORTRAIT, portrait.orientation)
        assertTrue(portrait.isLevel)

        val a = rad(3.0)
        val portraitTilt = MeasurementEngine.computeLevel(
            (9.81 * sin(a)).toFloat(), (9.81 * cos(a)).toFloat(), 0f
        )
        assertEquals(3f, portraitTilt.tiltDegrees, 0.01f)
        assertEquals(0.3f, portraitTilt.bubbleX, 0.01f)

        val b = rad(2.0)
        val landscape = MeasurementEngine.computeLevel(
            (9.81 * cos(b)).toFloat(), (9.81 * sin(b)).toFloat(), 0f
        )
        assertEquals(LevelOrientation.EDGE_LANDSCAPE, landscape.orientation)
        assertEquals(2f, landscape.tiltDegrees, 0.01f)
    }

    @Test
    fun nivel_diagonalNaoTemLeitura() {
        val r = MeasurementEngine.computeLevel(6.9f, 6.9f, 0f)
        assertEquals(LevelOrientation.NONE, r.orientation)
        assertFalse(r.isLevel)
    }
}
