package com.tensei.ytxtube

import android.content.Context
import android.util.Base64
import okhttp3.CacheControl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Saved Mirnah session — an activated code bound to its Xtream server.
 */
data class MirnahSession(
    val code: String,
    val dns: String,
    val username: String,
    val password: String,
    val type: String,        // "vip" / "free"
    val expiresAt: String?,  // raw date string from the panel, null = unlimited
    val notes: String,
    val notice: String = "",
) {
    val isVip: Boolean get() = type == "vip"
    val expiresInMillis: Long? get() = MirnahCodes.parseDate(expiresAt)
    fun isExpired(now: Long = System.currentTimeMillis()): Boolean =
        expiresInMillis?.let { it < now } ?: false
}

/** Outcome of a code login attempt, with Arabic messages ready for the UI. */
sealed class MirnahLoginResult {
    data class Success(val session: MirnahSession) : MirnahLoginResult()
    data class Failure(val message: String) : MirnahLoginResult()
}

/** Result of background code synchronization against codes.json. */
sealed interface MirnahSyncResult {
    data class UpToDate(val session: MirnahSession) : MirnahSyncResult
    data class Updated(val session: MirnahSession, val serverChanged: Boolean) : MirnahSyncResult
    data class Revoked(val message: String) : MirnahSyncResult
    data object Offline : MirnahSyncResult
}

/**
 * Code authentication for مرناة:
 * fetches the codes list from the panel frontend (Cloudflare Pages) and
 * validates a code exactly like the panel's api/validate.php does —
 * unknown code, already used, expired or not active are all rejected.
 *
 * VIP and free codes go through the same login; the type only decides the
 * badge shown on the subscription card.
 */
object MirnahAuth {

    private const val PREFS = "mirnah_session"
    private const val KEY = "session"
    private const val DEVICE_KEY = "device_id"

    fun deviceId(context: Context): String {
        val store = SecureStore(context, PREFS)
        store.get(DEVICE_KEY)?.takeIf { it.isNotBlank() }?.let { return it }
        val generated = UUID.randomUUID().toString().replace("-", "").take(12).uppercase(Locale.US)
        store.put(DEVICE_KEY, generated)
        return generated
    }

    fun load(context: Context): MirnahSession? {
        val store = SecureStore(context, PREFS)
        val raw = store.get(KEY) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            val s = MirnahSession(
                code = o.optString("code"),
                dns = o.optString("dns"),
                username = o.optString("username"),
                password = o.optString("password"),
                type = o.optString("type", "free").ifBlank { "free" },
                expiresAt = o.optString("expires_at", "").takeIf { it.isNotBlank() },
                notes = o.optString("notes"),
                notice = o.optString("notice"),
            )
            if (s.code.isBlank() || s.dns.isBlank() || s.isExpired()) null else s
        }.getOrElse {
            store.clear()
            null
        }
    }

    fun logout(context: Context) {
        val store = SecureStore(context, PREFS)
        val dev = store.get(DEVICE_KEY)
        store.clear()
        if (!dev.isNullOrBlank()) store.put(DEVICE_KEY, dev)
    }

    private fun save(context: Context, session: MirnahSession) {
        val o = JSONObject()
            .put("code", session.code)
            .put("dns", session.dns)
            .put("username", session.username)
            .put("password", session.password)
            .put("type", session.type)
            .put("expires_at", session.expiresAt ?: "")
            .put("notes", session.notes)
            .put("notice", session.notice)
        SecureStore(context, PREFS).put(KEY, o.toString())
    }

    private fun validateEntry(context: Context, fallbackCode: String, entry: JSONObject): MirnahLoginResult {
        val status = entry.optString("status", "active").lowercase(Locale.ROOT)
        val expires = MirnahCodes.opt(entry, "expires_at", "expire_date", "expires", "expiry")
        if (status == "used") {
            return MirnahLoginResult.Failure("هذا الكود مستخدم من قبل")
        }
        val expMs = MirnahCodes.parseDate(expires)
        if (expMs != null && expMs < System.currentTimeMillis()) {
            return MirnahLoginResult.Failure("انتهت صلاحية هذا الكود")
        }
        if (status != "active") {
            return MirnahLoginResult.Failure("هذا الكود غير مفعّل حالياً")
        }
        val deviceLock = entry.optBoolean("device_lock", false)
        val lockedDeviceId = MirnahCodes.opt(entry, "device_id")
        if (deviceLock && lockedDeviceId != null && !lockedDeviceId.equals(deviceId(context), ignoreCase = true)) {
            return MirnahLoginResult.Failure("هذا الكود مقفل ومرتبط بجهاز آخر")
        }

        val dns = MirnahCodes.normalizeDns(
            MirnahCodes.opt(entry, "dns", "server", "host", "panel_dns") ?: ""
        )
        val username = MirnahCodes.opt(entry, "username", "user", "xtream_user") ?: ""
        val password = MirnahCodes.opt(entry, "password", "pass", "xtream_pass") ?: ""
        if (dns.isBlank() || username.isBlank() || password.isBlank()) {
            return MirnahLoginResult.Failure("هذا الكود لا يحتوي بيانات خادم صالحة")
        }

        val typeRaw = (MirnahCodes.opt(entry, "type", "plan") ?: "")
            .lowercase(Locale.ROOT)
        val type = when {
            typeRaw == "vip" || typeRaw == "premium" -> "vip"
            typeRaw == "free" || typeRaw == "free_trial" -> "free"
            expires == null -> "vip"   // permanent codes are the premium tier
            else -> "free"
        }

        return MirnahLoginResult.Success(
            MirnahSession(
                code = entry.optString("code").trim().ifBlank { fallbackCode },
                dns = dns,
                username = username,
                password = password,
                type = type,
                expiresAt = expires,
                notes = MirnahCodes.opt(entry, "notes", "note") ?: "",
                notice = MirnahCodes.opt(entry, "notice") ?: "",
            ),
        )
    }

    /**
     * Validate [rawCode] against the remote codes.json and activate it.
     * Network work runs on the caller's dispatcher.
     */
    fun login(context: Context, rawCode: String): MirnahLoginResult {
        val code = rawCode.trim()
        if (code.isEmpty()) return MirnahLoginResult.Failure("أدخل الكود أولاً")

        var entries = MirnahCodes.fetch(context)
        if (entries is MirnahCodes.Fetch.Ok &&
            entries.list.none { it.optString("code", "").trim().equals(code, ignoreCase = true) }
        ) {
            val backup = MirnahCodes.fetchBackup()
            if (backup is MirnahCodes.Fetch.Ok) entries = backup
        }
        return when {
            entries == null ->
                MirnahLoginResult.Failure("تعذّر الاتصال بالخادم، تأكد من الإنترنت وحاول مجدداً")
            entries is MirnahCodes.Fetch.Bad ->
                MirnahLoginResult.Failure("ملف الأكواد على الخادم غير صالح أو مشفّر، راجع مدير اللوحة")
            else -> {
                val entry = (entries as MirnahCodes.Fetch.Ok).list
                    .firstOrNull { it.optString("code", "").trim().equals(code, ignoreCase = true) }
                    ?: return MirnahLoginResult.Failure("الكود غير صحيح، تأكد من الكود وحاول مجدداً")
                val res = validateEntry(context, code, entry)
                if (res is MirnahLoginResult.Success) {
                    MirnahBulk.invalidate(File(context.cacheDir, "mirnah_bulk"))
                    MirnahCache.clear(context)
                    save(context, res.session)
                }
                res
            }
        }
    }

    /** Silently sync the saved session against codes.json (updates server/notice/expiry). */
    fun sync(context: Context, current: MirnahSession): MirnahSyncResult {
        var entries = MirnahCodes.fetch(context)
        if (entries is MirnahCodes.Fetch.Ok &&
            entries.list.none { it.optString("code", "").trim().equals(current.code, ignoreCase = true) }
        ) {
            val backup = MirnahCodes.fetchBackup()
            if (backup is MirnahCodes.Fetch.Ok) entries = backup
        }
        val list = (entries as? MirnahCodes.Fetch.Ok)?.list ?: return MirnahSyncResult.Offline
        val entry = list.firstOrNull { it.optString("code", "").trim().equals(current.code, ignoreCase = true) }
            ?: run {
                MirnahBulk.invalidate(File(context.cacheDir, "mirnah_bulk"))
                MirnahCache.clear(context)
                logout(context)
                return MirnahSyncResult.Revoked("تم إيقاف أو استبدال هذا الكود من اللوحة")
            }
        return when (val res = validateEntry(context, current.code, entry)) {
            is MirnahLoginResult.Failure -> {
                MirnahBulk.invalidate(File(context.cacheDir, "mirnah_bulk"))
                MirnahCache.clear(context)
                logout(context)
                MirnahSyncResult.Revoked(res.message)
            }
            is MirnahLoginResult.Success -> {
                val next = res.session
                if (next == current) {
                    MirnahSyncResult.UpToDate(current)
                } else {
                    val serverChanged = next.dns != current.dns ||
                        next.username != current.username ||
                        next.password != current.password
                    if (serverChanged) {
                        MirnahBulk.invalidate(File(context.cacheDir, "mirnah_bulk"))
                        MirnahCache.clear(context)
                    }
                    save(context, next)
                    MirnahSyncResult.Updated(next, serverChanged)
                }
            }
        }
    }
}

/** Remote codes.json access + tolerant parsing of the panel's format. */
object MirnahCodes {

    private const val CODES_URL = "https://vidora1.pages.dev/codes.json"
    private const val BACKUP_CODES_URL = "http://camillecyrm.serv00.net/yot/data/codes.json"

    /**
     * The panel (لوحتي / IPTV Panel Pro) encrypts every data file with
     * AES-256-CBC before saving/publishing it: openssl_encrypt(
     * 'aes-256-cbc', AES_KEY, OPENSSL_RAW_DATA, iv) then base64(iv + ct).
     * The random 16-byte IV is PREPENDED to the ciphertext, and the raw
     * 32-char key string is used directly as the AES-256 key.
     */
    private const val AES_KEY = "1997219972@@aas1997219972@@aas12"

    /**
     * Mirror of the panel's decryptAES(): base64 decode, take the first
     * 16 bytes as the IV, decrypt the rest with AES-256-CBC/PKCS7.
     * Returns null when the payload is not valid encrypted content.
     */
    fun decryptAes(cipherText: String): String? = runCatching {
        val data = Base64.decode(cipherText.trim(), Base64.DEFAULT)
        if (data.size < 32 || (data.size - 16) % 16 != 0) return null
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(AES_KEY.toByteArray(Charsets.UTF_8), "AES"),
            IvParameterSpec(data, 0, 16),
        )
        val plain = cipher.doFinal(data, 16, data.size - 16)
        String(plain, Charsets.UTF_8)
    }.getOrNull()

    sealed class Fetch {
        data class Ok(val list: List<JSONObject>) : Fetch()
        object Bad : Fetch()
    }

    /** Fetch and parse the codes file; null = network failure, Bad = not valid JSON. */
    fun fetch(context: Context): Fetch? {
        val primary = fetchFrom(CODES_URL)
        if (primary is Fetch.Ok) return primary
        val backup = fetchBackup()
        if (backup is Fetch.Ok) return backup
        return primary ?: backup
    }

    fun fetchBackup(): Fetch? = fetchFrom(BACKUP_CODES_URL)

    private fun fetchFrom(baseUrl: String): Fetch? {
        return runCatching {
            val sep = if ('?' in baseUrl) '&' else '?'
            val url = "${baseUrl}${sep}t=${System.currentTimeMillis()}"
            val request = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Cache-Control", "no-cache, no-store, must-revalidate")
                .header("Pragma", "no-cache")
                .header("User-Agent", Net.USER_AGENT)
                .build()
            Net.client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return Fetch.Bad
                val body = response.body?.string() ?: return Fetch.Bad
                val trimmed = body.trim().trimStart('\uFEFF')
                // The panel publishes the file AES-encrypted; plain JSON is
                // also accepted so older deployments keep working.
                val json = if (trimmed.startsWith("[") || trimmed.startsWith("{")) trimmed
                else decryptAes(trimmed)?.trim()?.takeIf { it.startsWith("[") || it.startsWith("{") }
                    ?: return Fetch.Bad
                val list = when (val parsed = parseJson(json)) {
                    is JSONArray -> (0 until parsed.length()).map { parsed.getJSONObject(it) }
                    is JSONObject -> listOf(parsed)
                    else -> return Fetch.Bad
                }
                Fetch.Ok(list)
            }
        }.getOrElse {
            if (it is IOException) null else Fetch.Bad
        }
    }

    private fun parseJson(text: String): Any? = runCatching {
        when {
            text.startsWith("[") -> JSONArray(text)
            else -> JSONObject(text)
        }
    }.getOrNull()

    /** First non-blank value among several possible keys. */
    fun opt(o: JSONObject, vararg keys: String): String? =
        keys.firstNotNullOfOrNull { k ->
            val v = o.optString(k, "")
            if (v.isNotBlank() && v != "null") v else null
        }

    fun normalizeDns(raw: String): String {
        var dns = raw.trim()
        if (dns.isEmpty()) return dns
        if (!dns.startsWith("http://") && !dns.startsWith("https://")) dns = "http://$dns"
        return dns.trimEnd('/')
    }

    /** Parse the panel's date strings; all-digit values are treated as epoch millis. */
    fun parseDate(raw: String?): Long? {
        val value = raw?.trim().takeUnless { it.isNullOrEmpty() } ?: return null
        if (value.all { it.isDigit() }) {
            val asMillis = value.toLongOrNull() ?: return null
            return if (value.length <= 10) asMillis * 1000 else asMillis
        }
        val formats = arrayOf(
            "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd HH:mm", "yyyy-MM-dd", "dd/MM/yyyy HH:mm", "dd/MM/yyyy",
        )
        for (format in formats) {
            runCatching {
                val parser = SimpleDateFormat(format, Locale.US)
                parser.isLenient = false
                val date: Date = parser.parse(value) ?: return@runCatching
                return date.time
            }
        }
        return null
    }
}
