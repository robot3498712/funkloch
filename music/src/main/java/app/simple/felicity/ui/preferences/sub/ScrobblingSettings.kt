package app.simple.felicity.ui.preferences.sub

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import app.simple.felicity.R
import app.simple.felicity.extensions.fragments.BasePreferenceFragment
import app.simple.felicity.repository.scrobbling.ScrobbleSettings
import app.simple.felicity.repository.scrobbling.Scrobbler
import app.simple.felicity.repository.scrobbling.Verification
import app.simple.felicity.ui.panels.withAppTheme
import kotlinx.coroutines.launch

class ScrobblingSettings : BasePreferenceFragment() {
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?) =
        ScrollView(requireContext()).apply {
            isFillViewport = true
            // The fragment container would otherwise shrink the page to its content.
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val context = requireContext().withAppTheme()
        val form = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = resources.getDimensionPixelSize(R.dimen.padding_15)
            setPadding(pad, pad, pad, pad)
            ViewCompat.setOnApplyWindowInsetsListener(this) { form, insets ->
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                form.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom)
                insets
            }
        }
        (view as ScrollView).addView(form, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        form.addView(TextView(context).apply {
            setText(R.string.scrobbling)
            textSize = 24f
        })
        fun field(label: Int, variation: Int) = EditText(context).apply {
            setHint(label)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or variation
            isSaveEnabled = false
        }
        val enabled = CheckBox(context).apply { setText(R.string.scrobbling_enable) }
        val url = field(R.string.subsonic_url, InputType.TYPE_TEXT_VARIATION_URI)
        val token = field(R.string.scrobbling_token, InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val transfer = CheckBox(context).apply {
            setText(R.string.scrobbling_transfer)
            isVisible = false
        }
        val test = Button(context).apply { setText(R.string.subsonic_test) }
        val save = Button(context).apply { setText(R.string.save) }
        val message = TextView(context)
        val status = TextView(context)
        val controls = listOf(enabled, url, token, test, transfer, save)
        controls.forEach { form.addView(it) }
        form.addView(message)
        form.addView(status)
        fun busy(value: Boolean) = controls.forEach { it.isEnabled = !value }
        fun resetTransfer() {
            transfer.isVisible = false
            transfer.isChecked = false
        }
        url.doAfterTextChanged { resetTransfer() }
        val scope = viewLifecycleOwner.lifecycleScope
        scope.launch {
            Scrobbler.status.collect {
                status.text = buildString {
                    append(getString(R.string.scrobbling_waiting, it.waiting))
                    if (it.rejected) append(" " + getString(R.string.scrobbling_rejected))
                    if (it.wrongAddress) append(" " + getString(R.string.scrobbling_address))
                    if (it.storageError) append(" " + getString(R.string.scrobbling_storage))
                }
            }
        }
        fun submit(persist: Boolean) {
            val candidate = runCatching {
                ScrobbleSettings(!persist || enabled.isChecked, url.text.toString(), token.text.toString().trim())
            }.getOrNull()
            if (candidate == null) {
                message.setText(R.string.scrobbling_invalid)
                return
            }
            busy(true)
            message.setText(R.string.loading)
            scope.launch {
                val result = if (persist) {
                    when (runCatching { Scrobbler.save(context, candidate, transfer.isChecked) }.getOrNull()) {
                        true -> {
                            resetTransfer()
                            R.string.scrobbling_saved
                        }
                        false -> {
                            transfer.isVisible = true
                            R.string.scrobbling_confirm
                        }
                        null -> R.string.scrobbling_storage
                    }
                } else when (Scrobbler.verify(candidate)) {
                    Verification.VALID -> R.string.subsonic_connected
                    Verification.REJECTED -> R.string.scrobbling_bad_token
                    Verification.UNKNOWN -> R.string.scrobbling_unknown
                }
                message.setText(result)
                busy(false)
            }
        }
        test.setOnClickListener { submit(false) }
        save.setOnClickListener { submit(true) }
        busy(true)
        scope.launch {
            runCatching { Scrobbler.read(context) }.onSuccess {
                enabled.isChecked = it.enabled
                url.setText(it.base)
                token.setText(it.token)
                busy(false)
            }.onFailure { message.setText(R.string.scrobbling_storage) }
        }
    }
}
