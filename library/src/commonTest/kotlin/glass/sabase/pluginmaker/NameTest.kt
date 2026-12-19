package glass.sabase.pluginmaker

import kotlin.test.Test
import kotlin.test.assertEquals

class NameTest {
    @Test
    fun nameIsCutAtANaturalPlace() {
        assertEquals("タップで数が増えるカウンター", PluginMakerService.nameFromRequest("タップで数が増えるカウンター。長押しで0に戻す"))
        assertEquals("短い依頼", PluginMakerService.nameFromRequest("短い依頼\n2行目"))
        assertEquals(
            "会議の字幕をグラスに出して…",
            PluginMakerService.nameFromRequest("会議の字幕をグラスに出して、タップで要点に印を付け、終わったら一覧を出す"),
        )
        val long = PluginMakerService.nameFromRequest("あいうえおかきくけこさしすせそたちつてとなにぬねのはひふへほ")
        assertEquals(24, long.length)
        assertEquals('…', long.last())
    }
}
