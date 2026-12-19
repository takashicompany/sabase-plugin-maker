package glass.sabase.pluginmaker.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** 設定で選べるモデル。価格は 100 万トークンあたりの米ドル（2026-11 時点） */
data class ModelInfo(
    val id: String,
    val label: String,
    val note: String,
    val input: Double,
    val output: Double,
    val cacheRead: Double,
    /** 断られたときに別のモデルでやり直す仕組み（サーバー側）が使えるか */
    val serverFallback: Boolean,
)

object Models {
    const val DEFAULT = "claude-opus-5-5"

    val choices = listOf(
        ModelInfo("claude-opus-5-5", "Claude Opus 5.5", "いちばん賢い（おすすめ）", 4.0, 20.0, 0.20, true),
        ModelInfo("claude-sonnet-5-5", "Claude Sonnet 5.5", "速くて安い", 2.0, 10.0, 0.10, true),
        ModelInfo("claude-haiku-5-5", "Claude Haiku 5.5", "とても安い・簡単なもの向け", 0.10, 0.50, 0.01, false),
    )

    /** 断られたあとに別のモデルが答えることがあるので、ほかのモデルの価格も持っておく（概算用） */
    private val others = listOf(
        "claude-fable-5-2" to Triple(8.0, 40.0, 0.80),
        "claude-fable-5" to Triple(10.0, 50.0, 1.0),
        "claude-opus-5" to Triple(5.0, 25.0, 0.50),
        "claude-opus-4" to Triple(5.0, 25.0, 0.50),
        "claude-sonnet-5" to Triple(2.0, 10.0, 0.20),
        "claude-sonnet-4" to Triple(3.0, 15.0, 0.30),
        "claude-haiku-4" to Triple(1.0, 5.0, 0.10),
    )

    fun info(id: String): ModelInfo? = choices.firstOrNull { it.id == id }

    fun label(id: String): String = info(id)?.label ?: id

    private fun prices(model: String): Triple<Double, Double, Double> {
        info(model)?.let { return Triple(it.input, it.output, it.cacheRead) }
        others.firstOrNull { model.startsWith(it.first) }?.let { return it.second }
        return Triple(4.0, 20.0, 0.20)
    }

    /**
     * 1回の応答の概算の料金（米ドル）。usage.iterations があれば（別のモデルに切り替わったとき）回ごとに足す。
     * キャッシュの書き込みは入力の 1.25 倍で数える。
     */
    fun cost(model: String, usage: JsonObject?): Double {
        if (usage == null) return 0.0
        val iterations = usage["iterations"] as? JsonArray
        if (iterations != null && iterations.isNotEmpty()) {
            return iterations.sumOf {
                val o = it.jsonObject
                one(o["model"]?.jsonPrimitive?.contentOrNull ?: model, o)
            }
        }
        return one(model, usage)
    }

    private fun one(model: String, u: JsonObject): Double {
        val (inP, outP, readP) = prices(model)
        fun n(k: String) = (u[k]?.jsonPrimitive?.longOrNull ?: 0L).toDouble()
        return (n("input_tokens") * inP + n("output_tokens") * outP + n("cache_read_input_tokens") * readP +
            n("cache_creation_input_tokens") * inP * 1.25) / 1_000_000.0
    }
}
