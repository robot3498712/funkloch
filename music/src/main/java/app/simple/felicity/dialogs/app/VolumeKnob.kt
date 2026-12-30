package app.simple.felicity.dialogs.app

import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.dynamicanimation.animation.SpringForce
import androidx.fragment.app.FragmentManager
import app.simple.felicity.databinding.DialogVolumeKnobBinding
import app.simple.felicity.decorations.knobs.FelicityKnobListener
import app.simple.felicity.engine.audio.FineVolume
import app.simple.felicity.extensions.dialogs.ScopedBottomSheetFragment
import app.simple.felicity.preferences.EqualizerPreferences
import kotlin.math.pow
import kotlin.math.roundToInt

class VolumeKnob : ScopedBottomSheetFragment() {

    private lateinit var binding: DialogVolumeKnobBinding

    private var closeRunnable: Runnable? = null
    private val closeHandler = Handler(Looper.getMainLooper())
    private var interacting = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        binding = DialogVolumeKnobBinding.inflate(inflater, container, false)

        requireActivity().volumeControlStream = AudioManager.STREAM_MUSIC
        FineVolume.attach(requireContext())

        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        startCloseRunnable()
        setVolumeKnobPosition()
        setVolumeKnobGravity()

        binding.dotsIndicator.setCount(3)
        binding.dotsIndicator.setCurrentPage(0)
        binding.dotsIndicator.useThemeColors = true
        binding.dotsIndicator.springStiffness = SpringForce.STIFFNESS_LOW

        // Balance knob (constant-power panning).
        // Knob value 0-100 maps to pan -1 (full left) ... 0 (center) ... +1 (full right).
        binding.volumeKnobLayout.balanceKnob.centerSnapEnabled = true
        binding.volumeKnobLayout.balanceKnob.setTickTexts("L", "R")
        binding.volumeKnobLayout.balanceKnob.setKnobPosition(panToKnobValue(EqualizerPreferences.getBalance()), animate = false)
        binding.volumeKnobLayout.balanceKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                val pan = knobValueToPan(value)
                EqualizerPreferences.setBalance(pan)
                Log.d(TAG, "Balance updated: pan=$pan")
            }

            override fun onUserInteractionStart(value: Float) {
                stopCloseRunnable()
            }

            override fun onLabel(value: Float): String {
                val pan = knobValueToPan(value)
                return when {
                    pan < -0.02f -> "L ${"%.0f".format(-pan * 100)}%"
                    pan > 0.02f -> "R ${"%.0f".format(pan * 100)}%"
                    else -> "C"
                }
            }
        })

        // Volume Knob
        binding.volumeKnobLayout.volumeKnob.divisionCount = 101
        binding.volumeKnobLayout.volumeKnob.setTickTexts("0", "100")
        binding.volumeKnobLayout.volumeKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {

            }

            override fun onRotate(value: Float) {
                FineVolume.set(value)
            }

            override fun onLabel(value: Float) = FineVolume.percent.roundToInt().toString()

            override fun onUserInteractionStart(value: Float) {
                stopCloseRunnable()
                interacting = true
            }

            override fun onUserInteractionCancel() {
                interacting = false
                setVolumeKnobPosition()
            }

            override fun onUserInteractionEnd(value: Float) {
                interacting = false
                setVolumeKnobPosition()
                startCloseRunnable()
            }
        })

        // Bass knob (low-shelf at 250 Hz).
        // Knob value 0-100 maps to gain -12 dB (full cut) ... 0 dB (center) ... +12 dB (full boost).
        binding.toneKnobLayout.bassKnob.centerSnapEnabled = true
        binding.toneKnobLayout.bassKnob.setTickTexts("-12", "+12")
        binding.toneKnobLayout.bassKnob.divisionCount = 48 * 2
        binding.toneKnobLayout.bassKnob.setKnobPosition(bassDbToKnobValue(EqualizerPreferences.getBassDb()), animate = false)
        binding.toneKnobLayout.bassKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                val db = knobValueToBassDb(value)
                EqualizerPreferences.setBassDb(db)
                Log.d(TAG, "Bass gain updated: ${db}dB")
            }

            override fun onUserInteractionStart(value: Float) {
                stopCloseRunnable()
            }

            override fun onLabel(value: Float): String {
                val db = knobValueToBassDb(value)
                return when {
                    db > 0.05f -> "+${"%.1f".format(db)} dB"
                    db < -0.05f -> "${"%.1f".format(db)} dB"
                    else -> "0 dB"
                }
            }
        })

        // Treble knob (high-shelf at 4000 Hz).
        // Knob value 0-100 maps to gain -12 dB (full cut) ... 0 dB (center) ... +12 dB (full boost).
        binding.toneKnobLayout.trebleKnob.centerSnapEnabled = true
        binding.toneKnobLayout.trebleKnob.setTickTexts("-12", "+12")
        binding.toneKnobLayout.trebleKnob.divisionCount = 48 * 2
        binding.toneKnobLayout.trebleKnob.setKnobPosition(trebleDbToKnobValue(EqualizerPreferences.getTrebleDb()), animate = false)
        binding.toneKnobLayout.trebleKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                val db = knobValueToTrebleDb(value)
                EqualizerPreferences.setTrebleDb(db)
                Log.d(TAG, "Treble gain updated: ${db}dB")
            }

            override fun onUserInteractionStart(value: Float) {
                stopCloseRunnable()
            }

            override fun onLabel(value: Float): String {
                val db = knobValueToTrebleDb(value)
                return when {
                    db > 0.05f -> "+${"%.1f".format(db)} dB"
                    db < -0.05f -> "${"%.1f".format(db)} dB"
                    else -> "0 dB"
                }
            }
        })

        // Pitch knob — shifts the perceived musical pitch up or down by up to one full octave.
        // Knob 0 = -12 semitones (one octave down), center = 0 st (concert pitch), 100 = +12 st (one octave up).
        // The center snap makes returning to concert pitch effortless — you will spend 99 % of your time there.
        binding.speedKnobLayout.pitchKnob.centerSnapEnabled = true
        binding.speedKnobLayout.pitchKnob.setTickTexts("-12", "+12")
        binding.speedKnobLayout.pitchKnob.divisionCount = 24  // one division per semitone across the full range
        binding.speedKnobLayout.pitchKnob.setKnobPosition(pitchSemitonesToKnobValue(EqualizerPreferences.getPitch()), animate = false)
        binding.speedKnobLayout.pitchKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                // The player cannot handle rapid-fire PlaybackParameters updates without
                // stuttering, so we wait for the user to finish dragging before committing.
            }

            override fun onUserInteractionStart(value: Float) {
                stopCloseRunnable()
            }

            override fun onUserInteractionEnd(value: Float) {
                val semitones = knobValueToPitchSemitones(value)
                EqualizerPreferences.setPitch(semitones)
                Log.d(TAG, "Pitch updated: $semitones st → ×${"%.3f".format(pitchSemitonesToMultiplier(semitones))}")

                // When locked, mirror pitch to speed using the natural tape-speed relationship:
                // going up an octave doubles the speed, going down halves it.
                if (EqualizerPreferences.isPitchSpeedLocked()) {
                    val linkedSpeed = pitchSemitonesToMultiplier(semitones)
                    EqualizerPreferences.setPlaybackSpeed(linkedSpeed)
                    binding.speedKnobLayout.speedKnob.setKnobPosition(speedToKnobValue(linkedSpeed), animate = true)
                    Log.d(TAG, "Pitch lock → speed synced to ${linkedSpeed}x")
                }
            }

            override fun onLabel(value: Float): String {
                val st = knobValueToPitchSemitones(value)
                return when {
                    st > 0.05f -> "+${"%.1f".format(st)} st"
                    st < -0.05f -> "${"%.1f".format(st)} st"
                    else -> getString(app.simple.felicity.R.string.normal)
                }
            }
        })

        // Speed knob — speeds up or slows down playback without altering pitch.
        // Knob 0 = 0.5x (half speed), center = 1.0x (normal), 100 = 2.0x (double speed).
        // Like the pitch knob, the value is committed only when the user lifts their finger.
        binding.speedKnobLayout.speedKnob.centerSnapEnabled = true
        binding.speedKnobLayout.speedKnob.setTickTexts("0.5x", "2x")
        binding.speedKnobLayout.speedKnob.divisionCount = 100
        binding.speedKnobLayout.speedKnob.setKnobPosition(speedToKnobValue(EqualizerPreferences.getPlaybackSpeed()), animate = false)
        binding.speedKnobLayout.speedKnob.setListener(object : FelicityKnobListener {
            override fun onIncrement(value: Float) {}

            override fun onRotate(value: Float) {
                // Same reason as the pitch knob — we let the user finish before flushing.
            }

            override fun onUserInteractionStart(value: Float) {
                stopCloseRunnable()
            }

            override fun onUserInteractionEnd(value: Float) {
                val speed = knobValueToSpeed(value)
                EqualizerPreferences.setPlaybackSpeed(speed)
                Log.d(TAG, "Playback speed updated: ${speed}x")

                // When locked, derive the matching pitch from the speed so they always
                // stay in the tape-speed relationship (pitch = log2(speed) * 12 semitones).
                if (EqualizerPreferences.isPitchSpeedLocked()) {
                    val linkedSemitones = kotlin.math.log2(speed.toDouble()).toFloat() * 12f
                    EqualizerPreferences.setPitch(linkedSemitones)
                    binding.speedKnobLayout.pitchKnob.setKnobPosition(pitchSemitonesToKnobValue(linkedSemitones), animate = true)
                    Log.d(TAG, "Speed lock → pitch synced to $linkedSemitones st")
                }
            }

            override fun onLabel(value: Float): String {
                val speed = knobValueToSpeed(value)
                return when {
                    speed in 0.99f..1.01f -> getString(app.simple.felicity.R.string.normal)
                    else -> "${"%.2f".format(speed)}x"
                }
            }
        })

        // Lock button — sits between the speed and pitch knobs. Tapping it toggles whether
        // both knobs move together following the tape-speed relationship (faster = higher pitch).
        val lockButton = binding.speedKnobLayout.lockPitchSpeedButton
        lockButton.setImageResource(
                if (EqualizerPreferences.isPitchSpeedLocked()) app.simple.felicity.R.drawable.ic_locked_16dp else app.simple.felicity.R.drawable.ic_unlocked_16dp
        )

        lockButton.setOnClickListener {
            val nowLocked = !EqualizerPreferences.isPitchSpeedLocked()
            EqualizerPreferences.setPitchSpeedLocked(nowLocked)
            lockButton.setImageResource(if (nowLocked) app.simple.felicity.R.drawable.ic_locked_16dp else app.simple.felicity.R.drawable.ic_unlocked_16dp)
            Log.d(TAG, "Pitch/speed lock toggled: $nowLocked")
        }

        binding.speedKnobLayout.resetSpeedButton.setOnClickListener {
            EqualizerPreferences.setPlaybackSpeed(1.0f)
            EqualizerPreferences.setPitch(0.0f)
            binding.speedKnobLayout.speedKnob.setKnobPosition(speedToKnobValue(1.0f), animate = true)
            binding.speedKnobLayout.pitchKnob.setKnobPosition(pitchSemitonesToKnobValue(0.0f), animate = true)
        }

        binding.viewFlipper.setOnScreenChangedListener {
            stopCloseRunnable()
            binding.dotsIndicator.setCurrentPage(it)

            // User has swiped, and we should assume we are in the interaction mode
            // So let the dialog be... unless volume is pressed/adjusted
            //            if (it == 0) {
            //                startCloseRunnable()
            //            }
        }

        //        binding.equalizer.setOnClickListener {
        //            volumeListener?.onEqualizerClicked().also {
        //                dismiss()
        //            }
        //        }

        dialog?.setOnKeyListener { _, key, event ->
            if (key != KeyEvent.KEYCODE_VOLUME_UP && key != KeyEvent.KEYCODE_VOLUME_DOWN) {
                false
            } else {
                if (isResumed && binding.root.hasWindowFocus() && event.action == KeyEvent.ACTION_DOWN) {
                    binding.volumeKnobLayout.volumeKnob.cancelInteraction()
                    binding.viewFlipper.displayedChild = 0
                    handleVolumeKey(requireContext(), event)
                    setVolumeKnobPosition()
                    startCloseRunnable()
                }
                true
            }
        }
        binding.root.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
    }

    private val focusListener = android.view.ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (!focused) stopCloseRunnable() else if (isResumed) {
            setVolumeKnobPosition()
            startCloseRunnable()
        }
    }

    override fun onPause() {
        binding.volumeKnobLayout.volumeKnob.cancelInteraction()
        stopCloseRunnable()
        super.onPause()
    }

    private fun startCloseRunnable() {
        stopCloseRunnable()
        closeRunnable = Runnable { dismissAllowingStateLoss() }
        closeHandler.postDelayed(closeRunnable!!, VOLUME_CLOSE_DELAY_MS)
    }

    /**
     * The first page used to hold a single knob, so the "Volume Knob Position" preference could
     * slide it left / center / right. With balance and volume sharing the page it fills the sheet
     * edge to edge and there is no room left to shift, which is also why the old
     * `root.gravity` calls became a no-op as soon as the row got wider than the sheet.
     *
     * Kept as a no-op (instead of deleting the setting) until the page decides what the preference
     * should mean for a two-knob layout; see the layout comment in sub_layout_volume_knob.xml.
     */
    private fun setVolumeKnobGravity() = Unit

    private fun stopCloseRunnable() {
        closeRunnable?.let { closeHandler.removeCallbacks(it) }
        closeRunnable = null
    }

    override fun onStart() {
        super.onStart()
        FineVolume.onChanged = { if (!interacting && isResumed) setVolumeKnobPosition() }
        FineVolume.sync()
    }

    override fun onStop() {
        super.onStop()
        FineVolume.onChanged = null
    }

    private fun setVolumeKnobPosition() {
        binding.volumeKnobLayout.volumeKnob.setKnobPosition(FineVolume.percent, animate = false)
    }

    override fun onDestroyView() {
        stopCloseRunnable()
        binding.root.viewTreeObserver.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focusListener)
        dialog?.setOnKeyListener(null)
        super.onDestroyView()
    }

    companion object {
        private var lastStepTime = 0L

        fun handleVolumeKey(context: Context, event: KeyEvent) {
            if (event.repeatCount > 0 && event.eventTime - lastStepTime < VOLUME_REPEAT_DELAY_MS) return
            lastStepTime = event.eventTime
            FineVolume.attach(context)
            FineVolume.step(up = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP)
        }

        fun newInstance(): VolumeKnob {
            val fragment = VolumeKnob()
            fragment.arguments = Bundle()
            return fragment
        }

        fun AppCompatActivity.showVolumeKnob(): VolumeKnob {
            if (!supportFragmentManager.isVolumeKnobShowing()) {
                val dialog = newInstance()
                dialog.show(supportFragmentManager, TAG)
                return dialog
            }
            return supportFragmentManager.findFragmentByTag(TAG) as VolumeKnob
        }

        private fun FragmentManager.isVolumeKnobShowing(): Boolean = findFragmentByTag(TAG) != null

        /** Maps knob position [0..100] to bass/treble gain [-12..+12] dB. */
        fun knobValueToBassDb(knobValue: Float): Float = ((knobValue - 50f) / 50f * 12f).coerceIn(-12f, 12f)

        /** Maps bass gain [-12..+12] dB to knob position [0..100]. */
        fun bassDbToKnobValue(db: Float): Float = ((db / 12f * 50f) + 50f).coerceIn(0f, 100f)

        /** Maps knob position [0..100] to treble gain [-12..+12] dB. */
        fun knobValueToTrebleDb(knobValue: Float): Float = ((knobValue - 50f) / 50f * 12f).coerceIn(-12f, 12f)

        /** Maps treble gain [-12..+12] dB to knob position [0..100]. */
        fun trebleDbToKnobValue(db: Float): Float = ((db / 12f * 50f) + 50f).coerceIn(0f, 100f)

        /**
         * Maps knob position [0..100] to a pitch offset in semitones [-12..+12].
         *
         * The mapping is intentionally linear so each physical degree of rotation
         * corresponds to the same number of semitones — musicians think in semitones,
         * so a linear feel here is actually the most intuitive choice.
         */
        fun knobValueToPitchSemitones(knobValue: Float): Float =
            ((knobValue - 50f) / 50f * 12f).coerceIn(-12f, 12f)

        /** Maps a pitch offset in semitones [-12..+12] to knob position [0..100]. */
        fun pitchSemitonesToKnobValue(semitones: Float): Float =
            ((semitones / 12f) * 50f + 50f).coerceIn(0f, 100f)

        /**
         * Converts a semitone offset to a raw pitch multiplier using the standard formula
         * multiplier = 2^(n/12). This is what ExoPlayer's PlaybackParameters actually wants.
         *
         * Examples: -12 st → 0.5x (one octave down), 0 st → 1.0x, +12 st → 2.0x.
         */
        fun pitchSemitonesToMultiplier(semitones: Float): Float =
            (2f).pow(semitones / 12f).coerceIn(0.5f, 2.0f)

        /**
         * Maps knob position [0..100] to a playback speed multiplier [0.5..2.0].
         *
         * A logarithmic curve is used so the knob feels balanced — the center (50)
         * lands precisely at 1.0x, the left half covers 0.5x–1.0x, and the right half
         * covers 1.0x–2.0x, giving equal perceived "distance" on each side.
         * Formula: speed = 2^((knob - 50) / 50)
         */
        fun knobValueToSpeed(knobValue: Float): Float =
            (2f).pow((knobValue - 50f) / 50f).coerceIn(0.5f, 2.0f)

        /** Maps a speed multiplier [0.5..2.0] to knob position [0..100]. */
        fun speedToKnobValue(speed: Float): Float =
            (kotlin.math.ln(speed.toDouble()) / kotlin.math.ln(2.0) * 50.0 + 50.0).toFloat().coerceIn(0f, 100f)

        fun panToKnobValue(pan: Float): Float = ((pan * 50f) + 50f).coerceIn(0f, 100f)

        fun knobValueToPan(knobValue: Float): Float = ((knobValue - 50f) / 50f).coerceIn(-1f, 1f)

        const val TAG = "VolumeKnob"

        /** How long to wait between each automatic volume step while the button is held down. */
        private const val VOLUME_REPEAT_DELAY_MS = 90L
        private const val VOLUME_CLOSE_DELAY_MS = 3000L
    }
}
