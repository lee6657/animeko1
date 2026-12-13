/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */
package me.him188.ani.app.ios

import me.him188.ani.app.videoplayer.player.MkvDecoder
import platform.UIKit.UIView

// Export a small Objective-C protocol instead of importing VLC into shared Kotlin code.
interface MkvPlayerFactory {
    fun create(): MkvPlayer
}

interface MkvPlayer {
    val view: UIView
    val durationMs: Long
    val positionMs: Long
    val status: String
    fun open(url: String)
    fun play()
    fun pause()
    fun seek(ms: Long)
    fun setSpeed(speed: Float)
    fun stop()
}

object MkvPlayerRegistry {
    private lateinit var provider: MkvPlayerFactory

    fun register(factory: MkvPlayerFactory) {
        provider = factory
    }

    internal fun createDecoder(): MkvDecoder {
        val player = provider.create()
        return object : MkvDecoder {
            override val view get() = player.view
            override val durationMs get() = player.durationMs
            override val positionMs get() = player.positionMs
            override val status get() = player.status
            override fun open(url: String) = player.open(url)
            override fun play() = player.play()
            override fun pause() = player.pause()
            override fun seek(ms: Long) = player.seek(ms)
            override fun setSpeed(speed: Float) = player.setSpeed(speed)
            override fun stop() = player.stop()
        }
    }
}
