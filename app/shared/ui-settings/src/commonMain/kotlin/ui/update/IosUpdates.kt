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
import kotlinx.serialization.json.Json

internal expect val installedIpaBuild: Long?

/** Personal sideload builds use the iPhone workflow sequence, not upstream's version.name. */
object IosUpdates {
    const val repository = "lee6657/animeko1"
    const val buildsUrl = "https://github.com/$repository/actions/workflows/ios-ipa.yml"
    private const val api = "https://api.github.com/repos/$repository/actions"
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
        val runs = json.decodeFromString<Runs>(
            fetch("workflows/ios-ipa.yml/runs?status=success&per_page=10"),
        ).runs
        val candidates = runs.filter {
            it.number > installed && it.conclusion == "success" &&
                it.owner?.fullName == repository && (it.event == "push" || it.event == "workflow_dispatch")
        }.sortedByDescending { it.number }

        for (run in candidates.take(3)) {
            val artifact = json.decodeFromString<Artifacts>(fetch("runs/${run.id}/artifacts"))
                .artifacts.firstOrNull { it.name == "Animeko-iPhone" && !it.expired } ?: continue
            val name = "iOS #${run.number}"
            val date = run.date.substringBefore('T')
            val url = "https://github.com/$repository/actions/runs/${run.id}/artifacts/${artifact.id}"
            return NewVersion(name, listOf(Changelog(name, date, run.title)), listOf(url), date)
        }
        return null
    }

    @Serializable
    private class Runs(@SerialName("workflow_runs") val runs: List<Run>)

    @Serializable
    private class Run(
        val id: Long,
        @SerialName("run_number") val number: Long,
        val conclusion: String?,
        val event: String,
        @SerialName("head_repository") val owner: Repository?,
        @SerialName("display_title") val title: String,
        @SerialName("updated_at") val date: String,
    )

    @Serializable
    private class Repository(@SerialName("full_name") val fullName: String)

    @Serializable
    private class Artifacts(val artifacts: List<Artifact>)

    @Serializable
    private class Artifact(val id: Long, val name: String, val expired: Boolean)
}
