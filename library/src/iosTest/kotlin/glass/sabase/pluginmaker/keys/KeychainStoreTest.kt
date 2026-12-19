package glass.sabase.pluginmaker.keys

import platform.Foundation.NSUserDefaults
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeychainStoreTest {
    /** 中身を覚えるだけのキーチェーン。status を入れると次の書き込みがその状態で失敗する */
    private class FakeKeychain : Keychain {
        val items = mutableMapOf<String, String>()
        var failWith: Int? = null
        override fun read(service: String, account: String): Pair<Int, String?> =
            failWith?.let { it to null } ?: (items[account]?.let { 0 to it } ?: (-25300 to null))
        override fun update(service: String, account: String, value: String): Int {
            failWith?.let { return it }
            if (account !in items) return -25300
            items[account] = value
            return 0
        }
        override fun add(service: String, account: String, value: String): Int {
            failWith?.let { return it }
            items[account] = value
            return 0
        }
        override fun delete(service: String, account: String?): Int {
            failWith?.let { return it }
            if (account == null) items.clear() else items.remove(account)
            return 0
        }
    }

    private fun defaults(name: String) = NSUserDefaults(suiteName = name).also { d ->
        d.dictionaryRepresentation().keys.mapNotNull { it as? String }.filter { it.startsWith("pluginmaker.") }.forEach { d.removeObjectForKey(it) }
    }

    @Test
    fun aFailedSaveKeepsTheOldKey() {
        val kc = FakeKeychain()
        val store = KeychainStore("t", kc, defaults("kc-test-1"))
        assertTrue(store.put("claude", "old"))
        kc.failWith = -25308 // 書けなかった（ロック中など）
        assertFalse(store.put("claude", "new"))
        kc.failWith = null
        assertEquals("old", store.get("claude"))
        assertTrue(store.put("claude", "new"))
        assertEquals("new", store.get("claude"))
        assertFalse(store.insecure)
    }

    @Test
    fun withoutKeychainItFallsBackAndSaysSo() {
        val kc = FakeKeychain()
        val d = defaults("kc-test-2")
        val store = KeychainStore("t", kc, d)
        kc.failWith = -34018 // キーチェーンが使えないビルド
        assertTrue(store.put("claude", "k"))
        assertTrue(store.insecure)
        assertEquals("k", store.get("claude"))
        // 起動し直しても、控えを使っていることを覚えている
        assertTrue(KeychainStore("t", kc, d).insecure)
    }
}
