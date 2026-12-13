/*
 * Copyright (C) 2026 OpenAni and contributors.
 * Use of this source code is governed by the GNU AGPLv3 license.
 */

package me.him188.ani.app.videoplayer.player

import kotlinx.coroutines.CoroutineScope
import org.openani.mediamp.MediampPlayerFactory
import org.openani.mediamp.avkit.AVKitMediampPlayerFactory
import kotlin.coroutines.CoroutineContext

class AniAVKitMediampPlayerFactory : MediampPlayerFactory<AniAVKitMediampPlayer> {
    override val forClass = AniAVKitMediampPlayer::class

    override fun create(context: Any, parentCoroutineContext: CoroutineContext) =
        AniAVKitMediampPlayer(
            AVKitMediampPlayerFactory().create(context, parentCoroutineContext),
            CoroutineScope(parentCoroutineContext),
        )
}
