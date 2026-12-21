// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Android's digital assistant picker only lists apps that handle ACTION_ASSIST. */
@RunWith(AndroidJUnit4::class)
class AssistantEntryTest {
    @Test fun tesseraHandlesAssistForTheDigitalAssistantPicker() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val handled = context.packageManager.queryIntentActivities(
            Intent(Intent.ACTION_ASSIST).addCategory(Intent.CATEGORY_DEFAULT),
            PackageManager.MATCH_DEFAULT_ONLY,
        )
        val main = handled.firstOrNull { it.activityInfo.packageName == context.packageName }
        assertTrue("Tessera is missing from ACTION_ASSIST handling", main != null)
        assertEquals(MainActivity::class.java.name, main?.activityInfo?.name)
    }
}
