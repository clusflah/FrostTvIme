package com.frost.tvime

import android.content.Context
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale
import kotlin.concurrent.thread

object EnglishPredictor {

    private const val ASSET_PATH = "rime/en_words.txt"

    @Volatile
    private var initialized = false

    @Volatile
    private var sortedWords: Array<String> = emptyArray()

    // High-frequency daily + Android TV / streaming / tech terms (all lowercase, ordered by priority)
    private val PRIORITY_WORDS = arrayOf(
        "the", "and", "for", "you", "that", "with", "this", "from", "have", "not",
        "are", "but", "what", "all", "can", "when", "your", "more", "will", "about",
        "hello", "world", "welcome", "please", "thank", "thanks", "sorry", "yes", "good", "great",
        "best", "new", "top", "hot", "free", "pro", "plus", "max", "mini", "ultra",
        "smart", "super", "fast", "live", "home", "back", "next", "open", "close", "start",
        "stop", "play", "pause", "search", "find", "show", "watch", "view", "list", "menu",
        "setting", "settings", "system", "update", "version", "check", "download", "install", "uninstall", "setup",
        "login", "logout", "signin", "signup", "register", "account", "user", "username", "password", "passcode",
        "admin", "root", "guest", "email", "mail", "phone", "mobile", "code", "token", "key",
        "wifi", "network", "internet", "proxy", "server", "client", "host", "port", "local", "lan",
        "http", "https", "www", "com", "org", "net", "github", "google", "android", "apple",
        "chrome", "firefox", "edge", "safari", "youtube", "netflix", "disney", "prime", "hbo", "hulu",
        "spotify", "twitch", "tiktok", "bilibili", "iqiyi", "youku", "tencent", "weibo", "wechat", "alipay",
        "kodi", "plex", "emby", "jellyfin", "infuse", "vlc", "mxplayer", "potplayer", "clash", "v2ray",
        "movie", "movies", "film", "cinema", "video", "videos", "music", "song", "audio", "sound",
        "tv", "television", "channel", "channels", "drama", "series", "season", "episode", "trailer", "clip",
        "anime", "cartoon", "kids", "family", "action", "comedy", "horror", "thriller", "scifi", "fantasy",
        "romance", "documentary", "sport", "sports", "football", "basketball", "news", "weather", "game", "games",
        "gaming", "subtitle", "subtitles", "caption", "language", "english", "chinese", "japanese", "korean", "french",
        "china", "beijing", "shanghai", "hongkong", "taiwan", "america", "japan", "korea", "london", "paris",
        "bluetooth", "hdmi", "usb", "screen", "display", "resolution", "hdr", "dolby", "volume", "mute",
        "remote", "control", "keyboard", "input", "voice", "mic", "camera", "photo", "image", "picture",
        "file", "files", "folder", "storage", "memory", "cache", "clear", "delete", "remove", "copy",
        "paste", "cut", "edit", "save", "cancel", "confirm", "ok", "done", "finish", "skip",
        "love", "life", "time", "year", "month", "week", "day", "night", "today", "tomorrow",
        "happy", "fun", "cool", "nice", "awesome", "amazing", "star", "stars", "marvel", "avatar",
        "harry", "potter", "batman", "spider", "iron", "man", "woman", "king", "queen", "hero",
        "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten",
        "frost", "rime", "pinyin", "companion", "mirror", "release", "releases", "tag", "apk", "app", "apps"
    )

    fun initAsync(context: Context) {
        if (initialized) return
        initialized = true
        val appCtx = context.applicationContext
        thread(isDaemon = true, name = "en-dict-loader") {
            val loaded = runCatching {
                appCtx.assets.open(ASSET_PATH).use { input ->
                    BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { br ->
                        val list = ArrayList<String>(24000)
                        while (true) {
                            val line = br.readLine() ?: break
                            val w = line.trim()
                            if (w.length >= 2) list.add(w)
                        }
                        list.toTypedArray()
                    }
                }
            }.getOrNull()
            if (loaded != null && loaded.isNotEmpty()) {
                sortedWords = loaded
            }
        }
    }

    fun predict(
        prefixRaw: String,
        uppercase: Boolean,
        page: Int = 0,
        pageSize: Int = 6
    ): List<String> {
        val prefix = prefixRaw.trim().lowercase(Locale.US)
        if (prefix.isEmpty()) return emptyList()

        val seen = LinkedHashSet<String>(64)

        // 1. Exact match in priority list or main dictionary
        if (PRIORITY_WORDS.any { it == prefix }) {
            seen.add(prefix)
        } else if (sortedWords.isNotEmpty()) {
            val idx = lowerBound(sortedWords, prefix)
            if (idx < sortedWords.size && sortedWords[idx] == prefix) {
                seen.add(prefix)
            }
        }

        // 2. High-frequency priority words matching prefix
        for (w in PRIORITY_WORDS) {
            if (w.startsWith(prefix)) {
                seen.add(w)
            }
        }

        // 3. Dictionary prefix matches (prefer shorter words first for fast TV typing)
        val dict = sortedWords
        if (dict.isNotEmpty()) {
            val start = lowerBound(dict, prefix)
            val extra = ArrayList<String>(96)
            var i = start
            while (i < dict.size && extra.size < 160) {
                val w = dict[i]
                if (!w.startsWith(prefix)) break
                if (w !in seen) extra.add(w)
                i++
            }
            extra.sortWith(compareBy<String> { it.length }.thenBy { it })
            for (w in extra) {
                seen.add(w)
                if (seen.size >= 60) break
            }
        }

        val all = seen.toList()
        if (all.isEmpty()) return emptyList()

        val maxPage = ((all.size - 1) / pageSize).coerceAtLeast(0)
        val safePage = page.coerceIn(0, maxPage)
        val from = safePage * pageSize
        val to = (from + pageSize).coerceAtMost(all.size)

        return all.subList(from, to).map { word ->
            if (uppercase) word.uppercase(Locale.US) else word.lowercase(Locale.US)
        }
    }

    fun hasMorePages(prefixRaw: String, currentPage: Int, pageSize: Int = 6): Boolean {
        val next = predict(prefixRaw, uppercase = false, page = currentPage + 1, pageSize = pageSize)
        if (next.isEmpty()) return false
        val curr = predict(prefixRaw, uppercase = false, page = currentPage, pageSize = pageSize)
        return next != curr
    }

    private fun lowerBound(arr: Array<String>, target: String): Int {
        var lo = 0
        var hi = arr.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo
    }
}
