package com.openruler.app

import android.content.Context

/**
 * Preferências persistentes do OpenRuler (unidade, modo e fator de calibração de escala).
 */
class AppSettings(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var unit: MeasureUnit
        get() = runCatching {
            MeasureUnit.valueOf(prefs.getString(KEY_UNIT, MeasureUnit.CM.name) ?: MeasureUnit.CM.name)
        }.getOrDefault(MeasureUnit.CM)
        set(value) {
            prefs.edit().putString(KEY_UNIT, value.name).apply()
        }

    var mode: MeasureMode
        get() = runCatching {
            MeasureMode.valueOf(prefs.getString(KEY_MODE, MeasureMode.LINEAR.name) ?: MeasureMode.LINEAR.name)
        }.getOrDefault(MeasureMode.LINEAR)
        set(value) {
            prefs.edit().putString(KEY_MODE, value.name).apply()
        }

    /** Fator multiplicativo aplicado a todas as distâncias (área usa o fator ao quadrado). */
    var calibrationFactor: Float
        get() {
            val stored = prefs.getFloat(KEY_CALIBRATION, 1f)
            return if (MeasurementEngine.isValidCalibrationFactor(stored)) stored else 1f
        }
        set(value) {
            prefs.edit().putFloat(KEY_CALIBRATION, value).apply()
        }

    private companion object {
        const val PREFS_NAME = "openruler_prefs"
        const val KEY_UNIT = "unit"
        const val KEY_MODE = "mode"
        const val KEY_CALIBRATION = "calibration_factor"
    }
}
