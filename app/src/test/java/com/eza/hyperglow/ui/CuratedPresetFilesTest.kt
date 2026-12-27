package com.eza.hyperglow.ui

import com.eza.hyperglow.customization.CustomizationDocument
import com.eza.hyperglow.customization.SceneCompiler
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 云端精选预设是手工维护的 JSON 文件:这里锁住两件事——文件与 manifest 一致,
 * 以及每套外观仍携带完整的当前 `SurfaceProfile` 字段(不再依赖解码默认值)并能编译。
 */
class CuratedPresetFilesTest {

    private fun presetFile(name: String): File {
        var file = File("presets/$name")
        if (!file.isFile) file = File("../presets/$name")
        assertTrue("Missing ${file.absolutePath}", file.isFile)
        return file
    }

    private fun parse(name: String): JsonObject =
        SceneCompiler.json.parseToJsonElement(presetFile(name).readText()).jsonObject

    private val curatedNames = listOf(
        "classic_dark", "warm_gold", "ice_blue", "sakura", "mint", "showcase"
    )

    private val behaviorFields = setOf(
        "multiLineLyrics", "embedInMediaCard", "clockCollapse", "musicIsland",
        "surfaceTransitionAnimation", "stackedCapsule", "islandGestures", "mediaCardTitleTap"
    )

    private val requiredAppearanceFields = setOf(
        "aodAlignLockscreenLayout", "lyricAutoSize", "lyricAutoSizeMinPercent",
        "lyricAutoSizeMaxPercent", "multiLineHistoryLines", "multiLineNextLines",
        "multiLineBlur", "multiLineLineSpacing", "multiLineActiveYPercent",
        "multiLineDistanceBlur", "multiLineBlurScalePercent", "multiLineDistanceBlurStartLine",
        "multiLineDarkenPercent", "multiLineTextSizePercent", "multiLineActiveTextSizePercent",
        "multiLineInactiveTextSizePercent", "multiLineTextShadow", "lyricTextShadow",
        "lyricTextShadowOpacityPercent", "lyricTextShadowBlurPercent",
        "lyricTextShadowOffsetXPercent", "lyricTextShadowOffsetYPercent",
        "lyricActiveSungOpacityPercent", "lyricActiveUnsungOpacityPercent",
        "lyricUnsungOpacityPercent", "lyricSungOpacityPercent", "lyricGlassFont",
        "islandProgressGlow", "islandGlowCoverColor", "islandProgressGradient",
        "islandProgressColor", "islandProgressStyle", "wordEffect", "cardMaterial",
        "cardHdrHighlight", "cardMaterialAlpha", "cardMaterialTuning", "metadataParts",
        "metadataSeparators", "hideAlbumWhenSameAsTitle", "duetMarkers", "spectrum",
        "embedShowProgressBar", "embedShowControls"
    )

    @Test
    fun manifestMatchesTheSixFiles() {
        val manifest = parse("manifest.json")
        assertEquals("hyperglow-preset-hub", manifest["format"]?.jsonPrimitive?.content)
        assertEquals(1, manifest["version"]?.jsonPrimitive?.content?.toInt())
        val entries = manifest["presets"]!!.jsonArray.map { it.jsonObject }
        assertEquals(curatedNames.size, entries.size)
        assertEquals(
            curatedNames.map { "preset_$it" }.toSet(),
            entries.map { it["id"]!!.jsonPrimitive.content }.toSet()
        )
        for (entry in entries) {
            val id = entry["id"]!!.jsonPrimitive.content
            val name = id.removePrefix("preset_") + ".json"
            assertEquals("$name is out of sync with manifest.json", parse(name), entry)
        }
    }

    @Test
    fun everyPresetCarriesCompleteProfileSchemaAndCompiles() {
        for (name in curatedNames) {
            val entry = parse("$name.json")
            assertEquals("preset_$name", entry["id"]?.jsonPrimitive?.content)
            assertEquals("aodianjun", entry["author"]?.jsonPrimitive?.content)
            val payload = entry["payload"]?.jsonObject!!
            val customization = payload["customization"]?.jsonObject!!
            val profiles = customization["profiles"]?.jsonObject!!
            val document = SceneCompiler.decodeDocumentElement(customization)
            assertNotNull("$name must decode as CustomizationDocument", document)
            val compiled = SceneCompiler.compile(document!!)
            assertEquals(2, compiled.profiles.size)
            for (surface in listOf("lockscreen", "aod")) {
                val profile = profiles[surface]?.jsonObject
                assertNotNull("$name/$surface missing", profile)
                val keys = profile!!.keys
                val missing = requiredAppearanceFields - keys
                assertTrue("$name/$surface lacks $missing", missing.isEmpty())
                val spectrum = profile["spectrum"]?.jsonObject
                assertNotNull("$name/$surface spectrum missing", spectrum)
                assertTrue(
                    "$name/$surface spectrum lacks progressBar",
                    spectrum!!.containsKey("progressBar")
                )
                val behavior = keys intersect behaviorFields
                assertTrue(
                    "$name/$surface must not own HMC switches: $behavior",
                    behavior.isEmpty()
                )
            }
        }
    }

    @Test
    fun curatedStylesSurviveTheCompletedFields() {
        fun document(name: String): CustomizationDocument {
            val entry = parse("$name.json")
            val customization = entry["payload"]!!.jsonObject["customization"]!!.jsonObject
            return SceneCompiler.decodeDocumentElement(customization)!!
        }

        fun lock(name: String) =
            SceneCompiler.compile(document(name)).profiles.getValue(SceneCompiler.SURFACE_LOCKSCREEN)

        val classic = lock("classic_dark")
        assertEquals("Gradient", classic.animation)
        assertEquals("Off", classic.glow)
        assertEquals("solid", classic.cardMaterial)
        assertFalse(classic.lyricAutoSize)

        val warm = lock("warm_gold")
        assertEquals("BetterLyrics", warm.animation)
        assertEquals("On", warm.glow)
        assertEquals("Bold", warm.weight)
        assertEquals("single", warm.metadataLayout)
        assertEquals("dot", warm.metadataSeparators)
        assertEquals("#FFD9A0", warm.palette["sungText"])

        val sakura = lock("sakura")
        assertEquals("apple", sakura.fontFamily)
        assertEquals("circle", sakura.artworkShape)
        assertTrue(sakura.artworkSpin)
        assertTrue(sakura.secondaryWordKaraoke)

        val mint = lock("mint")
        assertEquals("Minimal", mint.animation)
        assertEquals("center", mint.alignment)
        assertEquals("single", mint.metadataLayout)
        assertEquals("slash", mint.metadataSeparators)

        val showcase = lock("showcase")
        assertTrue(showcase.showNextLine)
        assertTrue(showcase.secondaryNextLine)
        assertTrue(showcase.nextLineAux)
        assertTrue(showcase.artworkSpinWhenPaused)
        assertEquals("Fast", showcase.lineTransitionSpeed)
    }
}
