package app.eddy.browser

import app.eddy.browser.network.HostsProblem
import app.eddy.browser.network.asRules
import app.eddy.browser.network.ipFor
import app.eddy.browser.network.parseHostsFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostsFileTest {
    @Test fun anEmptyFileHasNoEntriesAndNoProblems() {
        for (text in listOf("", "   ", "\n\n\n", "# only a comment\n", "\r\n")) {
            val parsed = parseHostsFile(text)
            assertEquals(emptyList<Any>(), parsed.entries)
            assertEquals(emptyList<Any>(), parsed.issues)
        }
    }

    @Test fun commentsBlankLinesAndExtraWhitespaceAreIgnored() {
        val text = """
            # lab network
            
              192.168.1.50    app.corp.example     # the app server
            	10.0.0.9	api.corp.example	nas.corp.example
            #10.0.0.10 hidden.corp.example
        """.trimIndent()
        val parsed = parseHostsFile(text)
        assertEquals(listOf("app.corp.example", "api.corp.example", "nas.corp.example"), parsed.entries.map { it.host })
        assertEquals(listOf("192.168.1.50", "10.0.0.9", "10.0.0.9"), parsed.entries.map { it.ip })
        assertEquals(emptyList<Any>(), parsed.issues)
    }

    @Test fun oneLineWithSeveralDomainsBecomesOneEntryEach() {
        val parsed = parseHostsFile("192.168.1.50 a.corp.example b.corp.example c.corp.example")
        assertEquals(3, parsed.entries.size)
        assertTrue(parsed.entries.all { it.ip == "192.168.1.50" })
        assertEquals(setOf("a.corp.example", "b.corp.example", "c.corp.example"), parsed.domains)
    }

    @Test fun ipv4AndIpv6AreBothAccepted() {
        val text = """
            192.168.1.50 v4.corp.example
            fd00::1 v6.corp.example
            ::1 loop.corp.example
            [2001:db8::8a2e:370:7334] long.corp.example
        """.trimIndent()
        val parsed = parseHostsFile(text)
        assertEquals(4, parsed.entries.size)
        assertEquals(listOf("192.168.1.50", "fd00::1", "::1", "2001:db8::8a2e:370:7334"), parsed.entries.map { it.ip })
        assertEquals(emptyList<Any>(), parsed.issues)
        // Parsed once for storage, so a bad address cannot reach the database.
        assertEquals("fd00:0:0:0:0:0:0:1", parsed.entries.asRules().first { it.host == "v6.corp.example" }.ip)
        assertTrue(parsed.entries.asRules().all { it.port == 0 && it.enabled })
    }

    @Test fun aBadAddressSkipsTheWholeLine() {
        val text = """
            192.168.1.300 app.corp.example
            10.0.0.1.5     bad.corp.example
            not-an-ip      worse.corp.example
            192.168.1.50   good.corp.example
        """.trimIndent()
        val parsed = parseHostsFile(text)
        assertEquals(listOf("good.corp.example"), parsed.entries.map { it.host })
        assertEquals(3, parsed.issues.size)
        assertTrue(parsed.issues.all { it.problem == HostsProblem.INVALID_ADDRESS })
        assertEquals(listOf(1, 2, 3), parsed.issues.map { it.line })
    }

    @Test fun aLineWithOnlyAnAddressIsReported() {
        val parsed = parseHostsFile("192.168.1.50\n192.168.1.51   # trailing comment")
        assertEquals(emptyList<Any>(), parsed.entries)
        assertEquals(listOf(HostsProblem.NO_DOMAIN, HostsProblem.NO_DOMAIN), parsed.issues.map { it.problem })
    }

    @Test fun aBadDomainSkipsOnlyThatName() {
        val text = "192.168.1.50 good.corp.example bad..corp.example app:8080 http://x/y"
        val parsed = parseHostsFile(text)
        assertEquals(listOf("good.corp.example"), parsed.entries.map { it.host })
        assertEquals(listOf("bad..corp.example", "app:8080", "http://x/y"), parsed.issues.map { it.domain })
        assertTrue(parsed.issues.all { it.problem == HostsProblem.INVALID_DOMAIN })
    }

    @Test fun aDomainListedTwiceKeepsTheLastLineAndSaysSo() {
        val text = """
            10.0.0.1 db.corp.example
            10.0.0.2 DB.Corp.Example.
        """.trimIndent()
        val parsed = parseHostsFile(text)
        assertEquals(1, parsed.entries.size)
        assertEquals("10.0.0.2", parsed.entries.single().ip)
        assertEquals(HostsProblem.DUPLICATE_DOMAIN, parsed.issues.single().problem)
        assertEquals("db.corp.example", parsed.issues.single().domain)
        assertEquals(2, parsed.issues.single().line)
    }

    @Test fun namesAreNormalisedTheWayTheResolverComparesThem() {
        val parsed = parseHostsFile("192.168.1.50  App.Corp.Example.  ")
        assertEquals("app.corp.example", parsed.entries.single().host)
        assertEquals(setOf("app.corp.example"), parsed.domains)
    }

    @Test fun aLongLineIsKeptShortInThePreview() {
        val parsed = parseHostsFile("999.1.1.1 " + "a".repeat(200))
        assertEquals(80, parsed.issues.single().text.length)
    }

    @Test fun rulesFromAParseAreUsableByTheResolver() {
        val parsed = parseHostsFile("10.0.0.1 app.corp.example\n10.0.0.2 *.corp.example")
        val rules = parsed.entries.asRules()
        assertEquals(2, rules.size)
        assertEquals("10.0.0.1", rules.ipFor("app.corp.example", 443))
        assertEquals("10.0.0.2", rules.ipFor("other.corp.example", 443))
        assertNull(rules.ipFor("corp.example", 443))
    }
}
