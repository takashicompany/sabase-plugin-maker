package glass.sabase.pluginmaker.project

import okio.ByteString.Companion.toByteString
import okio.FileSystem
import okio.Path
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * プロジェクトのファイルの中身（Project.files・Version.files の値）。
 *
 * 文字のファイル（html・js・css など）はそのまま文字で持つ。画像・音・フォントなど文字でないファイルは、次のどちらかで持つ
 * （ふつうの文字のファイルは NUL で始まらないので見分けられる）:
 * - 中身の置き場（[BlobStore]）があるとき: 中身は置き場のファイルに 1 回だけ保存し、ここには「中身のハッシュと大きさ」だけを書く（[BLOB_PREFIX]）。
 *   版をいくつ作っても同じ中身は 1 つだけ保存され、プロジェクトの JSON とメモリも大きくならない
 * - 無いとき（テストなど）: [BINARY_PREFIX] のあとに base64（前の版で保存したものもこの形で読める）
 *
 * Claude には文字でないファイルの中身を見せず、名前と大きさだけを伝える。Claude が触らなければ次の版へそのまま引き継ぐ。
 * 端末のプラグインとして保存する・試運転する・共有するときは [bytes] で元のバイト列に戻す。
 */
@OptIn(ExperimentalEncodingApi::class)
object FileContent {
    const val BINARY_PREFIX = "\u0000sabera-binary;base64,"
    const val BLOB_PREFIX = "\u0000sabera-blob;"

    /** 文字でないファイルの中身の置き場（sabase-plugin-maker が始まるときに決める） */
    var blobStore: BlobStore? = null

    fun isBinary(content: String): Boolean = content.startsWith(BINARY_PREFIX) || content.startsWith(BLOB_PREFIX)

    /** 文字でないファイルを持つ形にする（置き場があればそこへ保存する） */
    fun binary(bytes: ByteArray): String = blobStore?.put(bytes) ?: (BINARY_PREFIX + Base64.encode(bytes))

    /** 元のバイト列（文字のファイルは UTF-8） */
    fun bytes(content: String): ByteArray = when {
        content.startsWith(BLOB_PREFIX) -> {
            val hash = blobHash(content)
            (blobStore ?: throw IllegalStateException("中身の置き場がない")).get(hash)
                ?: throw IllegalStateException("ファイルの中身が見つからない: $hash")
        }
        content.startsWith(BINARY_PREFIX) -> Base64.decode(content, BINARY_PREFIX.length)
        else -> content.encodeToByteArray()
    }

    /** 大きさ（バイト） */
    fun size(content: String): Long = when {
        content.startsWith(BLOB_PREFIX) -> content.substringAfterLast(';').toLongOrNull() ?: 0L
        content.startsWith(BINARY_PREFIX) -> ((content.length - BINARY_PREFIX.length) / 4 * 3 - content.takeLast(2).count { it == '=' }).toLong()
        else -> content.encodeToByteArray().size.toLong()
    }

    /** 置き場の中身のハッシュ（置き場の形でなければ null） */
    fun blobHashOrNull(content: String): String? = if (content.startsWith(BLOB_PREFIX)) blobHash(content) else null

    private fun blobHash(content: String) = content.removePrefix(BLOB_PREFIX).substringBefore(';')

    /** Claude に見せる説明（中身の代わり） */
    fun describe(path: String, content: String): String =
        "(binary file: $path, ${size(content)} bytes. Contents are not shown and it cannot be edited with this tool. " +
            "Use it by its relative path, e.g. <img src=\"$path\"> or fetch('$path'). It is kept as is unless you overwrite it with create.)"
}

/**
 * 文字でないファイルの中身の置き場。中身の SHA-256 を名前にして 1 回だけ保存する（同じ中身は使い回す）。
 * 書き終えてから名前を付けるので、途中で落ちても壊れた中身は残らない
 */
class BlobStore(private val fs: FileSystem, private val dir: Path) {
    init {
        fs.createDirectories(dir)
        fs.list(dir).filter { it.name.startsWith(".tmp-") }.forEach { fs.delete(it, mustExist = false) }
    }

    fun put(bytes: ByteArray): String {
        val hash = bytes.toByteString().sha256().hex()
        val target = dir / hash
        if (!fs.exists(target)) {
            val tmp = dir / ".tmp-$hash"
            fs.write(tmp) { write(bytes) }
            fs.atomicMove(tmp, target)
        }
        return FileContent.BLOB_PREFIX + hash + ";" + bytes.size
    }

    fun get(hash: String): ByteArray? {
        if (!Regex("[0-9a-f]{64}").matches(hash)) return null
        val p = dir / hash
        return if (fs.exists(p)) fs.read(p) { readByteArray() } else null
    }

    /** どこからも使われていない中身を消す（referenced は使っているハッシュ）。消した数を返す */
    fun collectGarbage(referenced: Set<String>): Int {
        var n = 0
        fs.list(dir).filter { !it.name.startsWith(".") && it.name !in referenced }.forEach {
            fs.delete(it, mustExist = false)
            n++
        }
        return n
    }
}
