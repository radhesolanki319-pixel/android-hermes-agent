package com.hermes.agent.tools

import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.put
import java.io.File
import java.net.URLEncoder

/**
 * android_media — FINAL_PLAN Kadam 5.
 *
 * Asal roop: `tools/android_tools.py` ka `android_media_tool` —
 * `open_youtube` / `play_audio` / `download_media`. Python me teeno
 * Termux commands par tike the (`termux-open-url`, `termux-media-player`,
 * `yt-dlp`).
 *
 * Kotlin me:
 * - `open_youtube`: YouTube search/video URL ko `ACTION_VIEW` intent
 *   se kholta hai (YouTube app ho toh wahi, na ho toh browser). Asal
 *   vyavhaar hu-ba-hu: kholne wala na mile toh bhi URL bana kar
 *   `success: true` ke saath wapas.
 * - `play_audio`: local file `MediaPlayer` se (pichla playback pehle
 *   roka jata hai).
 * - `download_media`: **NAHI banega** — `yt-dlp` native app me nahi
 *   hai (koi Termux nahi, koi Python runtime nahi). Saaf galti milti
 *   hai, chupke se kuch aur nahi hota.
 */
class AndroidMediaTool(private val context: Context) : ToolHandler {

    override val name: String = "android_media"
    override val description: String =
        "Play local audio, open YouTube video/song in YouTube app, or download media via yt-dlp."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "action": {"type": "string", "enum": ["open_youtube", "play_audio", "download_media"], "description": "'open_youtube' to search and play a video in YouTube app, 'play_audio' to play local file, 'download_media' to download via yt-dlp."},
            "query_or_path": {"type": "string", "description": "Search query for YouTube / URL, or local file path to play."}
          },
          "required": ["action", "query_or_path"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.ANDROID)

    /** Media hamesha uplabdh hai (intent/player framework me hain). */
    override fun isAvailable(): Boolean = true

    /** Abhi baj raha player — naya play shuru hone par pehle roka jata hai. */
    @Volatile
    private var currentPlayer: MediaPlayer? = null

    override suspend fun execute(argsJson: String): String = withContext(Dispatchers.IO) {
        val args = ToolJson.parseArgs(argsJson)
        val action = with(ToolJson) { args.string("action") }?.trim()?.lowercase()
        val target = with(ToolJson) { args.string("query_or_path") }?.trim() ?: ""
        when (action) {
            "open_youtube" -> openYoutube(target)
            "play_audio" -> playAudio(target)
            "download_media" -> ToolJson.error(
                "download_media native app me uplabdh nahi hai — yt-dlp yaha nahi chalta " +
                    "(koi Termux/Python runtime nahi). YouTube kholne ke liye 'open_youtube' istemal karo."
            )
            else -> ToolJson.error("Unknown action: $action")
        }
    }

    private fun openYoutube(target: String): String {
        if (target.isBlank()) return ToolJson.error("open_youtube: query ya URL chahiye")
        val url = if (target.startsWith("http://") || target.startsWith("https://")) {
            target
        } else {
            val encoded = URLEncoder.encode(target, Charsets.UTF_8.name())
            "https://www.youtube.com/results?search_query=$encoded"
        }
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val resolved = intent.resolveActivity(context.packageManager)
            if (resolved != null) {
                context.startActivity(intent)
                ToolJson.ok {
                    put("status", "Opened YouTube URL: $url")
                    put("url", url)
                }
            } else {
                // Asal vyavhaar: kholne wala na mile toh bhi URL wapas.
                ToolJson.ok {
                    put("status", "Generated YouTube URL")
                    put("url", url)
                }
            }
        } catch (e: Exception) {
            ToolJson.error("YouTube khol nahi paya: ${e.message ?: e::class.simpleName}")
        }
    }

    private fun playAudio(target: String): String {
        if (target.isBlank()) return ToolJson.error("play_audio: file path chahiye")
        val file = File(target)
        if (!file.exists() || !file.isFile) {
            return ToolJson.error("File does not exist: $target")
        }
        return try {
            stopCurrent()
            val player = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                prepare()
                start()
            }
            currentPlayer = player
            ToolJson.ok {
                put("status", "Playing audio: ${file.name}")
            }
        } catch (e: Exception) {
            ToolJson.error("Audio baja nahi paya: ${e.message ?: e::class.simpleName}")
        }
    }

    /** Chal raha playback roko (naye play se pehle, aur app band hote hue). */
    fun stopCurrent() {
        try {
            currentPlayer?.stop()
        } catch (e: Exception) { /* pehle se ruka ho toh theek hai */ }
        try {
            currentPlayer?.release()
        } catch (e: Exception) { /* pehle se chhuta ho toh theek hai */ }
        currentPlayer = null
    }
}
