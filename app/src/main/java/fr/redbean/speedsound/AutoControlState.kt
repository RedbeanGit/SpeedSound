package fr.redbean.speedsound

/**
 * Decides whether automatic speed-based volume control should be running.
 *
 * Pure logic with no Android dependencies, so it can be unit-tested directly.
 * The service owns one instance and feeds it events; the UI only reads the result.
 *
 * Inputs:
 *  - [armed]: user preference "start/stop automatically with the chosen headset"
 *  - [headsetConnected]: the chosen headset is connected (the service applies the
 *    disconnect grace period *before* calling [onHeadsetDisconnected])
 *  - [forcedOn]: the user switched automatic control on manually
 *  - [pausedByUser]: the user switched it off while the headset was connected;
 *    cleared by the next headset connect (or by switching it on again)
 *
 * Rules:
 *  - active = forcedOn || (armed && headsetConnected && !pausedByUser)
 *  - Switching on manually forces it on until switched off, regardless of the headset.
 *  - Switching off while armed with the headset connected pauses until the headset
 *    next connects.
 */
class AutoControlState(
    armed: Boolean = false,
    forcedOn: Boolean = false
) {

    enum class Status {
        /** Not armed and not forced on. */
        IDLE,
        /** Armed, waiting for the headset. */
        WAITING,
        /** Speed-based volume control is running. */
        ACTIVE,
        /** Armed and the headset is connected, but the user switched control off. */
        PAUSED
    }

    var armed: Boolean = armed
        private set

    var headsetConnected: Boolean = false
        private set

    var forcedOn: Boolean = forcedOn
        private set

    var pausedByUser: Boolean = false
        private set

    /** True when GPS and volume control should be running. */
    val active: Boolean
        get() = forcedOn || (armed && headsetConnected && !pausedByUser)

    val status: Status
        get() = when {
            active -> Status.ACTIVE
            armed && headsetConnected && pausedByUser -> Status.PAUSED
            armed -> Status.WAITING
            else -> Status.IDLE
        }

    /**
     * Armed preference changed. Disarming forgets the headset state and any pause;
     * the service stops watching the headset, and re-queries it when re-armed.
     */
    fun setArmed(value: Boolean) {
        armed = value
        if (!value) {
            headsetConnected = false
            pausedByUser = false
        }
    }

    /** The chosen headset connected (or was found already connected). */
    fun onHeadsetConnected() {
        // Only a real disconnected -> connected transition clears a pause, so a
        // repeated "connected" event cannot silently undo the user's switch-off.
        if (!headsetConnected) pausedByUser = false
        headsetConnected = true
    }

    /** The chosen headset has been gone for longer than the grace period. */
    fun onHeadsetDisconnected() {
        headsetConnected = false
        pausedByUser = false
    }

    /** The user flipped the manual "Automatic control" switch. */
    fun onManualSwitch(on: Boolean) {
        if (on) {
            forcedOn = true
            pausedByUser = false
        } else {
            forcedOn = false
            pausedByUser = armed && headsetConnected
        }
    }
}
