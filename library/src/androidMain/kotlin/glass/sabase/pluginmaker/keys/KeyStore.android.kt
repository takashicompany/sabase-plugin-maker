package glass.sabase.pluginmaker.keys

import android.content.Context
import glass.sabase.platform.SabaseAndroid

/** アプリ専用の SharedPreferences。端末の外へのバックアップはアプリが止める（allowBackup="false"） */
actual fun platformKeyStore(name: String): KeyStore = object : KeyStore {
    private val prefs = SabaseAndroid.context().getSharedPreferences("pluginmaker_$name", Context.MODE_PRIVATE)

    override fun get(key: String): String? = prefs.getString(key, null)

    override fun put(key: String, value: String?): Boolean =
        prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.commit()

    override fun clear() {
        prefs.edit().clear().commit()
    }

    override val insecure: Boolean = false
}
