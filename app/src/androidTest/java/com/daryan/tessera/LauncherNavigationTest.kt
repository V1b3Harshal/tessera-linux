// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import android.content.Context
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The launcher opens and its dock moves between every destination without a crash. The intro is
 * marked seen first, because a fresh install would otherwise show it instead of the dock.
 */
@RunWith(AndroidJUnit4::class)
class LauncherNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Before fun skipIntro() {
        ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("launcher", Context.MODE_PRIVATE)
            .edit().putBoolean(LauncherContainer.KEY_INTRO_SEEN, true).commit()
    }

    // Instrumentation can't use backticked names: DEX forbids spaces before version 040.
    @Test fun everyDockDestinationOpensAndAppsComesBack() {
        // The dock is the launcher's own surface: if it is here, the launcher drew.
        compose.onNodeWithContentDescription("Apps").assertExists()
        listOf("Files", "Sessions", "Labs", "Setup", "Apps").forEach { destination ->
            compose.onNodeWithContentDescription(destination).performClick()
            compose.waitForIdle()
            compose.onNodeWithContentDescription(destination).assertExists()
        }
        assertEquals(androidx.lifecycle.Lifecycle.State.RESUMED, compose.activityRule.scenario.state)
    }
}
