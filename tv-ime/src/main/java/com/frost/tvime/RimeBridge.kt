package com.frost.tvime

import android.content.Context
import org.json.JSONObject
import java.io.File

data class RimeState(
    val commit: String,
    val preedit: String,
    val candidates: List<String>
)

object RimeBridge {
    init {
        System.loadLibrary("c++_shared")
        System.loadLibrary("rime")
        System.loadLibrary("frost_rime")
    }

    @Volatile
    private var initialized = false

    @Synchronized
    fun initIfNeeded(context: Context) {
        if (initialized) return
        val targetDir = File(context.filesDir, "rime")
        val marker = File(targetDir, ".deployed_v2")
        if (!marker.exists()) {
            copyAssetsRecursively(context, "rime", targetDir)
            targetDir.mkdirs()
            marker.writeText("ok")
        }
        nativeInit(targetDir.absolutePath)
        initialized = true
    }

    private fun copyAssetsRecursively(context: Context, assetPath: String, destDir: File) {
        val list = context.assets.list(assetPath) ?: return
        if (list.isEmpty()) {
            destDir.parentFile?.mkdirs()
            runCatching {
                context.assets.open(assetPath).use { input ->
                    destDir.outputStream().use { output -> input.copyTo(output) }
                }
            }
        } else {
            destDir.mkdirs()
            for (child in list) {
                copyAssetsRecursively(context, "$assetPath/$child", File(destDir, child))
            }
        }
    }

    fun selectSchema(schemaId: String) {
        nativeClear()
        nativeSelectSchema(schemaId)
    }

    fun sendChar(ch: Char): RimeState {
        nativeProcessKey(ch.code, 0)
        return pollState()
    }

    fun backspace(): Boolean = nativeProcessKey(0xff08, 0)

    fun pageChange(next: Boolean): RimeState {
        nativeProcessKey(if (next) 0xff56 else 0xff55, 0)
        return pollState()
    }

    fun selectCandidate(index: Int): RimeState {
        nativeSelectCandidate(index)
        return pollState()
    }

    fun clear() = nativeClear()

    fun pollState(): RimeState {
        val obj = runCatching { JSONObject(nativePollState()) }.getOrElse {
            return RimeState("", "", emptyList())
        }
        val arr = obj.optJSONArray("candidates")
        val list = mutableListOf<String>()
        if (arr != null) {
            for (i in 0 until arr.length()) list.add(arr.getString(i))
        }
        return RimeState(
            commit = obj.optString("commit", ""),
            preedit = obj.optString("preedit", ""),
            candidates = list
        )
    }

    private external fun nativeInit(dataDir: String)
    private external fun nativeSelectSchema(schemaId: String): Boolean
    private external fun nativeProcessKey(keycode: Int, mask: Int): Boolean
    private external fun nativeSelectCandidate(index: Int): Boolean
    private external fun nativeClear()
    private external fun nativePollState(): String
}
