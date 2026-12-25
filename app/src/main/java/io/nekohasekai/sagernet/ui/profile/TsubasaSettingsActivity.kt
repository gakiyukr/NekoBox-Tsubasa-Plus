package io.nekohasekai.sagernet.ui.profile

import android.os.Bundle
import android.text.InputFilter
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.preference.EditTextPreferenceModifiers
import io.nekohasekai.sagernet.fmt.tsubasa.TsubasaBean
import io.nekohasekai.sagernet.fmt.tsubasa.TsubasaPortInput

class TsubasaSettingsActivity : ProfileSettingsActivity<TsubasaBean>() {

    override fun createEntity() = TsubasaBean()

    override fun TsubasaBean.init() {
        DataStore.profileName = name
        DataStore.serverAddress = serverAddress
        DataStore.serverPort = serverPort
        DataStore.serverPassword = password
        DataStore.profileCacheStore.putBoolean("tsubasaFec", fec)
        DataStore.profileCacheStore.putBoolean("tsubasaObfs", obfs)
        DataStore.profileCacheStore.putString("tsubasaPaths", (paths ?: 4).coerceIn(1, 16).toString())
        DataStore.profileCacheStore.putString("tsubasaExtra", extra)
        DataStore.profileCacheStore.putString("tsubasaPortRange", TsubasaPortInput.range(portRange).orEmpty())
        DataStore.profileCacheStore.putString(
            "tsubasaPortHopSeconds",
            TsubasaPortInput.hopSeconds(portHopSeconds?.toString()).toString(),
        )
    }

    override fun TsubasaBean.serialize() {
        name = DataStore.profileName
        serverAddress = DataStore.serverAddress
        // Read the raw preference before its stringToInt adapter can discard a range.
        val endpoint = TsubasaPortInput.endpoint(DataStore.profileCacheStore.getString(Key.SERVER_PORT))
        if (endpoint != null) serverPort = endpoint.port
        password = DataStore.serverPassword
        fec = DataStore.profileCacheStore.getBoolean("tsubasaFec", true)
        obfs = DataStore.profileCacheStore.getBoolean("tsubasaObfs", false)
        paths = DataStore.profileCacheStore.getString("tsubasaPaths")
            ?.trim()?.toIntOrNull()?.coerceIn(1, 16) ?: 4
        extra = DataStore.profileCacheStore.getString("tsubasaExtra", "") ?: ""
        portRange = endpoint?.range
            ?: TsubasaPortInput.range(DataStore.profileCacheStore.getString("tsubasaPortRange"))
            ?: TsubasaPortInput.range(portRange).orEmpty()
        portHopSeconds = TsubasaPortInput.hopSeconds(
            DataStore.profileCacheStore.getString("tsubasaPortHopSeconds"),
        )
    }

    override fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        addPreferencesFromResource(R.xml.tsubasa_preferences)

        val rangePreference = findPreference<EditTextPreference>("tsubasaPortRange")!!
        rangePreference.bindPortText()
        rangePreference.setOnPreferenceChangeListener { _, newValue ->
            val raw = newValue as String
            val range = TsubasaPortInput.range(raw)
            if (range == null) {
                rangePreference.rejectInput(
                    "Enter a range such as 30000-50000. Both ports must be between 1 and 65535, " +
                        "and the first must be less than the last. Clear this field to disable the configured range.",
                )
            } else {
                rangePreference.commitNormalized(raw, range)
            }
        }

        findPreference<EditTextPreference>(Key.SERVER_PORT)!!.apply {
            bindPortText()
            dialogMessage = "Enter a single port or a range such as 15300-15307. " +
                "A range is saved in Port Range; a single port leaves Port Range unchanged."
            setOnPreferenceChangeListener { _, newValue ->
                val raw = newValue as String
                val endpoint = TsubasaPortInput.endpoint(raw)
                if (endpoint == null) {
                    rejectInput(
                        "Enter a port from 1 to 65535, or a range of such ports in start-end format. " +
                            "The first port in a range must be less than the last.",
                    )
                } else {
                    // Move the range to its own preference immediately so it can be
                    // edited or cleared without a stale server-port value overriding it.
                    endpoint.range?.let { rangePreference.text = it }
                    commitNormalized(raw, endpoint.port.toString())
                }
            }
        }
        findPreference<EditTextPreference>(Key.SERVER_PASSWORD)!!.apply {
            summaryProvider = PasswordSummaryProvider
        }
        findPreference<EditTextPreference>("tsubasaPaths")!!.apply {
            setOnBindEditTextListener(EditTextPreferenceModifiers.Number)
        }
        findPreference<EditTextPreference>("tsubasaPortHopSeconds")!!.apply {
            setOnBindEditTextListener { editText ->
                editText.setSingleLine()
                editText.inputType = EditorInfo.TYPE_CLASS_NUMBER or EditorInfo.TYPE_NUMBER_FLAG_SIGNED
                editText.setSelection(editText.text.length)
            }
            setOnPreferenceChangeListener { _, newValue ->
                val raw = newValue as String
                commitNormalized(raw, TsubasaPortInput.hopSeconds(raw).toString())
            }
        }
    }

    private fun EditTextPreference.bindPortText() {
        setOnBindEditTextListener { editText ->
            editText.setSingleLine()
            editText.inputType = EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            editText.filters = arrayOf(portCharacters)
            editText.setSelection(editText.text.length)
        }
    }

    private fun EditTextPreference.commitNormalized(raw: String, normalized: String): Boolean {
        if (raw == normalized) return true
        // Persist and refresh the summary ourselves; do not then let the dialog
        // overwrite the normalized value with its original input.
        text = normalized
        return false
    }

    private fun EditTextPreference.rejectInput(message: String): Boolean {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        return false
    }

    private companion object {
        val portCharacters = InputFilter { source, start, end, dest, dstart, dend ->
            if ((start until end).all { i ->
                    val c = source[i]
                    c in '0'..'9' || c == '-' || c == ' '
                }) {
                null
            } else {
                // Reject the entire replacement, including pastes; never strip an
                // invalid separator and accidentally turn a range into a single port.
                dest.subSequence(dstart, dend)
            }
        }
    }
}
