// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.container

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PrivilegedUidTest {
    @Test fun `the Tessera package uid is parsed`() {
        assertEquals(10234, uidFromPackageList("package:com.daryan.tessera uid:10234\n"))
    }

    @Test fun `empty and malformed listings have no uid`() {
        assertNull(uidFromPackageList(""))
        assertNull(uidFromPackageList("not a package uid:nope\n"))
    }

    @Test fun `another package cannot answer for Tessera`() {
        assertNull(uidFromPackageList("package:com.example.other uid:10234\n"))
    }

    @Test fun `an apk path listing is parsed for the exact requested package`() {
        val text = "package:/data/app/x/base.apk=com.example.other uid:10001\n" +
            "package:/data/app/y/base.apk=com.daryan.tessera uid:10234\n"
        assertEquals(10234, uidFromPackageList(text))
        assertEquals(10001, uidFromPackageList(text, "com.example.other"))
    }
}
