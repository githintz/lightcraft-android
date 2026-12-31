package ai.storyteller.lightcraft.shutterkeep

import ai.storyteller.lightcraft.ui.ExportChoice
import ai.storyteller.lightcraft.ui.WatermarkChoice
import com.githin.nikontransfer.cloud.CopyBorder
import com.githin.nikontransfer.cloud.CopyFile
import com.githin.nikontransfer.cloud.CopyFinish
import com.githin.nikontransfer.cloud.CopyMark
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Export presets shared with Shutterkeep, as this app's export settings and back. */
class SharedExportsTest {
    private val web = CopyFile(2048, 85, finish = CopyFinish(CopyBorder("4:5", 6, 0xF3ECE0), CopyMark("© Anna", null, "top", 47, 200, 55, 0xF3ECE0)))

    @Test
    fun aPresetDrawsWhatShutterkeepDraws() {
        val c = exportChoiceOf(web, ExportChoice(format = "tiff", naming = "date", colorSpace = "displayP3"), "")
        val o = JSONObject(c.json())
        assertEquals("jpeg", o.getString("format"))
        assertEquals(2048, o.getInt("longEdge"))
        assertEquals(85, o.getInt("quality"))
        assertTrue(o.getBoolean("removeLocation"))
        assertEquals("what a preset doesn't say stays", "{date}", o.getString("naming"))
        assertEquals("displayP3", o.getString("colorSpace"))
        val w = o.getJSONObject("watermark")
        assertEquals("© Anna", w.getString("text"))
        assertEquals(.047, w.getDouble("size"), 1e-6)
        assertEquals(.55, w.getDouble("opacity"), 1e-6)
        assertEquals("[243,236,224]", w.getJSONArray("color").toString())
        assertFalse("the engine's own margin", w.has("offsetX"))
        assertEquals(6, o.getJSONObject("border").getInt("thickness"))
        // kept between launches as it is
        assertEquals(c, ExportChoice.fromPrefs(c.prefs()))
        // and saved again it is the same preset
        assertEquals(web, copyFileOf(c, null))
    }

    @Test
    fun aPictureIsDrawnFromWhereItIsHere() {
        val f = CopyFile(finish = CopyFinish(mark = CopyMark(logo = "a".repeat(32), width = 250, place = "bottomLeft")), keepLocation = true)
        val c = exportChoiceOf(f, ExportChoice(), "/files/logo.png")
        val w = JSONObject(c.json()).getJSONObject("watermark")
        assertEquals("/files/logo.png", w.getString("image"))
        assertEquals(.25, w.getDouble("imageWidth"), 1e-6)
        assertEquals(0, c.longEdge)
        assertEquals(95, c.quality)
        assertEquals(f.copy(quality = 95), copyFileOf(c, "a".repeat(32)))
    }

    @Test
    fun ownSettingsAsAPreset() {
        val own = ExportChoice(dimensions = "custom", customEdge = 1600, quality = 80, watermark = true, wm = WatermarkChoice(text = "Me", size = 10, opacity = 60, white = false, anchor = "center"), border = true, borderRatio = "even", borderThickness = 5)
        assertEquals(CopyFile(1600, 80, keepLocation = true, finish = CopyFinish(CopyBorder("even", 5), CopyMark("Me", null, "center", 50, 100, 60, 0))), copyFileOf(own, null))
        assertEquals("nothing drawn", null, copyFileOf(ExportChoice(watermark = true), null).finish)
        val c = exportChoiceOf(web, ExportChoice(), "")
        val changed = c.copy(wm = c.wm.copy(exact = "", anchor = "left"))
        assertEquals("left", JSONObject(changed.json()).getJSONObject("watermark").getString("anchor"))
        // a preset without a watermark leaves this app's own alone
        val plain = exportChoiceOf(CopyFile(3000), own, "")
        assertFalse(plain.watermark)
        assertEquals(own.wm, plain.wm)
    }
}
