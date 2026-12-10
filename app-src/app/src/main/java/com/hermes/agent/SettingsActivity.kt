package com.hermes.agent

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.hermes.agent.ui.HermesTheme

/**
 * Settings screen — provider/model/key entry + camera anumati.
 *
 * Pehchan (persona) wali screen user ke order par hata di gayi hai
 * (2026-12-10: "App ke ander se yeh hata do faltu hai"). Agent ki
 * pehchan andar waisi hi chalti hai — sirf use badalne wali screen
 * gayi hai.
 *
 * - **Provider:** provider chunav + model + base URL override + API key.
 *   Key sirf Android Keystore me encrypt hokar rakhi jati hai
 *   (FINAL_PLAN §3b) — saved key kabhi reset nahi.
 * - **Camera anumati:** torch/camera tools ke liye runtime permission.
 *
 * Saade Views se bana hai (koi nayi dependency nahi).
 */
class SettingsActivity : Activity() {

    private lateinit var providerSpinner: Spinner
    private lateinit var modelField: EditText
    private lateinit var baseUrlField: EditText
    private lateinit var apiKeyField: EditText
    private lateinit var keyStatusView: TextView

    /** Provider ids — FINAL_PLAN §2 ki band registry (custom/freellmapi/openrouter). */
    private val providerIds = listOf("custom", "freellmapi", "openrouter")
    private val providerLabels = listOf(
        "custom — apna OpenAI-compatible server",
        "freellmapi",
        "openrouter"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Dark mode — har screen dark (user order).
        HermesTheme.applyTo(this)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(HermesTheme.BACKGROUND)
            setPadding(48, 48, 48, 48)
        }

        layout.addView(sectionTitle("Provider aur key"))
        layout.addView(label("Provider"))
        providerSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@SettingsActivity,
                android.R.layout.simple_spinner_item,
                providerLabels
            ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: AdapterView<*>?, view: View?, position: Int, id: Long
                ) {
                    fillProviderFields(providerIds[position])
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        layout.addView(providerSpinner)
        modelField = editField(layout, "Model (jaise auto)")
        baseUrlField = editField(layout, "Base URL override (khaali = profile ka default)")
        apiKeyField = editField(layout, "API key (Keystore me encrypt hokar rakhi jayegi)").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        keyStatusView = note("")
        layout.addView(keyStatusView)
        layout.addView(button("Provider save karo") { saveProvider() })
        layout.addView(note("Saved key update par bhi waisi ki waisi rehti hai."))

        layout.addView(sectionTitle("Anumati"))
        layout.addView(button("Camera anumati maango (torch/photo tools)") {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
        })
        layout.addView(note("Na mile toh torch aur camera tools model ko dikhenge hi nahi."))

        val scroll = ScrollView(this).apply {
            setBackgroundColor(HermesTheme.BACKGROUND)
            addView(layout)
        }
        setContentView(scroll)

        val app = HermesApp.from(this)
        val selectedProvider = app.providerConfigStore.getSelectedProviderId()
            ?: providerIds.first()
        val index = providerIds.indexOf(selectedProvider).takeIf { it >= 0 } ?: 0
        providerSpinner.setSelection(index)
        fillProviderFields(providerIds[index])
    }

    private fun fillProviderFields(providerId: String) {
        val app = HermesApp.from(this)
        // Sirf chune hue provider ke fields dikhao — dusre provider ki
        // setting chhede bina (saved provider/model/key kabhi reset nahi).
        if (app.providerConfigStore.getSelectedProviderId() == providerId) {
            modelField.setText(app.providerConfigStore.getSelectedModel().orEmpty())
        } else {
            modelField.setText("")
        }
        baseUrlField.setText(app.providerConfigStore.getBaseUrlOverride(providerId).orEmpty())
        apiKeyField.setText("")
        apiKeyField.hint = if (app.providerKeyStore.hasApiKey(providerId)) {
            "Key rakhi hui hai ✅ (badalni ho toh nayi likho)"
        } else {
            "API key (abhi koi key nahi hai)"
        }
        keyStatusView.text = if (app.providerKeyStore.hasApiKey(providerId)) {
            "Key rakhi hui hai ✅ — khaali chhodne par wahi purani key rehti hai."
        } else {
            "Is provider ki abhi koi key nahi hai."
        }
    }

    private fun saveProvider() {
        val app = HermesApp.from(this)
        val providerId = providerIds[providerSpinner.selectedItemPosition]
        val model = modelField.text.toString().trim()
        val baseUrl = baseUrlField.text.toString().trim()
        val apiKey = apiKeyField.text.toString().trim()
        app.providerConfigStore.setSelectedProviderId(providerId)
        app.providerConfigStore.setSelectedModel(model.ifBlank { null })
        app.providerConfigStore.setBaseUrlOverride(providerId, baseUrl.ifBlank { null })
        // Key sirf tab badle jab user ne nayi likhi ho — khaali ka matlab
        // "purani key rehne do", mitana nahi (saved key kabhi reset nahi).
        if (apiKey.isNotBlank()) {
            app.providerKeyStore.setApiKey(providerId, apiKey)
        }
        apiKeyField.setText("")
        fillProviderFields(providerId)
        toast("Provider save ho gaya ✅")
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAMERA) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            toast(if (granted) "Camera anumati mil gayi ✅" else "Camera anumati nahi mili — torch/photo tools band rahenge")
        }
    }

    // -- Chhote UI sahayak -------------------------------------------------

    private fun sectionTitle(text: String) = TextView(this).apply {
        this.text = text
        textSize = 18f
        setTextColor(HermesTheme.TEXT_PRIMARY)
        setPadding(0, 32, 0, 8)
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTextColor(HermesTheme.TEXT_PRIMARY)
        setPadding(0, 16, 0, 4)
    }

    private fun note(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(HermesTheme.TEXT_SECONDARY)
        setPadding(0, 8, 0, 8)
    }

    private fun editField(
        layout: LinearLayout,
        hint: String
    ): EditText {
        val field = EditText(this).apply {
            this.hint = hint
            setTextColor(HermesTheme.TEXT_PRIMARY)
            setHintTextColor(HermesTheme.TEXT_HINT)
        }
        layout.addView(field)
        return field
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        setTextColor(HermesTheme.TEXT_PRIMARY)
        setBackgroundColor(HermesTheme.SURFACE)
        setOnClickListener { onClick() }
    }

    private fun toast(text: String) =
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    companion object {
        private const val REQUEST_CAMERA = 201
    }
}
