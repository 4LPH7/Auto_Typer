package com.alph7.autotyper.update

import org.json.JSONObject

// Mirrors auto_typer/updater.py: same repository, assets and checksum file.
const val REPO = "4LPH7/Auto_Typer"
const val LATEST_URL = "https://api.github.com/repos/$REPO/releases/latest"
const val DOWNLOAD_PREFIX = "https://github.com/$REPO/releases/download/"
const val APK_ASSET = "AutoTyper.apk"
const val SUMS_ASSET = "SHA256SUMS.txt"

private val VERSION = Regex("""v?(\d+)(?:\.(\d+))?(?:\.(\d+))?""")
private val SUM_LINE = Regex("""([0-9a-fA-F]{64}) [ *]?(\S+)""")

data class Release(val version: List<Int>, val assets: Map<String, String>) {
    val label: String get() = version.joinToString(".")
}

/** `v3.1.0` or `3.1` -> [3, 1, 0]. Pre-releases (`3.1.0-rc1`) and junk -> null. */
fun parseVersion(text: String): List<Int>? =
    VERSION.matchEntire(text.trim())?.groupValues?.drop(1)?.map { it.ifEmpty { "0" }.toInt() }

fun isNewer(candidate: List<Int>, current: List<Int>): Boolean {
    for ((a, b) in candidate.zip(current)) if (a != b) return a > b
    return false
}

/** A published, final release from GitHub's JSON, keeping only assets from this repository. */
fun parseRelease(json: String): Release? {
    val data = runCatching { JSONObject(json) }.getOrNull() ?: return null
    if (data.optBoolean("draft") || data.optBoolean("prerelease")) return null
    val version = parseVersion(data.optString("tag_name")) ?: return null
    val list = data.optJSONArray("assets")
    val assets = buildMap {
        for (i in 0 until (list?.length() ?: 0)) {
            val asset = list!!.optJSONObject(i) ?: continue
            val url = asset.optString("browser_download_url")
            if (url.startsWith(DOWNLOAD_PREFIX)) put(asset.optString("name"), url)
        }
    }
    return Release(version, assets)
}

/** `sha256sum` output -> file name to lowercase hex digest. */
fun parseSums(text: String): Map<String, String> =
    text.lineSequence().mapNotNull { SUM_LINE.matchEntire(it.trim()) }
        .associate { it.groupValues[2] to it.groupValues[1].lowercase() }
