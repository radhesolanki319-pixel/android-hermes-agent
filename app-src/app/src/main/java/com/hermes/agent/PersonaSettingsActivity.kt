package com.hermes.agent

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.hermes.agent.persona.LanguageMode
import com.hermes.agent.persona.Persona
import com.hermes.agent.ui.HermesTheme

/**
 * Settings screen — FINAL_PLAN Kadam 7 (persona) + Kadam 2 ka bacha hua
 * hissa (provider/model/key entry — key bina iske phone par kabhi nahi
 * bhari ja sakti thi).
 *
 * - **Pehchan:** agent naam, user naam, tone, bhasha, system_brief,
 *   SOUL.md text, Gemini-3-only niyam (saaf on/off, default band).
 *   `persona.yaml` / `SOUL.md` file se import bhi yahi se hota hai.
 * - **Provider:** provider chunav + model + base URL override + API key.
 *   Key sirf Android Keystore me encrypt hokar rakhi jati hai
 *   (FINAL_PLAN §3b) — koi baked key nahi, saved key kabhi reset nahi.
 * - **Camera anumati:** torch/camera tools ke liye runtime permission
 *   (manifest me CAMERA dangerous hai — Kadam 5 ka bacha hua hissa).
 *
 * Saade Views se bana hai (koi nayi dependency nahi); asli chat screen
 * baad ke kadamo me aayegi.
 */
class PersonaSettingsActivity : Activity() {

    private lateinit var agentNameField: EditText
    private lateinit var userNameField: EditText
    private lateinit var toneField: EditText
    private lateinit var languageSpinner: Spinner
    private lateinit var systemBriefField: EditText
    private lateinit var soulField: EditText
    private lateinit var geminiRuleBox: CheckBox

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

        layout.addView(sectionTitle("Pehchan (Persona)"))
        agentNameField = editField(layout, "Agent ka naam (jaise JARVIS)")
        userNameField = editField(layout, "User ka naam (jaise Boss)")
        toneField = editField(layout, "Tone — bolne ka andaaz", multiLine = true)
        layout.addView(label("Bhasha"))
        languageSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@PersonaSettingsActivity,
                android.R.layout.simple_spinner_item,
                LanguageMode.values().map { it.label }
            ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        }
        layout.addView(languageSpinner)
        systemBriefField = editField(layout, "System brief — seedha saaf andaaz", multiLine = true)
        soulField = editField(layout, "SOUL.md text (ho toh yahi pehchan banega)", multiLine = true)
        geminiRuleBox = CheckBox(this).apply {
            text = "Gemini-3-only niyam (Gemini 1.x/2.x model mile toh 3-series me badlo)"
            setTextColor(HermesTheme.TEXT_PRIMARY)
        }
        layout.addView(geminiRuleBox)
        layout.addView(note("Band rakho toh model jaisa hai waisa hi chalega — user ki pasand par koi zabardasti nahi."))

        layout.addView(button("Pehchan save karo") { savePersona() })
        layout.addView(button("persona.yaml import karo") { pickFile(REQUEST_IMPORT_PERSONA_YAML) })
        layout.addView(button("SOUL.md import karo") { pickFile(REQUEST_IMPORT_SOUL_MD) })
        layout.addView(button("Defaults wapas lao") {
            val app = HermesApp.from(this)
            val persona = app.personaManager.resetToDefaults()
            fillPersonaFields(persona)
            toast("Pehchan defaults par wapas aa gayi")
        })

        layout.addView(sectionTitle("Provider aur key"))
        layout.addView(label("Provider"))
        providerSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@PersonaSettingsActivity,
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
        layout.addView(note("Key sirf aap denge — code me koi key nahi hai. Saved key update par bhi waisi ki waisi rehti hai."))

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
        fillPersonaFields(app.personaManager.load())
        val selectedProvider = app.providerConfigStore.getSelectedProviderId()
            ?: providerIds.first()
        val index = providerIds.indexOf(selectedProvider).takeIf { it >= 0 } ?: 0
        providerSpinner.setSelection(index)
        fillProviderFields(providerIds[index])
    }

    private fun fillPersonaFields(persona: Persona) {
        agentNameField.setText(persona.agentName)
        userNameField.setText(persona.userName)
        toneField.setText(persona.tone)
        languageSpinner.setSelection(LanguageMode.values().indexOf(persona.languageMode))
        systemBriefField.setText(persona.systemBrief)
        soulField.setText(persona.soulText)
        geminiRuleBox.isChecked = persona.geminiOnlyRuleEnabled
    }

    private fun savePersona() {
        val app = HermesApp.from(this)
        val persona = Persona(
            agentName = agentNameField.text.toString().trim().ifBlank { Persona.DEFAULT.agentName },
            userName = userNameField.text.toString().trim().ifBlank { Persona.DEFAULT.userName },
            tone = toneField.text.toString().trim().ifBlank { Persona.DEFAULT.tone },
            languageMode = LanguageMode.values()[languageSpinner.selectedItemPosition],
            systemBrief = systemBriefField.text.toString().trim()
                .ifBlank { Persona.DEFAULT.systemBrief },
            soulText = soulField.text.toString().trim(),
            geminiOnlyRuleEnabled = geminiRuleBox.isChecked
        )
        app.personaManager.save(persona)
        toast("Pehchan save ho gayi ✅")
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

    private fun pickFile(requestCode: Int) {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply { type = "text/*" }
        @Suppress("DEPRECATION")
        startActivityForResult(
            Intent.createChooser(intent, "File chuno"),
            requestCode
        )
    }

    @Deprecated("Nayi dependency (androidx.activity) lane se behtar — purana tareeka abhi bhi chalta hai.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        val text = try {
            contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
        } catch (e: Exception) {
            null
        } ?: run {
            toast("File padhi nahi gayi")
            return
        }
        val app = HermesApp.from(this)
        when (requestCode) {
            REQUEST_IMPORT_PERSONA_YAML -> {
                val persona = app.personaManager.importPersonaYaml(text)
                fillPersonaFields(persona)
                toast("persona.yaml import ho gaya ✅")
            }
            REQUEST_IMPORT_SOUL_MD -> {
                val persona = app.personaManager.importSoulMd(text)
                fillPersonaFields(persona)
                toast("SOUL.md import ho gaya ✅")
            }
        }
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
        hint: String,
        multiLine: Boolean = false
    ): EditText {
        val field = EditText(this).apply {
            this.hint = hint
            setTextColor(HermesTheme.TEXT_PRIMARY)
            setHintTextColor(HermesTheme.TEXT_HINT)
            if (multiLine) {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 3
            }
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
        private const val REQUEST_IMPORT_PERSONA_YAML = 101
        private const val REQUEST_IMPORT_SOUL_MD = 102
        private const val REQUEST_CAMERA = 201
    }
}
