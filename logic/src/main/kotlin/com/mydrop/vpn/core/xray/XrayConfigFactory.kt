package com.mydrop.vpn.core.xray

import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.CustomRules
import com.mydrop.vpn.core.model.FragmentMode
import com.mydrop.vpn.core.model.FragmentOptions
import com.mydrop.vpn.core.model.FragmentScope
import com.mydrop.vpn.core.model.LogLevel
import com.mydrop.vpn.core.model.ProbeEndpoint
import com.mydrop.vpn.core.model.ProviderProfile
import com.mydrop.vpn.core.model.ProviderRule
import com.mydrop.vpn.core.model.ProviderTarget
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.dialed
import com.mydrop.vpn.core.model.identified
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.RoutingMode
import com.mydrop.vpn.core.model.TlsOptions
import com.mydrop.vpn.core.model.TransportOptions
import com.mydrop.vpn.core.parse.ProviderProfileParser
import com.mydrop.vpn.core.net.extractAuthorityHost
import com.mydrop.vpn.core.net.isForbiddenDnsHost
import com.mydrop.vpn.core.net.isNumericAddress
import java.math.BigInteger
import java.net.InetAddress
import java.util.Base64
import com.mydrop.vpn.core.net.splitHostPort
import com.mydrop.vpn.core.parse.decodeBase64Bytes
import com.mydrop.vpn.core.parse.normalizeRealityKey
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Turns the user's servers into a document Xray-core will accept.
 *
 * The counterpart to `SingBoxConfigFactory`, and deliberately not a translation of it. The two
 * cores disagree about more than field names, and the differences that matter are the ones that do
 * not fail loudly:
 *
 *  - **The tunnel is not described here.** sing-box is told its addresses, routes and per-app rules
 *    and asks the platform to open a matching interface. Xray is handed a descriptor and asks
 *    nothing, so addresses, routes, DNS servers and split tunnelling all move to
 *    `VpnService.Builder` on the Kotlin side, and the only thing left in this document is the MTU.
 *
 *  - **`autoOutboundsInterface` is never set,** and that is load-bearing rather than an omission.
 *    Setting it makes the TUN inbound register a second dialer controller which binds every socket
 *    with `SO_BINDTODEVICE` (`proxy/tun/handler.go`) — a call that needs `CAP_NET_RAW`, which an
 *    unprivileged Android app does not have. Left empty the whole block is skipped, and outbound
 *    sockets are protected by the controller the binding installs instead, which is what
 *    `VpnService.protect` is for.
 *
 *  - **`encryption` is mandatory on every VLESS user** (`infra/conf/vless.go`). sing-box has no
 *    such field at all, so a document ported field-for-field is rejected outright.
 *
 *  - **Every field belongs to its protocol.** Xray parses each outbound with unknown fields
 *    disallowed, so one field the protocol does not declare refuses the *whole document* rather
 *    than the one outbound. Nothing here is therefore emitted above the `when` that decides the
 *    protocol. The sing-box factory next door does the opposite — it writes `server` and
 *    `server_port` before it knows what it is building — and a `direct` node there stops that core
 *    from starting at all, which is where this rule was paid for.
 *
 * Anything the core cannot speak is refused rather than quietly degraded — see [unsupported].
 * That rule was learned the expensive way too: a transport dropped instead of refused produced
 * servers that connected, showed a plausible latency and carried nothing.
 */
object XrayConfigFactory {

    /**
     * The balancer every routing rule names, and the per-node outbound prefix it selects by.
     *
     * Both are spelled out identically in `core-xray/yumi.go` (`BalancerTag`, `NodeTagPrefix`).
     * The binding matches candidates with `strings.HasPrefix`
     * (`app/proxyman/outbound/outbound.go:177`) and reads the byte counters off the same prefix, so
     * a disagreement between the two files is silent in both directions: no candidates and no
     * counters, with nothing saying why.
     */
    const val BALANCER_TAG = "proxy"
    private const val NODE_TAG_PREFIX = "proxy-"

    const val DIRECT_TAG = "direct"
    const val BLOCK_TAG = "block"
    const val DNS_TAG = "dns-out"
    const val DNS_IN_TAG = "dns-in"
    const val TUN_TAG = "tun-in"
    const val PROBE_TAG = "probe-in"
    const val FRAGMENT_TAG = "fragment"

    /** The outbound tag for a node. Stable, because the node id is. */
    fun nodeTag(nodeId: String): String = NODE_TAG_PREFIX + nodeId

    private val json = Json { prettyPrint = true }
    private val compactJson = Json
    private val directOnlyDialerProxyTags = setOf(DIRECT_TAG)

    /**
     * A built configuration and the things the caller cannot read back out of the JSON.
     *
     * [pinnedTag] goes straight to `yumi.Start`, which points the balancer at it before returning:
     * an unpinned balancer chooses for itself, and a core pinned a moment after starting routes
     * whatever it dispatched in between through a server nobody chose.
     */
    data class Document(
        val json: String,
        val pinnedTag: String,
        /** Every node in the document, in the order it appears. What the balancer may move onto. */
        val nodeTags: List<String>,
        /**
         * Names of nodes whose "do not verify the certificate" was dropped on the floor.
         *
         * Xray removed `allowInsecure` in v26.7.28 and the replacement it names is
         * `pinnedPeerCertSha256` / `verifyPeerCertByName` (`infra/conf/transport_security.go:361`)
         * — a pin on one specific certificate, which this app does not have and cannot obtain from
         * a share link. So the flag cannot be honoured, and a node carrying it will fail its
         * handshake if the certificate really was self-signed. Reported so the journal can say
         * that, rather than leaving the user with a server that stopped working after an update.
         */
        val verificationForced: List<String>,
        val providerRules: Int = 0,
        val providerRulesDropped: Int = 0,
        val providerDns: Boolean = false,
        val resolver: String = "",
    )

    /**
     * Why this node cannot be part of an Xray configuration, or null when it can.
     *
     * Returns the offending feature rather than a sentence, because the sentence is a string
     * resource and this file has no business knowing the user's language.
     *
     * Called at import as well as here. A node refused at import never reaches the list, which is
     * the only honest outcome: the alternative is a row that looks like the others, pings like the
     * others and carries nothing.
     */
    fun unsupported(node: ProxyNode): String? {
        when (node.settings) {
            is ProxySettings.Vless,
            is ProxySettings.Vmess,
            is ProxySettings.Trojan,
            is ProxySettings.Shadowsocks,
            is ProxySettings.Hysteria2,
            is ProxySettings.WireGuard,
            is ProxySettings.Http,
            is ProxySettings.Socks,
            ProxySettings.Direct,
            -> Unit
            // Present in sing-box, absent from Xray v26.7.28. Checked against the core's own
            // outbound registry (`infra/conf/xray.go`) rather than from memory: `tuic` and
            // `anytls` do not appear anywhere in the tree, and there is no `proxy/ssh`.
            else -> return node.protocol.label
        }
        // Shadowsocks plugins — obfs, v2ray-plugin and the rest — have no client-side
        // implementation in Xray at all, and the difference is not cosmetic: a server expecting an
        // obfuscated stream and a client speaking plain Shadowsocks do not talk. Emitting the node
        // without its plugin would produce exactly the kind of server that dials, measures well and
        // carries nothing, so it is refused instead.
        (node.settings as? ProxySettings.Shadowsocks)
            ?.plugin
            ?.takeIf { it.isNotBlank() }
            ?.let { return "Shadowsocks + $it" }

        when (val s = node.settings) {
            is ProxySettings.Socks -> {
                val ver = s.version.trim()
                if (ver == "4" || ver.equals("4a", ignoreCase = true)) return "SOCKS4"
            }
            is ProxySettings.WireGuard -> {
                if (!isValidWireGuardKey(s.privateKey)) return "WireGuard privateKey"
            }
            is ProxySettings.Vless -> {
                if (s.flow !in KNOWN_VLESS_FLOWS) return "VLESS flow (${s.flow})"
            }
            else -> Unit
        }

        val reality = node.tls?.takeIf { it.enabled }?.reality
        if (reality != null) {
            if (decodeBase64Bytes(reality.publicKey)?.size != 32) return "REALITY publicKey"
            if (normalizeRealityShortId(reality.shortId) == null) return "REALITY shortId"
        }

        return when (node.transport) {
            // Both removed from the core outright, with an explicit "removed feature" error
            // (`infra/conf/transport_internet.go`). A node carrying one would take the whole
            // document down with it.
            is TransportOptions.Http -> "HTTP/2"
            TransportOptions.Quic -> "QUIC"
            else -> null
        }
    }

    /**
     * [node] as far as the core can carry it: a group without the members it cannot, the lone
     * member of a group that had only one it could, and null when nothing is left to dial.
     *
     * Asked at import in place of [unsupported], which reads a group as its first member and would
     * refuse a whole group for one member it cannot carry — or keep one whose first member it can,
     * with the rest waiting to sink the document the moment the group is selected.
     */
    fun carriable(node: ProxyNode): ProxyNode? {
        val group = node.group ?: return node.takeIf { unsupported(it) == null }
        val members = group.members.filter { unsupported(it) == null }
        return when {
            members.isEmpty() -> null
            members.size == group.members.size -> node
            members.size == 1 -> members.single().copy(name = node.name)
            else -> members.first().copy(
                name = node.name,
                sourceUri = null,
                group = group.copy(members = members),
            ).identified()
        }
    }

    fun usesFragment(node: ProxyNode, settings: AppSettings): Boolean =
        effectiveFragment(node, settings) != null

    /**
     * Minimal outbounds-only Xray document for ephemeral latency probes.
     */
    fun buildProbeConfig(nodes: List<ProxyNode>, settings: AppSettings): String {
        val seenIds = HashSet<String>(nodes.size * 2)
        val usable = ArrayList<ProxyNode>(nodes.size)
        for (node in nodes) {
            if (unsupported(node) == null && seenIds.add(node.id)) {
                usable.add(node)
            }
        }
        val (resolvedFragments, fragmentTags) = resolveFragments(usable, settings)
        val allowedDialerProxyTags = if (fragmentTags.isEmpty()) {
            directOnlyDialerProxyTags
        } else {
            fragmentTags.values.toSet() + DIRECT_TAG
        }

        val config = buildJsonObject {
            putJsonArray("outbounds") {
                usable.forEachIndexed { index, node ->
                    val dialerProxyTag = resolvedFragments[index]?.let(fragmentTags::get)
                    add(
                        buildOutbound(
                            node = node,
                            settings = settings,
                            dialerProxyTag = dialerProxyTag,
                            allowedDialerProxyTags = allowedDialerProxyTags,
                            allowDownloadSockopt = true,
                        ),
                    )
                }
                fragmentTags.forEach { (opts, tag) ->
                    add(buildFragmentOutbound(tag, opts))
                }
                addJsonObject {
                    put("tag", DIRECT_TAG)
                    put("protocol", "freedom")
                    putJsonObject("settings") { put("domainStrategy", "AsIs") }
                }
            }
        }
        // Compact JSON avoids 2-3x whitespace inflation across IPC/CLI and Go unmarshaling for 500-node sweeps.
        return compactJson.encodeToString(JsonObject.serializer(), config)
    }

    /**
     * Builds a single sanitized outbound JSON object for Desktop IPC without emitting `sockopt`
     * anywhere in the tree (including nested `xhttpSettings.extra.downloadSettings`); Desktop's
     * Go supervisor validates and injects companion fragment outbounds server-side from typed
     * `FragmentSpec` fields.
     */
    fun buildDesktopOutbound(node: ProxyNode, settings: AppSettings): JsonObject = buildOutbound(
        node = node,
        settings = settings,
        dialerProxyTag = null,
        allowedDialerProxyTags = emptySet(),
        allowDownloadSockopt = false,
    )

    /**
     * @param nodes every server the balancer may move onto without the core being rebuilt. The
     *   caller decides what belongs here — the failover group, the mobile list — and anything
     *   [unsupported] rejects is skipped rather than allowed to sink the document.
     * @param selected the server the tunnel starts on. Must be supported; without that there is
     *   nothing to build.
     * @param geoAvailable whether `geoip.dat` and `geosite.dat` are on disk. False keeps every
     *   `geoip:`/`geosite:` reference out of the document, because Xray resolves them while parsing
     *   and one it cannot resolve rejects the whole configuration rather than the single rule
     *   (`common/geodata/geodat_loader.go`). A tunnel that routes everything through the proxy
     *   beats one that will not start.
     */
    fun build(
        nodes: List<ProxyNode>,
        selected: ProxyNode,
        settings: AppSettings,
        probe: ProbeEndpoint? = null,
        dnsOverride: String? = null,
        geoAvailable: Boolean = true,
        provider: ProviderProfile? = null,
        geoKnown: (String) -> Boolean = { true },
    ): Document {
        unsupported(selected)?.let {
            throw IllegalArgumentException("Xray cannot carry $it, which ${selected.name} needs")
        }

        val usable = usable(nodes, selected)
        val dialed = members(nodes, selected)
        val applied = provider?.takeIf { settings.routingMode != RoutingMode.Direct }
        val carried = applied?.let { carry(it, geoAvailable, geoKnown) }
        val resolved = settings.withDnsOverride(dnsOverride)

        return Document(
            json = json.encodeToString(
                JsonObject.serializer(),
                buildConfig(dialed, resolved, probe, geoAvailable, geoKnown, carried),
            ),
            pinnedTag = nodeTag(selected.dialed().first().id),
            // The servers, not their members: this is what the tunnel can be moved onto, and a
            // group is moved onto as one (XrayTunnelController.selectOutbound).
            nodeTags = usable.map { nodeTag(it.id) },
            verificationForced = dialed
                .filter { node ->
                    val tls = node.tls
                    // A node that pins its certificate is not one that asked to skip the check —
                    // it asked to check against a specific certificate, which this core does.
                    tls != null && tls.enabled && tls.insecure && tls.reality == null &&
                        tls.pinnedCertSha256.isBlank() && tls.verifyPeerCertByName.isBlank()
                }
                .map { it.name },
            providerRules = carried?.rules?.size ?: 0,
            providerRulesDropped = (applied?.rules?.size ?: 0) - (carried?.rules?.size ?: 0),
            providerDns = carried?.dnsServers?.isNotEmpty() == true,
            resolver = carried?.dnsServers?.let(::primaryResolver) ?: chosenResolver(resolved),
        )
    }

    /** A provider profile reduced to what this core, with these databases, will accept. */
    private class CarriedProvider(
        val rules: List<JsonObject>,
        val dnsServers: List<JsonElement>,
        val queryStrategy: String?,
    )

    private fun primaryResolver(servers: List<JsonElement>): String? =
        (servers.firstOrNull { !skipsFallback(it) } ?: servers.firstOrNull())?.let(::resolverAddress)

    private fun skipsFallback(server: JsonElement): Boolean =
        ((server as? JsonObject)?.get("skipFallback") as? JsonPrimitive)?.booleanOrNull == true

    private fun resolverAddress(server: JsonElement): String? = when (server) {
        is JsonPrimitive -> server.takeIf { it.isString }?.content
        is JsonObject -> (server["address"] as? JsonPrimitive)?.content
        else -> null
    }

    private fun carry(
        provider: ProviderProfile,
        geoAvailable: Boolean,
        geoKnown: (String) -> Boolean,
    ): CarriedProvider? {
        val keeps = { entry: String -> keepsEntry(entry, geoAvailable, geoKnown) }
        val rules = provider.rules.mapNotNull { rule -> providerRule(rule, keeps) }
        val servers = provider.dns?.servers.orEmpty().mapNotNull { server -> providerResolver(server, keeps) }
        if (rules.isEmpty() && servers.isEmpty()) return null
        return CarriedProvider(rules, servers, provider.dns?.queryStrategy)
    }

    private fun keepsEntry(entry: String, geoAvailable: Boolean, geoKnown: (String) -> Boolean): Boolean {
        val lower = entry.trim().lowercase()
        return when {
            lower.startsWith("ext:") -> false
            lower.startsWith("geosite:") || lower.startsWith("geoip:") -> geoAvailable && geoKnown(entry.trim())
            else -> true
        }
    }

    private val LIST_CONDITIONS = setOf("domain", "ip", "source", "sourceIP")

    private fun providerRule(rule: ProviderRule, keeps: (String) -> Boolean): JsonObject? {
        if (ProviderProfileParser.isCatchAllMatch(rule.match)) return null
        val conditions = LinkedHashMap<String, JsonElement>()
        for ((key, value) in rule.match) {
            if (key !in LIST_CONDITIONS) {
                conditions[key] = value
                continue
            }
            val kept = entriesOf(value)?.filter(keeps) ?: return null
            if (kept.isEmpty()) return null
            conditions[key] = JsonArray(kept.map { JsonPrimitive(it) })
        }
        return buildJsonObject {
            put("type", "field")
            conditions.forEach { (key, value) -> put(key, value) }
            when (rule.target) {
                ProviderTarget.Proxy -> put("balancerTag", BALANCER_TAG)
                ProviderTarget.Direct -> put("outboundTag", DIRECT_TAG)
                ProviderTarget.Block -> put("outboundTag", BLOCK_TAG)
            }
        }
    }

    private fun providerResolver(server: JsonElement, keeps: (String) -> Boolean): JsonElement? {
        if (server !is JsonObject) return server
        val narrowed = LinkedHashMap<String, JsonElement>(server)
        for (key in listOf("domains", "expectIPs")) {
            val value = server[key] ?: continue
            val kept = entriesOf(value)?.filter(keeps) ?: return null
            if (kept.isEmpty()) return null
            narrowed[key] = JsonArray(kept.map { JsonPrimitive(it) })
        }
        return JsonObject(narrowed)
    }

    private fun entriesOf(value: JsonElement): List<String>? = when (value) {
        is JsonArray -> value.map { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        }
        is JsonPrimitive -> if (value.isString) listOf(value.content) else null
        else -> null
    }

    fun chosenResolver(settings: AppSettings, dnsOverride: String? = null): String =
        settings.withDnsOverride(dnsOverride).let {
            if (it.routingMode == RoutingMode.Direct) it.directDns else it.remoteDns
        }

    /**
     * Every outbound [build] writes for these servers, [selected]'s own first.
     *
     * What the core is given: a group is every one of its members, each under a tag of its own,
     * and the tunnel starts on the provider's first choice. Which member carries it after that is
     * the watchdog's to decide, by measuring them (see GroupSelector).
     *
     * Public because deciding what may go into the document means reasoning about exactly this
     * list — see `Ipv6Policy` — and a second derivation of it is a second chance to disagree.
     */
    fun members(nodes: List<ProxyNode>, selected: ProxyNode): List<ProxyNode> =
        usable(nodes, selected).flatMap { it.dialed() }.filter { unsupported(it) == null }

    /**
     * The selected node first, and the rest behind it. Order matters twice: the first outbound is
     * the core's default for anything no rule matched, and while the catch-all rule below means
     * that should never happen, "should never happen" is a poor thing to have pointing at an
     * arbitrary server.
     */
    private fun usable(nodes: List<ProxyNode>, selected: ProxyNode): List<ProxyNode> = buildList {
        add(selected)
        addAll(nodes.filter { it.id != selected.id && unsupported(it) == null })
    }

    /** See the sing-box factory for why the override lands on whichever server actually answers. */
    private fun AppSettings.withDnsOverride(override: String?): AppSettings = when {
        override.isNullOrBlank() -> this
        routingMode == RoutingMode.Direct -> copy(directDns = override)
        else -> copy(remoteDns = override)
    }

    private fun buildConfig(
        nodes: List<ProxyNode>,
        settings: AppSettings,
        probe: ProbeEndpoint?,
        geoAvailable: Boolean,
        geoKnown: (String) -> Boolean,
        provider: CarriedProvider?,
    ): JsonObject = buildJsonObject {
        putJsonObject("log") { put("loglevel", settings.logLevel.toXrayLevel()) }

        // Byte counters, which the core keeps only when asked. Without both of these the outbound
        // handler registers nothing and the speed shown on the connect screen stays at zero with
        // nothing to explain why.
        putJsonObject("stats") { }
        putJsonObject("policy") {
            // The one timeout the core gets wrong for a phone, spelled out because leaving it out
            // means accepting it.
            //
            // Xray's default for level 0 is a five-minute idle timeout
            // (`features/policy/policy.go`: `ConnectionIdle: 300`), and on this path it is applied
            // twice over — once by the tun stack, which builds its `StackOptions.IdleTimeout` from
            // it (`proxy/tun/handler.go:127`), and again by every outbound's
            // `CancelAfterInactivity`. Five minutes is a reasonable guess for a browser tab and the
            // wrong one for the sockets that matter most here, because the sockets that matter most
            // here are supposed to be silent: a push connection carries nothing between messages,
            // Firebase's heartbeat runs on the order of half an hour, and Android defers even that
            // into a Doze maintenance window.
            //
            // The reap itself is clean — `proxy/tun/handler.go:160` closes the connection, so the
            // phone is told. The cost is what being told sets in motion: Play services schedules a
            // reconnect, and in Doze that alarm waits for a maintenance window. A journal caught
            // the shape of it. The connection to `mtalk.google.com` opened at 17:04:11 and carried
            // nothing afterwards; the phone was idle from 17:06:41; the replacement connection was
            // accepted at 17:30:46, within a second of Doze ending. Twenty-six minutes with no
            // notifications, while the watchdog's own probes kept pulling 204s through the same
            // tunnel and correctly called it healthy.
            //
            // So this is a mitigation and not a proof: what is established is that the core would
            // have reaped that flow around 17:09, and that nothing else in the tunnel was wrong.
            // What is not established — the journal cannot show it — is that a message was sent
            // during those minutes and lost. Confirming that needs a paired test, one message id,
            // VPN on and off, screen on and dozing.
            //
            // Half an hour clears Firebase's heartbeat with room to spare. The trade is memory: an
            // idle flow held for thirty minutes instead of five is a map entry and a goroutine
            // kept six times as long, and a phone whose apps are suspended without closing their
            // sockets will hold more of them. Worth watching if the service starts being killed.
            putJsonObject("levels") {
                putJsonObject("0") {
                    put("connIdle", CONN_IDLE_SECONDS)
                    // The other two halves of the same story, and the ones that actually bite.
                    //
                    // Xray defaults both to one second (`features/policy/policy.go:132-133`), and
                    // they are not idle timeouts — they are what the idle timeout is *replaced*
                    // with the moment one direction of a connection finishes. `postRequest` in the
                    // VLESS outbound ends with `defer timer.SetTimeout(DownlinkOnly)`, so a
                    // connection whose uplink copy returns has one second of life left unless
                    // something arrives.
                    //
                    // Measured on a phone, against the socket this matters most for. Through the
                    // tunnel the push connection to `mtalk.google.com` lived two and a half
                    // minutes, died, was rebuilt, and walked through four different Google servers
                    // in twenty minutes — seven connections where there should have been one. With
                    // the tunnel off, one connection held the whole seventeen-minute window without
                    // a break. The same three-minute cadence shows against ten different servers
                    // across three days of journal, so it is not one proxy misbehaving.
                    //
                    // Thirty seconds is long enough that a connection waiting on a slow answer is
                    // not shot for it, and short enough that a genuinely half-closed connection
                    // does not linger. Zero would be the obvious way to say "no limit" and is the
                    // opposite: `ActivityTimer.SetTimeout` treats zero as "expire now".
                    put("uplinkOnly", HALF_CLOSED_SECONDS)
                    put("downlinkOnly", HALF_CLOSED_SECONDS)
                }
            }
            putJsonObject("system") {
                put("statsOutboundUplink", true)
                put("statsOutboundDownlink", true)
            }
        }

        put("dns", buildDns(settings, geoAvailable, provider))

        putJsonArray("inbounds") {
            add(buildTunInbound(settings))
            probe?.let { add(buildProbeInbound(it)) }
        }

        val (resolvedFragments, fragmentTags) = resolveFragments(nodes, settings)
        val allowedDialerProxyTags = fragmentTags.values.toSet() + DIRECT_TAG

        putJsonArray("outbounds") {
            nodes.forEachIndexed { index, node ->
                val dialerProxyTag = resolvedFragments[index]?.let(fragmentTags::get)
                add(
                    buildOutbound(
                        node = node,
                        settings = settings,
                        dialerProxyTag = dialerProxyTag,
                        allowedDialerProxyTags = allowedDialerProxyTags,
                        allowDownloadSockopt = true,
                    ),
                )
            }
            addJsonObject {
                put("tag", DIRECT_TAG)
                put("protocol", "freedom")
                putJsonObject("settings") { put("domainStrategy", "UseIP") }
            }
            addJsonObject {
                put("tag", BLOCK_TAG)
                put("protocol", "blackhole")
            }
            addJsonObject {
                put("tag", DNS_TAG)
                put("protocol", "dns")
            }
            fragmentTags.forEach { (opts, tag) ->
                add(buildFragmentOutbound(tag, opts))
            }
        }

        put("routing", buildRouting(settings, geoAvailable, geoKnown, provider, hasProbe = probe != null))
    }

    // ------------------------------------------------------------------ Inbounds

    /**
     * Everything that described the interface has moved to the Kotlin side; what is left is the one
     * number the core cannot derive from a descriptor it was simply handed.
     *
     * The descriptor itself is not in this document either. Xray reads it from the environment
     * variable `xray.tun.fd` while the inbound is being constructed
     * (`proxy/tun/tun_android.go:27`), which the binding sets before the config is parsed.
     */
    private fun buildTunInbound(settings: AppSettings): JsonObject = buildJsonObject {
        put("tag", TUN_TAG)
        put("protocol", "tun")
        putJsonObject("settings") {
            // Present only to stop the core going looking for a free one. An empty name sends
            // `TunConfig.Build` into `GetAvailableTunName`, which enumerates interfaces through
            // netlink — and Android has refused apps that since 11, so the whole configuration is
            // rejected with "permission denied" before anything else is even looked at.
            //
            // The value itself does nothing here. The interface already exists: it was created by
            // `VpnService.Builder` and handed over as a descriptor, and `AndroidTun` never consults
            // this field. It matters only on the platforms where the core creates the device.
            put("name", "tun0")
            put("mtu", settings.mtu)
            // Deliberately absent: autoOutboundsInterface. See the class comment — leaving it empty
            // is what keeps the core off SO_BINDTODEVICE and on VpnService.protect.
        }
        putJsonObject("sniffing") {
            put("enabled", true)
            // Without a sniffed domain the routing rules below can only match addresses, and every
            // `geosite:` rule silently stops applying to anything that arrives as an IP.
            putJsonArray("destOverride") {
                add("http")
                add("tls")
                add("quic")
            }
            // Sniff in order to route, but leave the destination alone. Rewriting it to the sniffed
            // name breaks connections to any host whose certificate does not match the name it was
            // dialled by, which is most of what sits behind a CDN.
            put("routeOnly", true)
        }
    }

    /**
     * The loopback inbound the app's own speed test dials; see `ProbeEndpoint` for why it exists.
     *
     * `listen` is deliberately `127.0.0.1` rather than `0.0.0.0`: bound to every interface this
     * would be an open proxy for the whole network the phone is on. The credentials close the same
     * hole for other applications on the device itself.
     */
    private fun buildProbeInbound(probe: ProbeEndpoint): JsonObject = buildJsonObject {
        put("tag", PROBE_TAG)
        put("protocol", "http")
        put("listen", "127.0.0.1")
        put("port", probe.port)
        putJsonObject("settings") {
            putJsonArray("accounts") {
                addJsonObject {
                    put("user", probe.username)
                    put("pass", probe.password)
                }
            }
        }
    }

    // ------------------------------------------------------------------ Outbounds

    /**
     * Every host here is `node.server`, never `node.address`.
     *
     * `ProxyNode.address` is a display string — `"$server:$port"` — and Xray's `Address` accepts
     * any string as a domain name. So `"example.com:443"` in an `address` field is a configuration
     * the core loads without complaint and then cannot resolve: the outbound exists, the tunnel
     * comes up, and nothing crosses it. The check for this is in `XrayConfigFactoryTest`.
     */
    private fun buildOutbound(
        node: ProxyNode,
        settings: AppSettings,
        dialerProxyTag: String?,
        allowedDialerProxyTags: Set<String>,
        allowDownloadSockopt: Boolean,
    ): JsonObject = buildJsonObject {
        put("tag", nodeTag(node.id))
        put("protocol", node.settings.xrayProtocol())
        put("settings", node.settings.xraySettings(node))
        buildStream(node, settings, dialerProxyTag, allowedDialerProxyTags, allowDownloadSockopt)
            ?.let { put("streamSettings", it) }
    }

    /**
     * Emits a `freedom` outbound with TCP/TLS fragmentation for `dialerProxy`.
     *
     * `domainStrategy` MUST stay `"AsIs"`: using `"UseIP"` routes domain-addressed proxy server
     * lookups through Xray's own DNS (`dns-in -> balancerTag: "proxy"`), deadlocking the tunnel.
     */
    private fun buildFragmentOutbound(tag: String, options: FragmentOptions): JsonObject = buildJsonObject {
        put("tag", tag)
        put("protocol", "freedom")
        putJsonObject("settings") {
            put("domainStrategy", "AsIs")
            putJsonObject("fragment") {
                put("packets", options.packets)
                put("length", options.length)
                put("interval", options.interval)
                if (options.maxSplit.isNotBlank()) put("maxSplit", options.maxSplit)
            }
        }
    }

    private fun resolveFragments(
        nodes: List<ProxyNode>,
        settings: AppSettings,
    ): Pair<List<FragmentOptions?>, LinkedHashMap<FragmentOptions, String>> {
        val resolvedFragments = nodes.map { effectiveFragment(it, settings) }
        val fragmentTags = LinkedHashMap<FragmentOptions, String>()
        resolvedFragments.filterNotNull().forEach { opts ->
            if (opts !in fragmentTags) {
                val tag = if (fragmentTags.isEmpty()) FRAGMENT_TAG else "$FRAGMENT_TAG-${fragmentTags.size + 1}"
                fragmentTags[opts] = tag
            }
        }
        return resolvedFragments to fragmentTags
    }

    fun effectiveFragment(node: ProxyNode, settings: AppSettings): FragmentOptions? {
        if (!supportsFragment(node)) return null
        if (settings.fragmentMode != FragmentMode.Off) {
            val eligible = when {
                settings.fragmentScope == FragmentScope.TlsOnly ->
                    node.tls?.enabled == true && node.tls.reality == null
                settings.fragmentMode == FragmentMode.TlsHello -> node.tls?.enabled == true
                settings.fragmentScope == FragmentScope.TlsAndReality -> node.tls?.enabled == true
                else -> true
            }
            if (!eligible) return null
            val packets = settings.fragmentMode.packets ?: return null
            val length = AppSettings.normalizeRange(
                settings.fragmentLength,
                AppSettings.MIN_FRAGMENT_LENGTH,
                AppSettings.MAX_FRAGMENT_LENGTH,
            ) ?: AppSettings.DEFAULT_FRAGMENT_LENGTH
            val interval = AppSettings.normalizeRange(
                settings.fragmentInterval,
                AppSettings.MIN_FRAGMENT_INTERVAL,
                AppSettings.MAX_FRAGMENT_INTERVAL,
            ) ?: AppSettings.DEFAULT_FRAGMENT_INTERVAL
            val maxSplit = AppSettings.normalizeRange(
                settings.fragmentMaxChunks,
                AppSettings.MIN_FRAGMENT_MAX_CHUNKS,
                AppSettings.MAX_FRAGMENT_MAX_CHUNKS,
            ).orEmpty()
            return FragmentOptions(
                packets = packets,
                length = length,
                interval = interval,
                maxSplit = maxSplit,
            )
        }
        return sanitizeProviderFragment(node.fragment)
    }

    private fun supportsFragment(node: ProxyNode): Boolean {
        if (node.settings is ProxySettings.WireGuard) return false
        if (node.settings is ProxySettings.Hysteria2) return false
        if (node.settings is ProxySettings.Direct) return false
        val isHttp3Xhttp = node.transport is TransportOptions.Xhttp &&
            node.tls?.alpn?.singleOrNull()?.equals("h3", ignoreCase = true) == true
        return !isHttp3Xhttp
    }

    private fun sanitizeProviderFragment(raw: FragmentOptions?): FragmentOptions? {
        raw ?: return null
        val packetsRaw = raw.packets.trim()
        if (!AppSettings.isValidFragmentPackets(packetsRaw)) return null
        val packets = if (packetsRaw.equals("tlshello", ignoreCase = true)) "tlshello" else packetsRaw
        val length = AppSettings.normalizeRange(
            raw.length,
            AppSettings.MIN_FRAGMENT_LENGTH,
            AppSettings.MAX_FRAGMENT_LENGTH,
        ) ?: return null
        val interval = AppSettings.normalizeRange(
            raw.interval,
            AppSettings.MIN_FRAGMENT_INTERVAL,
            AppSettings.MAX_FRAGMENT_INTERVAL,
        ) ?: return null
        val maxSplit = if (raw.maxSplit.isBlank()) {
            ""
        } else {
            AppSettings.normalizeRange(
                raw.maxSplit,
                AppSettings.MIN_FRAGMENT_MAX_CHUNKS,
                AppSettings.MAX_FRAGMENT_MAX_CHUNKS,
            ).orEmpty()
        }
        return FragmentOptions(packets = packets, length = length, interval = interval, maxSplit = maxSplit)
    }

    private fun ProxySettings.xrayProtocol(): String = when (this) {
        is ProxySettings.Vless -> "vless"
        is ProxySettings.Vmess -> "vmess"
        is ProxySettings.Trojan -> "trojan"
        is ProxySettings.Shadowsocks -> "shadowsocks"
        is ProxySettings.Hysteria2 -> "hysteria"
        is ProxySettings.WireGuard -> "wireguard"
        is ProxySettings.Http -> "http"
        is ProxySettings.Socks -> "socks"
        is ProxySettings.Direct -> "freedom"
        // Unreachable: [unsupported] is consulted before anything gets this far, and the branch
        // exists so a new settings type cannot be added without the compiler pointing here.
        else -> throw IllegalArgumentException(
            "Xray has no outbound for " + protocol.name.lowercase(),
        )
    }

    private fun ProxySettings.xraySettings(node: ProxyNode): JsonObject = when (this) {
        is ProxySettings.Vless -> buildJsonObject {
            putJsonArray("vnext") {
                addJsonObject {
                    put("address", node.server)
                    put("port", node.port)
                    putJsonArray("users") {
                        addJsonObject {
                            put("id", uuid)
                            if (flow.isNotBlank()) put("flow", flow)
                            // Mandatory, and the one field with no sing-box counterpart at all.
                            put("encryption", safeVlessEncryption(encryption))
                        }
                    }
                }
            }
        }

        is ProxySettings.Vmess -> buildJsonObject {
            putJsonArray("vnext") {
                addJsonObject {
                    put("address", node.server)
                    put("port", node.port)
                    putJsonArray("users") {
                        addJsonObject {
                            put("id", uuid)
                            put("security", security)
                            if (alterId != 0) put("alterId", alterId)
                        }
                    }
                }
            }
        }

        is ProxySettings.Trojan -> buildJsonObject {
            putJsonArray("servers") {
                addJsonObject {
                    put("address", node.server)
                    put("port", node.port)
                    put("password", password)
                }
            }
        }

        is ProxySettings.Shadowsocks -> buildJsonObject {
            putJsonArray("servers") {
                addJsonObject {
                    put("address", node.server)
                    put("port", node.port)
                    put("method", method)
                    put("password", password)
                }
            }
        }

        // Hysteria2 is split across two objects in Xray where sing-box has one, and the split is
        // not where it looks: the credential does NOT live here. The client-side settings are
        // exactly version, address and port (`infra/conf/hysteria.go`) — `users` belongs to the
        // server config, and putting the password there produces an outbound that dials, completes
        // nothing, and reports no configuration error at all. The password goes into
        // `streamSettings.hysteriaSettings.auth`; see [buildStream].
        is ProxySettings.Hysteria2 -> buildJsonObject {
            put("version", 2)
            put("address", node.server)
            put("port", node.port)
        }

        // Works here, and does not on the sing-box side of this app at all: that factory still
        // emits the pre-1.11 shape with `peer_public_key`, a field the pinned core dropped when
        // WireGuard became an `endpoint` rather than an outbound. In Xray it stayed an outbound, so
        // porting the app is also what fixes it.
        is ProxySettings.WireGuard -> buildJsonObject {
            put("secretKey", privateKey)
            if (localAddresses.isNotEmpty()) {
                putJsonArray("address") { localAddresses.forEach { add(it) } }
            }
            if (mtu > 0) put("mtu", mtu)
            // Cloudflare WARP hands out three bytes that have to be echoed back; anything else
            // leaves this empty and the field out.
            if (reserved.isNotEmpty()) {
                putJsonArray("reserved") { reserved.forEach { add(it) } }
            }
            putJsonArray("peers") {
                addJsonObject {
                    put("publicKey", peerPublicKey)
                    if (preSharedKey.isNotBlank()) put("preSharedKey", preSharedKey)
                    put("endpoint", endpointOf(node))
                    // Everything, because this is a full-tunnel client and the routing decision is
                    // made by the rules above rather than by the peer's allowed range.
                    putJsonArray("allowedIPs") {
                        add("0.0.0.0/0")
                        add("::/0")
                    }
                }
            }
        }

        is ProxySettings.Http -> buildJsonObject {
            putJsonArray("servers") {
                addJsonObject {
                    put("address", node.server)
                    put("port", node.port)
                    if (username.isNotBlank()) {
                        putJsonArray("users") {
                            addJsonObject {
                                put("user", username)
                                put("pass", password)
                            }
                        }
                    }
                }
            }
        }

        is ProxySettings.Socks -> buildJsonObject {
            putJsonArray("servers") {
                addJsonObject {
                    put("address", node.server)
                    put("port", node.port)
                    if (username.isNotBlank()) {
                        putJsonArray("users") {
                            addJsonObject {
                                put("user", username)
                                put("pass", password)
                            }
                        }
                    }
                }
            }
        }

        ProxySettings.Direct -> buildJsonObject { }

        else -> throw IllegalArgumentException(
            "Xray has no settings for " + protocol.name.lowercase(),
        )
    }

    /**
     * WireGuard is the one protocol that wants host and port in one string.
     *
     * Bracketed when the host is an IPv6 literal, because the core cannot tell the address's own
     * colons from the separator otherwise — and the failure is a peer that never comes up rather
     * than a parse error that says so.
     */
    private fun endpointOf(node: ProxyNode): String {
        val bare = splitHostPort(node.server)?.host ?: node.server
        return if (bare.contains(':')) "[$bare]:${node.port}" else "$bare:${node.port}"
    }

    // ------------------------------------------------------------------ Stream

    private fun buildStream(
        node: ProxyNode,
        settings: AppSettings,
        dialerProxyTag: String?,
        allowedDialerProxyTags: Set<String>,
        allowDownloadSockopt: Boolean,
    ): JsonObject? {
        // WireGuard carries its own crypto and has no stream layer at all; giving it one is exactly
        // the unknown-field mistake the class comment is about.
        if (node.settings is ProxySettings.WireGuard) return null

        val network = node.xrayNetwork()
        val tls = node.tls
        val hysteria = node.settings as? ProxySettings.Hysteria2
        val secured = tls != null && tls.enabled
        if (network == null && !secured && hysteria == null && dialerProxyTag == null) return null

        return buildJsonObject {
            network?.let { put("network", it) }
            when {
                // Hysteria2 runs on QUIC and there is no unencrypted form of it. The dialer reads
                // the TLS config out of the stream settings and fails the connection outright with
                // "tls config is nil" when `security` says anything else
                // (`transport/internet/hysteria/dialer.go`), so a link that named no TLS gets it
                // anyway rather than producing a node that cannot dial.
                hysteria != null -> {
                    put("security", "tls")
                    put("tlsSettings", buildTls(tls, node, settings, isHysteria = true))
                }
                tls == null || !tls.enabled -> put("security", "none")
                tls.reality != null -> {
                    put("security", "reality")
                    put("realitySettings", buildReality(tls, node, settings))
                }
                else -> {
                    put("security", "tls")
                    put("tlsSettings", buildTls(tls, node, settings, isHysteria = false))
                }
            }
            node.transport?.let { transport ->
                transportSettings(transport, allowedDialerProxyTags, allowDownloadSockopt)?.let {
                    put(transport.xraySettingsKey(), it)
                }
            }
            if (hysteria != null) {
                putJsonObject("hysteriaSettings") {
                    put("version", 2)
                    // The credential, and the only place the core looks for it.
                    put("auth", hysteria.password)
                }
                buildFinalMask(hysteria)?.let { put("finalmask", it) }
            }
            if (dialerProxyTag != null) {
                putJsonObject("sockopt") {
                    put("dialerProxy", dialerProxyTag)
                }
            }
        }
    }

    /**
     * The obfuscator and the congestion controller, which Xray keeps outside the protocol.
     *
     * In a share link and in sing-box, Salamander is a field on the Hysteria2 outbound. Xray has no
     * `obfs` field anywhere: obfuscation is a general packet-masking layer wrapping the raw
     * `net.PacketConn` before QUIC sees it, and Salamander is one of the maskers registered in it
     * (`infra/conf/transport_finalmask.go`). Emitting it as `obfs` would be silently ignored, and
     * the client would speak plain QUIC at a server expecting masked packets — a node that connects
     * and carries nothing.
     *
     * Bandwidth lives here too. The obvious `up`/`down` inside `hysteriaSettings` are read, warned
     * about and discarded; the values the core actually uses are `brutalUp` and `brutalDown`, and
     * they are strings with a unit rather than numbers.
     */
    private fun buildFinalMask(hysteria: ProxySettings.Hysteria2): JsonObject? {
        val obfuscated = hysteria.obfsType.equals("salamander", ignoreCase = true) &&
            hysteria.obfsPassword.isNotBlank()
        val shaped = hysteria.upMbps > 0 || hysteria.downMbps > 0
        if (!obfuscated && !shaped) return null

        return buildJsonObject {
            if (obfuscated) {
                putJsonArray("udp") {
                    addJsonObject {
                        put("type", "salamander")
                        putJsonObject("settings") { put("password", hysteria.obfsPassword) }
                    }
                }
            }
            if (shaped) {
                putJsonObject("quicParams") {
                    // Brutal is the point of declaring a bandwidth at all: it paces to the stated
                    // rate instead of discovering one. Naming a rate and leaving the controller on
                    // its default would make the numbers decorative.
                    put("congestion", "brutal")
                    if (hysteria.upMbps > 0) put("brutalUp", "${hysteria.upMbps}mbps")
                    if (hysteria.downMbps > 0) put("brutalDown", "${hysteria.downMbps}mbps")
                }
            }
        }
    }

    /**
     * The `network` value, or null when the node rides plain TCP and the field can be left out.
     *
     * Hysteria2 is a transport here as well as a protocol, which is the shape Xray chose rather
     * than a quirk of this code.
     */
    private fun ProxyNode.xrayNetwork(): String? = when (settings) {
        is ProxySettings.Hysteria2 -> "hysteria"
        else -> when (val t = transport) {
            null -> null
            is TransportOptions.WebSocket -> "ws"
            is TransportOptions.Grpc -> "grpc"
            is TransportOptions.HttpUpgrade -> "httpupgrade"
            is TransportOptions.Xhttp -> "xhttp"
            // Refused by [unsupported] long before this; the branches exist so the compiler keeps
            // this exhaustive as the model grows.
            is TransportOptions.Http ->
                throw IllegalArgumentException("Xray removed the http/h2 transport")
            TransportOptions.Quic ->
                throw IllegalArgumentException("Xray removed the quic transport")
            else -> throw IllegalArgumentException("unknown transport " + t.label)
        }
    }

    private fun TransportOptions.xraySettingsKey(): String = when (this) {
        is TransportOptions.WebSocket -> "wsSettings"
        is TransportOptions.Grpc -> "grpcSettings"
        is TransportOptions.HttpUpgrade -> "httpupgradeSettings"
        is TransportOptions.Xhttp -> "xhttpSettings"
        else -> throw IllegalArgumentException("no transport settings for " + label)
    }

    private fun transportSettings(
        transport: TransportOptions,
        allowedDialerProxyTags: Set<String> = setOf(DIRECT_TAG),
        allowDownloadSockopt: Boolean = true,
    ): JsonObject? = when (transport) {
        is TransportOptions.WebSocket -> buildJsonObject {
            put("path", transport.path)
            transport.headers["Host"]?.let { put("host", it) }
            if (transport.headers.isNotEmpty()) {
                putJsonObject("headers") {
                    transport.headers.forEach { (name, value) -> put(name, value) }
                }
            }
        }

        is TransportOptions.Grpc -> buildJsonObject {
            // Note the two spellings, which are the core's and not a slip here: `serviceName` is
            // camelCase and `permit_without_stream` is snake_case in the same struct
            // (`infra/conf/transport_method.go:578-586`). Writing either the other way round is
            // accepted silently and then ignored.
            put("serviceName", transport.serviceName)
            if (transport.permitWithoutStream) put("permit_without_stream", true)
            if (transport.multiMode) put("multiMode", true)
            if (transport.authority.isNotBlank()) put("authority", transport.authority)
        }

        is TransportOptions.HttpUpgrade -> buildJsonObject {
            put("path", transport.path)
            if (transport.host.isNotBlank()) put("host", transport.host)
            if (transport.headers.isNotEmpty()) {
                putJsonObject("headers") {
                    transport.headers.forEach { (name, value) -> put(name, value) }
                }
            }
        }

        is TransportOptions.Xhttp -> buildJsonObject {
            val headerHost = transport.headers.entries
                .firstOrNull { it.key.equals("host", ignoreCase = true) }
                ?.value
                ?.takeIf { it.isNotBlank() }
            val effectiveHost = transport.host.takeIf { it.isNotBlank() } ?: headerHost
            val nonHostHeaders = transport.headers.filterKeys { !it.equals("host", ignoreCase = true) }
            val effectiveMode = normalizeXhttpMode(transport.mode)

            put("path", transport.path)
            if (effectiveHost != null) put("host", effectiveHost)
            // Left out when the link did not name one (or named an unknown one): the core picks
            // between packet-up, stream-up and stream-one itself, and unknown modes are a hard error.
            if (effectiveMode != "auto") put("mode", effectiveMode)
            if (nonHostHeaders.isNotEmpty()) {
                putJsonObject("headers") {
                    nonHostHeaders.forEach { (name, value) -> put(name, value) }
                }
            }
            val parsedExtra = transport.extraJson?.takeIf { it.isNotBlank() }?.let { raw ->
                runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            }?.let {
                sanitizeXhttpExtra(
                    extra = it,
                    effectiveMode = effectiveMode,
                    outerHeaders = nonHostHeaders,
                    allowedDialerProxyTags = allowedDialerProxyTags,
                    allowDownloadSockopt = allowDownloadSockopt,
                )
            }
            if (parsedExtra != null && parsedExtra.isNotEmpty()) {
                put("extra", parsedExtra)
            }
        }

        else -> null
    }

    /**
     * @param tls null when the link named no TLS at all, which Hysteria2 still requires.
     *
     * `allowInsecure` is deliberately absent and cannot be brought back: v26.7.28 answers it with a
     * hard `PrintRemovedFeatureError` (`infra/conf/transport_security.go:361`), so emitting it for
     * one node stops the core from starting for all of them. See [Document.verificationForced] for
     * what happens to a node that asked for it.
     */
    private fun buildTls(
        tls: TlsOptions?,
        node: ProxyNode,
        settings: AppSettings,
        isHysteria: Boolean,
    ): JsonObject = buildJsonObject {
        put("serverName", tls?.serverName?.takeIf { it.isNotBlank() } ?: node.server)
        if (tls != null && tls.alpn.isNotEmpty()) {
            putJsonArray("alpn") { tls.alpn.forEach { add(it) } }
        }
        val overrideFp = if (!isHysteria) settings.tlsFingerprint.xrayValue else null
        val fp = overrideFp ?: tls?.fingerprint?.takeIf { it.isNotBlank() }
        fp?.let { put("fingerprint", safeFingerprint(it)) }
        // The pin, which is what makes a self-signed certificate usable at all now that
        // `allowInsecure` is gone. Emitted verbatim: the core accepts the OpenSSL spelling with
        // colons and checks the length itself, so normalising here could only break a value it
        // would have accepted.
        tls?.pinnedCertSha256?.takeIf { it.isNotBlank() }?.let { put("pinnedPeerCertSha256", it) }
        tls?.verifyPeerCertByName?.takeIf { it.isNotBlank() }?.let { put("verifyPeerCertByName", it) }
        val ech = tls?.echConfigList?.takeIf { it.isNotBlank() }
            ?: tls?.ech?.takeIf { it.enabled }?.config?.firstOrNull()?.takeIf { it.isNotBlank() }
        ech?.let { put("echConfigList", it) }
    }

    private fun buildReality(tls: TlsOptions, node: ProxyNode, settings: AppSettings): JsonObject = buildJsonObject {
        val reality = requireNotNull(tls.reality)
        put("serverName", tls.serverName?.takeIf { it.isNotBlank() } ?: node.server)
        put("publicKey", normalizeRealityKey(reality.publicKey))
        val shortId = normalizeRealityShortId(reality.shortId).orEmpty()
        if (shortId.isNotEmpty()) put("shortId", shortId)
        val spiderX = safeSpiderX(reality.spiderX)
        if (spiderX.isNotEmpty()) put("spiderX", spiderX)
        normalizedMldsa65Verify(reality.mldsa65Verify)?.let { put("mldsa65Verify", it) }
        // REALITY without a fingerprint presents Go's own ClientHello, which is precisely the
        // signature the whole exercise exists to avoid.
        put("fingerprint", safeFingerprint(settings.tlsFingerprint.xrayValue ?: tls.fingerprint))
    }

    internal fun safeSpiderX(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith('/')) trimmed else "/$trimmed"
    }

    internal fun safeVlessEncryption(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.equals("none", ignoreCase = true)) return "none"
        val parts = trimmed.split('.')
        if (parts.size < 4 || parts[0] != "mlkem768x25519plus") return "none"
        if (parts[1] !in setOf("native", "xorpub", "random")) return "none"
        if (parts[2] !in setOf("1rtt", "0rtt")) return "none"
        var hasKey = false
        for (segment in parts.drop(3)) {
            if (segment.length < 20) continue
            if ('=' in segment || '+' in segment || '/' in segment) return "none"
            val decoded = runCatching { Base64.getUrlDecoder().decode(segment) }.getOrNull() ?: return "none"
            if (decoded.size != 32 && decoded.size != 1184) return "none"
            hasKey = true
        }
        return if (hasKey) trimmed else "none"
    }

    private fun normalizedRealityPublicKey(raw: String): String? {
        val trimmed = raw.trim().trimEnd('=')
        if (trimmed.isEmpty()) return null
        if (!trimmed.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '-' || it == '_' }) {
            return null
        }
        val urlSafe = trimmed.replace('+', '-').replace('/', '_')
        val decoded = runCatching { Base64.getUrlDecoder().decode(urlSafe) }.getOrNull() ?: return null
        return if (decoded.size == 32) urlSafe else null
    }

    private fun normalizedMldsa65Verify(raw: String): String? {
        val trimmed = raw.trim().trimEnd('=')
        if (trimmed.isEmpty()) return null
        if (!trimmed.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '-' || it == '_' }) {
            return null
        }
        val urlSafe = trimmed.replace('+', '-').replace('/', '_')
        val decoded = runCatching { Base64.getUrlDecoder().decode(urlSafe) }.getOrNull() ?: return null
        return if (decoded.size == 1952) urlSafe else null
    }

    private val XHTTP_VALID_MODES = setOf("auto", "packet-up", "stream-up", "stream-one")
    private val XHTTP_VALID_PADDING_PLACEMENTS = setOf("cookie", "header", "query", "queryInHeader")
    private val XHTTP_VALID_PADDING_METHODS = setOf("repeat-x", "tokenish")
    private val XHTTP_VALID_META_PLACEMENTS = setOf("path", "cookie", "header", "query")
    private val XHTTP_PREDEFINED_SESSION_TABLES = mapOf(
        "ALPHABET" to "ABCDEFGHIJKLMNOPQRSTUVWXYZ",
        "Alphabet" to "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz",
        "BASE36" to "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ",
        "Base62" to "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz",
        "HEX" to "0123456789ABCDEF",
        "alphabet" to "abcdefghijklmnopqrstuvwxyz",
        "base36" to "0123456789abcdefghijklmnopqrstuvwxyz",
        "hex" to "0123456789abcdef",
        "number" to "0123456789",
    )
    private val XHTTP_SESSION_ID_MIN_ROOM: BigInteger = BigInteger.ONE.shiftLeft(31)

    private val XHTTP_DOWNLOAD_VALID_NETWORKS = setOf(
        "", "raw", "tcp", "xhttp", "splithttp", "ws", "websocket", "grpc", "httpupgrade", "kcp", "mkcp",
    )
    private val XHTTP_DOWNLOAD_REALITY_NETWORKS = setOf("", "raw", "tcp", "xhttp", "splithttp", "grpc")

    private fun isValidPinnedPeerCertSha256(raw: String): Boolean {
        var count = 0
        for (part in raw.split(',')) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            val hex = trimmed.replace(":", "")
            if (hex.length != 64 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                return false
            }
            count++
        }
        return count > 0
    }

    private fun sanitizeDownloadHeadersObject(
        obj: JsonObject,
        dropHostHeader: Boolean,
    ): JsonObject {
        val out = LinkedHashMap<String, JsonElement>()
        for ((k, v) in obj) {
            if (k.equals("headers", ignoreCase = true)) {
                (v as? JsonObject)?.let { hdrs ->
                    val filtered = LinkedHashMap<String, JsonElement>()
                    for ((hk, hv) in hdrs) {
                        if (dropHostHeader && hk.equals("host", ignoreCase = true)) continue
                        if (hv.asJsonStringOrNull() != null) filtered[hk] = hv
                    }
                    if (filtered.isNotEmpty()) out["headers"] = JsonObject(filtered)
                }
            } else {
                out[k] = v
            }
        }
        return JsonObject(out)
    }

    private fun sanitizeDownloadKcpSettings(obj: JsonObject): JsonObject {
        val out = LinkedHashMap<String, JsonElement>()
        for ((k, v) in obj) {
            if (k.equals("header", ignoreCase = true) || k.equals("seed", ignoreCase = true)) continue
            out[k] = v
        }
        return JsonObject(out)
    }

    internal fun normalizeXhttpMode(raw: String?): String {
        val value = raw?.trim()?.lowercase().orEmpty()
        return if (value in XHTTP_VALID_MODES) value else "auto"
    }

    /**
     * Parses Xray's `Int32Range` JSON representation (`infra/conf/common.go:313-377`), returning the
     * ordered `(from, to)` pair or null if `Int32Range.UnmarshalJSON` would reject it.
     */
    internal fun parseXrayInt32Range(element: JsonElement): Pair<Int, Int>? {
        val primitive = element as? JsonPrimitive ?: return null
        if (!primitive.isString) {
            val raw = primitive.content
            if (raw == "true" || raw == "false" || raw == "null") return null
            val v = raw.toIntOrNull() ?: return null
            return v to v
        }
        val str = primitive.content
        if (str.isEmpty()) return 0 to 0
        str.toIntOrNull()?.let { return it to it }
        val dash = if (str.startsWith('-')) str.indexOf('-', 1) else str.indexOf('-')
        if (dash <= 0 || dash >= str.lastIndex) return null
        val left = str.substring(0, dash).toIntOrNull() ?: return null
        val right = str.substring(dash + 1).toIntOrNull() ?: return null
        return if (left <= right) left to right else right to left
    }

    private fun isValidXhttpSessionIdConfig(rawTable: String, lengthRange: Pair<Int, Int>?): Boolean {
        val resolved = XHTTP_PREDEFINED_SESSION_TABLES[rawTable] ?: rawTable
        if (resolved.isEmpty()) return false
        for (ch in resolved) {
            if (ch.code >= 0x80) return false
        }
        val range = lengthRange ?: return false
        val from = range.first
        val to = range.second
        if (from <= 0 || to < from || to > 256) return false
        if (resolved.length <= 1) return false
        if (to >= 31) return true
        val base = BigInteger.valueOf(resolved.length.toLong())
        var room = BigInteger.ZERO
        for (k in from..to) {
            room = room.add(base.pow(k))
            if (room >= XHTTP_SESSION_ID_MIN_ROOM) return true
        }
        return false
    }

    private fun JsonElement.asJsonStringOrNull(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonElement.asJsonBoolOrNull(): Boolean? =
        (this as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

    private fun JsonElement.asJsonIntOrNull(): Int? {
        val p = this as? JsonPrimitive ?: return null
        if (p.isString) return null
        val raw = p.content
        if (raw == "true" || raw == "false" || raw == "null") return null
        return raw.toIntOrNull()
    }

    private fun JsonElement.asJsonLongOrNull(): Long? {
        val p = this as? JsonPrimitive ?: return null
        if (p.isString) return null
        val raw = p.content
        if (raw == "true" || raw == "false" || raw == "null") return null
        return raw.toLongOrNull()
    }

    private fun sanitizeXhttpXmux(element: JsonElement): JsonObject? {
        val obj = element as? JsonObject ?: return null
        val out = LinkedHashMap<String, JsonElement>()
        var maxConnectionsTo = 0
        var maxConcurrencyTo = 0
        for ((key, value) in obj) {
            when (key.lowercase()) {
                "maxconnections" -> parseXrayInt32Range(value)?.let { (_, to) ->
                    maxConnectionsTo = to
                    out["maxConnections"] = value
                }
                "maxconcurrency" -> parseXrayInt32Range(value)?.let { (_, to) ->
                    maxConcurrencyTo = to
                    out["maxConcurrency"] = value
                }
                "cmaxreusetimes" -> if (parseXrayInt32Range(value) != null) out["cMaxReuseTimes"] = value
                "hmaxrequesttimes" -> if (parseXrayInt32Range(value) != null) out["hMaxRequestTimes"] = value
                "hmaxreusablesecs" -> if (parseXrayInt32Range(value) != null) out["hMaxReusableSecs"] = value
                "hkeepaliveperiod" -> if (value.asJsonLongOrNull() != null) out["hKeepAlivePeriod"] = value
            }
        }
        // Xray rejects specifying both maxConnections and maxConcurrency simultaneously.
        if (maxConnectionsTo > 0 && maxConcurrencyTo > 0) {
            out.remove("maxConcurrency")
        }
        return if (out.isEmpty()) null else JsonObject(out)
    }

    private fun sanitizeXhttpFields(
        source: JsonObject,
        effectiveMode: String,
        outerHeaders: Map<String, String>,
        allowedDialerProxyTags: Set<String>,
        allowDownloadSockopt: Boolean,
        includeIdentityFields: Boolean,
        depth: Int,
    ): JsonObject {
        if (depth > 4) return buildJsonObject {}
        val out = LinkedHashMap<String, JsonElement>()
        var rawSessionIdTable: String? = null
        var rawSessionIdLengthElement: JsonElement? = null
        var parsedSessionIdLength: Pair<Int, Int>? = null
        var droppedUplinkDataPlacement = false

        for ((key, value) in source) {
            when (key.lowercase()) {
                "host" -> if (includeIdentityFields && value.asJsonStringOrNull() != null) {
                    out["host"] = value
                }
                "path" -> if (includeIdentityFields && value.asJsonStringOrNull() != null) {
                    out["path"] = value
                }
                "mode" -> if (includeIdentityFields && effectiveMode != "auto") {
                    out["mode"] = JsonPrimitive(effectiveMode)
                }
                "headers" -> (value as? JsonObject)?.let { hdrs ->
                    val filtered = LinkedHashMap<String, JsonElement>()
                    for ((hk, hv) in hdrs) {
                        if (!hk.equals("host", ignoreCase = true) && hv.asJsonStringOrNull() != null) {
                            filtered[hk] = hv
                        }
                    }
                    if (filtered.isNotEmpty()) out["headers"] = JsonObject(filtered)
                }
                "xpaddingbytes" -> parseXrayInt32Range(value)?.let { (from, to) ->
                    if (from > 0 && to > 0) out["xPaddingBytes"] = value
                }
                "xpaddingobfsmode" -> if (value.asJsonBoolOrNull() != null) out["xPaddingObfsMode"] = value
                "nogrpcheader" -> if (value.asJsonBoolOrNull() != null) out["noGRPCHeader"] = value
                "nosseheader" -> if (value.asJsonBoolOrNull() != null) out["noSSEHeader"] = value
                "xpaddingkey" -> if (value.asJsonStringOrNull() != null) out["xPaddingKey"] = value
                "xpaddingheader" -> if (value.asJsonStringOrNull() != null) out["xPaddingHeader"] = value
                "sessionidkey" -> if (value.asJsonStringOrNull() != null) out["sessionIDKey"] = value
                "seqkey" -> if (value.asJsonStringOrNull() != null) out["seqKey"] = value
                "uplinkdatakey" -> if (value.asJsonStringOrNull() != null) out["uplinkDataKey"] = value
                "xpaddingplacement" -> value.asJsonStringOrNull()?.let { placement ->
                    if (placement in XHTTP_VALID_PADDING_PLACEMENTS) out["xPaddingPlacement"] = value
                }
                "xpaddingmethod" -> value.asJsonStringOrNull()?.let { method ->
                    if (method in XHTTP_VALID_PADDING_METHODS) out["xPaddingMethod"] = value
                }
                "uplinkdataplacement" -> {
                    val placement = value.asJsonStringOrNull()
                    when (placement) {
                        "auto", "body" -> {
                            out["uplinkDataPlacement"] = value
                            droppedUplinkDataPlacement = false
                        }
                        "cookie", "header" -> if (effectiveMode == "packet-up") {
                            out["uplinkDataPlacement"] = value
                            droppedUplinkDataPlacement = false
                        } else {
                            out.remove("uplinkDataPlacement")
                            droppedUplinkDataPlacement = true
                        }
                        else -> {
                            out.remove("uplinkDataPlacement")
                            droppedUplinkDataPlacement = true
                        }
                    }
                }
                "uplinkhttpmethod" -> value.asJsonStringOrNull()?.trim()?.let { method ->
                    if (method.isNotEmpty() && (!method.equals("GET", ignoreCase = true) || effectiveMode == "packet-up")) {
                        out["uplinkHTTPMethod"] = JsonPrimitive(method)
                    }
                }
                "sessionidplacement" -> value.asJsonStringOrNull()?.let { placement ->
                    if (placement in XHTTP_VALID_META_PLACEMENTS) out["sessionIDPlacement"] = value
                }
                "seqplacement" -> value.asJsonStringOrNull()?.let { placement ->
                    if (placement in XHTTP_VALID_META_PLACEMENTS) out["seqPlacement"] = value
                }
                "sessionidtable" -> {
                    rawSessionIdTable = value.asJsonStringOrNull()
                }
                "sessionidlength" -> parseXrayInt32Range(value)?.let { range ->
                    rawSessionIdLengthElement = value
                    parsedSessionIdLength = range
                }
                "uplinkchunksize" -> if (parseXrayInt32Range(value) != null) out["uplinkChunkSize"] = value
                "scmaxeachpostbytes" -> if (parseXrayInt32Range(value) != null) out["scMaxEachPostBytes"] = value
                "scminpostsintervalms" -> if (parseXrayInt32Range(value) != null) out["scMinPostsIntervalMs"] = value
                "scstreamupserversecs" -> if (parseXrayInt32Range(value) != null) out["scStreamUpServerSecs"] = value
                "scmaxbufferedposts" -> if (value.asJsonLongOrNull() != null) out["scMaxBufferedPosts"] = value
                "servermaxheaderbytes" -> value.asJsonIntOrNull()?.let { maxBytes ->
                    if (maxBytes >= 0) out["serverMaxHeaderBytes"] = value
                }
                "xmux" -> sanitizeXhttpXmux(value)?.let { out["xmux"] = it }
                "downloadsettings" -> if (effectiveMode != "stream-one") {
                    (value as? JsonObject)?.let { ds ->
                        val cleaned = sanitizeXhttpDownloadSettings(ds, allowedDialerProxyTags, allowDownloadSockopt, depth + 1)
                        if (cleaned.isNotEmpty()) out["downloadSettings"] = cleaned
                    }
                }
                "extra" -> if (includeIdentityFields) {
                    (value as? JsonObject)?.let { extraObj ->
                        val cleaned = sanitizeXhttpExtra(
                            extra = extraObj,
                            effectiveMode = effectiveMode,
                            outerHeaders = outerHeaders,
                            allowedDialerProxyTags = allowedDialerProxyTags,
                            allowDownloadSockopt = allowDownloadSockopt,
                            depth = depth + 1,
                        )
                        if (cleaned.isNotEmpty()) out["extra"] = cleaned
                    }
                }
            }
        }

        if (droppedUplinkDataPlacement) {
            out.remove("uplinkDataKey")
            out.remove("uplinkChunkSize")
        }

        val sessionIdTable = rawSessionIdTable
        val sessionIdLengthElement = rawSessionIdLengthElement
        if (!sessionIdTable.isNullOrEmpty()) {
            if (isValidXhttpSessionIdConfig(sessionIdTable, parsedSessionIdLength)) {
                out["sessionIDTable"] = JsonPrimitive(sessionIdTable)
                sessionIdLengthElement?.let { out["sessionIDLength"] = it }
            }
        } else if (sessionIdLengthElement != null) {
            val range = parsedSessionIdLength
            if (range != null && range.first >= 0 && range.second >= 0) {
                out["sessionIDLength"] = sessionIdLengthElement
            }
        }

        if (!includeIdentityFields && out.isNotEmpty() && "headers" !in out && outerHeaders.isNotEmpty()) {
            out["headers"] = buildJsonObject { outerHeaders.forEach { (k, v) -> put(k, v) } }
        }
        return JsonObject(out)
    }

    private fun sanitizeXhttpExtra(
        extra: JsonObject,
        effectiveMode: String,
        outerHeaders: Map<String, String>,
        allowedDialerProxyTags: Set<String>,
        allowDownloadSockopt: Boolean,
        depth: Int = 0,
    ): JsonObject = sanitizeXhttpFields(
        source = extra,
        effectiveMode = effectiveMode,
        outerHeaders = outerHeaders,
        allowedDialerProxyTags = allowedDialerProxyTags,
        allowDownloadSockopt = allowDownloadSockopt,
        includeIdentityFields = false,
        depth = depth,
    )

    private fun sanitizeXhttpDownloadSettings(
        stream: JsonObject,
        allowedDialerProxyTags: Set<String>,
        allowDownloadSockopt: Boolean,
        depth: Int = 0,
    ): JsonObject {
        if (depth > 4) return buildJsonObject {}
        val out = LinkedHashMap<String, JsonElement>()
        var network = ""
        var security = ""
        var hasRealityPublicKey = false

        for ((key, value) in stream) {
            when (key.lowercase()) {
                "address" -> value.asJsonStringOrNull()?.takeIf { it.isNotBlank() }?.let {
                    out["address"] = JsonPrimitive(it)
                }
                "port" -> value.asJsonIntOrNull()?.takeIf { it in 1..65535 }?.let {
                    out["port"] = JsonPrimitive(it)
                }
                "network" -> {
                    val net = value.asJsonStringOrNull()?.trim()?.lowercase() ?: return buildJsonObject {}
                    if (net !in XHTTP_DOWNLOAD_VALID_NETWORKS) return buildJsonObject {}
                    network = net
                    if (net.isNotEmpty()) out["network"] = JsonPrimitive(net)
                }
                "security" -> {
                    val sec = value.asJsonStringOrNull()?.trim()?.lowercase() ?: return buildJsonObject {}
                    if (sec != "" && sec != "none" && sec != "tls" && sec != "reality") {
                        return buildJsonObject {}
                    }
                    security = sec
                    if (sec.isNotEmpty()) out["security"] = JsonPrimitive(sec)
                }
                "tlssettings" -> (value as? JsonObject)?.let { tlsObj ->
                    val cleaned = LinkedHashMap<String, JsonElement>()
                    for ((tk, tv) in tlsObj) {
                        when (tk.lowercase()) {
                            "allowinsecure" -> Unit
                            "fingerprint" -> tv.asJsonStringOrNull()?.takeIf { it.isNotBlank() }?.let {
                                cleaned["fingerprint"] = JsonPrimitive(safeFingerprint(it))
                            }
                            "servername" -> tv.asJsonStringOrNull()?.let { cleaned["serverName"] = JsonPrimitive(it) }
                            "alpn" -> (tv as? JsonArray)?.let { arr ->
                                val valid = arr.mapNotNull { it.asJsonStringOrNull()?.takeIf(String::isNotBlank) }
                                val invalidFromMitm = valid.size > 1 && valid.any { it.equals("fromMitm", ignoreCase = true) }
                                if (valid.isNotEmpty() && !invalidFromMitm) {
                                    cleaned["alpn"] = JsonArray(valid.map(::JsonPrimitive))
                                }
                            }
                            "pinnedpeercertsha256" -> tv.asJsonStringOrNull()
                                ?.takeIf(::isValidPinnedPeerCertSha256)
                                ?.let { cleaned["pinnedPeerCertSha256"] = JsonPrimitive(it) }
                            "verifypeercertbyname" -> tv.asJsonStringOrNull()?.let { cleaned["verifyPeerCertByName"] = JsonPrimitive(it) }
                            "echconfiglist" -> tv.asJsonStringOrNull()?.let { cleaned["echConfigList"] = JsonPrimitive(it) }
                        }
                    }
                    out["tlsSettings"] = JsonObject(cleaned)
                }
                "realitysettings" -> (value as? JsonObject)?.let { relObj ->
                    val cleaned = LinkedHashMap<String, JsonElement>()
                    for ((rk, rv) in relObj) {
                        when (rk.lowercase()) {
                            "servername" -> rv.asJsonStringOrNull()?.let { cleaned["serverName"] = JsonPrimitive(it) }
                            "fingerprint" -> rv.asJsonStringOrNull()?.let { cleaned["fingerprint"] = JsonPrimitive(safeFingerprint(it)) }
                            "publickey" -> rv.asJsonStringOrNull()?.let(::normalizedRealityPublicKey)?.let {
                                hasRealityPublicKey = true
                                cleaned["publicKey"] = JsonPrimitive(it)
                            }
                            "password" -> rv.asJsonStringOrNull()?.let(::normalizedRealityPublicKey)?.let {
                                hasRealityPublicKey = true
                                cleaned["password"] = JsonPrimitive(it)
                            }
                            "shortid" -> rv.asJsonStringOrNull()?.let(::normalizeRealityShortId)?.takeIf { it.isNotEmpty() }?.let {
                                cleaned["shortId"] = JsonPrimitive(it)
                            }
                            "spiderx" -> rv.asJsonStringOrNull()?.let { cleaned["spiderX"] = JsonPrimitive(safeSpiderX(it).ifEmpty { "/" }) }
                            "mldsa65verify" -> rv.asJsonStringOrNull()?.let(::normalizedMldsa65Verify)?.let {
                                cleaned["mldsa65Verify"] = JsonPrimitive(it)
                            }
                        }
                    }
                    if ("fingerprint" !in cleaned) {
                        cleaned["fingerprint"] = JsonPrimitive(safeFingerprint(null))
                    }
                    out["realitySettings"] = JsonObject(cleaned)
                }
                "sockopt" -> if (allowDownloadSockopt) {
                    (value as? JsonObject)?.let { sock ->
                        val dialer = sock.entries.firstOrNull { it.key.equals("dialerProxy", ignoreCase = true) }
                            ?.value?.asJsonStringOrNull()
                        val cleaned = if (dialer != null && dialer !in allowedDialerProxyTags) {
                            JsonObject(sock.filterKeys { !it.equals("dialerProxy", ignoreCase = true) })
                        } else {
                            sock
                        }
                        if (cleaned.isNotEmpty()) out["sockopt"] = cleaned
                    }
                }
                "xhttpsettings" -> (value as? JsonObject)?.let { xh ->
                    out["xhttpSettings"] = sanitizeNestedXhttpSettings(xh, allowedDialerProxyTags, allowDownloadSockopt, depth + 1)
                }
                "splithttpsettings" -> (value as? JsonObject)?.let { xh ->
                    out["splithttpSettings"] = sanitizeNestedXhttpSettings(xh, allowedDialerProxyTags, allowDownloadSockopt, depth + 1)
                }
                "wssettings" -> (value as? JsonObject)?.let {
                    out["wsSettings"] = sanitizeDownloadHeadersObject(it, dropHostHeader = false)
                }
                "grpcsettings" -> (value as? JsonObject)?.let { out["grpcSettings"] = it }
                "httpupgradesettings" -> (value as? JsonObject)?.let {
                    out["httpupgradeSettings"] = sanitizeDownloadHeadersObject(it, dropHostHeader = true)
                }
                "tcpsettings" -> (value as? JsonObject)?.let { out["tcpSettings"] = it }
                "rawsettings" -> (value as? JsonObject)?.let { out["rawSettings"] = it }
                "kcpsettings" -> (value as? JsonObject)?.let { out["kcpSettings"] = sanitizeDownloadKcpSettings(it) }
            }
        }
        if (security == "reality" && (!hasRealityPublicKey || network !in XHTTP_DOWNLOAD_REALITY_NETWORKS)) {
            return buildJsonObject {}
        }
        return JsonObject(out)
    }

    private fun sanitizeNestedXhttpSettings(
        xh: JsonObject,
        allowedDialerProxyTags: Set<String>,
        allowDownloadSockopt: Boolean,
        depth: Int,
    ): JsonObject {
        if (depth > 4) return buildJsonObject {}
        val nestedNonHostHeaders = LinkedHashMap<String, String>()
        val rawHeaders = xh.entries.lastOrNull { it.key.equals("headers", ignoreCase = true) }?.value as? JsonObject
        rawHeaders?.forEach { (k, v) ->
            if (!k.equals("host", ignoreCase = true)) {
                v.asJsonStringOrNull()?.let { nestedNonHostHeaders[k] = it }
            }
        }
        val rawMode = xh.entries.lastOrNull { it.key.equals("mode", ignoreCase = true) }?.value?.asJsonStringOrNull()
        val nestedMode = normalizeXhttpMode(rawMode)
        return sanitizeXhttpFields(
            source = xh,
            effectiveMode = nestedMode,
            outerHeaders = nestedNonHostHeaders,
            allowedDialerProxyTags = allowedDialerProxyTags,
            allowDownloadSockopt = allowDownloadSockopt,
            includeIdentityFields = true,
            depth = depth,
        )
    }

    private val KNOWN_VLESS_FLOWS = setOf("", "xtls-rprx-vision")

    private fun isValidWireGuardKey(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.length == 64 && trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return true
        }
        return decodeBase64Bytes(trimmed)?.size == 32
    }

    private fun normalizeRealityShortId(raw: String): String? {
        val cleaned = raw.trim()
            .filter { it != ':' && it != '-' && !it.isWhitespace() }
            .lowercase()
        if (cleaned.isEmpty()) return ""
        if (cleaned.length > 16 || cleaned.length % 2 != 0) return null
        if (!cleaned.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return cleaned
    }

    /**
     * A fingerprint the core will accept, substituting `chrome` for anything else.
     *
     * Not tidiness — the alternative is no tunnel. An unknown value is a hard error while the
     * document is being parsed (`infra/conf/transport_security.go:184` for REALITY, `:355` for
     * TLS), and a rejected document is the whole configuration, not the one node that carried the
     * odd spelling. A subscription with forty servers and one typo would otherwise refuse to
     * connect at all, and the message would name a field rather than a server.
     *
     * `unsafe` and `hellogolang` are known to the core and still refused here. The first turns the
     * disguise off, and the second *is* the Go ClientHello that REALITY exists to hide; a share
     * link should not be able to ask for either.
     */
    private fun safeFingerprint(requested: String?): String {
        val wanted = requested?.trim()?.lowercase().orEmpty()
        return if (wanted.isNotEmpty() && wanted in KNOWN_FINGERPRINTS) wanted else "chrome"
    }

    /**
     * What `tls.GetFingerprint` answers to, minus the two that are refused above.
     *
     * Read off the core rather than from documentation, because the list grows with every browser
     * release the maintainers add and a stale copy here would reject fingerprints that work.
     */
    private val KNOWN_FINGERPRINTS = setOf(
        "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq",
        "random", "randomized", "randomizednoalpn",
        "hellofirefox_120", "hellofirefox_148", "hellochrome_120", "hellochrome_131",
        "hellochrome_133", "helloios_13", "helloios_14", "helloedge_106", "hellosafari_26_3",
        "hello360_11_0", "helloqq_11_1", "hellorandomized", "hellorandomizedalpn",
        "hellorandomizednoalpn", "hellofirefox_auto", "hellofirefox_55", "hellofirefox_56",
        "hellofirefox_63", "hellofirefox_65", "hellofirefox_99", "hellofirefox_102",
        "hellofirefox_105", "hellochrome_auto", "hellochrome_58", "hellochrome_62",
        "hellochrome_70", "hellochrome_72", "hellochrome_83", "hellochrome_87",
        "hellochrome_96", "hellochrome_100", "hellochrome_102", "hellochrome_106_shuffle",
        "helloios_auto", "helloios_11_1", "helloios_12_1", "helloandroid_11_okhttp",
        "helloedge_85", "helloedge_auto", "hellosafari_16_0", "hellosafari_auto",
        "hello360_auto", "hello360_7_5", "helloqq_auto", "hellochrome_100_psk",
        "hellochrome_112_psk_shuf", "hellochrome_114_padding_psk_shuf", "hellochrome_115_pq",
        "hellochrome_115_pq_psk", "hellochrome_120_pq",
    )

    // ------------------------------------------------------------------ DNS

    internal fun xrayResolver(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val scheme = trimmed.substringBefore("://", missingDelimiterValue = "").lowercase()
        val normalized = when (scheme) {
            "" -> trimmed
            "udp" -> trimmed.substringAfter("://").trim()
            "https", "h2c", "tcp" -> trimmed
            "https+local", "h2c+local", "tcp+local", "quic+local" -> trimmed
            else -> return null
        }
        if (normalized.isEmpty()) return null
        val host = hostOf(normalized) ?: return null
        if (isForbiddenDnsHost(host)) return null
        return normalized
    }

    private fun JsonArrayBuilder.addDnsServer(resolved: String) {
        if ("://" !in resolved) {
            val parsed = splitHostPort(resolved)
            if (parsed != null && parsed.port != null && !parsed.host.equals("localhost", ignoreCase = true)) {
                addJsonObject {
                    put("address", parsed.host)
                    put("port", parsed.port)
                }
                return
            }
        }
        add(resolved)
    }

    private fun buildDns(settings: AppSettings, geoAvailable: Boolean, provider: CarriedProvider?): JsonObject = buildJsonObject {
        val remote = xrayResolver(settings.remoteDns)
        val direct = xrayResolver(settings.directDns)
        val directHost = direct?.let(::hostOf)
        val providers = provider?.dnsServers.orEmpty()

        if (providers.isNotEmpty()) {
            val includeUserRemote = remote != null &&
                providers.none { resolverAddress(it).equals(remote, ignoreCase = true) }
            putJsonArray("servers") {
                providers.forEach { element ->
                    if (element is JsonPrimitive && element.isString) {
                        addDnsServer(element.content)
                    } else {
                        add(element)
                    }
                }
                if (includeUserRemote) {
                    addDnsServer(remote)
                }
            }
            put("enableParallelQuery", true)
            val strategy = provider?.queryStrategy ?: "UseIP"
            put("queryStrategy", if (settings.enableIpv6) strategy else "UseIPv4")
            put("disableCache", false)
            put("tag", DNS_IN_TAG)
            return@buildJsonObject
        }

        putJsonArray("servers") {
            when (settings.routingMode) {
                RoutingMode.Direct -> direct?.let { addDnsServer(it) }
                RoutingMode.Rules -> {
                    remote?.let { addDnsServer(it) }
                    if (direct != null) {
                        if (geoAvailable) {
                            addJsonObject {
                                put("address", direct)
                                putJsonArray("domains") { add("geosite:category-ru") }
                            }
                        } else {
                            addDnsServer(direct)
                        }
                    }
                    if (remote == null && direct != null && geoAvailable) addDnsServer(FALLBACK_DNS)
                }
                RoutingMode.Global -> {
                    remote?.let { addDnsServer(it) }
                    direct?.let { addDnsServer(it) }
                }
            }
            if (direct != null && directHost != null && !isNumericAddress(directHost)) {
                addJsonObject {
                    put("address", "1.1.1.1")
                    putJsonArray("domains") { add("full:$directHost") }
                }
            }
            if (remote == null && direct == null) addDnsServer(FALLBACK_DNS)
        }
        put("queryStrategy", if (settings.enableIpv6) "UseIP" else "UseIPv4")
        put("disableCache", false)
        put("tag", DNS_IN_TAG)
    }

    /**
     * Where DNS goes when the chosen resolver stops answering, and why it is a constant.
     *
     * It has to be numeric, or the fallback would need the very thing that just failed in order to
     * be reached. It has to be somewhere with no relationship to whoever went down. And it has to
     * be the same on every install, because the point of a fallback is that it is already known to
     * work — a second resolver the user picked is a second thing that can be misconfigured.
     *
     * [FALLBACK_REMOTE_DNS_ALT] exists only so that falling back from 1.1.1.1 goes somewhere else.
     */
    const val FALLBACK_REMOTE_DNS = "https://1.1.1.1/dns-query"
    const val FALLBACK_REMOTE_DNS_ALT = "https://8.8.8.8/dns-query"

    /**
     * Names that only the carrier's own resolver can answer, and that must never ride the proxy.
     *
     * `3gppnetwork.org` is the tree the phone's IMS stack looks in to find the network it places
     * calls through — `pcscf.ims.mnc<NN>.mcc<NNN>.3gppnetwork.org` for the call server,
     * `epdg.epc.…` for Wi-Fi calling. The records live inside the operator's network and exist
     * nowhere else, so no public resolver can return them: 1.1.1.1 and 8.8.8.8 both answer
     * NXDOMAIN, honestly and uselessly.
     *
     * A journal shows the phone asking for `pcscf.ims.mnc002.mcc250.3gppnetwork.org` within
     * twenty milliseconds of every single Wi-Fi/cellular handover — which is exactly when the IMS
     * stack re-registers — and being told the name does not exist, four seconds at a time, after a
     * round trip to a proxy in Germany. Sending these to the proxy is wrong twice over: the answer
     * cannot be there, and the question says which operator the phone is on.
     *
     * What this list can and cannot do, precisely — because the obvious use of it does not work.
     *
     * It keeps a *connection* addressed to one of these names off the proxy. It cannot steer the
     * DNS lookup, and a rule that tries to is silently inert: the router matches a domain with
     * `ctx.GetTargetDomain()` (`app/router/condition.go:64`), which for a query leaving the DNS
     * module is the address of the resolver being asked — `1.1.1.1`, not the name being asked
     * about. Xray does offer per-name resolver selection, as `dns.servers[].domains`, and that is
     * where a fix belongs; but selection is only half of it, and the other half is having a
     * resolver that can answer at all. These records live inside the operator's core network, so
     * the only one that can is the resolver of the network underneath the tunnel, which nothing on
     * this side hands to the core yet. Until it does, the calls bug is not fixed by this file.
     */
    private val CARRIER_INTERNAL_DOMAINS = listOf("domain:3gppnetwork.org")

    /**
     * Names the rules mode sends through the proxy even when their address is Russian.
     *
     * `geoip:ru` decides by where an *address* is registered, and some of what is throttled here
     * is served from inside the country. YouTube's video comes from Google Global Cache nodes that
     * Google places in Russian providers' networks: a journal shows
     * `rr1---sn-4g5ednld.googlevideo.com` resolving to 173.194.182.102, which the database files
     * under RU, and the rule taking it `direct` — where the TLS handshake hung until the player
     * gave up, every retry, because every retry was sent to the same node. Even an open road would
     * not have played: the stream's URL is signed for the address the player asked from, which is
     * the proxy's. The node next to it, 173.194.187.170, went through the proxy and played.
     *
     * `domainStrategy` is `IPIfNonMatch`, so a name that matches here is routed on the name and
     * never resolved for the country rules; with sniffing on, that holds for connections the
     * application opened by address too.
     */
    private val PROXIED_DESPITE_RU_ADDRESS = listOf(
        "domain:googlevideo.com",
        "domain:youtube.com",
        "domain:youtu.be",
        "domain:ytimg.com",
        "domain:ggpht.com",
        "domain:youtube-nocookie.com",
        "domain:youtubei.googleapis.com",
    )

    /**
     * The resolver this tunnel advertises to applications, and the one address the core answers
     * for whatever the hijack setting says.
     *
     * Shared with the service rather than spelled twice, because the two have to agree exactly:
     * the service hands this address to `VpnService.Builder.addDnsServer`, and the rule built from
     * it in [buildRouting] is what makes anything answer there. Spelled in two files, a rename in
     * one of them is a phone with a resolver nobody is listening on.
     */
    const val TUN_DNS_V4 = "172.19.0.2"

    /**
     * The addresses the service gives the tunnel's interface, and their prefixes.
     *
     * Arbitrary and private on purpose — nothing routes to them, and they exist so the interface
     * has a family to install a default route for. The same pair the sing-box configuration used,
     * kept so a phone upgrading across the port sees no change.
     *
     * Here rather than in the service for the reason [TUN_DNS_V4] is: [buildRouting] drops whatever
     * is addressed to the subnet they make, and a subnet spelled in two files drifts.
     */
    const val TUN_ADDRESS_V4 = "172.19.0.1"
    const val TUN_PREFIX_V4 = 30
    const val TUN_ADDRESS_V6 = "fdfe:dcba:9876::1"
    const val TUN_PREFIX_V6 = 126

    /**
     * How long a flow may carry nothing before the core closes it, in seconds.
     *
     * Thirty minutes rather than the core's own five. See the `policy` block in [buildConfig] for
     * what the five cost.
     */
    private const val CONN_IDLE_SECONDS = 1800

    /**
     * How long a connection lives after one of its directions has finished, in seconds.
     *
     * The core's own default is one. See the `policy` block in [buildConfig].
     */
    private const val HALF_CLOSED_SECONDS = 30

    /** Used when everything the user chose turned out to be unexpressible; see [buildDns]. */
    private const val FALLBACK_DNS = FALLBACK_REMOTE_DNS

    /** Matches `AppSettings.remoteDns`, and is what [isShippedResolver] compares against. */
    const val DEFAULT_REMOTE_DNS = "https://1.1.1.1/dns-query"

    /**
     * Not the platform resolver, and that is load-bearing rather than a style choice.
     *
     * The temptation on both cores is to name the system resolver and let Android answer. On
     * sing-box that meant `"local"`, which fell through to a generic Go implementation reading
     * `/etc/resolv.conf`; that file does not exist on Android, its own fallback is `127.0.0.1:53`,
     * and nothing runs a resolver on this device's loopback — so every direct lookup failed
     * outright, on every install. Not a leak: a dead resolver.
     *
     * Xray offers the same trap under a different name. `localhost` in `dns.servers` builds a
     * server backed by Go's `net.DefaultResolver` (`app/dns/nameserver_local.go`), which lands in
     * exactly the same place for exactly the same reason, and additionally cannot follow the DNS of
     * the network the phone moves onto. So the default is a plain address, and the platform
     * resolver stays out of the list until something on this side actually bridges it.
     */
    const val DEFAULT_DIRECT_DNS = "8.8.8.8"

    /**
     * Whether the resolver in force is the one the app ships with rather than one the user chose.
     *
     * The distinction decides whether the watchdog may replace it on its own. Replacing a resolver
     * somebody deliberately configured is not a repair, it is a surprise — and the price of getting
     * it wrong was every open connection on the phone.
     *
     * Matched on the string the tunnel actually queries, so it holds whether the value arrived as
     * the untouched default, as the same URL typed into the field by hand, or as a DNS profile that
     * happens to name it.
     */
    fun isShippedResolver(resolver: String, mode: RoutingMode): Boolean =
        resolver == if (mode == RoutingMode.Direct) DEFAULT_DIRECT_DNS else DEFAULT_REMOTE_DNS

    /**
     * The resolver [build] would put in place of [primary]. Exposed so the journal can name it
     * before the switch happens, rather than leaving the user to infer it from a working tunnel.
     */
    fun fallbackResolver(primary: String): String =
        if (addressOf(primary) == addressOf(FALLBACK_REMOTE_DNS)) {
            FALLBACK_REMOTE_DNS_ALT
        } else {
            FALLBACK_REMOTE_DNS
        }

    /** The bare host of a resolver written either as an address or as a URL. */
    private fun addressOf(value: String): String =
        hostOf(value.trim().ifEmpty { DEFAULT_REMOTE_DNS }).orEmpty()

    // ------------------------------------------------------------------ Routing

    private fun buildRouting(
        settings: AppSettings,
        geoAvailable: Boolean,
        geoKnown: (String) -> Boolean,
        provider: CarriedProvider?,
        hasProbe: Boolean,
    ): JsonObject =
        buildJsonObject {
            put("domainStrategy", "IPIfNonMatch")

            // The balancer is what makes a server switch a pointer move rather than a rebuilt
            // tunnel. Every rule below names it instead of an outbound, and `yumi.SelectOutbound`
            // pins it — see the tag constants at the top for why both sides spell it out.
            putJsonArray("balancers") {
                addJsonObject {
                    put("tag", BALANCER_TAG)
                    putJsonArray("selector") { add(NODE_TAG_PREFIX) }
                }
            }

            putJsonArray("rules") {
                val providerDns = provider?.dnsServers.orEmpty()
                if (providerDns.isNotEmpty()) providerDnsRules(providerDns, settings) else dnsRules(settings)

                // Unconditional, and that is the difference between a setting and a trapdoor.
                //
                // The service advertises [TUN_DNS_V4] to every application in the tunnel, always —
                // it is the resolver they were handed, and they will use it whatever this setting
                // says. Only the rule below made anything answer there, so turning the hijack off
                // used to leave the whole tunnel pointed at an address where nobody was listening:
                // the query fell through to the ordinary rules, matched the private ranges of the
                // LAN bypass — 172.19.0.2 is inside 172.16.0.0/12 — and went out of the physical
                // interface addressed to an interface that only exists inside this phone. Not a
                // weaker setting: no DNS at all.
                //
                // Nor can the service simply stop advertising a resolver when the hijack is off.
                // `netd` falls back to the default network's nameservers for a VPN that declares
                // none (`NetworkController.cpp`, `getNetworkForDnsLocked`), so the tunnel would
                // carry the traffic while the physical network resolved the names — every lookup
                // in the clear, which is the one outcome worse than none.
                //
                // So the core always answers its own resolver, and the setting means what its name
                // says: whether queries addressed *elsewhere* are taken as well.
                addJsonObject {
                    put("type", "field")
                    putJsonArray("ip") { add("$TUN_DNS_V4/32") }
                    put("port", "53")
                    put("outboundTag", DNS_TAG)
                }

                // Everything else addressed to the tunnel's own subnet is dropped, ahead of the LAN
                // bypass, because sending it anywhere sends it round.
                //
                // A /30 has a broadcast address, 172.19.0.3, and the kernel's `local` table — read
                // before any of the rules that honour `VpnService.protect` — routes a packet for it
                // back into the interface it belongs to, protected socket or not. A journal from a
                // friend's phone caught what that costs. Some application there broadcast to every
                // interface it had; the LAN bypass sent the datagram `direct`, freedom sent it from
                // a new port straight back into the tunnel, and the core took that for a new flow
                // and sent it again — thirty-eight thousand journal lines in a few seconds, each
                // turn a UDP port held for [CONN_IDLE_SECONDS]. The second time it happened, twelve
                // minutes later with the first run's ports still held, the phone ran out of them:
                // `bind: address already in use` for every socket the core opened, Hysteria's QUIC
                // and the DNS among them. Every server looked dead, the watchdog measured the
                // spares through the same starved core, found none alive, and stayed put until the
                // tunnel was turned off.
                //
                // The resolver above is the one address in the subnet anything answers at, so
                // nothing that works is lost here.
                addJsonObject {
                    put("type", "field")
                    putJsonArray("ip") {
                        add(subnetOf(TUN_ADDRESS_V4, TUN_PREFIX_V4))
                        add(subnetOf(TUN_ADDRESS_V6, TUN_PREFIX_V6))
                    }
                    put("outboundTag", BLOCK_TAG)
                }

                // Loopback traffic arriving via tun-in must always be blocked ahead of hijackDns,
                // bypassLan, and provider rules so excluded/tunnelled apps cannot reach host loopback
                // services through the tunnel.
                addJsonObject {
                    put("type", "field")
                    putJsonArray("inboundTag") { add(TUN_TAG) }
                    putJsonArray("ip") {
                        add("127.0.0.0/8")
                        add("::1/128")
                    }
                    put("outboundTag", BLOCK_TAG)
                }

                if (settings.hijackDns) {
                    addJsonObject {
                        put("type", "field")
                        put("port", "53")
                        put("outboundTag", DNS_TAG)
                    }
                }

                // Whatever the mode says. A call signalling path that comes out in another
                // country is not a call signalling path; see [CARRIER_INTERNAL_DOMAINS].
                addJsonObject {
                    put("type", "field")
                    putJsonArray("domain") { CARRIER_INTERNAL_DOMAINS.forEach { add(it) } }
                    put("outboundTag", DIRECT_TAG)
                }

                // The probe measures the tunnel, so it has to ride it whatever the routing mode
                // says.
                if (hasProbe) {
                    addJsonObject {
                        put("type", "field")
                        putJsonArray("inboundTag") { add(PROBE_TAG) }
                        put("balancerTag", BALANCER_TAG)
                    }
                }

                if (settings.blockQuic) {
                    addJsonObject {
                        put("type", "field")
                        put("port", "443")
                        put("network", "udp")
                        put("outboundTag", BLOCK_TAG)
                    }
                }

                if (settings.bypassLan) {
                    addJsonObject {
                        put("type", "field")
                        // Spelled out rather than written as `geoip:private`, so that reaching the
                        // router, the printer or a phone on the same Wi-Fi does not depend on a
                        // twenty-three megabyte database having finished downloading. These ranges
                        // are fixed by the RFCs that reserved them and will not change.
                        putJsonArray("ip") { PRIVATE_RANGES.forEach { add(it) } }
                        put("outboundTag", DIRECT_TAG)
                    }
                }

                if (!settings.enableIpv6) {
                    addJsonObject {
                        put("type", "field")
                        putJsonArray("ip") { add("::/0") }
                        put("outboundTag", BLOCK_TAG)
                    }
                }

                addCustomRules(settings.customRules, geoAvailable, geoKnown)

                provider?.rules?.forEach { add(it) }

                if (settings.blockAds && geoAvailable) {
                    addJsonObject {
                        put("type", "field")
                        putJsonArray("domain") { add("geosite:category-ads-all") }
                        put("outboundTag", BLOCK_TAG)
                    }
                }

                when (settings.routingMode) {
                    RoutingMode.Global -> Unit
                    RoutingMode.Direct -> addJsonObject {
                        put("type", "field")
                        put("network", "tcp,udp")
                        put("outboundTag", DIRECT_TAG)
                    }
                    // Without the databases this is the same as Global: everything goes through the
                    // proxy. Saying so by omission rather than by an unresolvable rule is the whole
                    // point — the alternative is a configuration the core refuses to load.
                    RoutingMode.Rules -> if (geoAvailable) {
                        // Before the country rules, by name, so the address is never asked about;
                        // see [PROXIED_DESPITE_RU_ADDRESS].
                        addJsonObject {
                            put("type", "field")
                            putJsonArray("domain") { PROXIED_DESPITE_RU_ADDRESS.forEach { add(it) } }
                            put("balancerTag", BALANCER_TAG)
                        }
                        addJsonObject {
                            put("type", "field")
                            putJsonArray("domain") { add("geosite:category-ru") }
                            put("outboundTag", DIRECT_TAG)
                        }
                        addJsonObject {
                            put("type", "field")
                            putJsonArray("ip") { add("geoip:ru") }
                            put("outboundTag", DIRECT_TAG)
                        }
                    }
                }

                // Last, and not optional. The core's default for unmatched traffic is the *first
                // outbound*, which is one specific server — so without this the balancer would be
                // bypassed by everything no earlier rule happened to name.
                addJsonObject {
                    put("type", "field")
                    put("network", "tcp,udp")
                    put("balancerTag", BALANCER_TAG)
                }
            }
        }

    private fun JsonArrayBuilder.addCustomRules(
        rules: CustomRules,
        geoAvailable: Boolean,
        geoKnown: (String) -> Boolean,
    ) {
        if (rules.isEmpty) return
        val buckets = listOf(
            rules.block to ("outboundTag" to BLOCK_TAG),
            rules.proxy to ("balancerTag" to BALANCER_TAG),
            rules.direct to ("outboundTag" to DIRECT_TAG),
        )
        for ((entries, target) in buckets) {
            val kept = entries.filter { keepsEntry(it, geoAvailable, geoKnown) }
            if (kept.isEmpty()) continue
            val (ips, domains) = kept.partition(CustomRules::isAddress)
            if (domains.isNotEmpty()) {
                addJsonObject {
                    put("type", "field")
                    putJsonArray("domain") { domains.forEach { add(it) } }
                    put(target.first, target.second)
                }
            }
            if (ips.isNotEmpty()) {
                addJsonObject {
                    put("type", "field")
                    putJsonArray("ip") { ips.forEach { add(it) } }
                    put(target.first, target.second)
                }
            }
        }
    }

    private fun JsonArrayBuilder.providerDnsRules(servers: List<JsonElement>, settings: AppSettings) {
        val bootstrapHosts = (
            servers.mapNotNull { server -> resolverAddress(server)?.let(::hostOf)?.takeUnless(::isNumericAddress) } +
                listOfNotNull(xrayResolver(settings.remoteDns)?.let(::hostOf)?.takeUnless(::isNumericAddress))
        ).distinct()
        bootstrapHosts.forEach { host ->
            addJsonObject {
                put("type", "field")
                putJsonArray("inboundTag") { add(DNS_IN_TAG) }
                putJsonArray("domain") { add("full:$host") }
                put("outboundTag", DIRECT_TAG)
            }
        }
        addJsonObject {
            put("type", "field")
            putJsonArray("inboundTag") { add(DNS_IN_TAG) }
            put("balancerTag", BALANCER_TAG)
        }
    }

    /**
     * Where the core's own DNS traffic goes, split three ways rather than sent one way.
     *
     * The prototype sent everything the DNS app dialled out directly, reasoning that a lookup
     * through a tunnel that is not up yet deadlocks on its own name resolution. That is true of
     * exactly one query — the bootstrap for a resolver named by domain — and false of the rest:
     * sending the *encrypted* query out directly hands the ISP the list of names being asked, which
     * under a censor is the thing DoH was chosen to prevent.
     *
     * So:
     *
     *  1. the direct resolver's own address goes direct, because that is what "direct" means;
     *  2. a remote resolver named by domain gets its bootstrap lookup sent direct, because there is
     *     no tunnel to resolve it through yet;
     *  3. everything else the DNS app dials — which is the encrypted query itself — rides the proxy.
     *
     * `https://` is dispatched through the routing rules and `https+local://` is not
     * (`app/dns/nameserver.go:56-62`), so a user who picks the local form opts out of 3 by choosing
     * it, and no rule here can or should override that.
     */
    private fun JsonArrayBuilder.dnsRules(settings: AppSettings) {
        val directHost = xrayResolver(settings.directDns)?.let(::hostOf)
        if (directHost != null) {
            addJsonObject {
                put("type", "field")
                putJsonArray("inboundTag") { add(DNS_IN_TAG) }
                if (isNumericAddress(directHost)) {
                    putJsonArray("ip") { add(directHost) }
                } else {
                    putJsonArray("domain") { add("full:$directHost") }
                }
                put("outboundTag", DIRECT_TAG)
            }
        }

        if (settings.routingMode == RoutingMode.Direct) {
            // Nothing is proxied in this mode, so there is no third case and no bootstrap: every
            // remaining query follows the same road as the traffic it is resolving for.
            addJsonObject {
                put("type", "field")
                putJsonArray("inboundTag") { add(DNS_IN_TAG) }
                put("outboundTag", DIRECT_TAG)
            }
            return
        }

        addJsonObject {
            put("type", "field")
            putJsonArray("inboundTag") { add(DNS_IN_TAG) }
            put("balancerTag", BALANCER_TAG)
        }
    }

    /** The host a resolver address points at, with scheme, userinfo, path and port removed. */
    private fun hostOf(resolver: String): String? = extractAuthorityHost(resolver)

    // RFC 1918 / RFC 3927 / RFC 4193 / RFC 4291 local ranges plus RFC 6598 CGNAT/Tailscale
    // (100.64.0.0/10) and Radmin VPN virtual LAN (26.0.0.0/8).
    private val PRIVATE_RANGES = listOf(
        "10.0.0.0/8",
        "172.16.0.0/12",
        "192.168.0.0/16",
        "169.254.0.0/16",
        "100.64.0.0/10",
        "26.0.0.0/8",
        "fc00::/7",
        "fe80::/10",
    )

    /**
     * [address]/[prefix] with the host bits cleared: the subnet written the way a routing rule
     * reads it, rather than trusting the core to mask an interface address for us.
     */
    private fun subnetOf(address: String, prefix: Int): String {
        // A literal, so no lookup happens.
        val bytes = InetAddress.getByName(address).address
        for (index in bytes.indices) {
            val kept = (prefix - index * 8).coerceIn(0, 8)
            bytes[index] = (bytes[index].toInt() and (0xFF00 ushr kept)).toByte()
        }
        val formatted = if (bytes.size == 16) {
            formatIpv6Canonical(bytes)
        } else {
            InetAddress.getByAddress(bytes).hostAddress
        }
        return "$formatted/$prefix"
    }

    /** RFC 5952 canonical IPv6 compression so JVM and Android emit identical CIDR strings (e.g. `fdfe:dcba:9876::`). */
    private fun formatIpv6Canonical(bytes: ByteArray): String {
        val hextets = IntArray(8) { i ->
            ((bytes[i * 2].toInt() and 0xFF) shl 8) or (bytes[i * 2 + 1].toInt() and 0xFF)
        }
        var bestStart = -1
        var bestLen = 0
        var curStart = -1
        var curLen = 0
        for (i in 0 until 8) {
            if (hextets[i] == 0) {
                if (curStart < 0) curStart = i
                curLen++
                if (curLen > bestLen) {
                    bestStart = curStart
                    bestLen = curLen
                }
            } else {
                curStart = -1
                curLen = 0
            }
        }
        if (bestLen < 2) {
            return hextets.joinToString(":") { it.toString(16) }
        }
        val sb = StringBuilder()
        var i = 0
        while (i < 8) {
            if (i == bestStart) {
                sb.append("::")
                i += bestLen
                continue
            }
            if (i > 0 && i != bestStart + bestLen) {
                sb.append(':')
            }
            sb.append(hextets[i].toString(16))
            i++
        }
        return sb.toString()
    }

    private fun LogLevel.toXrayLevel(): String = when (this) {
        LogLevel.Trace -> "debug"
        LogLevel.Debug -> "debug"
        LogLevel.Info -> "info"
        LogLevel.Warn -> "warning"
        LogLevel.Error -> "error"
    }
}
