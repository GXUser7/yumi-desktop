package com.mydrop.vpn.core.parse

import com.mydrop.vpn.core.model.ProviderDns
import com.mydrop.vpn.core.model.ProviderProfile
import com.mydrop.vpn.core.model.ProviderRouting
import com.mydrop.vpn.core.model.ProviderRule
import com.mydrop.vpn.core.model.ProviderTarget
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.xray.XrayConfigFactory
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Reads the routing and DNS out of the Xray documents a provider hands out; see [ProviderProfile].
 *
 * Conservative on purpose. A rule this side cannot carry exactly is left out and counted, never
 * loosened into something that fits, because the loosened version is a rule the provider did not
 * write and the user cannot see.
 */
object ProviderProfileParser {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Encoding used only to derive a profile's key; field order is the data class's own. */
    private val keyJson = Json { encodeDefaults = true }

    internal val CARRIED_CONDITIONS =
        setOf("domain", "ip", "port", "sourcePort", "network", "protocol", "source", "sourceIP")

    /** Keys that are not conditions at all, and are rebuilt by the factory. */
    private val STRUCTURAL_KEYS = setOf("type", "ruleTag", "outboundTag", "balancerTag")

    /** What a resolver object may keep; the rest is the provider's tuning of features this side does not set. */
    private val CARRIED_DNS_KEYS = setOf("address", "port", "domains", "expectIPs", "skipFallback")

    private val UNUSABLE_RESOLVERS = setOf("localhost", "fakedns")

    private val QUERY_STRATEGIES = setOf("UseIP", "UseIPv4", "UseIPv6")

    fun parse(body: String): Map<String, ProviderProfile>? {
        val root = runCatching { json.parseToJsonElement(body.trim()) }.getOrNull() ?: return null
        val documents = when (root) {
            is JsonArray -> root.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(root)
            else -> return null
        }.filter { it["outbounds"] is JsonArray }
        if (documents.isEmpty()) return null

        val byName = LinkedHashMap<String, ProviderProfile>()
        for (document in documents) {
            val name = document.str("remarks")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            if (name in byName) continue
            val profile = profileOf(document)
            if (!profile.isEmpty) byName[name] = profile
        }
        return byName
    }

    /** One document's profile; see [ProviderRule] for what is carried and what is left out. */
    fun profileOf(document: JsonObject): ProviderProfile {
        val roles = rolesOf(document)
        val routing = document["routing"] as? JsonObject
        val written = (routing?.get("rules") as? JsonArray).orEmpty()
        val rules = written.mapNotNull { element -> (element as? JsonObject)?.let { translate(it, roles) } }
        return ProviderProfile(
            rules = rules,
            dns = dnsOf(document),
            skippedRules = written.size - rules.size,
        )
    }

    fun routingFor(nodes: List<ProxyNode>, byName: Map<String, ProviderProfile>): ProviderRouting {
        val keyed = byName.mapValues { (_, profile) -> keyOf(profile) to profile }
        val byNode = nodes.mapNotNull { node ->
            keyed[node.name.trim()]?.let { (key, _) -> node.id to key }
        }.toMap()
        val used = byNode.values.toSet()
        val profiles = keyed.values.filter { (key, _) -> key in used }.toMap()
        return ProviderRouting(profiles = profiles, byNode = byNode)
    }

    /** Stable for equal content, so a refresh that changes nothing rewrites nothing. */
    internal fun keyOf(profile: ProviderProfile): String {
        val encoded = keyJson.encodeToString(ProviderProfile.serializer(), profile)
        val digest = MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray())
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun rolesOf(document: JsonObject): Map<String, ProviderTarget?> {
        val roles = HashMap<String, ProviderTarget?>()
        (document["outbounds"] as? JsonArray).orEmpty().forEach { element ->
            val outbound = element as? JsonObject ?: return@forEach
            val tag = outbound.str("tag") ?: return@forEach
            roles[tag] = when (outbound.str("protocol")?.lowercase()) {
                "freedom" -> if (isPlainFreedom(outbound)) ProviderTarget.Direct else null
                "blackhole" -> ProviderTarget.Block
                "dns", "loopback" -> null
                null -> null
                else -> ProviderTarget.Proxy
            }
        }
        val routing = document["routing"] as? JsonObject
        (routing?.get("balancers") as? JsonArray).orEmpty().forEach { element ->
            (element as? JsonObject)?.str("tag")?.let { roles[it] = ProviderTarget.Proxy }
        }
        return roles
    }

    private fun isPlainFreedom(outbound: JsonObject): Boolean {
        val settings = outbound["settings"] as? JsonObject ?: return true
        return settings.keys.all { it == "domainStrategy" }
    }

    private val LIST_CONDITIONS = setOf("domain", "ip", "source", "sourceIP", "protocol")

    private fun translate(rule: JsonObject, roles: Map<String, ProviderTarget?>): ProviderRule? {
        val tag = rule.str("balancerTag") ?: rule.str("outboundTag") ?: return null
        val target = roles[tag] ?: return null
        if (rule.keys.any { it !in CARRIED_CONDITIONS && it !in STRUCTURAL_KEYS }) return null
        val rawMatch = LinkedHashMap<String, JsonElement>()
        for ((key, value) in rule) {
            if (key !in CARRIED_CONDITIONS) continue
            if (key in LIST_CONDITIONS) {
                val entries = stringEntriesOf(value).map(String::trim).filter(String::isNotEmpty)
                if (entries.isEmpty()) return null
                rawMatch[key] = JsonArray(entries.map(::JsonPrimitive))
            } else {
                rawMatch[key] = value
            }
        }
        val match = JsonObject(rawMatch)
        if (match.isEmpty() || isCatchAllMatch(match)) return null
        return ProviderRule(match = match, target = target)
    }

    /**
     * True when [match] selects all ordinary traffic rather than narrowing by host, IP range,
     * protocol, or specific port (e.g. `{"network":"tcp,udp"}`, `{"port":"0-65535"}`, or
     * `{"ip":["0.0.0.0/0","::/0"]}`). Carrying a provider's terminal catch-all rule ahead of
     * client routing rules shadows ad-blocking, geo bypasses, per-app split tunneling, and the
     * client's own fallback outbound.
     */
    internal fun isCatchAllMatch(match: JsonObject): Boolean {
        if (match.isEmpty()) return true
        return match.entries.none { (key, value) -> isNarrowingCondition(key, value) }
    }

    private fun isNarrowingCondition(key: String, value: JsonElement): Boolean = when (key) {
        "network" -> !coversAllNetworks(value)
        "port", "sourcePort" -> !coversAllPorts(value)
        "ip", "source", "sourceIP" -> !coversAllIpv4Traffic(value)
        "domain", "protocol" -> stringEntriesOf(value).isNotEmpty()
        "attrs" -> (value as? JsonObject)?.isNotEmpty() == true
        else -> true
    }

    private fun coversAllNetworks(value: JsonElement): Boolean {
        val tokens = stringEntriesOf(value)
            .flatMap { it.split(',') }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        return "tcp" in tokens && "udp" in tokens
    }

    private fun coversAllPorts(value: JsonElement): Boolean {
        val entries = stringEntriesOf(value)
            .flatMap { it.split(',') }
            .map { it.replace(" ", "").trim() }
            .filter { it.isNotEmpty() }
        return entries.isNotEmpty() && entries.any { it == "0-65535" || it == "1-65535" }
    }

    private fun coversAllIpv4Traffic(value: JsonElement): Boolean {
        val entries = stringEntriesOf(value).map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        return entries.isEmpty() || "0.0.0.0/0" in entries
    }

    private fun stringEntriesOf(value: JsonElement): List<String> = when (value) {
        is JsonPrimitive -> value.contentOrNullSafe()?.let(::listOf).orEmpty()
        is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNullSafe() }
        else -> emptyList()
    }

    private fun dnsOf(document: JsonObject): ProviderDns? {
        val dns = document["dns"] as? JsonObject ?: return null
        val servers = (dns["servers"] as? JsonArray).orEmpty().mapNotNull(::carriedServer)
        if (servers.isEmpty()) return null
        return ProviderDns(
            servers = servers,
            queryStrategy = dns.str("queryStrategy")?.takeIf { it in QUERY_STRATEGIES },
        )
    }

    private fun carriedServer(element: JsonElement): JsonElement? = when (element) {
        is JsonPrimitive -> element.contentOrNullSafe()?.let(::usableResolver)?.let { JsonPrimitive(it) }
        is JsonObject -> {
            val address = element.str("address")?.let(::usableResolver)
            if (address == null) {
                null
            } else {
                JsonObject(
                    element.filterKeys { it in CARRIED_DNS_KEYS } + ("address" to JsonPrimitive(address)),
                )
            }
        }
        else -> null
    }

    private fun usableResolver(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.lowercase() in UNUSABLE_RESOLVERS) return null
        val scheme = trimmed.substringBefore("://", "").lowercase()
        if (scheme.endsWith("+local")) return null
        return XrayConfigFactory.xrayResolver(trimmed)
    }

    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNullSafe()

    private fun JsonPrimitive.contentOrNullSafe(): String? =
        runCatching { content.takeIf { it.isNotEmpty() && it != "null" } }.getOrNull()
}
