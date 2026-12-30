package app.eddy.browser.network

import java.net.InetAddress

/** One mapping read out of a hosts file: an address and the domain it answers for. */
data class HostsCandidate(val host: String, val ip: String)

/** Why a line, or one name on a line, was left out. Kept free of Android types so the parser is testable. */
enum class HostsProblem { INVALID_ADDRESS, NO_DOMAIN, INVALID_DOMAIN, DUPLICATE_DOMAIN }

/** A line the import cannot use, with the text the user wrote so the preview can point at it. */
data class HostsIssue(val line: Int, val text: String, val problem: HostsProblem, val domain: String = "")

/**
 * The mappings [text] describes, in file order, plus everything that was skipped.
 *
 * The format is the one /etc/hosts uses: an address, one or more domains, and `#` starts a comment that runs to
 * the end of the line. Blank lines are ignored. A domain listed twice keeps the last definition, the way a later
 * line wins in a file the user is editing, and the earlier line is reported.
 */
data class HostsParse(val entries: List<HostsCandidate>, val issues: List<HostsIssue>) {
    val domains: Set<String> get() = entries.mapTo(LinkedHashSet()) { it.host }
}

/** Reads a pasted hosts file. Never throws: anything unusable becomes a [HostsIssue]. */
fun parseHostsFile(text: String): HostsParse {
    val entries = LinkedHashMap<String, HostsCandidate>()
    val issues = mutableListOf<HostsIssue>()
    text.lineSequence().forEachIndexed { index, raw ->
        val line = index + 1
        val shown = raw.trim().take(80)
        // A comment starts anywhere on the line, so stripping it also handles trailing comments.
        val content = raw.substringBefore('#').trim()
        if (content.isEmpty()) return@forEachIndexed
        val tokens = content.split(' ', '\t', '\u000B', '\u000C', '\r').filter { it.isNotEmpty() }
        val address = tokens.first().removeSurrounding("[", "]")
        if (!isIpLiteral(address)) {
            issues += HostsIssue(line, shown, HostsProblem.INVALID_ADDRESS)
            return@forEachIndexed
        }
        if (tokens.size == 1) {
            issues += HostsIssue(line, shown, HostsProblem.NO_DOMAIN)
            return@forEachIndexed
        }
        for (token in tokens.drop(1)) {
            // A hosts file has no ports or paths; say so instead of quietly trimming them away.
            if (token.any { it == ':' || it == '/' || it == '\\' } || !isDomainPattern(token)) {
                issues += HostsIssue(line, shown, HostsProblem.INVALID_DOMAIN, token)
                continue
            }
            val host = cleanHost(token)
            if (entries.put(host, HostsCandidate(host, address)) != null) {
                issues += HostsIssue(line, shown, HostsProblem.DUPLICATE_DOMAIN, host)
            }
        }
    }
    return HostsParse(entries.values.toList(), issues)
}

/** The address of a parsed entry, ready for the resolver; separated out so a bad row cannot reach the database. */
fun List<HostsCandidate>.asRules(): List<HostRule> = mapNotNull { candidate ->
    val address = candidate.ip.trim().removeSurrounding("[", "]")
    val host = cleanHost(candidate.host)
    if (host.isEmpty() || !isIpLiteral(address)) return@mapNotNull null
    HostRule(host, InetAddress.getByName(address).hostAddress, 0, true)
}
