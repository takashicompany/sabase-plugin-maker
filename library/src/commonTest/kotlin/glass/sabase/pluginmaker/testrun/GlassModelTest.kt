package glass.sabase.pluginmaker.testrun

import app.jigglass.glass.CommandManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GlassModelTest {
    private fun el(id: Int, text: String, x: Int = 0, y: Int = 0) = CommandManager.CanvasElement(id = id, x = x, y = y, width = 200, height = 40, text = text)

    @Test
    fun reportsDrawingOutsideTheVisibleArea() {
        // 試運転の既定（表示の高さ 90）: 見えるのは 576×330
        val g = RecordingGlassCommands()
        g.sendCanvas(listOf(el(0, "見える", y = 280)))
        assertTrue(g.model.violations.isEmpty(), g.model.violations.toString())
        g.sendCanvasElements(listOf(el(1, "下が切れる", y = 316)))
        assertTrue(g.model.violations.single().contains("見える範囲"), g.model.violations.toString())
        // 全部見える設定なら言わない
        val full = RecordingGlassCommands(settings = kotlinx.serialization.json.buildJsonObject {
            put("DISPLAY_HEIGHT_LEVEL", kotlinx.serialization.json.JsonPrimitive(60)); put("DISPLAY_DISTANCE_LEVEL", kotlinx.serialization.json.JsonPrimitive(27))
        })
        full.sendCanvas(listOf(el(0, "下まで見える", y = 316)))
        assertTrue(full.model.violations.isEmpty(), full.model.violations.toString())
    }

    @Test
    fun pageRules() {
        val g = RecordingGlassCommands()
        g.sendEmptyScreenContent("hi") // ページを開いていない
        assertTrue(g.model.violations.single().contains("汎用テキスト"))
        g.enterEmptyScreenPage()
        g.sendEmptyScreenContent("hi")
        assertEquals(1, g.model.violations.size)
        assertTrue(g.model.describe().contains("\"hi\""))
        assertEquals(listOf("sendEmptyScreenContent(\"hi\" [2B])", "enterEmptyScreenPage", "sendEmptyScreenContent(\"hi\" [2B])"), g.drainCalls())
    }

    @Test
    fun canvasPacketLimitIncludesTlvHeaders() {
        val g = RecordingGlassCommands()
        // sendCanvas で1要素: 190 - 5 - 12 = 173 バイトまで
        g.sendCanvas(listOf(el(0, "a".repeat(173))))
        assertTrue(g.model.violations.isEmpty())
        g.sendCanvas(listOf(el(0, "a".repeat(174))))
        assertTrue(g.model.violations.single().contains("190"))
        // 日本語は3バイト。sendCanvasElements の1要素は 178 バイト = 59 文字
        val m = RecordingGlassCommands()
        m.sendCanvasElements(listOf(el(1, "あ".repeat(59))))
        assertTrue(m.model.violations.isEmpty())
        m.sendCanvasElements(listOf(el(1, "あ".repeat(30)), el(2, "い".repeat(30))))
        assertEquals(1, m.model.violations.size) // 2要素で 12*2 + 180 > 190
        assertTrue(m.model.describe().contains("text #2"))
    }

    @Test
    fun canvasIdsImagesAndBuffer() {
        val g = RecordingGlassCommands()
        g.sendCanvas(listOf(el(8, "x")))
        assertTrue(g.model.violations.last().contains("0..7"))
        g.sendCanvasImage(0, 0, 0, 300, 300, ByteArray(0)) // 180,000
        g.sendCanvasImage(1, 0, 0, 300, 300, ByteArray(0)) // 360,000
        assertEquals(1, g.model.violations.size)
        g.sendCanvasImage(2, 0, 0, 110, 110, ByteArray(0)) // 384,200 > 380,000
        assertTrue(g.model.violations.last().contains("380000"))
        g.startCanvasAnimation(0, 0, 400, 300, 100) // 480,000 > 380,000
        assertTrue(g.model.violations.last().contains("2フレーム"))
    }

    @Test
    fun imagePageAndFirmware() {
        val g = RecordingGlassCommands()
        g.enterImageDisplayPage()
        g.sendImage(200, 100, ByteArray(0))
        assertTrue(g.model.violations.last().contains("196"))
        val old = RecordingGlassCommands(GlassModel(firmware = "1.1.0"))
        old.sendLayout(CommandManager.LayoutMode.FULL, mapOf(0 to "x"))
        assertTrue(old.model.violations.single().contains("1.2.0"))
        assertEquals("home", old.model.page)
    }

    @Test
    fun layoutRegionsAndHomeNames() {
        val g = RecordingGlassCommands()
        g.sendLayout(CommandManager.LayoutMode.TOP_BOTTOM, mapOf(0 to "a", 2 to "b"))
        assertTrue(g.model.violations.single().contains("領域 2"))
        g.sendHomeLayoutText(0, "MEDIUM", 0, 0, 100, 30, "x")
        assertTrue(g.model.violations.last().contains("SMALL"))
        g.sendHomeLayout(listOf(glass.sabase.bridge.HomeLayoutPlacement("WEATHER", 0, 0, true)))
        assertTrue(g.model.violations.last().contains("WEATHER_ICON"))
    }

    @Test
    fun stepParsing() {
        assertEquals(HeadlessStep.Gesture("SINGLE_TAP"), HeadlessStep.parse("tap"))
        assertEquals(HeadlessStep.Gesture("DOUBLE_TAP"), HeadlessStep.parse("double_tap"))
        assertEquals(HeadlessStep.Gesture("HOLD"), HeadlessStep.parse(" hold "))
        assertEquals(HeadlessStep.Wait(1500), HeadlessStep.parse("wait 1500ms"))
        assertEquals(HeadlessStep.PhoneClick("#save"), HeadlessStep.parse("phone_click #save"))
        assertEquals(HeadlessStep.PhoneFill("#name", "a = b"), HeadlessStep.parse("phone_fill #name = a = b"))
        assertEquals(null, HeadlessStep.parse("swipe up"))
    }

    @Test
    fun shimGoesFirst() {
        val html = "<!doctype html><html><head><script src=\"../../sdk/sabera.js\"></script></head></html>"
        val out = injectShim(html)
        assertTrue(out.indexOf("__sabaseHeadless") < out.indexOf("sabera.js"))
        assertTrue(injectShim("<p>x</p>").startsWith("<script>"))
    }
}
