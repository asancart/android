package io.github.asancart.android.core.profile

import io.github.asancart.android.core.profile.ApiTarget.Kind
import io.github.asancart.android.core.profile.PairingCode.Invalid
import io.github.asancart.android.core.profile.PairingCode.Reason
import io.github.asancart.android.core.profile.PairingCode.Valid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** T4.22: a pairing code, an address and a device name as a Persian keyboard types them. */
class TypedTextTest {
    @Test
    fun `a Platform code typed in any way is the dashboard's code`() {
        val typed = listOf(
            "K7QM-2XP4",
            "k7qm-2xp4",
            " k7qm 2xp4 ",
            "K7QM2XP4",
            // Persian and Arabic-Indic digits (qa-40), an en dash, a full-width dash, a kashida.
            "k\u06F7qm-\u06F2xp\u06F4",
            "K\u0667QM\u2013\u0662XP\u0664",
            "K7QM\uFF0D2XP4",
            "K7QM\u06402XP4",
            // Copied out of a right-to-left page, with its direction marks, and a no-break space.
            "\u2066K7QM-2XP4\u2069",
            "\u200EK7QM\u00A02XP4\u200F",
            "K7QM-2XP4\n",
        )
        for (t in typed) assertEquals(Valid("K7QM-2XP4"), PairingCode.parse(t, Kind.PLATFORM), t.map { "%04x".format(it.code) }.toString())
        assertEquals(Valid("2345-6789"), PairingCode.parse("\u06F2\u06F3\u06F4\u06F5-\u06F6\u06F7\u06F8\u06F9", Kind.PLATFORM))
        assertEquals(Valid("2345-6789"), PairingCode.parse("\u0662\u0663\u0664\u0665\u0666\u0667\u0668\u0669", Kind.PLATFORM))
    }

    @Test
    fun `a Platform code that can't be one is told before it is sent`() {
        for (t in listOf("", "  ", "\u200E", "-", " - ")) assertEquals(Invalid(Reason.BLANK), PairingCode.parse(t, Kind.PLATFORM))
        for (t in listOf("K7QM-2XP", "K7QM-2XP45", "K")) assertEquals(Invalid(Reason.LENGTH), PairingCode.parse(t, Kind.PLATFORM))
        // Typed with the Persian layout on.
        for (t in listOf("ن۷ضئ-۲طحش", "K7QM_2XP4", "K7QM-2XPé")) assertEquals(Invalid(Reason.CHARACTERS), PairingCode.parse(t, Kind.PLATFORM))
    }

    @Test
    fun `another service's code keeps its own form (DEC-010)`() {
        assertEquals(Valid("ab12-CD34-ef"), PairingCode.parse(" ab\u06F1\u06F2-CD34-ef ", Kind.CUSTOM))
        assertEquals(Valid("x"), PairingCode.parse("x", Kind.CUSTOM))
        assertEquals(Invalid(Reason.BLANK), PairingCode.parse(" ", Kind.CUSTOM))
    }

    @Test
    fun `a code never prints`() {
        assertFalse("K7QM" in PairingCode.parse("K7QM-2XP4", Kind.PLATFORM).toString())
    }

    @Test
    fun `an address typed with Persian digits or copied with direction marks`() {
        assertEquals(TargetUrl.Valid("https://pay.example.com:8443/api"), TargetUrl.parse("\u200Ehttps://pay.example.com:\u06F8\u06F4\u06F4\u06F3/api/ ", allowHttp = false))
    }

    @Test
    fun `a device name the target takes (REQ-DEV-001, REQ-DAPI-016)`() {
        assertEquals("گوشی صندوق", DeviceName.clean("  گوشی صندوق\n"))
        // ZWNJ stays, a bidi override and a control character don't.
        assertEquals("گوشی‌ام a b", DeviceName.clean("گوشی‌ام \u202Ea\tb\u202C"))
        assertEquals(100, DeviceName.clean("آ".repeat(150))!!.length)
        // Counted in characters, never cut inside one.
        assertEquals("a" + "\uD83D\uDCF1".repeat(99), DeviceName.clean("a" + "\uD83D\uDCF1".repeat(120)))
        for (t in listOf("", "   ", "123", "\u06F1\u06F2", "\u200F", "---")) assertNull(DeviceName.clean(t), t)
    }

    @Test
    fun `the name offered is the phone's model and its own tag (REQ-APP-023)`() {
        assertEquals("SM-A546E K7QM", DeviceName.default("SM-A546E", "K7QM"))
        assertEquals("Android 2201 K7QM", DeviceName.default("2201", "K7QM"))
        assertEquals("Android K7QM", DeviceName.default(null, "K7QM"))
        val long = DeviceName.default("m".repeat(200), "K7QM")
        assertTrue(long.length == DeviceName.MAX && long.endsWith(" K7QM"), "the tag is never cut off")
        val tags = List(200) { DeviceName.newTag() }
        assertTrue(tags.all { t -> t.length == 4 && t.none { it in "0O1IBS852GZ" } })
        assertTrue(tags.toSet().size > 190, "two phones of one model differ (T4.56)")
    }
}
