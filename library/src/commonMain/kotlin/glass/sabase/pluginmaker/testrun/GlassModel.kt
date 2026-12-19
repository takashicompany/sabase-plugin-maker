package glass.sabase.pluginmaker.testrun

/**
 * グラスの振る舞いを真似るモデル（試運転用）。グラスに何が出ているかを文字で表し、決まりに外れた送り方を [violations] に残す。
 * 決まりはブラウザのシミュレーター（simulator/glass.js）と同じ:
 * - ページの決まり（開いていないページへの送信は表示されない。キャンバス・分割レイアウトは送るだけで切り替わる）
 * - 1回の送信のペイロードは 190 バイトまで（TLV の見出しを含む）
 * - キャンバスの id は 0..7、画像バッファは 380,000 バイト、画像表示ページは 196x196 まで、ナビ地図は 255 まで
 * - ファームの版による対応（古いファームは黙って読み捨てる）
 */
class GlassModel(val firmware: String = "1.5.0") {
    data class TextBox(val id: Int, val x: Int, val y: Int, val width: Int, val height: Int, val text: String)
    data class ImageBox(val id: Int, val x: Int, val y: Int, val width: Int, val height: Int)
    data class Anim(val x: Int, val y: Int, val width: Int, val height: Int, val intervalMs: Int, var frames: Int = 0)

    /** 決まりに外れた送り方（説明つき） */
    val violations = mutableListOf<String>()

    /**
     * キャンバスのうちグラスで見える範囲（キャンバスの座標）。実機ではグラスの設定で変わる（sabase の GlassSettings）。
     * 試運転では [RecordingGlassCommands] の設定から決める。文字の 1 行目・画像がこの外に出たら [violations] に残す
     */
    var visible: glass.sabase.bridge.VisibleCanvas = glass.sabase.bridge.VisibleCanvas.FULL

    /** 文字の 1 行目（上端 y、高さ 38px）・画像が見える範囲の外にかかっていないか */
    private fun checkVisible(method: String, what: String, x: Int, y: Int, width: Int, height: Int) {
        val v = visible
        if (x < v.x || y < v.y || x + width > v.x + v.width || y + height > v.y + v.height) {
            warn(
                "$method: $what ($x, $y, ${width}x$height) が、グラスで見える範囲 (${v.x}, ${v.y}, ${v.width}x${v.height}) の外にかかる" +
                    "（見える範囲は sabera.getVisibleCanvas() で取る）",
            )
        }
    }

    var page = "home"
        private set
    private var emptyText = ""
    private var image: Pair<Int, Int>? = null
    private var layoutMode: String? = null
    private val layoutTexts = mutableMapOf<Int, String>()
    private var canvasOpen = false
    private val canvasTexts = mutableMapOf<Int, TextBox>()
    private val canvasImages = mutableMapOf<Int, ImageBox>()
    private var canvasAnim: Anim? = null
    private var teleText = ""
    private var teleStatus = "READY"
    private var teleMode = "TELEPROMPT"
    private var translateLang: Pair<String, String>? = null
    private var translateText = ""
    private var aiPendingLanguage: String? = null
    private val aiBubbles = mutableListOf<Pair<String, String>>()
    private var naviStatus = "READY"
    private var naviInfo: String? = null
    private var naviMap: Pair<Int, Int>? = null
    private var lastMessage: String? = null
    private val homeTexts = mutableMapOf<Int, TextBox>()
    private val homeImages = mutableMapOf<Int, ImageBox>()
    private var homeAnim: Anim? = null
    private val homePlacements = linkedMapOf<String, Triple<Int, Int, Boolean>>()
    private var imu = false
    private var mic = false

    private fun warn(msg: String) {
        violations += msg
    }

    /** ファームが対応しているか。未対応なら違反に残して false */
    fun supports(method: String): Boolean {
        val need = FW_REQUIRED[method] ?: return true
        if (compareVersion(firmware, need) >= 0) return true
        warn("$method: ファーム $firmware は未対応（$need 以上）。グラスは黙って読み捨てる")
        return false
    }

    private fun leavePage() {
        if (page == "home" && homeAnim != null) {
            warn("ホーム画面のアニメーションを止めずにホームを離れた（止めてから離れる）")
            homeAnim = null
        }
        if (page == "canvas") discardCanvas()
        if (page == "layout") {
            layoutMode = null
            layoutTexts.clear()
        }
    }

    private fun goTo(p: String) {
        if (page != p) leavePage()
        page = p
    }

    private fun requirePage(p: String, method: String): Boolean {
        if (page == p) return true
        warn(
            "$method: 「${PAGE_NAMES[p] ?: p}」ページが開いていないので表示されない" +
                "（今は「${PAGE_NAMES[page] ?: page}」）。先に対応する enter...Page を呼ぶ",
        )
        return false
    }

    private fun discardCanvas() {
        canvasOpen = false
        canvasTexts.clear()
        canvasImages.clear()
        canvasAnim = null
    }

    private fun ensureCanvas() {
        if (!canvasOpen) {
            canvasOpen = true
            canvasTexts.clear()
            canvasImages.clear()
            canvasAnim = null
        }
        goTo("canvas")
    }

    // ---- 画面遷移 ----
    fun enterPage(method: String) {
        when (method) {
            "enterHomePage" -> goTo("home")
            "enterEmptyScreenPage" -> {
                goTo("empty")
                emptyText = ""
            }
            "enterImageDisplayPage" -> {
                goTo("image")
                image = null
            }
            "enterTeleprompterPage" -> goTo("teleprompter")
            "enterTranslatePage" -> goTo("translate")
            "enterAiChatPage" -> {
                if (aiPendingLanguage == null) warn("enterAiChatPage: 先に sendAiChatLanguage を送らないとフォントが決まらない")
                goTo("aichat")
            }
            "enterNavigationPage" -> goTo("navi")
            "enterGlassAngleAdjustmentPage" -> goTo("angle")
            "enterImuDebugPage" -> goTo("imudebug")
        }
    }

    // ---- 汎用テキスト・画像 ----
    fun sendEmptyScreenContent(content: String) {
        if (requirePage("empty", "sendEmptyScreenContent")) emptyText = content
    }

    fun sendImage(width: Int, height: Int) {
        if (!requirePage("image", "sendImage")) return
        if (width > IMAGE_DISPLAY_SIZE || height > IMAGE_DISPLAY_SIZE) {
            warn("sendImage: ${width}x$height は ${IMAGE_DISPLAY_SIZE}x$IMAGE_DISPLAY_SIZE を超えるので何も表示されない")
            image = null
            return
        }
        image = width to height
    }

    // ---- 1パケット（190バイト）に収める ----
    private fun limitTexts(method: String, entries: List<Pair<Int, String>>, head: Int, per: Int): List<Pair<Int, String>> {
        var used = head
        var cut = false
        val out = mutableListOf<Pair<Int, String>>()
        for ((k, text) in entries) {
            val room = PACKET_TEXT_BYTES - used - per
            val n = byteLength(text)
            if (n > room) {
                cut = true
                out += k to cutBytes(text, maxOf(0, room))
                used = PACKET_TEXT_BYTES
            } else {
                out += k to text
                used += per + n
            }
        }
        if (cut) {
            warn(
                "$method: ペイロードが${PACKET_TEXT_BYTES}バイトを超えた（見出し込み。1要素なら本文 ${PACKET_TEXT_BYTES - head - per} バイトまで。" +
                    "日本語は1文字3バイト）。超えた分は届かない。要素を分けて送る（sendCanvasElements を要素ごとに呼ぶ）か短くする",
            )
        }
        return out
    }

    // ---- 分割レイアウト ----
    fun sendLayout(mode: String, texts: Map<Int, String>) {
        if (!supports("sendLayout")) return
        val regions = LAYOUT_REGIONS[mode] ?: run {
            warn("sendLayout: 不明な mode $mode")
            return
        }
        goTo("layout")
        layoutMode = mode
        layoutTexts.clear()
        applyLayoutTexts("sendLayout", texts, regions, TLV_LAYOUT_MODE)
    }

    fun sendLayoutTexts(texts: Map<Int, String>) {
        if (!supports("sendLayoutTexts")) return
        if (page != "layout" || layoutMode == null) {
            goTo("layout")
            layoutMode = "FULL"
            layoutTexts.clear()
        }
        applyLayoutTexts("sendLayoutTexts", texts, LAYOUT_REGIONS.getValue(layoutMode!!), 0)
    }

    private fun applyLayoutTexts(method: String, texts: Map<Int, String>, regions: Int, head: Int) {
        val entries = texts.entries.sortedBy { it.key }.map { it.key to it.value }
        for ((k, t) in limitTexts(method, entries, head, TLV_LAYOUT_REGION)) {
            if (k !in 0 until regions) {
                warn("$method: 領域 $k はこの分割（$layoutMode）にない")
                continue
            }
            if (t.isEmpty()) layoutTexts.remove(k) else layoutTexts[k] = t
        }
    }

    fun closeLayout() {
        if (!supports("closeLayout")) return
        if (page == "layout") {
            layoutMode = null
            layoutTexts.clear()
            page = "home"
        }
    }

    // ---- キャンバス ----
    private fun checkElements(method: String, elements: List<TextBox>, head: Int): List<TextBox> {
        val valid = elements.filter { e ->
            val ok = e.id in 0 until CANVAS_IDS
            if (!ok) warn("$method: id ${e.id} は 0..${CANVAS_IDS - 1} の範囲外")
            ok
        }
        valid.forEach { e ->
            if (e.x < 0 || e.y < 0 || e.x + e.width > CANVAS_WIDTH || e.y + e.height > CANVAS_HEIGHT) {
                warn("$method: 要素 ${e.id} (${e.x}, ${e.y}, ${e.width}x${e.height}) がキャンバス ${CANVAS_WIDTH}x$CANVAS_HEIGHT からはみ出す")
            }
        }
        valid.filter { it.text.isNotEmpty() }.forEach { e ->
            checkVisible(method, "要素 ${e.id} の 1 行目", e.x, e.y, minOf(e.width, CANVAS_WIDTH), TEXT_LINE)
        }
        val limited = limitTexts(method, valid.map { it.id to it.text }, head, TLV_CANVAS_ELEMENT)
        return valid.zip(limited).map { (e, l) -> e.copy(text = l.second) }
    }

    fun sendCanvas(elements: List<TextBox>) {
        if (!supports("sendCanvas")) return
        val list = checkElements("sendCanvas", elements, TLV_CANVAS_CLEAR)
        ensureCanvas()
        canvasTexts.clear()
        list.filter { it.text.isNotEmpty() }.forEach { canvasTexts[it.id] = it }
    }

    fun sendCanvasElements(elements: List<TextBox>) {
        if (!supports("sendCanvasElements")) return
        val list = checkElements("sendCanvasElements", elements, 0)
        ensureCanvas()
        list.forEach { if (it.text.isEmpty()) canvasTexts.remove(it.id) else canvasTexts[it.id] = it }
    }

    private fun bufferUsed(images: Map<Int, ImageBox>, exceptId: Int) =
        images.filterKeys { it != exceptId }.values.sumOf { it.width * it.height * 2 }

    fun sendCanvasImage(id: Int, x: Int, y: Int, width: Int, height: Int) {
        if (!supports("sendCanvasImage")) return
        if (page == "navi") {
            warn("sendCanvasImage: ナビ表示中はキャンバス画像を使えない（画像バッファを共有）")
            return
        }
        if (id !in 0 until CANVAS_IDS) {
            warn("sendCanvasImage: id $id は 0..${CANVAS_IDS - 1} の範囲外")
            return
        }
        ensureCanvas()
        if (canvasAnim != null) {
            warn("sendCanvasImage: アニメーション再生中だったので再生が止まった")
            canvasAnim = null
        }
        val total = bufferUsed(canvasImages, id) + width * height * 2
        if (total > IMAGE_BUFFER_BYTES) {
            warn("sendCanvasImage: 画像バッファ超過（$total / $IMAGE_BUFFER_BYTES バイト。1枚は 幅x高さx2 バイト）。表示されない")
            return
        }
        canvasImages[id] = ImageBox(id, x, y, width, height)
        checkVisible("sendCanvasImage", "画像 $id", x, y, width, height)
    }

    fun removeCanvasImage(id: Int) {
        if (supports("removeCanvasImage")) canvasImages.remove(id)
    }

    fun clearCanvas() {
        if (!supports("clearCanvas")) return
        canvasAnim = null
        canvasTexts.clear()
        canvasImages.clear()
    }

    fun closeCanvas() {
        if (!supports("closeCanvas")) return
        if (page == "canvas") {
            discardCanvas()
            page = "home"
        }
    }

    private fun animFits(method: String, width: Int, height: Int): Boolean {
        val need = width * height * 2 * 2
        if (need > IMAGE_BUFFER_BYTES) {
            warn("$method: 2フレーム分 $need バイトが画像バッファ $IMAGE_BUFFER_BYTES を超えるので再生できない")
            return false
        }
        return true
    }

    fun startCanvasAnimation(x: Int, y: Int, width: Int, height: Int, intervalMs: Int) {
        if (!supports("startCanvasAnimation")) return
        if (!animFits("startCanvasAnimation", width, height)) return
        checkVisible("startCanvasAnimation", "アニメーション", x, y, width, height)
        ensureCanvas()
        canvasImages.clear()
        canvasAnim = Anim(x, y, width, height, intervalMs)
    }

    fun sendCanvasAnimationFrame(width: Int, height: Int) {
        if (!supports("sendCanvasAnimationFrame")) return
        val anim = canvasAnim
        if (page != "canvas" || anim == null) {
            warn("sendCanvasAnimationFrame: startCanvasAnimation が先に必要")
            return
        }
        if (width != anim.width || height != anim.height) {
            warn("sendCanvasAnimationFrame: 寸法 ${width}x$height が宣言（${anim.width}x${anim.height}）と違う")
            return
        }
        anim.frames++
    }

    fun stopCanvasAnimation() {
        if (supports("stopCanvasAnimation")) canvasAnim = null
    }

    // ---- テレプロンプター・翻訳 ----
    fun sendTeleprompterContent(content: String) {
        if (requirePage("teleprompter", "sendTeleprompterContent")) teleText = content
    }

    fun sendTeleprompterLine(text: String, scrollUp: Boolean) {
        if (!requirePage("teleprompter", "sendTeleprompterLine")) return
        if (!scrollUp) teleText = if (teleText.isEmpty()) text else "$teleText\n$text"
    }

    fun sendTeleprompterStatus(status: String, mode: String) {
        if (!requirePage("teleprompter", "sendTeleprompterStatus")) return
        teleStatus = status
        teleMode = mode
    }

    fun sendTeleprompterTime() {
        requirePage("teleprompter", "sendTeleprompterTime")
    }

    fun clearInscriptionText() {
        teleText = ""
        translateText = ""
    }

    fun sendTranslateLanguage(source: String, target: String) {
        if (requirePage("translate", "sendTranslateLanguage")) translateLang = source to target
    }

    fun sendTranslateContent(content: String) {
        if (requirePage("translate", "sendTranslateContent")) translateText = content
    }

    // ---- AI チャット ----
    fun sendAiChatLanguage(code: String) {
        aiPendingLanguage = code
    }

    fun sendAiChatSenderText(sender: String, text: String) {
        if (requirePage("aichat", "sendAiChatSenderText")) aiBubbles += sender to text
    }

    fun sendAiChatText(text: String) {
        if (!requirePage("aichat", "sendAiChatText")) return
        if (aiBubbles.isEmpty()) {
            warn("sendAiChatText: 先に sendAiChatSenderText で吹き出しを作る")
            return
        }
        val (s, t) = aiBubbles.removeAt(aiBubbles.lastIndex)
        aiBubbles += s to (t + text)
    }

    fun aiChatStatus(method: String) {
        requirePage("aichat", method)
    }

    fun clearAiChat() {
        if (supports("clearAiChat")) aiBubbles.clear()
    }

    // ---- ナビ ----
    fun naviCall(method: String) {
        requirePage("navi", method)
    }

    fun sendNaviStatus(status: String) {
        if (requirePage("navi", "sendNaviStatus")) naviStatus = status
    }

    fun sendNavi(instruction: String, distance: String, mapWidth: Int?, mapHeight: Int?) {
        if (!requirePage("navi", "sendNavi")) return
        if (naviStatus != "START") warn("sendNavi: 状態が START でないので表示されない（sendNaviStatus('START') を先に）")
        naviInfo = "$instruction / $distance"
        naviMap = null
        if (mapWidth != null && mapHeight != null) {
            if (mapWidth > NAVI_MAP_SIZE || mapHeight > NAVI_MAP_SIZE) {
                warn("sendNavi: 地図 ${mapWidth}x$mapHeight は $NAVI_MAP_SIZE を超える")
            } else {
                naviMap = mapWidth to mapHeight
            }
        }
    }

    // ---- 通知 ----
    fun sendMessage(title: String, text: String) {
        lastMessage = "$title: $text"
    }

    // ---- ホーム画面の配置・コンテンツ ----
    fun sendHomeLayout(placements: List<Pair<String, Triple<Int, Int, Boolean>>>) {
        if (!supports("sendHomeLayout")) return
        for ((key, v) in placements) {
            if (key !in HOME_ELEMENTS) {
                warn("sendHomeLayout: 要素 $key はない（${HOME_ELEMENTS.joinToString(", ")}）")
                continue
            }
            if (v.first !in 0 until CANVAS_WIDTH || v.second !in 0 until CANVAS_HEIGHT) {
                warn("sendHomeLayout: $key の座標 (${v.first}, ${v.second}) が ${CANVAS_WIDTH}x$CANVAS_HEIGHT の外")
                continue
            }
            homePlacements[key] = v
        }
    }

    fun resetHomeLayout() {
        if (!supports("resetHomeLayout")) return
        homePlacements.clear()
        homeTexts.clear()
        homeImages.clear()
        homeAnim = null
    }

    fun clearHomeLayoutContent() {
        if (!supports("clearHomeLayoutContent")) return
        homeTexts.clear()
        homeImages.clear()
        homeAnim = null
    }

    fun sendHomeLayoutImage(method: String, id: Int, x: Int, y: Int, width: Int, height: Int): Boolean {
        if (!supports(method)) return false
        if (id !in 0 until CANVAS_IDS) {
            warn("$method: id $id は 0..${CANVAS_IDS - 1} の範囲外")
            return false
        }
        if (x < 0 || y < 0 || x + width > CANVAS_WIDTH || y + height > CANVAS_HEIGHT) {
            warn("$method: 画像 ($x, $y, ${width}x$height) が ${CANVAS_WIDTH}x$CANVAS_HEIGHT からはみ出す")
        }
        if (homeAnim != null) {
            warn("$method: ホーム画面のアニメーション再生中だったので再生が止まった")
            homeAnim = null
        }
        val total = bufferUsed(homeImages, id) + width * height * 2
        if (total > IMAGE_BUFFER_BYTES) {
            warn("$method: 画像バッファ超過（$total / $IMAGE_BUFFER_BYTES バイト）。表示されない")
            return false
        }
        homeImages[id] = ImageBox(id, x, y, width, height)
        return true
    }

    fun removeHomeLayoutImage(id: Int) {
        if (supports("removeHomeLayoutImage")) homeImages.remove(id)
    }

    fun sendHomeLayoutText(id: Int, font: String, x: Int, y: Int, width: Int, height: Int, text: String) {
        if (!supports("sendHomeLayoutText")) return
        if (id !in 0 until CANVAS_IDS) {
            warn("sendHomeLayoutText: id $id は 0..${CANVAS_IDS - 1} の範囲外")
            return
        }
        if (font !in HOME_FONTS) warn("sendHomeLayoutText: フォント $font はない（${HOME_FONTS.joinToString(", ")}）")
        val body = limitTexts("sendHomeLayoutText", listOf(id to text), 0, TLV_HOME_TEXT).single().second
        if (body.isEmpty()) homeTexts.remove(id) else homeTexts[id] = TextBox(id, x, y, width, height, body)
    }

    fun removeHomeLayoutText(id: Int) {
        if (supports("removeHomeLayoutText")) homeTexts.remove(id)
    }

    fun startHomeLayoutAnimation(x: Int, y: Int, width: Int, height: Int, intervalMs: Int) {
        if (!supports("startHomeLayoutAnimation")) return
        if (!animFits("startHomeLayoutAnimation", width, height)) return
        if (page != "home") warn("startHomeLayoutAnimation: 今はホーム画面ではない。ホームに戻ると見える")
        homeAnim = Anim(x, y, width, height, intervalMs)
    }

    fun sendHomeLayoutAnimationFrame(width: Int, height: Int): String {
        if (!supports("sendHomeLayoutAnimationFrame")) return "FAILED"
        val anim = homeAnim ?: run {
            warn("sendHomeLayoutAnimationFrame: startHomeLayoutAnimation が先に必要")
            return "FAILED"
        }
        if (width != anim.width || height != anim.height) {
            warn("sendHomeLayoutAnimationFrame: 寸法 ${width}x$height が宣言（${anim.width}x${anim.height}）と違う")
            return "FAILED"
        }
        anim.frames++
        return "SENT"
    }

    fun stopHomeLayoutAnimation() {
        if (supports("stopHomeLayoutAnimation")) homeAnim = null
    }

    fun homeLayoutCall(method: String) {
        supports(method)
    }

    // ---- センサー ----
    fun setImu(on: Boolean) {
        if (supports(if (on) "startImuData" else "stopImuData")) imu = on
    }

    fun setMic(on: Boolean) {
        mic = on
    }

    /** 今グラスに出ているものを文字で表す */
    fun describe(): String = buildString {
        append("page: ${PAGE_NAMES[page] ?: page} ($page)")
        when (page) {
            "empty" -> append("\n  text: ${quote(emptyText)}")
            "image" -> append("\n  image: ${image?.let { "${it.first}x${it.second}" } ?: "(none)"}")
            "layout" -> {
                append(" mode=$layoutMode")
                layoutTexts.entries.sortedBy { it.key }.forEach { (k, v) -> append("\n  region $k: ${quote(v)}") }
            }
            "canvas" -> {
                if (canvasTexts.isEmpty() && canvasImages.isEmpty() && canvasAnim == null) append("\n  (empty canvas)")
                canvasImages.values.sortedBy { it.id }.forEach {
                    append("\n  image #${it.id} at (${it.x},${it.y}) ${it.width}x${it.height}")
                }
                canvasTexts.values.sortedBy { it.id }.forEach {
                    append("\n  text #${it.id} at (${it.x},${it.y}) ${it.width}x${it.height}: ${quote(it.text)}")
                }
                canvasAnim?.let {
                    append("\n  animation at (${it.x},${it.y}) ${it.width}x${it.height} every ${it.intervalMs}ms, frames sent: ${it.frames}")
                }
            }
            "teleprompter" -> append("\n  $teleStatus/$teleMode: ${quote(teleText)}")
            "translate" -> append("\n  ${translateLang ?: ""}: ${quote(translateText)}")
            "aichat" -> aiBubbles.takeLast(4).forEach { (s, t) -> append("\n  $s: ${quote(t)}") }
            "navi" -> append("\n  $naviStatus ${naviInfo ?: ""}${naviMap?.let { " map ${it.first}x${it.second}" } ?: ""}")
            "home" -> {
                homeTexts.values.sortedBy { it.id }.forEach { append("\n  home text #${it.id} at (${it.x},${it.y}): ${quote(it.text)}") }
                homeImages.values.sortedBy { it.id }.forEach {
                    append("\n  home image #${it.id} at (${it.x},${it.y}) ${it.width}x${it.height}")
                }
                homeAnim?.let { append("\n  home animation ${it.width}x${it.height}, frames sent: ${it.frames}") }
            }
        }
        lastMessage?.let { append("\n  last notification: ${quote(it)}") }
        if (imu) append("\n  IMU streaming: on")
        if (mic) append("\n  mic streaming: on")
    }

    private fun quote(s: String): String = "\"" + s.replace("\n", "\\n") + "\""

    companion object {
        /** キャンバスの文字 1 行の高さ */
        const val TEXT_LINE = 38
        const val CANVAS_WIDTH = 576
        const val CANVAS_HEIGHT = 360
        const val PACKET_TEXT_BYTES = 190
        const val CANVAS_IDS = 8
        const val IMAGE_BUFFER_BYTES = 380_000
        const val IMAGE_DISPLAY_SIZE = 196
        const val NAVI_MAP_SIZE = 255
        const val TLV_LAYOUT_MODE = 5
        const val TLV_LAYOUT_REGION = 4
        const val TLV_CANVAS_CLEAR = 5
        const val TLV_CANVAS_ELEMENT = 12
        const val TLV_HOME_TEXT = 13

        val LAYOUT_REGIONS = mapOf("FULL" to 1, "TOP_BOTTOM" to 2, "LEFT_RIGHT" to 2, "QUAD" to 4)

        /** SDK の HomeLayoutKey.Element の名前 */
        val HOME_ELEMENTS = listOf(
            "DATE", "TIME", "TEMPERATURE", "NOTIFICATION_COUNT", "NOTIFICATION_BELL",
            "BATTERY", "WEATHER_ICON", "BLE_ICON", "BLE_TEXT",
        )

        /** SDK の HomeLayoutKey.TextFont の名前 */
        val HOME_FONTS = listOf("SMALL", "LARGE")

        val PAGE_NAMES = mapOf(
            "home" to "ホーム", "empty" to "汎用テキスト", "image" to "画像表示", "layout" to "分割レイアウト",
            "canvas" to "キャンバス", "teleprompter" to "テレプロンプター", "translate" to "翻訳", "aichat" to "AI チャット",
            "navi" to "ナビ", "angle" to "角度調整", "imudebug" to "IMU デバッグ",
        )

        /** 必要なファームの版（simulator/glass.js と同じ） */
        val FW_REQUIRED: Map<String, String> = buildMap {
            listOf(
                "sendLayout", "sendLayoutTexts", "closeLayout", "sendCanvas", "sendCanvasElements", "sendCanvasImage",
                "removeCanvasImage", "clearCanvas", "closeCanvas", "startCanvasAnimation", "sendCanvasAnimationFrame",
                "stopCanvasAnimation", "startImuData", "stopImuData",
            ).forEach { put(it, "1.2.0") }
            put("clearAiChat", "1.1.0")
            listOf(
                "requestHomeLayout", "sendHomeLayout", "resetHomeLayout", "clearHomeLayoutContent", "sendHomeLayoutImage",
                "transferHomeLayoutImage", "removeHomeLayoutImage", "sendHomeLayoutText", "removeHomeLayoutText",
                "startHomeLayoutAnimation", "sendHomeLayoutAnimationFrame", "stopHomeLayoutAnimation",
            ).forEach { put(it, "1.5.0") }
        }

        fun byteLength(s: String): Int = s.encodeToByteArray().size

        /** UTF-8 のバイト数で切る（文字の途中では切らない） */
        fun cutBytes(text: String, max: Int): String {
            val sb = StringBuilder()
            var used = 0
            var i = 0
            while (i < text.length) {
                val cp = if (text[i].isHighSurrogate() && i + 1 < text.length) 2 else 1
                val ch = text.substring(i, i + cp)
                val n = byteLength(ch)
                if (used + n > max) break
                sb.append(ch)
                used += n
                i += cp
            }
            return sb.toString()
        }

        fun compareVersion(a: String, b: String): Int {
            val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
            val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
            for (i in 0 until 3) {
                val d = pa.getOrElse(i) { 0 } - pb.getOrElse(i) { 0 }
                if (d != 0) return d
            }
            return 0
        }
    }
}
