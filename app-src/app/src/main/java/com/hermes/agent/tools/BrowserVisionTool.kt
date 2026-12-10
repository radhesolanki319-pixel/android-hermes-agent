package com.hermes.agent.tools

import kotlinx.serialization.json.put
import java.io.File

// Screenshot ka vishleshan karne wala seam — asal me ya toh model khud
// screenshot dekhta hai, ya auxiliary vision model text analysis deta
// hai. App me analyzer na juda ho toh tool sirf screenshot_path deta
// hai aur imaandari se kehta hai ki analysis nahi hua.
fun interface BrowserVisionAnalyzer {
    suspend fun analyze(screenshotPath: String, question: String): String?
}

// browser_vision — asal contract: params {question, annotate?};
// natija {success, screenshot_path, ...}. Screenshot asal page ka
// asal capture hai (WebView draw), file cache me rehti hai aur uska
// path laut-ta hai — koi bana-banaaya varnan nahi.
class BrowserVisionTool(
    private val sessionProvider: () -> BrowserSession? = { null },
    private val screenshotsDirProvider: () -> File = {
        File(System.getProperty("java.io.tmpdir") ?: "/tmp", "hermes-screenshots")
    },
    private val analyzer: BrowserVisionAnalyzer? = null
) : ToolHandler {

    override val name: String = "browser_vision"
    override val description: String =
        "Take a screenshot of the current page so you can inspect it visually. Use this when you " +
            "need to understand what the page looks like — CAPTCHAs, visual verification challenges, " +
            "complex layouts, or cases where the text snapshot misses important visual information. " +
            "Returns a screenshot_path that you can share with the user by including " +
            "MEDIA:<screenshot_path> in your response. Requires browser_navigate first."
    override val schemaJson: String = """
        {
          "type": "object",
          "properties": {
            "question": {"type": "string", "description": "What you want to know about the page visually. Be specific."},
            "annotate": {"type": "boolean", "default": false, "description": "If true, overlay numbered labels on interactive elements. Each label maps to ref @eN for subsequent browser commands."}
          },
          "required": ["question"]
        }
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = sessionProvider() != null

    override suspend fun execute(argsJson: String): String {
        val args = ToolJson.parseArgs(argsJson)
        val question = with(ToolJson) { args.string("question") }?.trim()
            ?: return ToolJson.error("question is required")
        val annotate = with(ToolJson) { args.bool("annotate", false) }
        val session = sessionProvider()
            ?: return ToolJson.error("No browser session is attached in the app. The browser tools are unavailable.")
        return try {
            val png = session.screenshotPng(annotate)
                ?: return ToolJson.error("Failed to capture screenshot of the current page")
            val dir = screenshotsDirProvider()
            dir.mkdirs()
            val file = File(dir, "browser_screenshot_${java.util.UUID.randomUUID().toString().replace("-", "")}.png")
            file.writeBytes(png)
            val path = file.absolutePath
            val analysis = analyzer?.analyze(path, question)
            ToolJson.ok {
                put("screenshot_path", path)
                put("question", question)
                if (analysis != null) {
                    put("analysis", analysis)
                } else {
                    put(
                        "note",
                        "Screenshot saved at screenshot_path. No vision analyzer is wired in the app, " +
                            "so no text analysis was generated — inspect the image at that path."
                    )
                }
            }
        } catch (e: BrowserSessionException) {
            ToolJson.error(e.message ?: "Failed to capture screenshot")
        } catch (e: Exception) {
            ToolJson.error("browser_vision error: ${e.message ?: e::class.simpleName}")
        }
    }
}
