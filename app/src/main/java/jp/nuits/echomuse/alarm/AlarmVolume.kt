package jp.nuits.echomuse.alarm

internal object AlarmVolume {
    const val DEFAULT = 50
    const val STEP = 5

    fun clamp(percent: Int) = percent.coerceIn(1, 100)

    // A quadratic fader gives finer adjustments near the quiet end. Never change
    // system volume, so other apps and Muse calls keep their own settings.
    fun gain(percent: Int, quiet: Boolean = false): Float {
        val level = clamp(percent) / 100f
        return level * level * if (quiet) 0.35f else 1f
    }
}
