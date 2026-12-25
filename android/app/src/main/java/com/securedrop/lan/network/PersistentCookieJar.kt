package com.securedrop.lan.network

import com.securedrop.lan.security.VaultStore
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Hardware-encrypted persistent CookieJar preserving HMAC-signed HttpOnly guest,
 * user, and admin session cookies across app restarts and WebSocket reconnects.
 */
class PersistentCookieJar(private val vault: VaultStore) : CookieJar {

    private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

    init {
        loadFromVault()
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val host = url.host
        val list = store.getOrPut(host) { mutableListOf() }
        synchronized(list) {
            val now = System.currentTimeMillis()
            for (c in cookies) {
                list.removeAll { it.name == c.name && it.path == c.path }
                if (c.expiresAt > now && c.value.isNotEmpty()) {
                    list.add(c)
                }
            }
        }
        persistToVault()
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val list = store[url.host] ?: return emptyList()
        val now = System.currentTimeMillis()
        synchronized(list) {
            list.removeAll { it.expiresAt <= now }
            return list.filter { it.matches(url) }.toList()
        }
    }

    fun cookieHeaderForHost(host: String): String? {
        val list = store[host] ?: return null
        val now = System.currentTimeMillis()
        synchronized(list) {
            list.removeAll { it.expiresAt <= now }
            if (list.isEmpty()) return null
            return list.joinToString("; ") { "${it.name}=${it.value}" }
        }
    }

    fun clearHost(host: String) {
        store.remove(host)
        persistToVault()
    }

    fun clearAll() {
        store.clear()
        vault.removeSecret(VAULT_KEY)
    }

    private fun persistToVault() {
        try {
            val root = JSONObject()
            val now = System.currentTimeMillis()
            for ((host, list) in store) {
                val arr = JSONArray()
                synchronized(list) {
                    for (c in list) {
                        if (c.expiresAt <= now) continue
                        arr.put(JSONObject().apply {
                            put("name", c.name)
                            put("value", c.value)
                            put("domain", c.domain)
                            put("path", c.path)
                            put("expiresAt", c.expiresAt)
                            put("secure", c.secure)
                            put("httpOnly", c.httpOnly)
                            put("hostOnly", c.hostOnly)
                        })
                    }
                }
                if (arr.length() > 0) root.put(host, arr)
            }
            vault.putSecret(VAULT_KEY, root.toString())
        } catch (_: Throwable) {
        }
    }

    private fun loadFromVault() {
        val raw = vault.getSecret(VAULT_KEY) ?: return
        try {
            val root = JSONObject(raw)
            val now = System.currentTimeMillis()
            val keys = root.keys()
            while (keys.hasNext()) {
                val host = keys.next()
                val arr = root.optJSONArray(host) ?: continue
                val list = mutableListOf<Cookie>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val expires = o.optLong("expiresAt", 0L)
                    if (expires <= now) continue
                    val b = Cookie.Builder()
                        .name(o.getString("name"))
                        .value(o.getString("value"))
                        .path(o.optString("path", "/"))
                        .expiresAt(expires)
                    val domain = o.optString("domain", host)
                    if (o.optBoolean("hostOnly", true)) b.hostOnlyDomain(domain) else b.domain(domain)
                    if (o.optBoolean("secure", false)) b.secure()
                    if (o.optBoolean("httpOnly", false)) b.httpOnly()
                    list.add(b.build())
                }
                if (list.isNotEmpty()) store[host] = list
            }
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val VAULT_KEY = "http_cookies_json_v1"
    }
}
