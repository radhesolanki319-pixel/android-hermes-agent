package com.hermes.agent.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// browser_get_images — asal contract: params {}; natija
// {success, images: [{src, alt, width, height}], count}.
// Current page se asal images — koi html param nahi (asal me bhi nahi hai).
class BrowserGetImagesTool(
    private val sessionProvider: () -> BrowserSession? = { null }
) : ToolHandler {

    override val name: String = "browser_get_images"
    override val description: String =
        "Get a list of all images on the current page with their URLs and alt text. " +
            "Useful for finding images to analyze with the vision tool. Requires browser_navigate first."
    override val schemaJson: String = """
        {"type": "object", "properties": {}, "required": []}
    """.trimIndent()
    override val toolsets: Set<String> = setOf(Toolsets.WEB)

    override fun isAvailable(): Boolean = sessionProvider() != null

    override suspend fun execute(argsJson: String): String {
        val session = sessionProvider()
            ?: return ToolJson.error("No browser session is attached in the app. The browser tools are unavailable.")
        return try {
            val images = session.images()
            ToolJson.ok {
                put("images", JsonArray(images.map { img ->
                    buildJsonObject {
                        put("src", img.src)
                        put("alt", img.alt)
                        put("width", img.width)
                        put("height", img.height)
                    }
                }))
                put("count", images.size)
            }
        } catch (e: BrowserSessionException) {
            ToolJson.error(e.message ?: "Failed to get images")
        } catch (e: Exception) {
            ToolJson.error("browser_get_images error: ${e.message ?: e::class.simpleName}")
        }
    }
}
