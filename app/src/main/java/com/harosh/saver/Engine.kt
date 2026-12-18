package com.harosh.saver

import android.app.Dialog
import android.app.DownloadManager
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import kotlin.math.max
import kotlin.math.min

class Engine(private val act: MainActivity) {

    companion object {
        const val VERSION = "1.2.0"
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"
        val BUCKETS = intArrayOf(144, 240, 360, 480, 720, 1080, 1440, 2160, 4320)
        val BUCKET_NAMES = mapOf(1440 to "2K", 2160 to "4K", 4320 to "8K")
        val MP3_RATES = intArrayOf(320, 256, 192, 128)
        val LOGIN = mapOf(
            "Instagram" to Triple("https://www.instagram.com/accounts/login/", "instagram.com", "sessionid"),
            "Facebook" to Triple("https://www.facebook.com/login/", "facebook.com", "c_user"),
        )
    }

    private val ctx: Context = act.applicationContext
    private val prefs = ctx.getSharedPreferences("saver", Context.MODE_PRIVATE)
    private val cancelled = ConcurrentHashMap<String, Boolean>()
    private val cookieFile get() = File(ctx.filesDir, "cookies.txt")
    @Volatile private var ready = false
    @Volatile private var initError: String? = null

    // ---------------------------------------------------------------- basics
    fun log(s: String) {
        try { File(ctx.filesDir, "error.log").appendText("${Date()} $s\n") } catch (_: Throwable) {}
    }

    fun initEngine() {
        try {
            YoutubeDL.getInstance().init(ctx)
            FFmpeg.getInstance().init(ctx)
            ready = true
        } catch (e: Throwable) {
            initError = e.message ?: e.toString()
            log("init: $e")
        }
    }

    private fun waitReady() {
        var n = 0
        while (!ready && initError == null && n < 900) { Thread.sleep(100); n++ }
        if (!ready) throw RuntimeException("Engine failed to start: ${initError ?: "timeout"}")
    }

    fun dispatch(name: String, a: JSONArray): Any? = when (name) {
        "app_info" -> appInfo()
        "clipboard" -> clipboard()
        "analyze" -> analyze(a.optString(0))
        "download" -> download(a.getJSONObject(0))
        "cancel" -> { cancel(a.optString(0)); true }
        "open_path", "play" -> { openPath(a.optString(0)); true }
        "choose_folder" -> "Download/Saver"
        "choose_cookie_file" -> settingsJson()
        "set_setting" -> { setSetting(a.optString(0), a.opt(1)); settingsJson() }
        "update_engine" -> updateEngine()
        "login_status" -> logins()
        "login" -> { login(a.optString(0)); true }
        "logout" -> { logout(a.optString(0)); logins() }
        else -> null
    }

    private fun appInfo(): JSONObject = JSONObject()
        .put("version", VERSION).put("yt_dlp", "built-in").put("gallery_dl", "—")
        .put("ffmpeg", true).put("deno", true).put("platform", "android")
        .put("settings", settingsJson()).put("logins", logins())

    private fun settingsJson(): JSONObject = JSONObject()
        .put("folder", "Download/Saver (phone storage)")
        .put("cookies", "none")
        .put("sort_folders", prefs.getBoolean("sort_folders", true))
        .put("preview", prefs.getBoolean("preview", false))

    private fun setSetting(key: String, value: Any?) {
        if (key == "sort_folders" || key == "preview") prefs.edit().putBoolean(key, value == true).apply()
    }

    private fun clipboard(): String {
        var out = ""
        val latch = CountDownLatch(1)
        act.runOnUiThread {
            try {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                out = cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString() ?: ""
            } catch (_: Throwable) {}
            latch.countDown()
        }
        latch.await()
        return out.trim()
    }

    // ---------------------------------------------------------------- helpers
    private fun platformOf(url: String): String {
        val u = url.lowercase(Locale.ROOT)
        return when {
            "youtu" in u -> "YouTube"
            "tiktok" in u -> "TikTok"
            "instagram" in u || "instagr.am" in u -> "Instagram"
            "facebook" in u || "fb.watch" in u || "fb.com" in u -> "Facebook"
            else -> "Web"
        }
    }

    private fun humanSize(n: Double): String {
        if (n <= 0) return ""
        var v = n
        for (u in listOf("B", "KB", "MB", "GB")) {
            if (v < 1024 || u == "GB") return if (u == "B" || u == "KB") "${v.toInt()} $u" else String.format(Locale.US, "%.2f %s", v, u)
            v /= 1024
        }
        return ""
    }

    private fun humanTime(sec: Double): String {
        if (sec <= 0) return ""
        val s = sec.toInt(); val h = s / 3600; val m = (s % 3600) / 60; val r = s % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, r) else String.format(Locale.US, "%d:%02d", m, r)
    }

    private fun safeName(s: String, limit: Int = 100): String {
        var t = s.replace(Regex("[\\\\/:*?\"<>|\\r\\n\\t]+"), " ").replace(Regex("\\s+"), " ").trim(' ', '.')
        if (t.length > limit) t = t.substring(0, limit).trim(' ', '.')
        return t.ifEmpty { "download" }
    }

    private fun str(o: JSONObject, k: String): String = if (o.isNull(k)) "" else o.optString(k, "")
    private fun num(o: JSONObject, k: String): Double = if (o.isNull(k)) 0.0 else o.optDouble(k, 0.0).let { if (it.isNaN()) 0.0 else it }
    private fun noCodec(x: String) = x.isEmpty() || x == "none"

    private fun cookieHeader(url: String): String? = try { CookieManager.getInstance().getCookie(url) } catch (_: Throwable) { null }

    private fun httpGet(url: String, referer: String? = null, withCookies: Boolean = false): Pair<ByteArray, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000; c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", UA)
        if (referer != null) c.setRequestProperty("Referer", referer)
        if (withCookies) cookieHeader(url)?.let { c.setRequestProperty("Cookie", it) }
        c.inputStream.use { return it.readBytes() to (c.contentType ?: "") }
    }

    private fun dataUri(url: String, referer: String? = null): String {
        if (url.isEmpty()) return ""
        return try {
            val (b, t) = httpGet(url, referer)
            "data:${t.substringBefore(';').ifEmpty { "image/jpeg" }};base64," + Base64.encodeToString(b, Base64.NO_WRAP)
        } catch (_: Throwable) { url }
    }

    private fun useCookies(url: String) = platformOf(url) in setOf("Instagram", "Facebook") && cookieFile.exists()

    private fun cookieProblem(m: String) = "cookie" in m.lowercase() && listOf("database", "could not", "decrypt", "failed to").any { it in m.lowercase() }

    // ---------------------------------------------------------------- yt-dlp info -> menus
    private fun ytJson(url: String): JSONObject {
        val r = YoutubeDLRequest(url)
        r.addOption("--dump-single-json")
        r.addOption("--no-playlist")
        r.addOption("--no-warnings")
        if (useCookies(url)) r.addOption("--cookies", cookieFile.absolutePath)
        val resp = YoutubeDL.getInstance().execute(r)
        return JSONObject(resp.out)
    }

    private fun bucketOf(px: Int): Int {
        var best = 0
        for (b in BUCKETS) if (px >= b * 0.92) best = b
        return best
    }

    private fun fsize(f: JSONObject?, dur: Double): Double {
        if (f == null) return 0.0
        var s = num(f, "filesize")
        if (s <= 0) s = num(f, "filesize_approx")
        if (s <= 0 && num(f, "tbr") > 0 && dur > 0) s = num(f, "tbr") * 1000 / 8 * dur
        return s
    }

    private fun buildOptions(info: JSONObject): Pair<JSONArray, JSONArray> {
        val fmts = info.optJSONArray("formats") ?: JSONArray()
        val dur = num(info, "duration")
        val audioOnly = mutableListOf<JSONObject>()
        for (i in 0 until fmts.length()) {
            val f = fmts.getJSONObject(i)
            if (noCodec(str(f, "vcodec")) && !noCodec(str(f, "acodec"))) audioOnly.add(f)
        }
        val abr = { f: JSONObject -> max(num(f, "abr"), num(f, "tbr")) }
        val bestA = audioOnly.maxByOrNull(abr)
        val bestM4a = audioOnly.filter { str(it, "ext") == "m4a" }.maxByOrNull(abr)
        val mergeA = bestM4a ?: bestA
        val aSize = fsize(mergeA, dur)

        data class Pick(val key: Triple<Int, Double, Double>, val f: JSONObject)
        val byBucket = HashMap<Int, Pick>()
        for (i in 0 until fmts.length()) {
            val f = fmts.getJSONObject(i)
            if (noCodec(str(f, "vcodec"))) continue
            val note = (str(f, "format_note") + " " + str(f, "format_id")).lowercase()
            if ("watermark" in note || str(f, "ext") == "mhtml" || str(f, "protocol").startsWith("mhtml")) continue
            val w = num(f, "width").toInt(); val h = num(f, "height").toInt()
            val side = if (w > 0 && h > 0) min(w, h) else max(w, h)
            val b = bucketOf(side)
            if (b == 0) continue
            val h264 = str(f, "vcodec").startsWith("avc") || str(f, "vcodec").startsWith("h264")
            val key = Triple(if (b <= 1080 && h264) 1 else 0, num(f, "tbr"), fsize(f, dur))
            val cur = byBucket[b]
            if (cur == null || compareValuesBy(key, cur.key, { it.first }, { it.second }, { it.third }) > 0) byBucket[b] = Pick(key, f)
        }

        val video = JSONArray()
        for (b in byBucket.keys.sortedDescending()) {
            val f = byBucket[b]!!.f
            val hasAudio = !noCodec(str(f, "acodec"))
            val size = fsize(f, dur) + (if (hasAudio) 0.0 else aSize)
            val id = str(f, "format_id")
            val fmt = if (hasAudio || mergeA == null) id else "$id+bestaudio[ext=m4a]/$id+bestaudio/$id"
            video.put(JSONObject().put("id", "v$b").put("label", "${b}p")
                .put("badge", BUCKET_NAMES[b] ?: if (b >= 720) "HD" else "")
                .put("size", humanSize(size)).put("fps", num(f, "fps").toInt())
                .put("format", fmt).put("kind", "video").put("quality", "${b}p").put("best", video.length() == 0))
        }
        if (video.length() == 0 && str(info, "url").isNotEmpty()) {
            video.put(JSONObject().put("id", "vbest").put("label", "Best").put("badge", "").put("size", "")
                .put("format", "best").put("kind", "video").put("quality", "best").put("best", true))
        }

        val audio = JSONArray()
        if (bestA != null || video.length() > 0) {
            val orig = bestM4a ?: bestA
            val srcAbr = orig?.let { num(it, "abr") } ?: 0.0
            var ext = orig?.let { str(it, "ext") } ?: "m4a"
            if (ext == "webm") ext = "opus"
            audio.put(JSONObject().put("id", "aorig").put("label", "Original")
                .put("badge", if (srcAbr > 0) "${ext.uppercase()} · ${srcAbr.toInt()}kbps" else ext.uppercase())
                .put("size", humanSize(fsize(orig, dur))).put("kind", "audio_orig")
                .put("format", "bestaudio[ext=m4a]/bestaudio/best").put("quality", "original").put("best", true)
                .put("hint", "Source audio, no re-encoding"))
            for (r in MP3_RATES) {
                val upscale = srcAbr > 0 && r > srcAbr * 1.15
                audio.put(JSONObject().put("id", "a$r").put("label", "$r kbps").put("badge", "MP3")
                    .put("size", humanSize(if (dur > 0) r * 1000.0 / 8 * dur else 0.0)).put("kind", "mp3").put("bitrate", r)
                    .put("format", "bestaudio/best").put("quality", "${r}kbps")
                    .put("hint", if (upscale) "No quality gain over Original, only a larger file" else ""))
            }
        }
        return video to audio
    }

    // ---------------------------------------------------------------- Instagram photos (no login, like savefrom)
    private fun unescapeJs(s: String): String {
        var t = s
        repeat(3) {
            t = t.replace("\\\\/", "/").replace("\\/", "/")
                .replace("\\\\u0026", "&").replace("\\u0026", "&")
                .replace("\\\\\"", "\"").replace("\\\"", "\"")
        }
        return t.replace("&amp;", "&")
    }

    private fun parseEmbed(t: String, add: (String, Int, Int) -> Int): Int {
        var n = 0
        Regex("\"display_resources\"\\s*:\\s*\\[(.*?)]", RegexOption.DOT_MATCHES_ALL).findAll(t).forEach { m ->
            val res = Regex("\"src\"\\s*:\\s*\"(https://[^\"]+)\"\\s*,\\s*\"config_width\"\\s*:\\s*(\\d+)\\s*,\\s*\"config_height\"\\s*:\\s*(\\d+)")
                .findAll(m.groupValues[1]).map { Triple(it.groupValues[1], it.groupValues[2].toInt(), it.groupValues[3].toInt()) }.toList()
            res.maxByOrNull { it.second }?.let { n += add(it.first, it.second, it.third) }
        }
        if (n > 0) return n
        Regex("\"candidates\"\\s*:\\s*\\[(.*?)]", RegexOption.DOT_MATCHES_ALL).findAll(t).forEach { m ->
            val block = m.groupValues[1]
            val res = Regex("\\{[^{}]*\\}").findAll(block).mapNotNull { o ->
                val s = o.value
                val u = Regex("\"url\"\\s*:\\s*\"(https://[^\"]+)\"").find(s)?.groupValues?.get(1)
                val w = Regex("\"width\"\\s*:\\s*(\\d+)").find(s)?.groupValues?.get(1)?.toInt()
                val h = Regex("\"height\"\\s*:\\s*(\\d+)").find(s)?.groupValues?.get(1)?.toInt() ?: 0
                if (u != null && w != null) Triple(u, w, h) else null
            }.toList()
            res.maxByOrNull { it.second }?.let { n += add(it.first, it.second, it.third) }
        }
        if (n > 0) return n
        Regex("<img[^>]+class=\"[^\"]*EmbeddedMediaImage[^\"]*\"[^>]*>").findAll(t).forEach { m ->
            val tag = m.value
            val ss = Regex("srcset=\"([^\"]+)\"").find(tag)?.groupValues?.get(1)
            val cands = ss?.split(",")?.mapNotNull { p ->
                val bits = p.trim().split(Regex("\\s+"))
                if (bits.size == 2 && bits[1].endsWith("w")) bits[1].dropLast(1).toIntOrNull()?.let { it to bits[0] } else null
            } ?: emptyList()
            if (cands.isNotEmpty()) { val best = cands.maxByOrNull { it.first }!!; n += add(best.second, best.first, 0) }
            else Regex("src=\"(https://[^\"]+)\"").find(tag)?.let { n += add(it.groupValues[1], 0, 0) }
        }
        return n
    }

    private fun igGraphql(code: String): JSONObject? {
        val vars = JSONObject().put("shortcode", code).put("fetch_tagged_user_count", JSONObject.NULL)
            .put("hoisted_comment_id", JSONObject.NULL).put("hoisted_reply_id", JSONObject.NULL).toString()
        val body = "av=0&__d=www&__user=0&__a=1&__req=3&dpr=2&__ccg=UNKNOWN&server_timestamps=true" +
            "&doc_id=8845758582119845&variables=" + URLEncoder.encode(vars, "UTF-8")
        val c = URL("https://www.instagram.com/graphql/query").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 15000; c.readTimeout = 30000
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        c.setRequestProperty("Accept", "*/*")
        c.setRequestProperty("X-IG-App-ID", "936619743392459")
        c.setRequestProperty("X-ASBD-ID", "129477")
        c.setRequestProperty("X-IG-WWW-Claim", "0")
        c.setRequestProperty("Origin", "https://www.instagram.com")
        c.setRequestProperty("Referer", "https://www.instagram.com/p/$code/")
        if (logins().optBoolean("Instagram")) {
            val ck = cookieHeader("https://www.instagram.com/") ?: ""
            if (ck.isNotEmpty()) c.setRequestProperty("Cookie", ck)
            Regex("csrftoken=([^;]+)").find(ck)?.let { c.setRequestProperty("X-CSRFToken", it.groupValues[1]) }
        }
        c.outputStream.use { it.write(body.toByteArray()) }
        val text = c.inputStream.use { String(it.readBytes()) }
        val data = JSONObject(text).optJSONObject("data") ?: return null
        return data.optJSONObject("xdt_shortcode_media") ?: data.optJSONObject("shortcode_media")
    }

    private fun igApi(url: String): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept", "*/*")
        c.setRequestProperty("X-IG-App-ID", "936619743392459")
        c.setRequestProperty("X-ASBD-ID", "129477")
        c.setRequestProperty("X-IG-WWW-Claim", "0")
        c.setRequestProperty("Referer", "https://www.instagram.com/")
        c.setRequestProperty("Origin", "https://www.instagram.com")
        if (logins().optBoolean("Instagram")) {
            val ck = cookieHeader("https://www.instagram.com/") ?: ""
            if (ck.isNotEmpty()) c.setRequestProperty("Cookie", ck)
            Regex("csrftoken=([^;]+)").find(ck)?.let { c.setRequestProperty("X-CSRFToken", it.groupValues[1]) }
        }
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.use { String(it.readBytes()) } ?: ""
        if (code !in 200..299) throw RuntimeException("Instagram $code: ${text.take(200)}")
        return JSONObject(text)
    }

    /** Instagram app-API item (post, story, highlight) -> photo/video entries. */
    private fun igApiItem(it: JSONObject, out: MutableList<JSONObject>, user: String, tag: String) {
        if (it.optInt("media_type") == 8) {
            val cm = it.optJSONArray("carousel_media") ?: return
            for (i in 0 until cm.length()) igApiItem(cm.getJSONObject(i), out, user, tag)
            return
        }
        val cands = it.optJSONObject("image_versions2")?.optJSONArray("candidates")
        var img = ""; var iw = 0; var ih = 0
        if (cands != null) for (i in 0 until cands.length()) {
            val c = cands.getJSONObject(i)
            if (c.optInt("width") > iw) { iw = c.optInt("width"); ih = c.optInt("height"); img = str(c, "url") }
        }
        val vids = it.optJSONArray("video_versions")
        if (it.optInt("media_type") == 2 && vids != null && vids.length() > 0) {
            var best = vids.getJSONObject(0)
            for (i in 0 until vids.length()) if (vids.getJSONObject(i).optInt("width") > best.optInt("width")) best = vids.getJSONObject(i)
            out.add(JSONObject().put("url", str(best, "url")).put("ext", "mp4").put("is_video", true)
                .put("w", best.optInt("width")).put("h", best.optInt("height")).put("thumbsrc", img)
                .put("num", out.size + 1).put("code", tag).put("user", user)
                .put("caption", it.optJSONObject("caption")?.let { c -> str(c, "text") }?.take(200) ?: ""))
        } else if (img.isNotEmpty()) {
            out.add(JSONObject().put("url", img).put("ext", "jpg").put("is_video", false).put("w", iw).put("h", ih)
                .put("thumbsrc", img).put("num", out.size + 1).put("code", tag).put("user", user)
                .put("caption", it.optJSONObject("caption")?.let { c -> str(c, "text") }?.take(200) ?: ""))
        }
    }

    private fun igProfile(username: String): JSONObject =
        igApi("https://www.instagram.com/api/v1/users/web_profile_info/?username=$username").getJSONObject("data").getJSONObject("user")

    private fun igReel(reelId: String, user: String, tag: String): List<JSONObject> {
        val j = igApi("https://www.instagram.com/api/v1/feed/reels_media/?reel_ids=" + URLEncoder.encode(reelId, "UTF-8"))
        val out = mutableListOf<JSONObject>()
        val reels = j.optJSONObject("reels")
        val list = mutableListOf<JSONObject>()
        if (reels != null) reels.keys().forEach { k -> reels.optJSONObject(k)?.let { list.add(it) } }
        j.optJSONArray("reels_media")?.let { a -> for (i in 0 until a.length()) list.add(a.getJSONObject(i)) }
        for (r in list) {
            val items = r.optJSONArray("items") ?: continue
            val u = r.optJSONObject("user")?.let { str(it, "username") }?.ifEmpty { null } ?: user
            for (i in 0 until items.length()) igApiItem(items.getJSONObject(i), out, u, tag)
        }
        return out
    }

    /** Stories, highlights and whole profiles (needs the Instagram login, except a profile's latest posts). */
    private fun igSpecial(url: String): List<JSONObject>? {
        Regex("instagram\\.com/stories/highlights/(\\d+)").find(url)?.let {
            if (!logins().optBoolean("Instagram")) throw NeedLogin("Instagram only shows highlights to logged-in accounts.")
            return igReel("highlight:" + it.groupValues[1], "", "highlight_" + it.groupValues[1])
        }
        Regex("instagram\\.com/stories/([A-Za-z0-9._]+)/?(\\d+)?").find(url)?.let { m ->
            if (!logins().optBoolean("Instagram")) throw NeedLogin("Instagram only shows stories to logged-in accounts.")
            val user = m.groupValues[1]
            val id = str(igProfile(user), "id")
            val all = igReel(id, user, "story")
            val one = m.groupValues[2]
            return if (one.isNotEmpty()) all.filter { one in it.optString("url") }.ifEmpty { all } else all
        }
        val pm = Regex("instagram\\.com/([A-Za-z0-9._]+)/?(?:\\?.*)?$").find(url) ?: return null
        val user = pm.groupValues[1]
        if (user in setOf("p", "reel", "reels", "tv", "stories", "explore", "accounts")) return null
        val out = mutableListOf<JSONObject>()
        val prof = igProfile(user)
        if (logins().optBoolean("Instagram")) {
            val id = str(prof, "id")
            var maxId = ""
            var pages = 0
            while (out.size < 50 && pages < 4) {
                val j = igApi("https://www.instagram.com/api/v1/feed/user/$id/?count=33" + if (maxId.isNotEmpty()) "&max_id=$maxId" else "")
                val items = j.optJSONArray("items") ?: break
                for (i in 0 until items.length()) { if (out.size >= 50) break; igApiItem(items.getJSONObject(i), out, user, str(items.getJSONObject(i), "code")) }
                maxId = str(j, "next_max_id"); pages++
                if (!j.optBoolean("more_available") || maxId.isEmpty()) break
            }
        } else {
            val edges = prof.optJSONObject("edge_owner_to_timeline_media")?.optJSONArray("edges")
            if (edges != null) for (i in 0 until edges.length()) {
                val n = edges.getJSONObject(i).optJSONObject("node") ?: continue
                val src = str(n, "display_url"); if (src.isEmpty()) continue
                val d = n.optJSONObject("dimensions")
                out.add(JSONObject().put("url", src).put("ext", "jpg").put("is_video", false)
                    .put("w", d?.optInt("width") ?: 0).put("h", d?.optInt("height") ?: 0).put("thumbsrc", src)
                    .put("num", out.size + 1).put("code", str(n, "shortcode")).put("user", user).put("caption", ""))
            }
        }
        if (out.isEmpty() && !logins().optBoolean("Instagram")) throw NeedLogin("Log in to Instagram to download a whole profile.")
        return out
    }

    class NeedLogin(msg: String) : RuntimeException(msg)

    // ---------------------------------------------------------------- Facebook photo posts
    private fun fbPhotos(url: String): List<JSONObject> {
        val logged = logins().optBoolean("Facebook")
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true; c.connectTimeout = 15000; c.readTimeout = 30000
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        c.setRequestProperty("Accept", "text/html,application/xhtml+xml")
        if (logged) cookieHeader("https://www.facebook.com/")?.let { c.setRequestProperty("Cookie", it) }
        val page = unescapeJs(c.inputStream.use { String(it.readBytes()) })
        val found = LinkedHashMap<String, Triple<String, Int, Int>>()   // photo id/key -> biggest version
        fun put(u: String, w: Int, h: Int) {
            if (!u.startsWith("http") || "scontent" !in u && "fbcdn" !in u) return
            val key = u.substringBefore('?').substringAfterLast('/').replace(Regex("_[a-z]\\.jpg$"), "")
            val cur = found[key]
            if (cur == null || w > cur.second) found[key] = Triple(u, w, h)
        }
        // full-size versions in the page data
        for (rx in listOf(
            "\"(?:viewer_image|photo_image|image|full_image)\"\\s*:\\s*\\{\"height\"\\s*:\\s*(\\d+)\\s*,\\s*\"width\"\\s*:\\s*(\\d+)\\s*,\\s*\"uri\"\\s*:\\s*\"([^\"]+)\"",
            "\"(?:viewer_image|photo_image|image|full_image)\"\\s*:\\s*\\{\"uri\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"width\"\\s*:\\s*(\\d+)\\s*,\\s*\"height\"\\s*:\\s*(\\d+)")) {
            Regex(rx).findAll(page).forEach { m ->
                val g = m.groupValues
                if (g[1].startsWith("http")) put(g[1], g[2].toInt(), g[3].toInt()) else put(g[3], g[2].toInt(), g[1].toInt())
            }
        }
        // small images (profile pictures, icons) are not the post
        val big = found.values.filter { it.second >= 480 || it.second == 0 }
        val out = mutableListOf<JSONObject>()
        val list = if (big.isNotEmpty()) big else {
            val og = Regex("<meta[^>]+property=\"og:image\"[^>]+content=\"([^\"]+)\"").find(page)?.groupValues?.get(1)?.replace("&amp;", "&")
            if (og != null) listOf(Triple(og, 0, 0)) else emptyList()
        }
        val title = Regex("<meta[^>]+property=\"og:title\"[^>]+content=\"([^\"]*)\"").find(page)?.groupValues?.get(1) ?: ""
        list.take(50).forEachIndexed { i, t ->
            out.add(JSONObject().put("url", t.first).put("ext", "jpg").put("is_video", false).put("w", t.second).put("h", t.third)
                .put("thumbsrc", t.first).put("num", i + 1).put("code", "fb").put("user", "Facebook").put("caption", title.take(200)))
        }
        log("fb photos $url: ${out.size}")
        return out
    }

    // ---------------------------------------------------------------- TikTok photo posts (slideshows)
    private fun ttPhotos(url: String): List<JSONObject> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true; c.connectTimeout = 15000; c.readTimeout = 30000
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        val page = c.inputStream.use { String(it.readBytes()) }
        val raw = Regex("<script[^>]+id=\"__UNIVERSAL_DATA_FOR_REHYDRATION__\"[^>]*>(.*?)</script>", RegexOption.DOT_MATCHES_ALL).find(page)?.groupValues?.get(1)
            ?: return emptyList()
        val item = JSONObject(raw).optJSONObject("__DEFAULT_SCOPE__")?.optJSONObject("webapp.video-detail")
            ?.optJSONObject("itemInfo")?.optJSONObject("itemStruct") ?: return emptyList()
        val imgs = item.optJSONObject("imagePost")?.optJSONArray("images") ?: return emptyList()
        val user = item.optJSONObject("author")?.let { str(it, "uniqueId") } ?: ""
        val out = mutableListOf<JSONObject>()
        for (i in 0 until imgs.length()) {
            val im = imgs.getJSONObject(i)
            val src = im.optJSONObject("imageURL")?.optJSONArray("urlList")?.optString(0) ?: continue
            out.add(JSONObject().put("url", src).put("ext", "jpg").put("is_video", false)
                .put("w", im.optInt("imageWidth")).put("h", im.optInt("imageHeight")).put("thumbsrc", src)
                .put("num", i + 1).put("code", str(item, "id")).put("user", user).put("caption", str(item, "desc").take(200)))
        }
        return out
    }

    private fun igPhotos(url: String): List<JSONObject> {
        igSpecial(url)?.let { return it }
        val m = Regex("instagram\\.com/(?:[^/]+/)?(p|reel|reels|tv)/([A-Za-z0-9_-]+)").find(url) ?: return emptyList()
        val code = m.groupValues[2]
        val items = mutableListOf<JSONObject>()
        val seen = HashSet<String>()
        val addItem = { src: String, w: Int, h: Int, video: Boolean, thumb: String ->
            val key = src.substringBefore('?').substringAfterLast('/')
            if (seen.add(key)) {
                items.add(JSONObject().put("url", src).put("ext", if (video) "mp4" else "jpg").put("is_video", video).put("w", w).put("h", h)
                    .put("thumbsrc", thumb.ifEmpty { if (video) "" else src })
                    .put("num", items.size + 1).put("code", code).put("user", "").put("caption", ""))
                1
            } else 0
        }
        val add = { src: String, w: Int, h: Int -> addItem(src, w, h, false, "") }

        // 1) public post data (same source yt-dlp uses): every carousel photo + video, caption, username
        try {
            val media = igGraphql(code)
            if (media != null) {
                val nodes = mutableListOf<JSONObject>()
                val edges = media.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")
                if (edges != null) for (i in 0 until edges.length()) edges.getJSONObject(i).optJSONObject("node")?.let { nodes.add(it) }
                else nodes.add(media)
                for (n in nodes) {
                    val dims = n.optJSONObject("dimensions")
                    val w = dims?.optInt("width") ?: 0; val h = dims?.optInt("height") ?: 0
                    val res = n.optJSONArray("display_resources")
                    var best = str(n, "display_url")
                    if (res != null && res.length() > 0) {
                        var bw = -1
                        for (i in 0 until res.length()) { val r = res.getJSONObject(i); if (r.optInt("config_width") > bw) { bw = r.optInt("config_width"); best = str(r, "src") } }
                    }
                    if (n.optBoolean("is_video") && str(n, "video_url").isNotEmpty()) addItem(str(n, "video_url"), w, h, true, best)
                    else if (best.isNotEmpty()) addItem(best, w, h, false, best)
                }
                val user = media.optJSONObject("owner")?.let { str(it, "username") } ?: ""
                val capEdges = media.optJSONObject("edge_media_to_caption")?.optJSONArray("edges")
                val cap = if (capEdges != null && capEdges.length() > 0) capEdges.getJSONObject(0).optJSONObject("node")?.let { str(it, "text") } ?: "" else ""
                items.forEach { it.put("user", user).put("caption", cap.take(200)) }
                log("ig graphql $code: ${items.size} items")
                if (items.isNotEmpty()) return items
            }
        } catch (e: Throwable) { log("ig graphql $code: $e") }

        val logged = logins().optBoolean("Instagram")
        var page = ""
        for (src in listOf("https://www.instagram.com/p/$code/embed/captioned/", "https://www.instagram.com/p/$code/embed/", "https://www.instagram.com/p/$code/")) {
            try {
                val (raw, _) = httpGet(src, "https://www.instagram.com/", withCookies = logged)
                val t = unescapeJs(String(raw))
                var found = parseEmbed(t, add)
                if (found == 0 && src.endsWith("/p/$code/")) {
                    val og = Regex("<meta[^>]+property=\"og:image\"[^>]+content=\"([^\"]+)\"").find(t)
                        ?: Regex("<meta[^>]+content=\"([^\"]+)\"[^>]+property=\"og:image\"").find(t)
                    if (og != null && ("cdninstagram" in og.groupValues[1] || "fbcdn" in og.groupValues[1])) found = add(og.groupValues[1], 0, 0)
                }
                if (found > 0 || page.isEmpty()) page = t
                log("ig $src: ${raw.size} bytes, $found photos")
            } catch (e: Throwable) { log("ig $src: $e") }
            if (items.isNotEmpty()) break
        }
        if (items.isEmpty()) {
            try {
                val c = URL("https://www.instagram.com/p/$code/media/?size=l").openConnection() as HttpURLConnection
                c.setRequestProperty("User-Agent", UA); c.instanceFollowRedirects = true
                c.inputStream.close()
                if ((c.contentType ?: "").startsWith("image/")) add(c.url.toString(), 0, 0)
            } catch (e: Throwable) { log("ig media link: $e") }
        }
        val user = Regex("\"username\"\\s*:\\s*\"([^\"]+)\"").find(page)?.groupValues?.get(1) ?: ""
        val cap = Regex("\"edge_media_to_caption\".*?\"text\"\\s*:\\s*\"(.*?)\"", RegexOption.DOT_MATCHES_ALL).find(page)?.groupValues?.get(1) ?: ""
        items.forEach { it.put("user", user).put("caption", cap.take(200)) }
        return items
    }

    // ---------------------------------------------------------------- analyze
    private fun err(msg: String, needLogin: String = "") = JSONObject().put("ok", false).put("error", msg).put("need_login", needLogin)

    private fun looksLikeLogin(m: String): Boolean {
        val l = m.lowercase()
        return listOf("login", "log in", "sign in", "cookies", "rate-limit", "401", "403", "not available",
            "unavailable for this", "redirect", "available to everyone", "certain audiences", "restricted").any { it in l }
    }

    private fun friendly(msg: String, url: String): String {
        val m = msg.lowercase(); val plat = platformOf(url)
        if (("certain audiences" in m || "available to everyone" in m || "restricted" in m) && plat in setOf("Instagram", "Facebook"))
            return "This $plat post is restricted (age or country), so $plat only shows it to logged-in accounts. Tap \"Log in to $plat\" below, then try again."
        if (looksLikeLogin(m) && plat in setOf("Instagram", "Facebook"))
            return "This $plat post needs a login. Tap \"Log in to $plat\" below, sign in once, then try again."
        if ("private" in m) return "This is private content and can't be downloaded."
        if ("unsupported url" in m) return "This link isn't supported. Paste a YouTube, TikTok, Facebook or Instagram link."
        if ("unable to resolve host" in m || "timed out" in m || "network" in m) return "Check your internet connection and try again."
        val clean = msg.replace(Regex("\u001B\\[[0-9;]*m"), "").replace("ERROR:", "").trim()
        return clean.take(300).ifEmpty { "Unknown error" }
    }

    /** facebook.com/share/..., fb.watch/... are short links: follow them to the real post/video link. */
    private fun resolveShare(url: String): String {
        val l = url.lowercase()
        if (platformOf(url) != "Facebook" || !("/share/" in l || "fb.watch" in l)) return url
        return try {
            val c = URL(url).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = true; c.connectTimeout = 15000; c.readTimeout = 20000
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            if (logins().optBoolean("Facebook")) cookieHeader("https://www.facebook.com/")?.let { c.setRequestProperty("Cookie", it) }
            val body = try { c.inputStream.use { String(it.readBytes()) } } catch (_: Throwable) { "" }
            var fin = c.url.toString()
            if ("/login" in fin) Regex("[?&]next=([^&]+)").find(fin)?.let { fin = URLDecoder.decode(it.groupValues[1], "UTF-8") }
            if ("/share/" in fin || "/login" in fin) {
                Regex("<meta[^>]+property=\"og:url\"[^>]+content=\"([^\"]+)\"").find(body)?.let { fin = it.groupValues[1].replace("&amp;", "&") }
                    ?: Regex("<link[^>]+rel=\"canonical\"[^>]+href=\"([^\"]+)\"").find(body)?.let { fin = it.groupValues[1].replace("&amp;", "&") }
            }
            log("fb share $url -> $fin")
            if (fin.startsWith("http") && "/login" !in fin) fin else url
        } catch (e: Throwable) { log("fb share: $e"); url }
    }

    private fun analyze(raw: String): JSONObject {
        var url = raw.trim()
        if (!url.startsWith("http")) url = Regex("https?://\\S+").find(url)?.value ?: return err("Paste a link that starts with https://")
        url = resolveShare(url)
        waitReady()
        val plat = platformOf(url)
        val res = JSONObject().put("ok", true).put("url", url).put("platform", plat).put("title", "").put("uploader", "")
            .put("duration", "").put("thumb", "").put("video", JSONArray()).put("audio", JSONArray())
            .put("photos", JSONArray()).put("embed", "").put("direct", "")

        var info: JSONObject? = null
        var ytErr: String? = null
        try {
            var j: JSONObject? = ytJson(url)
            val type = j?.let { str(it, "_type") } ?: ""
            if (type == "playlist" || type == "multi_video") {
                val e = j!!.optJSONArray("entries")
                res.put("title", str(j, "title"))
                j = if (e != null && e.length() > 0 && (e.length() == 1 || plat != "Instagram")) e.optJSONObject(0) else null
            }
            info = j
        } catch (e: Throwable) {
            ytErr = e.message ?: e.toString()
            log("yt-dlp analyze $url: $ytErr")
        }

        if (info != null) {
            res.put("title", str(info, "title").ifEmpty { str(info, "description").take(80) }.ifEmpty { res.optString("title") })
            res.put("uploader", str(info, "uploader").ifEmpty { str(info, "channel") }.ifEmpty { str(info, "uploader_id") })
            res.put("duration", humanTime(num(info, "duration")))
            res.put("thumb", dataUri(str(info, "thumbnail"), url))
            val (v, a) = buildOptions(info)
            res.put("video", v).put("audio", a)
            res.put("page_url", str(info, "webpage_url").ifEmpty { url })
        }

        var needLogin: NeedLogin? = null
        val fbPhoto = plat == "Facebook" && listOf("/photo", "photo.php", "/photos/", "fbid=", "/posts/", "/permalink").any { it in url.lowercase() }
        if (plat == "Instagram" || plat == "TikTok" && ("/photo/" in url || info == null) || fbPhoto || info == null) {
            try {
                val items = when (plat) {
                    "Instagram" -> try { igPhotos(url).take(50) } catch (e: NeedLogin) { needLogin = e; emptyList() }
                    "TikTok" -> ttPhotos(url).take(50)
                    "Facebook" -> fbPhotos(url)
                    else -> emptyList()
                }
                val photos = JSONArray()
                // thumbnails in parallel (a profile can have 50 items)
                val pool = java.util.concurrent.Executors.newFixedThreadPool(6)
                val thumbs = items.map { it2 -> pool.submit<String> { val ts = it2.optString("thumbsrc"); if (ts.isNotEmpty()) dataUri(ts, url) else "" } }
                pool.shutdown()
                items.forEachIndexed { i, it ->
                    val w = it.optInt("w"); val h = it.optInt("h")
                    val ext = it.optString("ext", "jpg")
                    val ts = it.optString("thumbsrc")
                    photos.put(JSONObject().put("id", "p$i").put("url", it.optString("url")).put("ext", ext).put("is_video", it.optBoolean("is_video"))
                        .put("res", if (w > 0) "$w×$h" else "")
                        .put("thumb", try { thumbs[i].get() } catch (_: Throwable) { "" })
                        .put("name", safeName("${it.optString("user").ifEmpty { plat }}_${it.optString("code")}_${it.optInt("num")}", 80) + ".$ext"))
                }
                res.put("photos", photos)
                if (items.isNotEmpty()) {
                    if (res.optString("thumb").isEmpty()) res.put("thumb", photos.getJSONObject(0).optString("thumb"))
                    if (res.optString("title").isEmpty()) res.put("title", items[0].optString("caption").ifEmpty { "$plat post" })
                    if (res.optString("uploader").isEmpty()) res.put("uploader", items[0].optString("user"))
                }
            } catch (e: Throwable) { log("photos $url: $e") }
        }

        if (res.getJSONArray("video").length() == 0 && res.getJSONArray("audio").length() == 0 && res.getJSONArray("photos").length() == 0) {
            needLogin?.let { return err((it.message ?: "") + " Tap \"Log in to Instagram\" below, then try again.", "Instagram") }
            val raw2 = ytErr ?: "Nothing found"
            if (plat == "Instagram" && "/stories/" in url && !logins().optBoolean("Instagram"))
                return err("Instagram only shows stories to logged-in accounts. Tap \"Log in to Instagram\" once, then paste the story link again.", "Instagram")
            return err(friendly(raw2, url), if (plat in LOGIN.keys && looksLikeLogin(raw2)) plat else "")
        }
        return res
    }

    // ---------------------------------------------------------------- downloads
    private fun download(req: JSONObject): String {
        val jid = UUID.randomUUID().toString().take(8)
        cancelled[jid] = false
        Thread {
            try {
                val (uri, name, size) = if (req.has("photo")) dlDirect(jid, req) else dlYt(jid, req)
                push(JSONObject().put("type", "done").put("id", jid).put("path", uri.toString()).put("name", name).put("size", size))
            } catch (e: Throwable) {
                if (cancelled[jid] == true) push(JSONObject().put("type", "cancelled").put("id", jid))
                else {
                    log("job $jid: $e")
                    push(JSONObject().put("type", "error").put("id", jid).put("msg", friendly(e.message ?: e.toString(), req.optString("url"))))
                }
            } finally { cancelled.remove(jid) }
        }.start()
        return jid
    }

    private fun cancel(jid: String) {
        cancelled[jid] = true
        try { YoutubeDL.getInstance().destroyProcessById(jid) } catch (_: Throwable) {}
    }

    private fun push(ev: JSONObject) = act.push(ev)

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> "video/mp4"; "webm" -> "video/webm"; "mkv" -> "video/x-matroska"
        "mp3" -> "audio/mpeg"; "m4a" -> "audio/mp4"; "opus", "ogg" -> "audio/ogg"; "aac" -> "audio/aac"
        "png" -> "image/png"; "webp" -> "image/webp"; else -> "image/jpeg"
    }

    /** Save into the phone's Download/Saver/<Platform> folder (visible in Files, Gallery, Music). */
    private fun saveToDownloads(name: String, platform: String, writer: (java.io.OutputStream) -> Unit): Uri {
        val sub = if (prefs.getBoolean("sort_folders", true)) "/$platform" else ""
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Saver" + sub)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val cr = ctx.contentResolver
        val uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw RuntimeException("Could not create the file in Downloads")
        try {
            cr.openOutputStream(uri)!!.use(writer)
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Throwable) {
            try { cr.delete(uri, null, null) } catch (_: Throwable) {}
            throw e
        }
        return uri
    }

    private fun dlDirect(jid: String, req: JSONObject): Triple<Uri, String, String> {
        val p = req.getJSONObject("photo")
        val c = URL(p.getString("url")).openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", UA); c.setRequestProperty("Referer", req.optString("url"))
        val total = c.contentLengthLong
        var got = 0L
        val t0 = System.currentTimeMillis()
        var last = 0L
        val name = p.optString("name", "photo.jpg")
        val uri = saveToDownloads(name, req.optString("platform", "Web")) { out ->
            c.inputStream.use { input: InputStream ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    if (cancelled[jid] == true) throw RuntimeException("cancelled")
                    val n = input.read(buf); if (n < 0) break
                    out.write(buf, 0, n); got += n
                    val now = System.currentTimeMillis()
                    if (now - last > 250) {
                        last = now
                        val el = max((now - t0) / 1000.0, 0.01)
                        push(JSONObject().put("type", "progress").put("id", jid).put("pct", if (total > 0) got * 100.0 / total else 0.0)
                            .put("stage", "Downloading").put("speed", humanSize(got / el) + "/s").put("done", humanSize(got.toDouble())).put("total", humanSize(total.toDouble())))
                    }
                }
            }
        }
        return Triple(uri, name, humanSize(got.toDouble()))
    }

    private fun dlYt(jid: String, req: JSONObject): Triple<Uri, String, String> {
        waitReady()
        val opt = req.getJSONObject("option")
        val kind = opt.optString("kind")
        val url = req.optString("page_url").ifEmpty { req.getString("url") }
        val title = safeName(req.optString("title", "video")).replace("%", "%%")
        val dir = File(ctx.cacheDir, "dl/$jid").apply { deleteRecursively(); mkdirs() }

        val label = when (kind) { "video" -> opt.optString("quality"); "audio_orig" -> "original"; else -> "${opt.optInt("bitrate")}kbps" }
        val r = YoutubeDLRequest(url)
        r.addOption("--no-playlist")
        r.addOption("--no-mtime")
        r.addOption("--newline")
        r.addOption("-o", "${dir.absolutePath}/$title ($label).%(ext)s")
        r.addOption("--embed-thumbnail")
        r.addOption("--add-metadata")
        when (kind) {
            "video" -> { r.addOption("-f", opt.optString("format")); r.addOption("--merge-output-format", "mp4") }
            "audio_orig" -> { r.addOption("-f", opt.optString("format")); r.addOption("-x"); r.addOption("--audio-format", "best") }
            else -> {
                r.addOption("-f", "bestaudio/best"); r.addOption("-x"); r.addOption("--audio-format", "mp3")
                r.addOption("--audio-quality", "${opt.optInt("bitrate", 320)}K")
            }
        }
        if (useCookies(url)) r.addOption("--cookies", cookieFile.absolutePath)

        push(JSONObject().put("type", "progress").put("id", jid).put("pct", 0).put("stage", "Starting").put("busy", true))
        var last = 0L
        try {
            YoutubeDL.getInstance().execute(r, jid) { progress: Float, eta: Long, line: String ->
                val now = System.currentTimeMillis()
                if (now - last >= 250) {
                    last = now
                    val stage = when {
                        "[Merger]" in line -> "Merging video + audio"
                        "[ExtractAudio]" in line -> "Converting"
                        "[EmbedThumbnail]" in line || "[ThumbnailsConvertor]" in line -> "Adding cover art"
                        "[Metadata]" in line -> "Adding info"
                        else -> null
                    }
                    val ev = JSONObject().put("type", "progress").put("id", jid)
                    if (stage != null) ev.put("pct", 100).put("stage", stage).put("busy", true)
                    else {
                        ev.put("pct", max(progress.toDouble(), 0.0)).put("stage", "Downloading")
                        Regex("of\\s+~?\\s*([\\d.]+\\s*\\w+)").find(line)?.let { ev.put("total", it.groupValues[1]) }
                        Regex("at\\s+([\\d.]+\\s*\\w+/s)").find(line)?.let { ev.put("speed", it.groupValues[1]) }
                        if (eta > 0) ev.put("eta", humanTime(eta.toDouble()))
                        if (progress < 0) ev.put("busy", true)
                    }
                    push(ev)
                }
            }
        } catch (e: Throwable) {
            if (cancelled[jid] == true) throw e
            val msg = (e.message ?: "").lowercase()
            val f = pickFile(dir)
            if (f == null || !("thumbnail" in msg || "embed" in msg)) {
                if (cookieProblem(msg)) log("cookie problem: $msg")
                throw e
            }
            log("cover art not embedded: $msg")
        }
        val f = pickFile(dir) ?: throw RuntimeException("Download finished but no file was found")
        val uri = saveToDownloads(f.name, req.optString("platform", "Web")) { out -> f.inputStream().use { it.copyTo(out) } }
        val size = humanSize(f.length().toDouble())
        dir.deleteRecursively()
        return Triple(uri, f.name, size)
    }

    private fun pickFile(dir: File): File? = dir.listFiles()
        ?.filter { it.isFile && it.extension.lowercase() !in setOf("part", "ytdl", "jpg", "jpeg", "webp", "png", "json", "temp") && !it.name.contains(".temp.") }
        ?.maxByOrNull { it.length() }

    // ---------------------------------------------------------------- open files
    private fun openPath(path: String) {
        act.runOnUiThread {
            try {
                if (path.isEmpty()) {
                    act.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } else {
                    val uri = Uri.parse(path)
                    val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, ctx.contentResolver.getType(uri))
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    act.startActivity(Intent.createChooser(i, "Open with"))
                }
            } catch (e: Throwable) { log("open: $e") }
        }
    }

    // ---------------------------------------------------------------- engine update
    private fun updateEngine(): JSONObject = try {
        waitReady()
        val st = YoutubeDL.getInstance().updateYoutubeDL(ctx)
        JSONObject().put("ok", true).put("changed", st.toString().contains("DONE"))
    } catch (e: Throwable) {
        log("update: $e"); JSONObject().put("ok", false).put("changed", false)
    }

    // ---------------------------------------------------------------- logins (Instagram / Facebook)
    private fun cookieLines(): List<String> = try {
        cookieFile.readLines().filter { it.isNotBlank() && !it.startsWith("#") }
    } catch (_: Throwable) { emptyList() }

    private fun logins(): JSONObject {
        val lines = cookieLines().map { it.split("\t") }.filter { it.size >= 7 }
        val o = JSONObject()
        for ((site, info) in LOGIN) o.put(site, lines.any { info.second in it[0] && it[5] == info.third && it[6].isNotEmpty() })
        return o
    }

    private fun writeCookies(domain: String, header: String) {
        val keep = cookieLines().filter { domain !in it.split("\t").first() }.toMutableList()
        val exp = System.currentTimeMillis() / 1000 + 365L * 86400
        header.split(";").map { it.trim() }.filter { "=" in it }.forEach {
            val name = it.substringBefore("="); val value = it.substringAfter("=")
            keep.add(listOf(".$domain", "TRUE", "/", "TRUE", exp.toString(), name, value).joinToString("\t"))
        }
        cookieFile.writeText("# Netscape HTTP Cookie File\n" + keep.joinToString("\n") + "\n")
    }

    private fun login(site: String) {
        val info = LOGIN[site] ?: return
        act.runOnUiThread {
            val d = Dialog(act, android.R.style.Theme_Black_NoTitleBar)
            val root = android.widget.LinearLayout(act).apply { orientation = android.widget.LinearLayout.VERTICAL; setBackgroundColor(0xFF070B14.toInt()) }
            val bar = android.widget.LinearLayout(act).apply { orientation = android.widget.LinearLayout.HORIZONTAL; setPadding(24, 24, 24, 24) }
            val title = android.widget.TextView(act).apply {
                text = "Log in to $site, then tap Done"; setTextColor(0xFFE8EEFC.toInt()); textSize = 15f
                layoutParams = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val doneBtn = android.widget.Button(act).apply { text = "Done" }
            val closeBtn = android.widget.Button(act).apply { text = "✕" }
            bar.addView(title); bar.addView(doneBtn); bar.addView(closeBtn)
            val wv = WebView(act)
            wv.settings.javaScriptEnabled = true
            wv.settings.domStorageEnabled = true
            // look like normal Chrome (some sites refuse logins inside app web views)
            wv.settings.userAgentString = wv.settings.userAgentString.replace("; wv", "").replace("Version/4.0 ", "")
            wv.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                    val sch = request.url.scheme ?: ""
                    return sch != "http" && sch != "https"   // ignore intent:// fb:// instagram:// app links
                }
            }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
            root.addView(bar)
            root.addView(wv, android.widget.LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            d.setContentView(root)

            var done = false
            val h = Handler(Looper.getMainLooper())
            val home = "https://www.${info.second}/"
            fun allCookies(): String {
                val parts = LinkedHashMap<String, String>()
                for (u in listOf(home, "https://${info.second}/", "https://m.${info.second}/", info.first)) {
                    (CookieManager.getInstance().getCookie(u) ?: "").split(";").map { it.trim() }.filter { "=" in it }
                        .forEach { parts[it.substringBefore("=")] = it.substringAfter("=") }
                }
                return parts.entries.joinToString("; ") { "${it.key}=${it.value}" }
            }
            fun tryFinish(manual: Boolean): Boolean {
                val c = allCookies()
                val ok = c.split(";").any { it.trim().startsWith(info.third + "=") && it.trim().length > info.third.length + 1 }
                if (ok) {
                    done = true
                    CookieManager.getInstance().flush()
                    writeCookies(info.second, c)
                    d.dismiss()
                    push(JSONObject().put("type", "login").put("site", site).put("ok", true))
                } else if (manual) {
                    log("login $site: Done pressed, cookies=${c.split(";").map { it.trim().substringBefore("=") }}")
                    android.widget.Toast.makeText(act, "Not logged in yet. Finish signing in first.", android.widget.Toast.LENGTH_SHORT).show()
                }
                return ok
            }
            val poll = object : Runnable {
                override fun run() {
                    if (done || !d.isShowing) return
                    if (!tryFinish(false)) h.postDelayed(this, 1000)
                }
            }
            doneBtn.setOnClickListener { tryFinish(true) }
            closeBtn.setOnClickListener { d.dismiss() }
            d.setOnDismissListener { if (!done) { done = true; push(JSONObject().put("type", "login").put("site", site).put("ok", false)) } }
            d.show()
            wv.loadUrl(info.first)
            h.postDelayed(poll, 1500)
        }
    }

    private fun logout(site: String) {
        val info = LOGIN[site] ?: return
        val keep = cookieLines().filter { info.second !in it.split("\t").first() }
        cookieFile.writeText("# Netscape HTTP Cookie File\n" + keep.joinToString("\n") + "\n")
        act.runOnUiThread {
            val cm = CookieManager.getInstance()
            val home = "https://www.${info.second}"
            (cm.getCookie(home) ?: "").split(";").map { it.trim().substringBefore("=") }.filter { it.isNotEmpty() }.forEach {
                cm.setCookie(home, "$it=; Max-Age=0; Domain=.${info.second}; Path=/")
            }
            cm.flush()
        }
    }
}
