package glass.sabase.pluginmaker.testrun

import app.jigglass.glass.CommandManager
import glass.sabase.bridge.GlassCommands
import glass.sabase.bridge.GlassEvent
import glass.sabase.bridge.GlassSettings
import glass.sabase.bridge.HomeLayoutPlacement
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * グラスの代わりに、届いた命令を記録して [model] に当てる GlassCommands（実機のグラスなしで試運転するため）。
 * グラスからの入力は [inject] で流す。
 */
class RecordingGlassCommands(
    val model: GlassModel = GlassModel(),
    /**
     * グラスの設定（readSettings の返事）。試運転の既定は、表示の高さ 90・距離 27（キャンバスのうち見えるのは
     * 576×330）。見える範囲が全体でない場合にも収まるかを確かめるため
     */
    var settings: JsonObject? = DEFAULT_SETTINGS,
) : GlassCommands {
    init {
        model.visible = GlassSettings.visibleCanvas(settings)
    }

    override suspend fun readSettings(): JsonObject? {
        model.visible = GlassSettings.visibleCanvas(settings)
        return settings
    }

    companion object {
        val DEFAULT_SETTINGS: JsonObject = buildJsonObject {
            put(GlassSettings.HEIGHT_KEY, 90)
            put(GlassSettings.DISTANCE_KEY, 27)
        }
    }

    private val calls = mutableListOf<String>()
    private val eventFlow = MutableSharedFlow<GlassEvent>(extraBufferCapacity = 64)
    override val events = eventFlow

    /** 前回から届いた命令（短い説明つき）を取り出す */
    fun drainCalls(): List<String> = calls.toList().also { calls.clear() }

    /** グラスからの入力を流す（gesture など） */
    fun inject(event: GlassEvent): Boolean = eventFlow.tryEmit(event)

    private fun rec(method: String, detail: String = "") {
        calls += if (detail.isEmpty()) method else "$method($detail)"
    }

    private fun q(s: String) = "\"" + (if (s.length > 80) s.take(80) + "…" else s).replace("\n", "\\n") + "\" [${GlassModel.byteLength(s)}B]"

    private fun page(method: String) {
        rec(method)
        model.enterPage(method)
    }

    override fun enterHomePage() = page("enterHomePage")
    override fun enterEmptyScreenPage() = page("enterEmptyScreenPage")
    override fun enterImageDisplayPage() = page("enterImageDisplayPage")
    override fun enterTeleprompterPage() = page("enterTeleprompterPage")
    override fun enterTranslatePage() = page("enterTranslatePage")
    override fun enterAiChatPage() = page("enterAiChatPage")
    override fun enterNavigationPage() = page("enterNavigationPage")
    override fun enterGlassAngleAdjustmentPage() = page("enterGlassAngleAdjustmentPage")
    override fun enterImuDebugPage() = page("enterImuDebugPage")

    override fun sendEmptyScreenContent(content: String) {
        rec("sendEmptyScreenContent", q(content))
        model.sendEmptyScreenContent(content)
    }

    override fun sendImage(width: Int, height: Int, grayscale: ByteArray) {
        rec("sendImage", "${width}x$height")
        model.sendImage(width, height)
    }

    override fun sendLayout(mode: CommandManager.LayoutMode, texts: Map<Int, String>) {
        rec("sendLayout", "${mode.name}, ${texts.entries.joinToString { "${it.key}=${q(it.value)}" }}")
        model.sendLayout(mode.name, texts)
    }

    override fun sendLayoutTexts(texts: Map<Int, String>) {
        rec("sendLayoutTexts", texts.entries.joinToString { "${it.key}=${q(it.value)}" })
        model.sendLayoutTexts(texts)
    }

    override fun closeLayout() {
        rec("closeLayout")
        model.closeLayout()
    }

    private fun boxes(elements: List<CommandManager.CanvasElement>) =
        elements.map { GlassModel.TextBox(it.id, it.x, it.y, it.width, it.height, it.text) }

    private fun describe(elements: List<CommandManager.CanvasElement>) =
        elements.joinToString { "#${it.id}@${it.x},${it.y} ${it.width}x${it.height} ${q(it.text)}" }

    override fun sendCanvas(elements: List<CommandManager.CanvasElement>) {
        rec("sendCanvas", describe(elements))
        model.sendCanvas(boxes(elements))
    }

    override fun sendCanvasElements(elements: List<CommandManager.CanvasElement>) {
        rec("sendCanvasElements", describe(elements))
        model.sendCanvasElements(boxes(elements))
    }

    override fun sendCanvasImage(id: Int, x: Int, y: Int, width: Int, height: Int, grayscale: ByteArray) {
        rec("sendCanvasImage", "#$id@$x,$y ${width}x$height")
        model.sendCanvasImage(id, x, y, width, height)
    }

    override fun removeCanvasImage(id: Int) {
        rec("removeCanvasImage", "#$id")
        model.removeCanvasImage(id)
    }

    override fun clearCanvas() {
        rec("clearCanvas")
        model.clearCanvas()
    }

    override fun closeCanvas() {
        rec("closeCanvas")
        model.closeCanvas()
    }

    override fun startCanvasAnimation(x: Int, y: Int, width: Int, height: Int, intervalMs: Int) {
        rec("startCanvasAnimation", "$x,$y ${width}x$height ${intervalMs}ms")
        model.startCanvasAnimation(x, y, width, height, intervalMs)
    }

    override fun sendCanvasAnimationFrame(width: Int, height: Int, grayscale: ByteArray) {
        rec("sendCanvasAnimationFrame", "${width}x$height")
        model.sendCanvasAnimationFrame(width, height)
    }

    override fun stopCanvasAnimation() {
        rec("stopCanvasAnimation")
        model.stopCanvasAnimation()
    }

    override fun sendTeleprompterContent(content: String, percent: Int?) {
        rec("sendTeleprompterContent", q(content))
        model.sendTeleprompterContent(content)
    }

    override fun sendTeleprompterLine(text: String, percent: Int, scrollUp: Boolean) {
        rec("sendTeleprompterLine", q(text))
        model.sendTeleprompterLine(text, scrollUp)
    }

    override fun sendTeleprompterStatus(status: CommandManager.TeleprompterStatus, mode: CommandManager.TeleprompterMode) {
        rec("sendTeleprompterStatus", "${status.name}, ${mode.name}")
        model.sendTeleprompterStatus(status.name, mode.name)
    }

    override fun sendTeleprompterTime(time: String) {
        rec("sendTeleprompterTime", time)
        model.sendTeleprompterTime()
    }

    override fun clearInscriptionText() {
        rec("clearInscriptionText")
        model.clearInscriptionText()
    }

    override fun sendTranslateLanguage(source: String, target: String) {
        rec("sendTranslateLanguage", "$source→$target")
        model.sendTranslateLanguage(source, target)
    }

    override fun sendTranslateContent(content: String) {
        rec("sendTranslateContent", q(content))
        model.sendTranslateContent(content)
    }

    override fun sendAiChatLanguage(languageCode: String) {
        rec("sendAiChatLanguage", languageCode)
        model.sendAiChatLanguage(languageCode)
    }

    override fun sendAiChatSenderText(
        sender: CommandManager.AiChatSender,
        text: String,
        model: CommandManager.AiChatModel?,
    ) {
        rec("sendAiChatSenderText", "${sender.name}, ${q(text)}")
        this.model.sendAiChatSenderText(sender.name, text)
    }

    override fun sendAiChatSenderStatus(
        sender: CommandManager.AiChatSender,
        status: CommandManager.AiChatStatus,
        model: CommandManager.AiChatModel?,
    ) {
        rec("sendAiChatSenderStatus", "${sender.name}, ${status.name}")
        this.model.aiChatStatus("sendAiChatSenderStatus")
    }

    override fun sendAiChatText(text: String) {
        rec("sendAiChatText", q(text))
        model.sendAiChatText(text)
    }

    override fun sendAiChatStatus(status: CommandManager.AiChatStatus) {
        rec("sendAiChatStatus", status.name)
        model.aiChatStatus("sendAiChatStatus")
    }

    override fun clearAiChat() {
        rec("clearAiChat")
        model.clearAiChat()
    }

    override fun sendNaviLanguage(languageCode: String) {
        rec("sendNaviLanguage", languageCode)
        model.naviCall("sendNaviLanguage")
    }

    override fun sendNaviStatus(status: CommandManager.NaviStatus) {
        rec("sendNaviStatus", status.name)
        model.sendNaviStatus(status.name)
    }

    override fun sendNavi(
        maneuverIcon: CommandManager.ManeuverIcon,
        instructionText: String,
        distanceText: String,
        estimatedArrivalText: String,
        timeAndDistanceText: String,
        bitmapWidth: Int?,
        bitmapHeight: Int?,
        grayscale: ByteArray?,
    ) {
        rec("sendNavi", "${maneuverIcon.name}, ${q(instructionText)}")
        model.sendNavi(instructionText, distanceText, bitmapWidth, bitmapHeight)
    }

    override fun sendNaviLargeImage(width: Int, height: Int, grayscale: ByteArray) {
        rec("sendNaviLargeImage", "${width}x$height")
        model.naviCall("sendNaviLargeImage")
    }

    override fun sendNaviCourse(courseDegrees: Double) {
        rec("sendNaviCourse", courseDegrees.toString())
    }

    override fun sendMessage(name: String, title: String, time: Long, text: String) {
        rec("sendMessage", "${q(title)}, ${q(text)}")
        model.sendMessage(title, text)
    }

    override fun syncNotificationCount(count: Int) = rec("syncNotificationCount", count.toString())
    override fun syncTime() = rec("syncTime")
    override fun syncWeather(type: CommandManager.WeatherType, value: Int) = rec("syncWeather", "${type.name}, $value")

    override fun requestHomeLayout() {
        rec("requestHomeLayout")
        model.homeLayoutCall("requestHomeLayout")
        eventFlow.tryEmit(
            GlassEvent("homeLayout", buildJsonObject { put("placements", buildJsonArray { }) }),
        )
    }

    override fun sendHomeLayout(placements: List<HomeLayoutPlacement>) {
        rec("sendHomeLayout", placements.joinToString { "${it.key}@${it.x},${it.y}${if (it.visible) "" else " hidden"}" })
        model.sendHomeLayout(placements.map { it.key to Triple(it.x, it.y, it.visible) })
    }

    override fun resetHomeLayout() {
        rec("resetHomeLayout")
        model.resetHomeLayout()
    }

    override fun clearHomeLayoutContent() {
        rec("clearHomeLayoutContent")
        model.clearHomeLayoutContent()
    }

    override fun sendHomeLayoutImage(id: Int, x: Int, y: Int, width: Int, height: Int, grayscale: ByteArray) {
        rec("sendHomeLayoutImage", "#$id@$x,$y ${width}x$height")
        model.sendHomeLayoutImage("sendHomeLayoutImage", id, x, y, width, height)
    }

    override suspend fun transferHomeLayoutImage(id: Int, x: Int, y: Int, width: Int, height: Int, grayscale: ByteArray): Boolean {
        rec("transferHomeLayoutImage", "#$id@$x,$y ${width}x$height")
        return model.sendHomeLayoutImage("transferHomeLayoutImage", id, x, y, width, height)
    }

    override fun removeHomeLayoutImage(id: Int) {
        rec("removeHomeLayoutImage", "#$id")
        model.removeHomeLayoutImage(id)
    }

    override fun sendHomeLayoutText(id: Int, font: String, x: Int, y: Int, width: Int, height: Int, text: String) {
        rec("sendHomeLayoutText", "#$id $font@$x,$y ${q(text)}")
        model.sendHomeLayoutText(id, font, x, y, width, height, text)
    }

    override fun removeHomeLayoutText(id: Int) {
        rec("removeHomeLayoutText", "#$id")
        model.removeHomeLayoutText(id)
    }

    override fun startHomeLayoutAnimation(x: Int, y: Int, width: Int, height: Int, intervalMs: Int) {
        rec("startHomeLayoutAnimation", "$x,$y ${width}x$height ${intervalMs}ms")
        model.startHomeLayoutAnimation(x, y, width, height, intervalMs)
    }

    override suspend fun sendHomeLayoutAnimationFrame(
        width: Int,
        height: Int,
        grayscale: ByteArray,
        intervalMs: Int,
        maxBusyRetries: Int?,
    ): String {
        rec("sendHomeLayoutAnimationFrame", "${width}x$height")
        return model.sendHomeLayoutAnimationFrame(width, height)
    }

    override fun stopHomeLayoutAnimation() {
        rec("stopHomeLayoutAnimation")
        model.stopHomeLayoutAnimation()
    }

    override fun sendAdjust(status: CommandManager.AdjustStatus, imageType: CommandManager.AdjustImageType) =
        rec("sendAdjust", "${status.name}, ${imageType.name}")

    override fun sendWakeupTiltThreshold(degrees: Int) = rec("sendWakeupTiltThreshold", degrees.toString())

    override fun startImuData() {
        rec("startImuData")
        model.setImu(true)
    }

    override fun stopImuData() {
        rec("stopImuData")
        model.setImu(false)
    }

    override fun openGlassMic() = rec("openGlassMic")
    override fun closeGlassMic() = rec("closeGlassMic")

    override fun startMicStreaming() {
        rec("startMicStreaming")
        model.setMic(true)
    }

    override fun stopMicStreaming() {
        rec("stopMicStreaming")
        model.setMic(false)
    }

    override fun requestSystemStatus() = rec("requestSystemStatus")
}
