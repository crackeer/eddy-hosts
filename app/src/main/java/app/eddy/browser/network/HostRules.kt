package app.eddy.browser.network

import java.net.InetAddress

/**
 * One saved host mapping, the equivalent of a line in /etc/hosts. Kept free of Android types so the matching
 * and validation rules can be exercised from plain JVM tests.
 *
 * [port] limits a mapping to connections to that port and 0 means every port. A [host] that starts with "*."
 * covers every subdomain, the way "*.corp.example" behaves in a DNS zone file.
 */
data class HostRule(val host: String, val ip: String, val port: Int = 0, val enabled: Boolean = true)

/**
 * The enabled rule that answers [host]:[port], or null to let DNS answer.
 *
 * The most specific rule wins: a longer name beats a shorter one, an exact name beats a wildcard of the same
 * length, and a rule for this port beats a rule for all ports. So "app.corp.example" wins over "*.corp.example",
 * and "*.corp.example" wins over "*.example".
 */
fun List<HostRule>.ruleFor(host: String, port: Int): HostRule? {
    val name = cleanHost(host)
    if (name.isEmpty()) return null
    var best: HostRule? = null
    var bestRank = -1
    for (rule in this) {
        if (!rule.enabled) continue
        // A rule for one port is ignored everywhere else; 0, or a port that cannot exist, means "all ports".
        if (rule.port in 1..65535 && rule.port != port) continue
        val pattern = cleanHost(rule.host)
        if (pattern.isEmpty() || rule.ip.isBlank()) continue
        val exact = !pattern.startsWith("*.")
        val matches = if (exact) name == pattern else {
            val suffix = pattern.substring(1) // ".corp.example", so the apex itself does not match
            name.length > suffix.length && name.endsWith(suffix)
        }
        if (!matches) continue
        val rank = pattern.length * 4 + (if (exact) 2 else 0) + (if (rule.port != 0) 1 else 0)
        if (rank > bestRank) {
            bestRank = rank
            best = rule
        }
    }
    return best
}

/** The address [host] must be dialled at for [port], or null to let DNS answer. */
fun List<HostRule>.ipFor(host: String, port: Int): String? = ruleFor(host, port)?.ip

/** [ipFor] with the address already parsed, so a mapping that is not an address fails here, not mid-connection. */
fun List<HostRule>.addressFor(host: String, port: Int): InetAddress? {
    val mapped = ipFor(host, port)?.trim()?.removeSurrounding("[", "]") ?: return null
    return InetAddress.getByName(mapped)
}

/** Lowercase, no scheme, no port, no trailing dot: what a mapping is stored as and what it is compared by. */
fun cleanHost(text: String): String {
    val value = text.trim().lowercase().let { it.substringAfter("://", it) }
    return value.substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
        .removeSurrounding("[", "]")
        .substringBefore(':')
        .trim()
        .trimEnd('.')
}

/** True when [text] can be stored as a domain: a name, optionally prefixed with "*.", never an address. */
fun isDomainPattern(text: String): Boolean {
    val name = cleanHost(text)
    val bare = name.removePrefix("*.")
    if (bare.isEmpty() || bare.length > 253) return false
    // All digits and dots would be an address, which belongs in the IP field.
    if (bare.all { it.isDigit() || it == '.' }) return false
    return bare.split('.').all { label ->
        label.isNotEmpty() && label.length <= 63 && label.all { it.isLetterOrDigit() || it == '-' || it == '_' }
    }
}

/** True for an IPv4 or IPv6 literal. Host names are refused: saving one would need a DNS lookup first. */
fun isIpLiteral(text: String): Boolean {
    val value = text.trim().removeSurrounding("[", "]")
    if (value.isEmpty()) return false
    // InetAddress parses a value with a colon as a literal, so this never asks a DNS server.
    if (':' in value) return runCatching { InetAddress.getByName(value) }.isSuccess
    val parts = value.split('.')
    return parts.size == 4 && parts.all { part ->
        part.isNotEmpty() && part.length <= 3 && part.all(Char::isDigit) && part.toInt() <= 255
    }
}
