package com.hermes.agent.ui

import android.app.Activity
import android.graphics.drawable.ColorDrawable

/**
 * Hermes Agent — dark-mode palette (user order 2026-12-10 ~12:12 IST:
 * "Sab dark mode karna"). Final APK khulte hi DARK milega:
 * kaala peeche, user ke bulbule NEELE, jawab GREY.
 *
 * Rang (user ke order ke hisaab se):
 * - Peeche: kaala #000000
 * - User ka bulbula: gehra neela #1E88E5, text safed
 * - Agent ka jawab: gehra grey #2C2C2E, text halka grey #E8E8E8
 * - Chhota text / hint: #9E9E9E / #757575
 *
 * WIRING (abhi baaki — ek hi atomic commit me hoga):
 * 1. AndroidManifest.xml — <application> par
 *    android:theme="@style/HermesDark" lagao (themes.xml taiyaar hai).
 * 2. ChatActivity.addBubble — setColor(HermesTheme.bubbleBackground(fromUser))
 *    aur setTextColor(HermesTheme.bubbleTextColor(fromUser)) lagao; purane
 *    USER_BUBBLE_COLOR (halka neela #D6E9FF) aur AGENT_BUBBLE_COLOR
 *    (halka grey #ECECEC) hatao. Bina iske theme akele lagane se halke
 *    bulbulo par halka text padhne layak nahi rahega.
 * 3. applyTo(activity) — theme na lage hone par bhi window ka peeche
 *    kaala karne ka suraksha-jaal; onCreate me sabse pehle bulana hai.
 *
 * ⚠️ Wiring is run me NAHI hui: ChatActivity.kt is waqt Claude Code
 * mission loop ki in-flight file hai (uncommitted changes) — usi ko
 * chhedna takraav karega. Loop ke commit karne ke baad agla run ya
 * loop khud yeh 2-line wiring karega, phir manifest flip hoga.
 * Koi provider/model/key default yaha NAHI hai.
 */
object HermesTheme {

    /** App ka peeche — kaala. */
    const val BACKGROUND: Int = 0xFF000000.toInt()

    /** Upar/neeche ki pattiyo jaisi satahein. */
    const val SURFACE: Int = 0xFF1C1C1E.toInt()

    /** User ke bulbule — gehre neele. */
    const val USER_BUBBLE_BACKGROUND: Int = 0xFF1E88E5.toInt()

    /** User ke bulbule ka text — safed. */
    const val USER_BUBBLE_TEXT: Int = 0xFFFFFFFF.toInt()

    /** Agent ke jawab — gehre grey. */
    const val AGENT_BUBBLE_BACKGROUND: Int = 0xFF2C2C2E.toInt()

    /** Agent ke jawab ka text — halka grey. */
    const val AGENT_BUBBLE_TEXT: Int = 0xFFE8E8E8.toInt()

    /** Aam text — halka grey. */
    const val TEXT_PRIMARY: Int = 0xFFE8E8E8.toInt()

    /** Chhota / doosra text. */
    const val TEXT_SECONDARY: Int = 0xFF9E9E9E.toInt()

    /** Hint text (jaise "Message" dabbe ka hint). */
    const val TEXT_HINT: Int = 0xFF757575.toInt()

    /** Neela accent. */
    const val ACCENT: Int = 0xFF1E88E5.toInt()

    /** Bulbule ka peeche — user neela, agent grey. */
    fun bubbleBackground(fromUser: Boolean): Int =
        if (fromUser) USER_BUBBLE_BACKGROUND else AGENT_BUBBLE_BACKGROUND

    /** Bulbule ka text — user safed, agent halka grey. */
    fun bubbleTextColor(fromUser: Boolean): Int =
        if (fromUser) USER_BUBBLE_TEXT else AGENT_BUBBLE_TEXT

    /**
     * Activity ki window ka peeche kaala karo. Theme lagne ke baad yeh
     * sirf suraksha-jaal hai; onCreate me sabse pehle bulana hai.
     */
    fun applyTo(activity: Activity) {
        activity.window.setBackgroundDrawable(ColorDrawable(BACKGROUND))
        activity.window.decorView.setBackgroundColor(BACKGROUND)
    }
}
