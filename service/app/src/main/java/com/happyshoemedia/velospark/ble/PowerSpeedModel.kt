package com.happyshoemedia.velospark.ble

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Speed-from-power polynomial model (derived from PeloMon by Imran Haque).
 *
 * Computes indicated speed as a two-piece polynomial function of power:
 * - For P < 26W (driveline/ground friction regime):
 *     speed = 0.057 - 0.172*r + 0.759*r^2 - 0.079*r^3
 * - For P >= 26W (aerodynamic drag regime):
 *     speed = -1.635 + 2.325*r - 0.064*r^2 + 0.001*r^3
 * where r = sqrt(power), and speed is in mph.
 */
object PowerSpeedModel {

    const val MPH_TO_METERS_PER_SEC = 0.44704

    /**
     * Calculates indicated speed in mph from power in Watts.
     *
     * @param watts Instantaneous power in Watts.
     * @return Simulated speed in miles per hour (mph), non-negative and finite.
     */
    fun powerToSpeedMph(watts: Double): Double {
        if (!watts.isFinite() || watts <= 0.0) return 0.0
        val r = sqrt(watts)
        val r2 = r * r
        val r3 = r2 * r
        val speed = if (watts < 26.0) {
            0.057 - 0.172 * r + 0.759 * r2 - 0.079 * r3
        } else {
            -1.635 + 2.325 * r - 0.064 * r2 + 0.001 * r3
        }
        return max(0.0, speed)
    }

    /**
     * Calculates indicated speed in meters per second (m/s) from power in Watts.
     *
     * @param watts Instantaneous power in Watts.
     * @return Speed in m/s.
     */
    fun powerToSpeedMps(watts: Double): Double {
        return powerToSpeedMph(watts) * MPH_TO_METERS_PER_SEC
    }
}
