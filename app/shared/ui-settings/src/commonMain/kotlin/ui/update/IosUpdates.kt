/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */
package me.him188.ani.app.ui.update

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement

internal expect val installedIpaBuild: Long?

/** Personal sideload builds use the iPhone workflow sequence, not upstream's version.name. */
object IosUpdates {
    const val repository = "lee6657/animeko1"
    const val buildsUrl = "https://github.com/$repository/releases"
    private const val api = "https://api.github.com/repos/$repository"
    private const val filename = "Animeko.ipa"
    private val buildTag = Regex("ios-([1-9][0-9]*)-[0-9a-f]{7}")
    val enabled get() = installedIpaBuild != null
    val buildNumber get() = installedIpaBuild ?: 0L
    private val json = Json { ignoreUnknownKeys = true }

    internal suspend fun check(client: HttpClient): NewVersion? = check(buildNumber) { path ->
        client.get("$api/$path") {
            header(HttpHeaders.UserAgent, "Animeko-iPhone")
            header(HttpHeaders.Accept, "application/vnd.github+json")
        }.bodyAsText()
    }

    internal suspend fun check(installed: Long, fetch: suspend (String) -> String): NewVersion? {
        val releases = json.decodeFromString<List<JsonElement>>(fetch("releases?per_page=100"))
        val (number, release) = releases.mapNotNull { entry ->
            val release = try {
                json.decodeFromJsonElement<Release>(entry)
            } catch (_: SerializationException) {
                return@mapNotNull null
            }
            if (release.draft || release.prerelease) return@mapNotNull null
            val number = buildTag.matchEntire(release.tag)?.groupValues?.get(1)?.toLongOrNull()
                ?: return@mapNotNull null
            if (number <= installed || release.assets.none { it.isIpa }) return@mapNotNull null
            number to release
        }.maxByOrNull { it.first } ?: return null

        val name = "iOS #$number"
        val date = release.publishedAt.orEmpty().substringBefore('T')
        val notes = release.body?.trim().orEmpty().ifBlank { release.name ?: name }
        // Only the validated tag varies; never follow an asset URL from the response.
        val url = "$buildsUrl/download/${release.tag}/$filename"
        return NewVersion(name, listOf(Changelog(name, date, notes)), listOf(url), date)
    }

    @Serializable
    private class Release(
        @SerialName("tag_name") val tag: String,
        val draft: Boolean,
        val prerelease: Boolean,
        val assets: List<Asset>,
        val name: String? = null,
        val body: String? = null,
        @SerialName("published_at") val publishedAt: String? = null,
    )

    @Serializable
    private class Asset(val name: String, val state: String, val size: Long) {
        val isIpa get() = name == filename && state == "uploaded" && size > 0
    }
}
