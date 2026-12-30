package app.eddy.browser

import app.eddy.browser.browser.HandoffWindow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffWindowTest {
    @Test fun aFreshWindowRemembersNothing() {
        assertFalse(HandoffWindow(2_000).isRepeat("http://a.test/", 1_000))
    }

    @Test fun theSameUrlInsideTheWindowIsARepeat() {
        val window = HandoffWindow(2_000)
        window.record("http://a.test/", 1_000)
        assertTrue(window.isRepeat("http://a.test/", 1_001))
        assertTrue(window.isRepeat("http://a.test/", 2_999))
    }

    @Test fun anotherUrlIsNeverARepeat() {
        val window = HandoffWindow(2_000)
        window.record("http://a.test/", 1_000)
        assertFalse(window.isRepeat("http://b.test/", 1_001))
        assertFalse(window.isRepeat("http://a.test/x", 1_001))
    }

    @Test fun theWindowExpiresSoALaterTapOpensTheAppAgain() {
        val window = HandoffWindow(2_000)
        window.record("http://a.test/", 1_000)
        assertFalse(window.isRepeat("http://a.test/", 3_000))
        assertFalse(window.isRepeat("http://a.test/", 10_000))
    }

    @Test fun recordingAgainMovesTheWindow() {
        val window = HandoffWindow(2_000)
        window.record("http://a.test/", 1_000)
        window.record("http://b.test/", 2_000)
        assertFalse(window.isRepeat("http://a.test/", 2_100))
        assertTrue(window.isRepeat("http://b.test/", 2_100))
    }

    @Test fun aClockThatJumpedBackwardsStillCountsAsARepeat() {
        val window = HandoffWindow(2_000)
        window.record("http://a.test/", 5_000)
        assertTrue(window.isRepeat("http://a.test/", 4_000))
    }
}
