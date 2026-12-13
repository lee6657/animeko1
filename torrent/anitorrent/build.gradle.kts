/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kotlin.multiplatform.library)
    `ani-mpp-lib-targets`
    alias(libs.plugins.kotlin.plugin.serialization)

    // alias(libs.plugins.kotlinx.atomicfu)
}

kotlin {
    androidLibrary {
        namespace = "me.him188.ani.torrent.anitorrent"
    }
    sourceSets.commonMain.dependencies {
        api(libs.kotlinx.coroutines.core)
        implementation(libs.kotlinx.collections.immutable)
        api(projects.utils.io)
        api(projects.utils.platform)
        api(projects.torrent.torrentApi)
        api(projects.utils.coroutines)
        implementation(libs.atomicfu)
    }
    sourceSets.getByName("jvmMain").dependencies {
        api(anitorrentLibs.anitorrent.native)
    }
    if (project.enableIos) {
        val localBt = project.getPropertyOrNull("ani.ios.localBt") == "true"
        val fallback = "src/noLocalBt/kotlin"
        sourceSets.getByName("iosSimulatorArm64Main").kotlin.srcDir(fallback)
        if (localBt) {
            val archive = layout.buildDirectory.file("iosArm64/libani_bt.a")
            sourceSets.getByName("iosArm64Main").kotlin.srcDir("src/localBt/kotlin")
            iosArm64().compilations.getByName("main").cinterops.create("aniBt") {
                definitionFile.set(project.file("ios/bridge.def"))
                includeDirs(project.file("ios"))
                extraOpts("-libraryPath", archive.get().asFile.parent, "-staticLibrary", "libani_bt.a")
            }
            tasks.named("cinteropAniBtIosArm64") {
                inputs.file(archive)
                inputs.file(project.file("ios/bridge.h"))
            }
        } else {
            sourceSets.getByName("iosArm64Main").kotlin.srcDir(fallback)
        }
    }
    sourceSets.getByName("desktopMain").dependencies {
        val triple = getAnitorrentTriple()
        if (triple != null) {
            api(
                anitorrentLibs.anitorrent.native.desktop.asProvider().map { notation ->
                    "$notation:${triple}"
                },
            )
        }
    }
}

fun getAnitorrentTriple(): String? {
    return when (getOs()) {
        Os.MacOS -> {
            when (getArch()) {
                Arch.X86_64 -> "macos-x64"
                Arch.AARCH64 -> "macos-aarch64"
            }
        }

        Os.Windows -> {
            when (getArch()) {
                Arch.X86_64 -> "windows-x64"
                else -> error("Unsupported architecture: ${getArch()}")
            }
        }

        Os.Linux -> {
            when (getArch()) {
                Arch.X86_64 -> "linux-x64"
                else -> error("Unsupported architecture: ${getArch()}")
            }
        }

        Os.Unknown -> error("Unsupported OS: ${getOs()}")
    }
}
