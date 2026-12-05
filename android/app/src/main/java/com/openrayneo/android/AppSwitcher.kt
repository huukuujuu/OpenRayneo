// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.content.Intent
import android.content.pm.PackageManager

/** The official RayNeo app ships under two package names (domestic and public builds). */
internal object AppSwitcher {
    val OFFICIAL_PACKAGES = listOf("com.rayneo.venus", "com.rayneo.venus.pub")

    fun findOfficialLaunchIntent(packageManager: PackageManager): Intent? =
        OFFICIAL_PACKAGES.firstNotNullOfOrNull { packageManager.getLaunchIntentForPackage(it) }
}
