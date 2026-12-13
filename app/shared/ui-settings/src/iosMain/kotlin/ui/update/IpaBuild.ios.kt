package me.him188.ani.app.ui.update

import platform.Foundation.NSBundle

internal actual val installedIpaBuild: Long? by lazy {
    (NSBundle.mainBundle.objectForInfoDictionaryKey("AniIpaBuild") as? String)?.toLongOrNull() ?: 0L
}
