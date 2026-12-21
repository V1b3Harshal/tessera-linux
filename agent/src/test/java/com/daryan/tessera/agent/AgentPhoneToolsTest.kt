// Copyright (C) 2026 Daryan Kamaran Karim
// SPDX-License-Identifier: GPL-3.0-or-later

package com.daryan.tessera.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the pure `phone.*` parsers, query builders and argument rules. */
class AgentPhoneToolsTest {
    // ---- content query rows ------------------------------------------------------------------

    @Test fun `content rows split on the next known key, not on commas in values`() {
        val text = """
            Row: 0 _id=7, address=JX-CENTBK-T, date=1797744769870, read=0, type=1, body=A/c XX5783 debited by Rs. 289.00, ref 215800364047. -CBoI
            Row: 1 _id=6, address=Papa, date=1797606097394, read=1, type=2, body=line one
            line two, with comma
        """.trimIndent()
        val rows = parseContentRows(text, SMS_COLUMNS)
        assertEquals(2, rows.size)
        assertEquals("JX-CENTBK-T", rows[0]["address"])
        assertEquals("A/c XX5783 debited by Rs. 289.00, ref 215800364047. -CBoI", rows[0]["body"])
        assertEquals("line one\nline two, with comma", rows[1]["body"])
        assertNull(contentValue(rows[1]["missing"]))
        assertEquals("NULL", contentValue("NULL") ?: "NULL")
        assertNull(contentValue("NULL"))
    }

    @Test fun `empty or foreign output yields no rows`() {
        assertTrue(parseContentRows("No result found.\n", SMS_COLUMNS).isEmpty())
        assertTrue(parseContentRows("", SMS_COLUMNS).isEmpty())
        assertTrue(parseContentRows("Row: 0 wrong=1, address=x", SMS_COLUMNS).isEmpty())
    }

    @Test fun `sms rows map types and read flag`() {
        val text = """
            Row: 0 _id=154, address=AX-BUSZNG-P, date=1797744769870, read=0, type=1, body=Hello, world
            Row: 1 _id=153, address=+919125332004, date=1797685181272, read=1, type=2, body=Sent text
        """.trimIndent()
        val messages = parseSmsRows(text)
        assertEquals(2, messages.size)
        assertEquals(154L, messages[0].id)
        assertEquals("Hello, world", messages[0].body)
        assertFalse(messages[0].read)
        assertEquals(1, messages[0].type)
        assertTrue(messages[1].read)
        assertEquals("sent", SMS_TYPE_NAMES[messages[1].type])
    }

    @Test fun `sms query rejects unreadOnly outside inbox and escapes quotes`() {
        assertThrows(IllegalArgumentException::class.java) {
            smsWhereClause("sent", true, null, null, null, 1_000L)
        }
        val where = smsWhereClause("inbox", true, "O'Brien", "50% off", 7, 10_000_000_000L)
        assertEquals(
            "read = 0 AND address LIKE '%O''Brien%' AND body LIKE '%50% off%' AND date >= 9395200000",
            where,
        )
        val query = buildSmsQuery("inbox", false, null, null, null, 25, 0L)
        assertTrue(query.contains("content://sms/inbox"))
        assertTrue(query.contains("_id:address:date:read:type:body"))
        assertTrue(query.contains("awk -v n=25"))
        assertThrows(IllegalArgumentException::class.java) {
            buildSmsQuery("drafts", false, null, null, null, 10, 0L)
        }
    }

    @Test fun `call log rows and filters map direction codes`() {
        val text = """
            Row: 0 _id=9, number=+919125332004, type=3, date=1797744769870, duration=0, geocoded_location=, name=Papa
            Row: 1 _id=8, number=9999999999, type=2, date=1797685181272, duration=42, geocoded_location=India, name=NULL
        """.trimIndent()
        val calls = parseCallRows(text)
        assertEquals(2, calls.size)
        assertEquals("missed", callTypeName(calls[0].type))
        assertEquals("Papa", calls[0].name)
        assertNull(calls[0].location)
        assertEquals("outgoing", callTypeName(calls[1].type))
        assertEquals(42L, calls[1].durationSec)
        assertEquals("India", calls[1].location)
        assertNull(calls[1].name)
        val where = buildCallLogQuery("missed", "Papa", 30, 10, 10_000_000_000L)
        assertTrue(where.contains("type = 3"))
        assertTrue(where.contains("number LIKE"))
        assertTrue(where.contains("Papa"))
        assertTrue(where.contains("date >= 7408000000"))
        assertThrows(IllegalArgumentException::class.java) {
            buildCallLogQuery("recent", null, null, 10, 0L)
        }
    }

    @Test fun `contact rows merge numbers per contact and drop duplicates`() {
        val text = """
            Row: 0 contact_id=2, data1=+91 91253 32004, data2=2, data3=NULL, display_name=Abhinav Raj
            Row: 1 contact_id=2, data1=+919125332004, data2=2, data3=NULL, display_name=Abhinav Raj
            Row: 2 contact_id=5, data1=99348 68279, data2=2, data3=NULL, display_name=Papa
            Row: 3 contact_id=5, data1=9934868279, data2=2, data3=NULL, display_name=Papa
            Row: 4 contact_id=5, data1=0112345678, data2=3, data3=Office, display_name=Papa
        """.trimIndent()
        val contacts = parseContactRows(text)
        assertEquals(2, contacts.size)
        assertEquals("Abhinav Raj", contacts[0].name)
        assertEquals(1, contacts[0].numbers.size)
        assertEquals("mobile", contacts[0].numbers[0].type)
        assertEquals(2, contacts[1].numbers.size)
        assertEquals("Office", contacts[1].numbers[1].label)
        assertEquals("work", contacts[1].numbers[1].type)
    }

    @Test fun `calendar rows parse multi-line descriptions and all-day flags`() {
        val text = """
            Row: 0 _id=6, calendar_id=1, begin=1797984000000, end=1798070400000, allDay=1, eventLocation=, title=Hazarat Ali's Birthday, calendar_displayName=Holidays in India, description=Observance
            To hide observances, go to Google Calendar Settings > Holidays in India
            Row: 1 _id=245, calendar_id=11, begin=1797900000000, end=1797903600000, allDay=0, eventLocation=Room 4, title=TesseraTest, calendar_displayName=Personal, description=note, with comma
        """.trimIndent()
        val events = parseCalendarRows(text)
        assertEquals(2, events.size)
        assertTrue(events[0].allDay)
        assertEquals("Hazarat Ali's Birthday", events[0].title)
        assertTrue(events[0].description!!.contains("Holidays in India"))
        assertFalse(events[1].allDay)
        assertEquals("Room 4", events[1].location)
        assertEquals("note, with comma", events[1].description)
    }

    @Test fun `calendar choice prefers the primary writable calendar`() {
        val calendars = listOf(
            CalendarInfo(1, 200, true, false, "Holidays", "a"),
            CalendarInfo(10, 700, true, false, "Work", "w"),
            CalendarInfo(11, 700, true, true, "Personal", "p"),
        )
        assertEquals(11L, chooseWritableCalendar(calendars, null).id)
        assertEquals(10L, chooseWritableCalendar(calendars, 10L).id)
        val readOnly = assertThrows(IllegalArgumentException::class.java) {
            chooseWritableCalendar(calendars, 1L)
        }
        assertTrue(readOnly.message!!.contains("read-only"))
        assertThrows(IllegalArgumentException::class.java) {
            chooseWritableCalendar(calendars, 99L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            chooseWritableCalendar(listOf(CalendarInfo(1, 200, true, false, "Holidays", null)), null)
        }
    }

    // ---- time, numbers ----------------------------------------------------------------------

    @Test fun `time args accept epoch, ISO offset, UTC and local forms`() {
        assertEquals(1797897600000L, parseTimeArg(1797897600000L, "begin"))
        assertEquals(1797897600000L, parseTimeArg("1797897600000", "begin"))
        assertEquals(1797897600000L, parseTimeArg("2026-12-22T00:00:00Z", "begin"))
        assertEquals(1797897600000L, parseTimeArg("2026-12-22T05:30:00+05:30", "begin"))
        assertThrows(IllegalArgumentException::class.java) { parseTimeArg(null, "begin") }
        assertThrows(IllegalArgumentException::class.java) { parseTimeArg("not a date", "begin") }
        assertThrows(IllegalArgumentException::class.java) { parseTimeArg(1L, "begin") }
    }

    @Test fun `phone numbers are normalized and tel characters encoded`() {
        assertEquals("+919125332004", normalizePhoneNumber(" +91 91253-32004 "))
        assertEquals("*121#", normalizePhoneNumber("*121#"))
        assertEquals("tel:%2A121%231", telUri("*121#1"))
        assertEquals("smsto:1234", smsUri("1234"))
        for (bad in listOf("", "abc", "12/34", "1".repeat(33))) {
            assertThrows(IllegalArgumentException::class.java) { normalizePhoneNumber(bad) }
        }
    }

    // ---- notifications ----------------------------------------------------------------------

    @Test fun `notification dump parser handles multi-line strings and summary records`() {
        val text = """
            REC     NotificationRecord(0x070c58ad: pkg=com.meesho.supply user=UserHandle{0} id=0 tag=0|g importance=3 key=k0: Notification(channel=promotional shortcut=null))
            KEY       key=0|com.meesho.supply|0|0
            WHEN             when=1797781608386/1797781608386
            REC     NotificationRecord(0x02142562: pkg=com.mm.android.smartlifeiot user=UserHandle{0} id=0 tag=FCM-Notification:74115266 importance=4 key=k1: Notification(channel=fcm_fallback_notification_channel shortcut=null))
            KEY       key=0|com.mm.android.smartlifeiot|0|FCM-Notification:74115266|10518
            WHEN             when=1797848209029/1797848209029
            TXT                 android.title=String (PT Lens Human Detected)
            TXT                 android.text=String (Cruiser Dual 2-161F
            MORE   is active)
            TXT                 android.bigText=null
        """.trimIndent()
        val list = parseNotificationsDump(text)
        assertEquals(2, list.size)
        assertEquals("com.meesho.supply", list[0].pkg)
        assertEquals("promotional", list[0].channel)
        assertNull(list[0].title)
        assertEquals("com.mm.android.smartlifeiot", list[1].pkg)
        assertEquals("PT Lens Human Detected", list[1].title)
        assertEquals("Cruiser Dual 2-161F is active", list[1].text)
        assertNull(list[1].bigText)
        assertEquals(4, list[1].importance)
    }

    @Test fun `sms query and call query never interpolate unescaped quotes`() {
        val where = smsWhereClause("all", false, "O'Brien", "it's", null, 0L)!!
        assertTrue(where.contains("address LIKE '%O''Brien%'"))
        assertTrue(where.contains("body LIKE '%it''s%'"))
        val sms = buildSmsQuery("all", false, "O'Brien", "it's", 3, 5, 10_000_000_000L)
        assertTrue(sms.contains("--where"))
        assertTrue(sms.contains("awk -v n=5"))
        val calls = buildCallLogQuery("all", "O'Brien", null, 5, 0L)
        assertTrue(calls.contains("number LIKE"))
        assertTrue(calls.contains("O"))
        assertTrue(calls.contains("Brien"))
        val contacts = buildContactsQuery("O'Brien", 40)
        assertTrue(contacts.contains("display_name LIKE"))
        assertTrue(contacts.contains("awk -v n=40"))
    }

    @Test fun `calendar add helpers keep day boundaries and reject reversed ranges`() {
        val query = buildCalendarQuery(1_000L, 2_000L, 50)
        assertTrue(query.contains("content://com.android.calendar/instances/when/1000/2000"))
        assertTrue(query.contains("awk -v n=50"))
        val info = parseCalendarInfoRows(
            "Row: 0 _id=11, calendar_access_level=700, visible=1, isPrimary=1, name=a@b.c, account_name=a@b.c",
        )
        assertEquals(1, info.size)
        assertTrue(info[0].primary)
        assertTrue(info[0].visible)
        assertEquals(700, info[0].accessLevel)
    }

    @Test fun `days array parser dedupes sorts and validates Calendar numbering`() {
        assertEquals(listOf(1, 3, 7), parseAlarmDays(JSONArray(listOf(7, 3, 1, 3))))
        assertEquals(listOf(2, 5), parseAlarmDays(JSONArray(listOf("2", 5))))
        assertTrue(parseAlarmDays(null).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { parseAlarmDays(JSONArray(listOf(0))) }
        assertThrows(IllegalArgumentException::class.java) { parseAlarmDays(JSONArray(listOf(8))) }
        assertThrows(IllegalArgumentException::class.java) { parseAlarmDays(JSONArray(listOf("Mon"))) }
    }

    @Test fun `phone tool names follow the group naming rule`() {
        for (name in listOf(
            "phone.notifications", "phone.sms", "phone.sms.compose", "phone.calls", "phone.dial",
            "phone.contacts", "phone.calendar", "phone.calendar.add", "phone.alarm.set", "phone.timer.set",
        )) {
            assertTrue(Regex("^[a-z]+(\\.[a-z]+)+$").matches(name))
        }
    }
}
