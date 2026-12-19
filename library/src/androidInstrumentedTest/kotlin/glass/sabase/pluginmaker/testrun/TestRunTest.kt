package glass.sabase.pluginmaker.testrun

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import glass.sabase.platform.SabaseAndroid
import glass.sabase.plugin.PluginOrigins
import kotlinx.coroutines.runBlocking
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 試運転を Android の本物の WebView で確かめる（エミュレーターで動かす） */
@RunWith(AndroidJUnit4::class)
class TestRunTest {
    companion object {
        @JvmStatic
        @BeforeClass
        fun setUp() {
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            InstrumentationRegistry.getInstrumentation().runOnMainSync { SabaseAndroid.start(app) }
            // テストの APK には同梱の sabera.js が無いので、同じ場所（/sdk/sabera.js）で配る
            val sdk = TEST_SABERA_JS.encodeToByteArray()
            PluginOrigins.registerShared("sdk/") { if (it == "sabera.js") sdk else null }
        }
    }

    private val html = """
        <!doctype html><html><head><meta charset="utf-8">
        <script src="../../sdk/sabera.js"></script></head>
        <body><h1>Counter</h1><p id="n">0</p><button id="b">reset</button>
        <script>
          let n = 0;
          sabera.ready().then((s) => {
            sabera.enterEmptyScreenPage();
            sabera.sendEmptyScreenContent('host: ' + s.host);
          });
          sabera.on('gesture', (e) => {
            if (e.type === 'SINGLE_TAP') {
              n++;
              document.getElementById('n').textContent = String(n);
              sabera.sendCanvas([{ id: 0, x: 0, y: 0, width: 576, height: 60, text: 'あ'.repeat(70) }]);
            }
            if (e.type === 'HOLD') throw new Error('hold is broken');
          });
          document.getElementById('b').onclick = () => { n = 0; document.getElementById('n').textContent = 'reset'; };
          setTimeout(() => console.log('five seconds passed'), 5000);
        </script></body></html>
    """.trimIndent()

    @Test
    fun runsPluginReportsCallsLimitsErrorsAndTime() = runBlocking {
        val result = HeadlessRunner().run(
            HeadlessRequest(
                files = mapOf("index.html" to html.encodeToByteArray()),
                steps = listOf(
                    HeadlessStep.Gesture("SINGLE_TAP"),
                    HeadlessStep.Wait(6000),
                    HeadlessStep.Gesture("HOLD"),
                    HeadlessStep.PhoneClick("#b"),
                    HeadlessStep.PhoneClick("#missing"),
                ),
            ),
        )
        val text = result.toText()
        println(text)
        assertTrue(result.loaded, text)
        assertEquals(6, result.snapshots.size)
        assertTrue(text.contains("host: android"), text)
        assertTrue(result.violations.any { it.contains("190") }, text)
        assertTrue(text.contains("five seconds passed"), text)
        assertTrue(result.errors.any { it.contains("hold is broken") }, text)
        assertTrue(text.contains("reset"), text)
        assertTrue(text.contains("no element matches #missing"), text)
    }

    /** 試運転は本番のプラグインの保存データに触れず、試運転どうしも保存データを持ち越さない */
    @Test
    fun testRunsDoNotSeeOrKeepStorage() = runBlocking {
        val page = """
            <!doctype html><html><head><meta charset="utf-8"><script src="../../sdk/sabera.js"></script></head><body>
            <script>
              console.log('before=' + localStorage.getItem('k') + ' cookie=' + document.cookie);
              localStorage.setItem('k', 'from-test-run');
              document.cookie = 'c=1; max-age=3600';
            </script></body></html>
        """.trimIndent()
        val req = HeadlessRequest(files = mapOf("index.html" to page.encodeToByteArray()))
        val first = HeadlessRunner().run(req).toText()
        val second = HeadlessRunner().run(req).toText()
        println(first)
        println(second)
        assertTrue(first.contains("before=null cookie="), first)
        assertTrue(second.contains("before=null cookie="), second)
        assertFalse(second.contains("before=from-test-run"), second)
    }
}
