package glass.sabase.pluginmaker.keys

/**
 * sabase-plugin-maker の小さな値の保存場所（API キー・設定）。
 * Android はアプリ専用の保存場所（バックアップから外すのはアプリの設定: allowBackup="false"）、iOS はキーチェーン。
 */
interface KeyStore {
    fun get(key: String): String?

    /**
     * 保存する（null で消す）。保存できなかったら false を返し、前の値はそのまま残す。
     */
    fun put(key: String, value: String?): Boolean

    /** 全部消す */
    fun clear()

    /**
     * 安全な保存場所が使えず、ふつうの保存場所（暗号化されない）に控えているか。
     * iOS でキーチェーンが使えないビルド（署名していないなど）のときだけ true になる
     */
    val insecure: Boolean
}

/** この端末の保存場所 */
expect fun platformKeyStore(name: String): KeyStore
