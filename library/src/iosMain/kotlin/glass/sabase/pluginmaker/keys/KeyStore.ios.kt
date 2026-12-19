@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package glass.sabase.pluginmaker.keys

import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDefaults
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.SecItemUpdate
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData

/** キーチェーンが使えないとき（署名していないビルドなど）だけ使う控え（UserDefaults。暗号化されない） */
private const val FALLBACK_PREFIX = "pluginmaker.insecure."
private const val ERR_MISSING_ENTITLEMENT = -34018

/** キーチェーン（この端末だけ・初回ロック解除後）。使えない環境では UserDefaults に控え、[KeyStore.insecure] を true にする */
actual fun platformKeyStore(name: String): KeyStore = KeychainStore("pluginmaker.$name")

/** キーチェーンを呼ぶ部分（テストで差し替える） */
internal interface Keychain {
    /** 戻り値: 状態と値 */
    fun read(service: String, account: String): Pair<Int, String?>
    fun update(service: String, account: String, value: String): Int
    fun add(service: String, account: String, value: String): Int
    fun delete(service: String, account: String?): Int
}

internal class KeychainStore(
    private val service: String,
    private val keychain: Keychain = SecKeychain,
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
) : KeyStore {
    private var fallback = defaults.boolForKey("$FALLBACK_PREFIX$service.__on")

    override val insecure: Boolean get() = fallback

    private fun useFallback() {
        fallback = true
        defaults.setBool(true, forKey = "$FALLBACK_PREFIX$service.__on")
    }

    private fun fallbackKey(key: String) = "$FALLBACK_PREFIX$service.$key"

    override fun get(key: String): String? {
        if (fallback) return defaults.stringForKey(fallbackKey(key))
        val (status, value) = keychain.read(service, key)
        if (status == ERR_MISSING_ENTITLEMENT) {
            useFallback()
            return defaults.stringForKey(fallbackKey(key))
        }
        return if (status == errSecSuccess) value else null
    }

    override fun put(key: String, value: String?): Boolean {
        if (!fallback) {
            if (value == null) {
                val st = keychain.delete(service, key)
                if (st == errSecSuccess || st == errSecItemNotFound) return true
                if (st != ERR_MISSING_ENTITLEMENT) return false
                useFallback()
            } else {
                // 前のキーを消さずに置き換える（失敗したら前のキーが残る）
                var st = keychain.update(service, key, value)
                if (st == errSecItemNotFound) st = keychain.add(service, key, value)
                if (st == errSecSuccess) return true
                if (st != ERR_MISSING_ENTITLEMENT) return false
                useFallback()
            }
        }
        if (value == null) defaults.removeObjectForKey(fallbackKey(key)) else defaults.setObject(value, forKey = fallbackKey(key))
        return true
    }

    override fun clear() {
        keychain.delete(service, null)
        defaults.dictionaryRepresentation().keys.mapNotNull { it as? String }
            .filter { it.startsWith("$FALLBACK_PREFIX$service.") && !it.endsWith(".__on") }
            .forEach { defaults.removeObjectForKey(it) }
    }
}

/** 本物のキーチェーン */
private object SecKeychain : Keychain {
    private fun query(service: String, account: String?, build: (CFMutableDictionaryRef?) -> Unit = {}): Pair<CFMutableDictionaryRef?, List<CFTypeRef?>> {
        val dict = CFDictionaryCreateMutable(null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        val retained = mutableListOf<CFTypeRef?>()
        CFDictionaryAddValue(dict, kSecClass, kSecClassGenericPassword)
        val s = CFBridgingRetain(service as NSString?)
        retained += s
        CFDictionaryAddValue(dict, kSecAttrService, s)
        if (account != null) {
            val a = CFBridgingRetain(account as NSString?)
            retained += a
            CFDictionaryAddValue(dict, kSecAttrAccount, a)
        }
        build(dict)
        return dict to retained
    }

    private fun release(q: Pair<CFMutableDictionaryRef?, List<CFTypeRef?>>) {
        q.second.forEach { it?.let(::CFRelease) }
        q.first?.let(::CFRelease)
    }

    private fun data(value: String): CFTypeRef? =
        CFBridgingRetain((value as NSString).dataUsingEncoding(NSUTF8StringEncoding))

    override fun read(service: String, account: String): Pair<Int, String?> {
        val q = query(service, account) {
            CFDictionaryAddValue(it, kSecReturnData, kCFBooleanTrue)
            CFDictionaryAddValue(it, kSecMatchLimit, kSecMatchLimitOne)
        }
        try {
            memScoped {
                val out = alloc<CFTypeRefVar>()
                val status = SecItemCopyMatching(q.first, out.ptr)
                if (status != errSecSuccess) return status to null
                val d = CFBridgingRelease(out.value) as? NSData ?: return status to null
                return status to NSString.create(data = d, encoding = NSUTF8StringEncoding)?.toString()
            }
        } finally {
            release(q)
        }
    }

    override fun update(service: String, account: String, value: String): Int {
        val q = query(service, account)
        val d = data(value)
        val attrs = CFDictionaryCreateMutable(null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        CFDictionaryAddValue(attrs, kSecValueData, d)
        val st = SecItemUpdate(q.first, attrs)
        CFRelease(attrs)
        d?.let(::CFRelease)
        release(q)
        return st
    }

    override fun add(service: String, account: String, value: String): Int {
        val d = data(value)
        val q = query(service, account) {
            CFDictionaryAddValue(it, kSecValueData, d)
            CFDictionaryAddValue(it, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
        }
        val st = SecItemAdd(q.first, null)
        release(q)
        d?.let(::CFRelease)
        return st
    }

    override fun delete(service: String, account: String?): Int {
        val q = query(service, account)
        val st = SecItemDelete(q.first)
        release(q)
        return st
    }
}
