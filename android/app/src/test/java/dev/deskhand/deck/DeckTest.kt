package dev.deskhand.deck

import dev.deskhand.core.J
import dev.deskhand.hid.HidDescriptor
import dev.deskhand.hid.KeyMap
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class DeckTest {
    @Before fun reset() = TapGate.reset()

    @Test fun tapGateOnlyIssuesTokensForFreshRealTouches() {
        assertNull("no touch yet", TapGate.take(10_000, screenBusy = false))
        TapGate.recordTouchUp(10_000)
        assertNull("busy screen", TapGate.take(10_100, screenBusy = true))
        val tap = TapGate.take(10_100, screenBusy = false)
        assertNotNull(tap)
        assertNull("one token per touch", TapGate.take(10_200, screenBusy = false))
        assertTrue(tap!!.consume(10_300))
        assertFalse("single use", tap.consume(10_310))

        TapGate.recordTouchUp(20_000)
        assertNull("too late", TapGate.take(20_000 + TapGate.WINDOW_MS + 1, screenBusy = false))

        TapGate.recordInjected(29_900)
        TapGate.recordTouchUp(30_000)
        assertNull("an injected gesture just happened", TapGate.take(30_050, screenBusy = false))

        TapGate.recordTouchUp(40_000)
        val late = TapGate.take(40_100, false)!!
        assertFalse("stale tokens can't be spent later", late.consume(40_000 + TapGate.WINDOW_MS + 500))
    }

    @Test fun laptopOutputNeedsAFreshTap() = runBlocking {
        var now = 50_000L
        val hub = LaptopHub(uptime = { now })
        TapGate.recordTouchUp(50_000)
        val tap = TapGate.take(50_010, false)!!
        now = 50_000 + 5_000
        assertEquals("deck actions need a fresh tap on the dock", hub.send(DeckAction.Keys("cmd+t"), tap).message)
    }

    @Test fun keyMapUsLayout() {
        assertEquals(KeyMap.Stroke(0, 0x04), KeyMap.forChar('a'))
        assertEquals(KeyMap.Stroke(KeyMap.SHIFT, 0x04), KeyMap.forChar('A'))
        assertEquals(KeyMap.Stroke(0, 0x27), KeyMap.forChar('0'))
        assertEquals(KeyMap.Stroke(KeyMap.SHIFT, 0x1E), KeyMap.forChar('!'))
        assertEquals(KeyMap.Stroke(KeyMap.SHIFT, 0x27), KeyMap.forChar(')'))
        assertEquals(KeyMap.Stroke(KeyMap.SHIFT, 0x1F), KeyMap.forChar('@'))
        assertEquals(KeyMap.Stroke(0, 0x38), KeyMap.forChar('/'))
        assertEquals(KeyMap.Stroke(KeyMap.SHIFT, 0x38), KeyMap.forChar('?'))
        assertEquals(KeyMap.Stroke(KeyMap.SHIFT, 0x34), KeyMap.forChar('"'))
        assertEquals(KeyMap.Stroke(0, 0x28), KeyMap.forChar('\n'))
        assertNull(KeyMap.forChar('é'))
        // every printable ASCII character can be typed
        (32..126).map { it.toChar() }.forEach { assertNotNull("char '$it'", KeyMap.forChar(it)) }

        assertEquals(KeyMap.Stroke(KeyMap.GUI or KeyMap.SHIFT, 0x10), KeyMap.parseCombo("cmd+shift+m"))
        assertEquals(KeyMap.Stroke(KeyMap.CTRL or KeyMap.SHIFT, 0x10), KeyMap.parseCombo("Ctrl + Shift + M"))
        assertEquals(KeyMap.Stroke(KeyMap.ALT, 0x04), KeyMap.parseCombo("alt+a"))
        assertEquals(KeyMap.Stroke(0, 0x3E), KeyMap.parseCombo("f5"))
        assertEquals(KeyMap.Stroke(0, 0x68), KeyMap.parseCombo("f13"))
        assertEquals(KeyMap.Stroke(KeyMap.CTRL, 0x35), KeyMap.parseCombo("ctrl+`"))
        assertEquals(KeyMap.Stroke(KeyMap.CTRL or KeyMap.ALT, 0x4C), KeyMap.parseCombo("ctrl+alt+delete"))
        listOf("cmd+a+b", "hyper+x", "").forEach { bad ->
            try { KeyMap.parseCombo(bad); throw AssertionError("accepted $bad") } catch (e: IllegalArgumentException) { }
        }
    }

    @Test fun hidDescriptorAndReports() {
        val d = HidDescriptor.REPORT_MAP
        assertEquals(0x05.toByte(), d[0])
        assertEquals(0xC0.toByte(), d.last())
        assertEquals(2, d.count { it == 0xC0.toByte() })
        // report ids 1 and 2 are declared
        val s = d.joinToString(",") { (it.toInt() and 0xFF).toString(16) }
        assertTrue(s.contains("85,1"))
        assertTrue(s.contains("85,2"))
        assertArrayEquals(byteArrayOf(0x0A, 0, 0x10, 0, 0, 0, 0, 0), HidDescriptor.keyboardReport(KeyMap.GUI or KeyMap.SHIFT, listOf(0x10)))
        assertArrayEquals(byteArrayOf(0xCD.toByte(), 0), HidDescriptor.consumerReport(KeyMap.MEDIA["play_pause"]!!))
        assertEquals(DeckAction.MEDIA_KEYS, KeyMap.MEDIA.keys)
    }

    @Test fun defaultLayoutIsValidAndButtonsResolve() {
        val f = listOf("src/main/assets/dock/default-layout.json", "android/app/src/main/assets/dock/default-layout.json").map { File(it) }.first { it.isFile }
        val o = J.parseObject(f.readText())
        assertEquals(emptyList<String>(), DockLayout.validate(o))
        val l = DockLayout(o)
        assertEquals("settings-battery", l.runSkillOf("w:2"))
        assertEquals("work", l.button("k:0")!!.target)
        assertEquals(DeckAction.Keys("ctrl+shift+m"), l.button("k:0")!!.action)
        assertEquals(DeckAction.Keys("cmd+shift+p"), l.button("d:0:0")!!.action)
        assertNull(l.button("k:99"))
        assertNull(l.button("x:1"))
        assertNull(l.button("d:zz:1"))
    }

    @Test fun layoutValidationRejectsBadDecks() {
        val bad = J.parseObject(
            """{"widgets":[{"type":"value"},{"type":"button","label":"x"},{"type":"gauge"}],
               "workDeck":{"buttons":[{"label":"open","action":{"type":"url","url":"https://x"}}]}}""",
        )
        val p = DockLayout.validate(bad).joinToString("\n")
        assertTrue(p, p.contains("needs skill and output"))
        assertTrue(p, p.contains("exactly one of run or action"))
        assertTrue(p, p.contains("type must be one of"))
        assertTrue(p, p.contains("work deck can only send keys"))
    }
}
