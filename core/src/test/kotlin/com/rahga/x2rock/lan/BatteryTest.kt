package com.rahga.x2rock.lan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A portable's battery off its `/status/batterystatus` page. */
class BatteryTest {

    /** Kitchen's, 2026-10-10: a speaker on mains answers 200 with an empty document. */
    @Test fun `a speaker on mains has no battery`() {
        assertNull(parseBattery(com.rahga.x2rock.lan.FakePlayer.fixtureText("status.batterystatus.none.xml")))
    }

    /** A tester's Move 1 on its pack, firmware 27.3 (issue #2, 2026-11-06), verbatim. */
    @Test fun `a portable on its pack is read, and not charging`() {
        val battery = parseBattery(com.rahga.x2rock.lan.FakePlayer.fixtureText("status.batterystatus.move1.xml"))!!
        assertEquals(Battery(level = 85, health = "GREEN", temperature = "NORMAL", powerSource = "BATTERY"), battery)
        assertEquals(false, battery.charging)
    }

    /**
     * **Not a capture**: x2rock's example of a portable on its charger, the one case no reply has shown
     * yet (PUNCH P-16). It pins that any source but `BATTERY` reads as charging; replace it with one.
     */
    @Test fun `a portable on its charger reads as charging`() {
        val body = """<?xml version="1.0" ?><ZPSupportInfo><LocalBatteryStatus>
            <Data name="Health">GREEN</Data><Data name="Level">83</Data>
            <Data name="Temperature">NORMAL</Data><Data name="PowerSource">SONOS_CHARGING_RING</Data>
            </LocalBatteryStatus></ZPSupportInfo>"""
        assertEquals(true, parseBattery(body)!!.charging)
    }
}
