package app.simple.felicity.ui.preferences.sub

import android.os.Bundle
import android.os.Build
import android.content.pm.PackageManager
import androidx.activity.result.contract.ActivityResultContracts
import java.net.InetAddress
import java.net.URI
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.CheckBox
import android.widget.ScrollView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import app.simple.felicity.R
import app.simple.felicity.extensions.fragments.BasePreferenceFragment
import app.simple.felicity.repository.subsonic.Server
import app.simple.felicity.repository.subsonic.SubsonicClient
import app.simple.felicity.repository.subsonic.SubsonicStore
import app.simple.felicity.ui.panels.withAppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SubsonicSettings : BasePreferenceFragment() {
    private var permissionResult: ((Boolean) -> Unit)? = null
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        permissionResult?.invoke(allowed)
        permissionResult = null
    }

    override fun onDestroyView() {
        permissionResult = null
        super.onDestroyView()
    }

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
            setText(R.string.subsonic_settings)
            textSize = 24f
        })
        fun field(label: Int, variation: Int) = EditText(context).apply {
            setHint(label)
            isSingleLine = true // before inputType, or it would unmask the password
            inputType = InputType.TYPE_CLASS_TEXT or variation
            isSaveEnabled = false
            form.addView(this)
        }
        val url = field(R.string.subsonic_url, InputType.TYPE_TEXT_VARIATION_URI)
        val warning = TextView(context).apply {
            setText(R.string.subsonic_http)
            isVisible = false
            form.addView(this)
        }
        url.doAfterTextChanged { warning.isVisible = it.toString().trim().startsWith("http://", true) }
        val user = field(R.string.subsonic_user, InputType.TYPE_TEXT_VARIATION_NORMAL)
        val password = field(R.string.subsonic_password, InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val test = Button(context).apply { setText(R.string.subsonic_test) }
        val save = Button(context).apply { setText(R.string.save) }
        val status = TextView(context)
        form.addView(test)
        form.addView(save)
        form.addView(status)
        form.addView(TextView(context).apply {
            setText(R.string.subsonic_quality)
            setPadding(0, resources.getDimensionPixelSize(R.dimen.padding_15), 0, 0)
        })
        for ((use, label) in listOf(SubsonicStore.Original.WIFI to R.string.subsonic_quality_wifi,
                SubsonicStore.Original.MOBILE to R.string.subsonic_quality_mobile,
                SubsonicStore.Original.DOWNLOADS to R.string.subsonic_quality_downloads)) {
            form.addView(CheckBox(context).apply {
                setText(label)
                isChecked = SubsonicStore.original(context, use)
                setOnCheckedChangeListener { _, checked -> SubsonicStore.setOriginal(context, use, checked) }
            })
        }
        form.addView(TextView(context).apply { setText(R.string.subsonic_quality_hint) })

        fun busy(value: Boolean) {
            for (control in listOf(url, user, password, test, save)) control.isEnabled = !value
        }

        fun submit(persist: Boolean, granted: Boolean = false) {
            val base = url.text.toString()
            val username = user.text.toString().trim()
            val secret = password.text.toString()
            busy(true)
            status.setText(R.string.loading)
            viewLifecycleOwner.lifecycleScope.launch {
                if (!granted && Build.VERSION.SDK_INT >= 37 &&
                        context.checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") != PackageManager.PERMISSION_GRANTED) {
                    val local = withContext(Dispatchers.IO) {
                        runCatching {
                            val host = URI(Server.normalize(base)).host
                            InetAddress.getAllByName(host).any {
                                it.isSiteLocalAddress || it.isLinkLocalAddress ||
                                        (it.address.size == 16 && (it.address[0].toInt() and 0xfe) == 0xfc)
                            }
                        }.getOrDefault(false)
                    }
                    if (local) {
                        permissionResult = { allowed ->
                            if (allowed) submit(persist, true)
                            else {
                                busy(false)
                                status.setText(R.string.subsonic_permission)
                            }
                        }
                        permission.launch("android.permission.ACCESS_LOCAL_NETWORK")
                        return@launch
                    }
                }
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val server = Server(base, username, secret)
                        if (persist) SubsonicStore.save(context, server)
                        else SubsonicClient(server, context.packageName).ping()
                    }
                }
                busy(false)
                status.text = result.exceptionOrNull()?.message
                    ?: getString(if (persist) R.string.subsonic_saved else R.string.subsonic_connected)
            }
        }
        test.setOnClickListener { submit(false) }
        save.setOnClickListener { submit(true) }
        busy(true)
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { SubsonicStore.read(context) } }
            result.getOrNull()?.let {
                url.setText(it.base)
                user.setText(it.user)
                password.setText(it.password)
            }
            if (result.isFailure) status.setText(R.string.subsonic_error)
            busy(false)
        }
    }
}
