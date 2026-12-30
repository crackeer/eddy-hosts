package app.eddy.browser

import app.eddy.browser.network.HostRule
import app.eddy.browser.network.addressFor
import app.eddy.browser.network.cleanHost
import app.eddy.browser.network.ipFor
import app.eddy.browser.network.isDomainPattern
import app.eddy.browser.network.isIpLiteral
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.UnknownHostException

class HostRulesTest {
    private val exact = HostRule("app.corp.example", "192.168.1.50")
    private val wildcard = HostRule("*.corp.example", "10.0.0.10")

    @Test fun exactNameWinsOverWildcard() {
        val rules = listOf(wildcard, exact)
        assertEquals("192.168.1.50", rules.ipFor("app.corp.example", 443))
        assertEquals("10.0.0.10", rules.ipFor("other.corp.example", 443))
        assertNull(rules.ipFor("corp.example", 443))
    }

    @Test fun wildcardCoversEveryDepthButNotTheApex() {
        assertEquals("10.0.0.10", listOf(wildcard).ipFor("a.b.corp.example", 80))
        assertNull(listOf(wildcard).ipFor("corp.example", 80))
        assertNull(listOf(wildcard).ipFor("notcorp.example", 80))
        assertNull(listOf(wildcard).ipFor("corp.example.evil.test", 80))
    }

    @Test fun longerSuffixWins() {
        val rules = listOf(HostRule("*.example", "1.1.1.1"), HostRule("*.corp.example", "2.2.2.2"))
        assertEquals("2.2.2.2", rules.ipFor("a.corp.example", 443))
        assertEquals("1.1.1.1", rules.ipFor("a.other.example", 443))
    }

    @Test fun portLimitsAndDisabledRulesAreSkipped() {
        val scoped = HostRule("app.corp.example", "192.168.1.50", port = 8443)
        assertEquals("192.168.1.50", listOf(scoped).ipFor("app.corp.example", 8443))
        assertNull(listOf(scoped).ipFor("app.corp.example", 443))
        assertNull(listOf(scoped.copy(enabled = false)).ipFor("app.corp.example", 8443))
        // A rule for all ports still answers on a port another rule is limited to, but the port-specific one wins there.
        val both = listOf(HostRule("app.corp.example", "192.168.1.51"), scoped)
        assertEquals("192.168.1.50", both.ipFor("app.corp.example", 8443))
        assertEquals("192.168.1.51", both.ipFor("app.corp.example", 443))
    }

    @Test fun namesAreComparedCaseAndDotInsensitively() {
        assertEquals("192.168.1.50", listOf(exact).ipFor("APP.Corp.Example.", 443))
        assertNull(listOf(exact).ipFor("", 443))
        assertEquals("10.0.0.10", listOf(HostRule("*.CORP.example.", "10.0.0.10")).ipFor("a.corp.example", 80))
    }

    @Test fun storedNamesLoseSchemePortAndSlash() {
        assertEquals("app.corp.example", cleanHost("  https://App.Corp.Example:8443/login?x=1 "))
        assertEquals("app.corp.example", cleanHost("app.corp.example."))
        assertEquals("*.corp.example", cleanHost("*.corp.example"))
    }

    @Test fun onlyDomainsAreAcceptedAsPatterns() {
        assertTrue(isDomainPattern("app.corp.example"))
        assertTrue(isDomainPattern("*.corp.example"))
        assertTrue(isDomainPattern("nas_1.home.lan"))
        // A pasted URL is accepted; the stored value is the name inside it.
        assertTrue(isDomainPattern("https://app.corp.example/login"))
        assertFalse(isDomainPattern(""))
        assertFalse(isDomainPattern("192.168.1.1"))
        assertFalse(isDomainPattern("app..corp.example"))
        assertFalse(isDomainPattern("app corp.example"))
        assertFalse(isDomainPattern("*"))
    }

    @Test fun onlyIpLiteralsAreAcceptedAsTargets() {
        assertTrue(isIpLiteral("192.168.1.50"))
        assertTrue(isIpLiteral("10.0.0.1"))
        assertTrue(isIpLiteral("::1"))
        assertTrue(isIpLiteral("fd00::1"))
        assertTrue(isIpLiteral("2001:db8::8a2e:370:7334"))
        assertFalse(isIpLiteral("256.1.1.1"))
        assertFalse(isIpLiteral("192.168.1"))
        assertFalse(isIpLiteral("corp.example"))
        assertFalse(isIpLiteral("192.168.1.1.1"))
        assertFalse(isIpLiteral(""))
    }

    // The cases below are the ones that would otherwise reach the socket layer with bad data.

    @Test fun unusableRowsAreIgnoredInsteadOfBreakingTheList() {
        val rules = listOf(
            HostRule("", "192.168.1.50"),            // no name
            HostRule("app.corp.example", "   "),      // no address
            HostRule("app.corp.example", ""),         // no address
            wildcard,
        )
        assertEquals("10.0.0.10", rules.ipFor("app.corp.example", 443))
        assertNull(listOf(HostRule("app.corp.example", " ")).ipFor("app.corp.example", 443))
    }

    @Test fun impossiblePortsBehaveLikeEveryPort() {
        // A hand-edited or restored row can carry a port that cannot exist; it must not swallow every match.
        assertEquals("192.168.1.50", listOf(HostRule("app.corp.example", "192.168.1.50", port = -1)).ipFor("app.corp.example", 443))
        assertEquals("192.168.1.50", listOf(HostRule("app.corp.example", "192.168.1.50", port = 70_000)).ipFor("app.corp.example", 443))
        assertEquals("192.168.1.50", listOf(HostRule("app.corp.example", "192.168.1.50", port = 1)).ipFor("app.corp.example", 1))
        assertNull(listOf(HostRule("app.corp.example", "192.168.1.50", port = 65535)).ipFor("app.corp.example", 443))
    }

    @Test fun blankQueriedNamesNeverMatch() {
        assertNull(listOf(exact).ipFor("", 443))
        assertNull(listOf(exact).ipFor("   ", 443))
        assertNull(listOf(HostRule("*.corp.example", "10.0.0.10")).ipFor(".corp.example", 443))
    }

    @Test fun addressesAreParsedOnceTheRuleMatches() {
        assertEquals("192.168.1.50", listOf(exact).addressFor("app.corp.example", 443)?.hostAddress)
        assertNull(listOf(exact).addressFor("other.corp.example", 443))
        // A stored value that is not an address fails loudly here instead of at connect time.
        assertThrows(UnknownHostException::class.java) { listOf(HostRule("app.corp.example", "not-an-address")).addressFor("app.corp.example", 443) }
        assertEquals("fd00:0:0:0:0:0:0:1", listOf(HostRule("v6.test", "[fd00::1]")).addressFor("v6.test", 443)?.hostAddress)
    }

    @Test fun mappingForAnotherPortLeavesThePageOnDns() {
        // This is the shape of the report: a mapping limited to 8080 must not answer a request to port 80.
        val rules = listOf(HostRule("app.corp.example", "192.168.1.50", port = 8080))
        assertNull(rules.addressFor("app.corp.example", 80))
        assertEquals("192.168.1.50", rules.addressFor("app.corp.example", 8080)?.hostAddress)
    }
}
