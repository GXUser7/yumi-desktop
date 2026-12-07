package com.mydrop.vpn.core.xray

import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.NodeGroup
import com.mydrop.vpn.core.model.ProbeEndpoint
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.RealityOptions
import com.mydrop.vpn.core.model.RoutingMode
import com.mydrop.vpn.core.model.TlsOptions
import com.mydrop.vpn.core.model.TransportOptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the core will and will not accept, asserted against the document rather than against the
 * builder.
 *
 * These are not tests of Kotlin. Every one of them stands for a way the core refuses a
 * configuration or, worse, accepts one and carries nothing — the failures that cost afternoons in
 * this project, written down so the next edit trips over them here instead of on a phone.
 */
class XrayConfigFactoryTest {

    // ------------------------------------------------------------------ Fixtures

    private fun node(
        id: String = "n1",
        name: String = "Server",
        server: String = "example.com",
        port: Int = 443,
        settings: ProxySettings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-555555555555"),
        tls: TlsOptions? = null,
        transport: TransportOptions? = null,
    ) = ProxyNode(
        id = id,
        name = name,
        server = server,
        port = port,
        settings = settings,
        tls = tls,
        transport = transport,
    )

    private fun validWgKey(seed: Int = 1): String =
        java.util.Base64.getEncoder().encodeToString(ByteArray(32) { (it + seed).toByte() })

    private fun validRealityKey(seed: Int = 1): String =
        java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(ByteArray(32) { (it + seed).toByte() })

    private val settings = AppSettings()

    private fun build(
        vararg nodes: ProxyNode,
        settings: AppSettings = this.settings,
        probe: ProbeEndpoint? = null,
        geoAvailable: Boolean = true,
    ): JsonObject {
        val list = nodes.toList()
        val document = XrayConfigFactory.build(
            nodes = list,
            selected = list.first(),
            settings = settings,
            probe = probe,
            geoAvailable = geoAvailable,
        )
        return Json.parseToJsonElement(document.json).jsonObject
    }

    private fun JsonObject.outbounds(): List<JsonObject> =
        this["outbounds"]!!.jsonArray.map { it.jsonObject }

    private fun JsonObject.rules(): List<JsonObject> =
        this["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }

    private fun JsonObject.outboundNamed(tag: String): JsonObject =
        outbounds().first { it["tag"]?.jsonPrimitive?.content == tag }

    private fun JsonObject.dnsRules(): List<JsonObject> =
        rules().filter { rule ->
            rule["inboundTag"]?.jsonArray?.any {
                it.jsonPrimitive.content == XrayConfigFactory.DNS_IN_TAG
            } == true
        }

    // ------------------------------------------------------------------ Timeouts

    /**
     * Xray's own default here is five minutes, and leaving the key out is a decision to accept it.
     *
     * Five minutes reaps any flow that goes quiet — which is what a push connection does by design
     * between messages, for far longer than that. The core then drops the tun side without an RST
     * the phone can see, so the notification socket is not reconnected, it is simply never used
     * again. Asserted rather than trusted because the symptom is silence: nothing fails, nothing is
     * logged, and the tunnel goes on passing every health check.
     */
    @Test
    fun `idle connections outlive a push heartbeat`() {
        val level0 = build(node())["policy"]!!.jsonObject["levels"]!!.jsonObject["0"]!!.jsonObject
        val idle = level0["connIdle"]!!.jsonPrimitive.content.toInt()

        assertTrue("connIdle $idle s is under Firebase's half-hour heartbeat", idle >= 1800)
    }

    /**
     * One second is what the core replaces the idle timeout with once a direction finishes, and it
     * is far too little for a connection that is supposed to sit quietly waiting to be spoken to.
     */
    @Test
    fun `a half-closed connection is not shot within the second`() {
        val level0 = build(node())["policy"]!!.jsonObject["levels"]!!.jsonObject["0"]!!.jsonObject

        listOf("uplinkOnly", "downlinkOnly").forEach { key ->
            val seconds = level0[key]!!.jsonPrimitive.content.toInt()
            assertTrue("$key is $seconds s", seconds >= 15)
            // Zero reads as "no limit" and means "expire now" — see ActivityTimer.SetTimeout.
            assertTrue("$key must never be zero", seconds > 0)
        }
    }

    /** The counters are what the connect screen reads; they were here first and stay. */
    @Test
    fun `outbound byte counters survive the policy block`() {
        val system = build(node())["policy"]!!.jsonObject["system"]!!.jsonObject

        assertTrue(system["statsOutboundUplink"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(system["statsOutboundDownlink"]!!.jsonPrimitive.content.toBoolean())
    }

    // ------------------------------------------------------------------ The DNS hijack setting

    private fun JsonObject.dnsCatchRules(): List<JsonObject> =
        rules().filter { it["port"]?.jsonPrimitive?.content == "53" }

    /**
     * Turning the hijack off must weaken the setting, not remove DNS from the phone.
     *
     * The tunnel advertises [XrayConfigFactory.TUN_DNS_V4] to applications whatever this setting
     * says, so something has to answer there. When the only port-53 rule was the hijack itself,
     * turning it off left every application in the tunnel pointed at an address with nobody
     * listening — and the query did not even fail quickly, it matched the LAN bypass and went out
     * of the physical interface addressed to an interface that exists only inside the phone.
     */
    @Test
    fun `the core answers its own resolver with the hijack off`() {
        val rules = build(node(), settings = settings.copy(hijackDns = false)).dnsCatchRules()
        val own = rules.filter { rule ->
            rule["ip"]?.jsonArray?.any {
                it.jsonPrimitive.content.startsWith(XrayConfigFactory.TUN_DNS_V4)
            } == true
        }

        assertEquals("exactly one rule may claim the tunnel's own resolver", 1, own.size)
        assertEquals(XrayConfigFactory.DNS_TAG, own.single()["outboundTag"]?.jsonPrimitive?.content)
    }

    /** And with the hijack off, nothing claims queries addressed anywhere else. */
    @Test
    fun `queries addressed elsewhere are taken only when the hijack is on`() {
        val off = build(node(), settings = settings.copy(hijackDns = false)).dnsCatchRules()
        assertTrue("a blanket port-53 rule survived the setting being off", off.all { it["ip"] != null })

        val on = build(node(), settings = settings.copy(hijackDns = true)).dnsCatchRules()
        assertTrue("nothing claims port 53 in general with the hijack on", on.any { it["ip"] == null })
    }

    // ------------------------------------------------------------------ The tunnel's own subnet

    /**
     * Whatever else is addressed to the tunnel's subnet is dropped before the LAN bypass can send
     * it `direct`: its broadcast address routes back into the tunnel even from a protected socket,
     * and each turn of that loop held a UDP port until the phone had none left.
     */
    @Test
    fun `the tunnel's own subnet is dropped ahead of the lan bypass`() {
        val rules = build(node(), settings = settings.copy(bypassLan = true)).rules()
        // The v6 half is only checked loosely: how an address is written back out differs between
        // the JVM and Android, and the core reads either.
        val own = rules.indexOfFirst { rule ->
            val ips = rule["ip"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
            "172.19.0.0/30" in ips && ips.any { it.startsWith("fdfe:dcba:9876:") && it.endsWith("/126") }
        }
        val resolver = rules.indexOfFirst { rule ->
            rule["ip"]?.jsonArray?.any { it.jsonPrimitive.content == "${XrayConfigFactory.TUN_DNS_V4}/32" } == true
        }
        val lan = rules.indexOfFirst { rule ->
            rule["ip"]?.jsonArray?.any { it.jsonPrimitive.content == "172.16.0.0/12" } == true
        }

        assertTrue("no rule drops the tunnel's subnet", own >= 0)
        assertEquals(XrayConfigFactory.BLOCK_TAG, rules[own]["outboundTag"]?.jsonPrimitive?.content)
        assertTrue("the resolver has to be answered before its subnet is dropped", resolver in 0 until own)
        assertTrue("the lan bypass would send the subnet round first", own < lan)
    }

    // ------------------------------------------------------------------ The carrier's own names

    /**
     * A connection addressed to the operator's own tree goes out of the phone, not to the proxy.
     *
     * This is all the list can do from here, and the test says so on purpose. Steering the *DNS
     * lookup* for these names cannot be expressed as a routing rule: the router matches a domain
     * with `ctx.GetTargetDomain()`, which for a query leaving the DNS module is the resolver's own
     * address rather than the name being looked up. A rule written that way passes review, passes
     * a shape assertion like this one, and matches nothing at runtime — which is how the first
     * version of this fix was written.
     */
    @Test
    fun `connections to carrier internal names leave the phone directly`() {
        val rule = build(node()).rules().first { rule ->
            rule["domain"]?.jsonArray?.any { it.jsonPrimitive.content.endsWith("3gppnetwork.org") } == true
        }

        assertEquals(XrayConfigFactory.DIRECT_TAG, rule["outboundTag"]?.jsonPrimitive?.content)
        assertNull(rule["balancerTag"])
        assertNull("a dns-in rule cannot see the queried name; see the doc comment", rule["inboundTag"])
    }

    // ------------------------------------------------------------------ The balancer contract

    /**
     * The binding selects candidates with `strings.HasPrefix(tag, selector)`, so a node tag that
     * does not start with the selector is a server the balancer cannot see — and a balancer with no
     * candidates hands every connection to the fallback, silently.
     */
    @Test
    fun `every node tag matches the balancer selector`() {
        val config = build(node(id = "a"), node(id = "b"))
        val selector = config["routing"]!!.jsonObject["balancers"]!!.jsonArray
            .single().jsonObject["selector"]!!.jsonArray
            .single().jsonPrimitive.content

        val nodeTags = listOf("a", "b").map(XrayConfigFactory::nodeTag)
        assertTrue(nodeTags.all { it.startsWith(selector) })
        assertTrue(nodeTags.all { tag -> config.outbounds().any { it["tag"]?.jsonPrimitive?.content == tag } })
    }

    /** The plumbing outbounds must fall outside the selector, or the balancer routes into `direct`. */
    @Test
    fun `direct block and dns outbounds are not balancer candidates`() {
        val config = build(node())
        val selector = config["routing"]!!.jsonObject["balancers"]!!.jsonArray
            .single().jsonObject["selector"]!!.jsonArray
            .single().jsonPrimitive.content

        listOf(
            XrayConfigFactory.DIRECT_TAG,
            XrayConfigFactory.BLOCK_TAG,
            XrayConfigFactory.DNS_TAG,
        ).forEach { assertFalse("$it must not match $selector", it.startsWith(selector)) }
    }

    /**
     * The core's default for traffic no rule matched is the *first outbound* — one specific server.
     * Without a catch-all naming the balancer, a switch would leave part of the traffic behind on
     * whichever node happened to be first.
     */
    @Test
    fun `the last rule sends everything left to the balancer`() {
        val last = build(node()).rules().last()
        assertEquals(XrayConfigFactory.BALANCER_TAG, last["balancerTag"]?.jsonPrimitive?.content)
        assertEquals("tcp,udp", last["network"]?.jsonPrimitive?.content)
        assertNull("outboundTag wins over balancerTag when both are present", last["outboundTag"])
    }

    /** Every rule has to point somewhere the document actually declares. */
    @Test
    fun `no rule names an outbound that does not exist`() {
        val config = build(node(id = "a"), node(id = "b"), probe = ProbeEndpoint(1080, "u", "p"))
        val tags = config.outbounds().map { it["tag"]!!.jsonPrimitive.content }.toSet()

        config.rules().forEach { rule ->
            rule["outboundTag"]?.jsonPrimitive?.content?.let {
                assertTrue("rule points at unknown outbound $it", it in tags)
            }
            rule["balancerTag"]?.jsonPrimitive?.content?.let {
                assertEquals(XrayConfigFactory.BALANCER_TAG, it)
            }
        }
    }

    /** The pinned tag goes straight to `yumi.Start`, which refuses one the document does not hold. */
    @Test
    fun `the pinned tag is the selected node and appears first`() {
        val nodes = listOf(node(id = "a"), node(id = "b"))
        val document = XrayConfigFactory.build(nodes = nodes, selected = nodes[1], settings = settings)

        assertEquals(XrayConfigFactory.nodeTag("b"), document.pinnedTag)
        assertEquals(XrayConfigFactory.nodeTag("b"), document.nodeTags.first())
        assertTrue(document.pinnedTag in document.nodeTags)
    }

    // ------------------------------------------------------------------ Per-protocol fields

    /**
     * The lesson from the sing-box side of this app, asserted here so it cannot repeat: that
     * factory writes `server` and `server_port` before it knows the protocol, and a `direct` node
     * therefore produces a document the core refuses outright — no tunnel at all, for every server.
     */
    @Test
    fun `a direct node carries no address fields and no stream settings`() {
        val config = build(node(settings = ProxySettings.Direct))
        val outbound = config.outboundNamed(XrayConfigFactory.nodeTag("n1"))

        assertEquals("freedom", outbound["protocol"]!!.jsonPrimitive.content)
        assertNull(outbound["server"])
        assertNull(outbound["server_port"])
        assertNull(outbound["streamSettings"])
    }

    /** Mandatory on every VLESS user, and the one field with no sing-box counterpart at all. */
    @Test
    fun `vless users always declare encryption`() {
        val config = build(node())
        val user = config.outboundNamed(XrayConfigFactory.nodeTag("n1"))["settings"]!!
            .jsonObject["vnext"]!!.jsonArray.single().jsonObject["users"]!!.jsonArray
            .single().jsonObject

        assertEquals("none", user["encryption"]!!.jsonPrimitive.content)
    }

    /**
     * `ProxyNode.address` is a display string, and Xray takes any string as a domain name — so
     * `"example.com:443"` in an address field loads without complaint and then resolves to nothing.
     */
    @Test
    fun `addresses never carry the port`() {
        val config = build(node(settings = ProxySettings.Trojan(password = "p")))
        val server = config.outboundNamed(XrayConfigFactory.nodeTag("n1"))["settings"]!!
            .jsonObject["servers"]!!.jsonArray.single().jsonObject

        assertEquals("example.com", server["address"]!!.jsonPrimitive.content)
        assertEquals(443, server["port"]!!.jsonPrimitive.content.toInt())
    }

    /**
     * The credential is not in `settings` — `users` there belongs to the server config, and a
     * password put in it produces an outbound that dials, completes nothing, and reports no error.
     */
    @Test
    fun `hysteria2 keeps its password in the stream settings`() {
        val config = build(node(settings = ProxySettings.Hysteria2(password = "secret")))
        val outbound = config.outboundNamed(XrayConfigFactory.nodeTag("n1"))

        assertNull(outbound["settings"]!!.jsonObject["users"])
        assertNull(outbound["settings"]!!.jsonObject["password"])
        assertEquals("hysteria", outbound["streamSettings"]!!.jsonObject["network"]!!.jsonPrimitive.content)
        assertEquals(
            "secret",
            outbound["streamSettings"]!!.jsonObject["hysteriaSettings"]!!
                .jsonObject["auth"]!!.jsonPrimitive.content,
        )
        // No unencrypted form of it exists; a link naming no TLS gets it anyway.
        assertEquals("tls", outbound["streamSettings"]!!.jsonObject["security"]!!.jsonPrimitive.content)
    }

    /** Salamander is a packet mask in Xray, not a field on the protocol. Emitted as `obfs` it is ignored. */
    @Test
    fun `hysteria2 obfuscation and bandwidth land in finalmask`() {
        val config = build(
            node(
                settings = ProxySettings.Hysteria2(
                    password = "secret",
                    obfsType = "salamander",
                    obfsPassword = "mask",
                    upMbps = 50,
                    downMbps = 200,
                ),
            ),
        )
        val stream = config.outboundNamed(XrayConfigFactory.nodeTag("n1"))["streamSettings"]!!.jsonObject
        assertNull(stream["hysteriaSettings"]!!.jsonObject["obfs"])

        val mask = stream["finalmask"]!!.jsonObject
        assertEquals(
            "salamander",
            mask["udp"]!!.jsonArray.single().jsonObject["type"]!!.jsonPrimitive.content,
        )
        val quic = mask["quicParams"]!!.jsonObject
        assertEquals("brutal", quic["congestion"]!!.jsonPrimitive.content)
        assertEquals("50mbps", quic["brutalUp"]!!.jsonPrimitive.content)
        assertEquals("200mbps", quic["brutalDown"]!!.jsonPrimitive.content)
    }

    /**
     * Broken on the sing-box side of this app — that factory still emits the pre-1.11 shape with
     * `peer_public_key`, which the pinned core dropped. Porting is what fixes it, so it is asserted.
     */
    @Test
    fun `wireguard is a peer with an endpoint and no stream layer`() {
        val priv = validWgKey(1)
        val config = build(
            node(
                server = "wg.example.com",
                port = 51820,
                settings = ProxySettings.WireGuard(
                    privateKey = priv,
                    peerPublicKey = "pub",
                    localAddresses = listOf("10.0.0.2/32"),
                    reserved = listOf(1, 2, 3),
                ),
            ),
        )
        val outbound = config.outboundNamed(XrayConfigFactory.nodeTag("n1"))
        assertEquals("wireguard", outbound["protocol"]!!.jsonPrimitive.content)
        assertNull("wireguard has no stream layer to give it", outbound["streamSettings"])

        val settings = outbound["settings"]!!.jsonObject
        assertEquals(priv, settings["secretKey"]!!.jsonPrimitive.content)
        assertNull("the pre-1.11 sing-box spelling has no place here", settings["peer_public_key"])

        val peer = settings["peers"]!!.jsonArray.single().jsonObject
        assertEquals("pub", peer["publicKey"]!!.jsonPrimitive.content)
        assertEquals("wg.example.com:51820", peer["endpoint"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an ipv6 wireguard endpoint is bracketed`() {
        val config = build(
            node(
                server = "2001:db8::1",
                port = 51820,
                settings = ProxySettings.WireGuard(privateKey = validWgKey(2), peerPublicKey = "pub"),
            ),
        )
        val peer = config.outboundNamed(XrayConfigFactory.nodeTag("n1"))["settings"]!!
            .jsonObject["peers"]!!.jsonArray.single().jsonObject
        assertEquals("[2001:db8::1]:51820", peer["endpoint"]!!.jsonPrimitive.content)
    }

    // ------------------------------------------------------------------ TLS

    /**
     * v26.7.28 answers `allowInsecure` with a hard removed-feature error, so one node carrying it
     * stops the core from starting for all of them.
     */
    @Test
    fun `allowInsecure never appears and the node is reported instead`() {
        val nodes = listOf(node(name = "Self-signed", tls = TlsOptions(insecure = true)))
        val document = XrayConfigFactory.build(nodes, nodes.first(), settings)

        assertFalse(document.json.contains("allowInsecure"))
        assertEquals(listOf("Self-signed"), document.verificationForced)
    }

    /** REALITY brings its own verification, so its nodes are not what the report above is about. */
    @Test
    fun `a reality node is not reported as forced verification`() {
        val pbk = validRealityKey(1)
        val nodes = listOf(
            node(
                tls = TlsOptions(
                    insecure = true,
                    serverName = "decoy.example.com",
                    reality = RealityOptions(publicKey = pbk, shortId = "ab", spiderX = "/"),
                ),
            ),
        )
        val document = XrayConfigFactory.build(nodes, nodes.first(), settings)
        assertTrue(document.verificationForced.isEmpty())
    }

    @Test
    fun `reality keeps the camouflage name and always names a fingerprint`() {
        val pbk = validRealityKey(2)
        val config = build(
            node(
                tls = TlsOptions(
                    serverName = "decoy.example.com",
                    reality = RealityOptions(publicKey = pbk, shortId = "ab", spiderX = "/x"),
                ),
            ),
        )
        val stream = config.outboundNamed(XrayConfigFactory.nodeTag("n1"))["streamSettings"]!!.jsonObject
        assertEquals("reality", stream["security"]!!.jsonPrimitive.content)

        val reality = stream["realitySettings"]!!.jsonObject
        assertEquals("decoy.example.com", reality["serverName"]!!.jsonPrimitive.content)
        assertEquals(pbk, reality["publicKey"]!!.jsonPrimitive.content)
        assertEquals("ab", reality["shortId"]!!.jsonPrimitive.content)
        // Go's own ClientHello is the signature the whole exercise exists to avoid.
        assertEquals("chrome", reality["fingerprint"]!!.jsonPrimitive.content)
    }

    // ------------------------------------------------------------------ Transports

    @Test
    fun `xhttp reaches the document, which is what this port was for`() {
        val config = build(
            node(
                tls = TlsOptions(serverName = "example.com"),
                transport = TransportOptions.Xhttp(path = "/x", host = "cdn.example.com", mode = "stream-up"),
            ),
        )
        val stream = config.outboundNamed(XrayConfigFactory.nodeTag("n1"))["streamSettings"]!!.jsonObject
        assertEquals("xhttp", stream["network"]!!.jsonPrimitive.content)

        val xhttp = stream["xhttpSettings"]!!.jsonObject
        assertEquals("/x", xhttp["path"]!!.jsonPrimitive.content)
        assertEquals("cdn.example.com", xhttp["host"]!!.jsonPrimitive.content)
        assertEquals("stream-up", xhttp["mode"]!!.jsonPrimitive.content)
    }

    /** `auto` is the core deciding for itself, and a server that knows better should not be overridden. */
    @Test
    fun `xhttp mode auto is left out entirely`() {
        val config = build(node(transport = TransportOptions.Xhttp(mode = "auto")))
        val xhttp = config.outboundNamed(XrayConfigFactory.nodeTag("n1"))["streamSettings"]!!
            .jsonObject["xhttpSettings"]!!.jsonObject
        assertNull(xhttp["mode"])
    }

    /** Two spellings in one struct, both the core's: `serviceName` and `permit_without_stream`. */
    @Test
    fun `grpc keeps both of the core's spellings`() {
        val config = build(
            node(transport = TransportOptions.Grpc(serviceName = "svc", permitWithoutStream = true)),
        )
        val grpc = config.outboundNamed(XrayConfigFactory.nodeTag("n1"))["streamSettings"]!!
            .jsonObject["grpcSettings"]!!.jsonObject
        assertEquals("svc", grpc["serviceName"]!!.jsonPrimitive.content)
        assertEquals(true, grpc["permit_without_stream"]!!.jsonPrimitive.content.toBoolean())
    }

    // ------------------------------------------------------------------ What Xray cannot carry

    @Test
    fun `protocols absent from the core are refused rather than emitted`() {
        assertEquals("TUIC", XrayConfigFactory.unsupported(node(settings = ProxySettings.Tuic(uuid = "u", password = "p"))))
        assertEquals("AnyTLS", XrayConfigFactory.unsupported(node(settings = ProxySettings.AnyTls(password = "p"))))
        assertNotNull(XrayConfigFactory.unsupported(node(settings = ProxySettings.Ssh(user = "root"))))
    }

    @Test
    fun `transports removed from the core are refused`() {
        assertEquals(
            "HTTP/2",
            XrayConfigFactory.unsupported(node(transport = TransportOptions.Http(path = "/"))),
        )
        assertEquals(
            "QUIC",
            XrayConfigFactory.unsupported(node(transport = TransportOptions.Quic)),
        )
    }

    @Test
    fun `what the core can carry is not refused`() {
        assertNull(XrayConfigFactory.unsupported(node()))
        assertNull(XrayConfigFactory.unsupported(node(transport = TransportOptions.Xhttp())))
        assertNull(
            XrayConfigFactory.unsupported(
                node(settings = ProxySettings.WireGuard(privateKey = validWgKey(3), peerPublicKey = "b")),
            ),
        )
    }

    /** A subscription is forty servers, and one the core cannot speak must not sink the other 39. */
    @Test
    fun `an unsupported node is skipped rather than sinking the document`() {
        val good = node(id = "good")
        val bad = node(id = "bad", settings = ProxySettings.Tuic(uuid = "u", password = "p"))
        val document = XrayConfigFactory.build(listOf(good, bad), good, settings)

        assertEquals(listOf(XrayConfigFactory.nodeTag("good")), document.nodeTags)
        assertFalse(document.json.contains(XrayConfigFactory.nodeTag("bad")))
    }

    // ------------------------------------------------------------------ DNS

    /**
     * The schemes are matched by name in `app/dns/nameserver.go` and anything unrecognised is
     * treated as a plain UDP address — so `tls://1.1.1.1` becomes a hostname of that spelling and
     * the resolver answers nothing at all, without an error.
     */
    @Test
    fun `resolvers the core has no transport for are refused rather than downgraded`() {
        assertNull(XrayConfigFactory.xrayResolver("tls://1.1.1.1"))
        assertNull(XrayConfigFactory.xrayResolver("quic://dns.example.com"))
        assertNull(XrayConfigFactory.xrayResolver("h3://dns.example.com"))

        assertEquals("https://1.1.1.1/dns-query", XrayConfigFactory.xrayResolver("https://1.1.1.1/dns-query"))
        assertEquals("8.8.8.8", XrayConfigFactory.xrayResolver("8.8.8.8"))
        assertEquals("8.8.8.8", XrayConfigFactory.xrayResolver("udp://8.8.8.8"))
        assertEquals("quic+local://dns.example.com", XrayConfigFactory.xrayResolver("quic+local://dns.example.com"))
    }

    /**
     * The prototype sent every query the DNS app made out directly, which hands the ISP the list of
     * names being asked — the exact thing DoH was chosen to prevent.
     */
    @Test
    fun `the encrypted resolver rides the proxy and the direct one does not`() {
        val config = build(
            node(),
            settings = settings.copy(
                remoteDns = "https://1.1.1.1/dns-query",
                directDns = "8.8.8.8",
                routingMode = RoutingMode.Rules,
            ),
        )
        val dnsRules = config.rules().filter { rule ->
            rule["inboundTag"]?.jsonArray?.any {
                it.jsonPrimitive.content == XrayConfigFactory.DNS_IN_TAG
            } == true
        }

        val direct = dnsRules.first { it["outboundTag"]?.jsonPrimitive?.content == XrayConfigFactory.DIRECT_TAG }
        assertEquals("8.8.8.8", direct["ip"]!!.jsonArray.single().jsonPrimitive.content)

        assertEquals(
            XrayConfigFactory.BALANCER_TAG,
            dnsRules.last()["balancerTag"]?.jsonPrimitive?.content,
        )
    }

    /**
     * A domain-named remote DoH resolver must ride the proxy balancer rather than going direct,
     * which would leak every encrypted DNS query and trigger a freedom UseIP loop.
     */
    @Test
    fun `a domain-named remote resolver stays on the proxy balancer rather than going direct`() {
        val config = build(
            node(),
            settings = settings.copy(remoteDns = "https://dns.example.com/dns-query"),
        )
        val dnsRules = config.dnsRules()
        assertFalse(
            dnsRules.any { rule ->
                rule["outboundTag"]?.jsonPrimitive?.content == XrayConfigFactory.DIRECT_TAG &&
                    rule["domain"]?.jsonArray?.any { it.jsonPrimitive.content == "full:dns.example.com" } == true
            },
        )
        assertEquals(XrayConfigFactory.BALANCER_TAG, dnsRules.last()["balancerTag"]?.jsonPrimitive?.content)
    }

    @Test
    fun `direct routing mode never sends a query through the proxy`() {
        val config = build(node(), settings = settings.copy(routingMode = RoutingMode.Direct))
        val dnsRules = config.rules().filter { rule ->
            rule["inboundTag"]?.jsonArray?.any {
                it.jsonPrimitive.content == XrayConfigFactory.DNS_IN_TAG
            } == true
        }
        assertTrue(dnsRules.isNotEmpty())
        assertTrue(dnsRules.none { it.containsKey("balancerTag") })
    }

    // ------------------------------------------------------------------ Geo databases

    /**
     * Xray resolves `geosite:`/`geoip:` while parsing, and one it cannot resolve rejects the whole
     * configuration rather than the single rule. A tunnel that routes everything through the proxy
     * beats one that will not start.
     */
    @Test
    fun `without the geo databases no rule mentions them`() {
        val config = build(
            node(),
            settings = settings.copy(routingMode = RoutingMode.Rules, blockAds = true),
            geoAvailable = false,
        )
        assertFalse(config.toString().contains("geosite:"))
        assertFalse(config.toString().contains("geoip:"))
    }

    @Test
    fun `with the geo databases the rules mode routes ru traffic direct`() {
        val config = build(node(), settings = settings.copy(routingMode = RoutingMode.Rules))
        val ru = config.rules().filter {
            it["outboundTag"]?.jsonPrimitive?.content == XrayConfigFactory.DIRECT_TAG
        }
        assertTrue(
            ru.any { rule ->
                rule["domain"]?.jsonArray?.any { it.jsonPrimitive.content == "geosite:category-ru" } == true
            },
        )
    }

    /**
     * YouTube's video nodes sit inside Russian networks and `geoip:ru` sent one direct, where it
     * hung. Its names have to be matched, and sent to the proxy, before the country rules are.
     */
    @Test
    fun `the rules mode keeps youtube on the proxy ahead of the ru rules`() {
        val config = build(node(), settings = settings.copy(routingMode = RoutingMode.Rules))
        val rules = config.rules()
        val youtube = rules.indexOfFirst { rule ->
            rule["domain"]?.jsonArray?.any { it.jsonPrimitive.content == "domain:googlevideo.com" } == true
        }
        val ruByAddress = rules.indexOfFirst { rule ->
            rule["ip"]?.jsonArray?.any { it.jsonPrimitive.content == "geoip:ru" } == true
        }
        assertTrue(youtube >= 0)
        assertTrue(youtube < ruByAddress)
        assertEquals(XrayConfigFactory.BALANCER_TAG, rules[youtube]["balancerTag"]?.jsonPrimitive?.content)
    }

    /** The LAN ranges are spelled out so reaching the router never waits on a 23 MB download. */
    @Test
    fun `bypassing the lan does not depend on the geo databases`() {
        val config = build(
            node(),
            settings = settings.copy(bypassLan = true),
            geoAvailable = false,
        )
        val lan = config.rules().first { rule ->
            rule["ip"]?.jsonArray?.any { it.jsonPrimitive.content == "192.168.0.0/16" } == true
        }
        assertEquals(XrayConfigFactory.DIRECT_TAG, lan["outboundTag"]!!.jsonPrimitive.content)
        val ips = lan["ip"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue("100.64.0.0/10 (CGNAT/Tailscale) must be bypassed", "100.64.0.0/10" in ips)
        assertTrue("26.0.0.0/8 (Radmin VPN) must be bypassed", "26.0.0.0/8" in ips)
    }

    @Test
    fun `radmin vpn and cgnat bypass sits behind loopback and tun subnet blocks and disappears when disabled`() {
        val rulesOn = build(node(), settings = settings.copy(bypassLan = true)).rules()
        val loopbackBlockIdx = rulesOn.indexOfFirst { rule ->
            rule["outboundTag"]?.jsonPrimitive?.content == XrayConfigFactory.BLOCK_TAG &&
                rule["ip"]?.jsonArray?.any { it.jsonPrimitive.content == "127.0.0.0/8" } == true
        }
        val tunBlockIdx = rulesOn.indexOfFirst { rule ->
            rule["outboundTag"]?.jsonPrimitive?.content == XrayConfigFactory.BLOCK_TAG &&
                rule["ip"]?.jsonArray?.any { it.jsonPrimitive.content == "172.19.0.0/30" } == true
        }
        val lanIdx = rulesOn.indexOfFirst { rule ->
            val ips = rule["ip"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
            rule["outboundTag"]?.jsonPrimitive?.content == XrayConfigFactory.DIRECT_TAG &&
                "26.0.0.0/8" in ips && "100.64.0.0/10" in ips
        }
        assertTrue("loopback block rule missing", loopbackBlockIdx >= 0)
        assertTrue("tun subnet block rule missing", tunBlockIdx >= 0)
        assertTrue("lan bypass rule missing 26.0.0.0/8 and 100.64.0.0/10", lanIdx >= 0)
        assertTrue("tun subnet block must precede lan bypass", tunBlockIdx < lanIdx)
        assertTrue("loopback block must precede lan bypass", loopbackBlockIdx < lanIdx)

        val rulesOff = build(node(), settings = settings.copy(bypassLan = false)).rules()
        assertTrue(
            "26.0.0.0/8 and 100.64.0.0/10 must not be bypassed when bypassLan=false",
            rulesOff.none { rule ->
                val ips = rule["ip"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
                "26.0.0.0/8" in ips || "100.64.0.0/10" in ips
            },
        )
    }

    // ------------------------------------------------------------------ Inbounds

    /**
     * An empty name sends the core into `GetAvailableTunName`, which enumerates interfaces through
     * netlink — refused to apps since Android 11, and it takes the whole configuration down with it
     * before anything else is even looked at.
     */
    @Test
    fun `the tun inbound always names an interface`() {
        val config = build(node())
        val tun = config["inbounds"]!!.jsonArray.map { it.jsonObject }
            .first { it["tag"]?.jsonPrimitive?.content == XrayConfigFactory.TUN_TAG }

        val name = tun["settings"]!!.jsonObject["name"]!!.jsonPrimitive.content
        assertTrue(name.isNotBlank())
        // Needs CAP_NET_RAW, which an unprivileged Android app does not have.
        assertNull(tun["settings"]!!.jsonObject["autoOutboundsInterface"])
        // Route on the sniffed name, but do not dial by it: most of what sits behind a CDN breaks.
        assertEquals(true, tun["sniffing"]!!.jsonObject["routeOnly"]!!.jsonPrimitive.content.toBoolean())
    }

    /** Bound to every interface this would be an open proxy for the whole network the phone is on. */
    @Test
    fun `the probe inbound listens on loopback with credentials`() {
        val config = build(node(), probe = ProbeEndpoint(1080, "user", "pass"))
        val probe = config["inbounds"]!!.jsonArray.map { it.jsonObject }
            .first { it["tag"]?.jsonPrimitive?.content == XrayConfigFactory.PROBE_TAG }

        assertEquals("http", probe["protocol"]!!.jsonPrimitive.content)
        assertEquals("127.0.0.1", probe["listen"]!!.jsonPrimitive.content)
        val account = probe["settings"]!!.jsonObject["accounts"]!!.jsonArray.single().jsonObject
        assertEquals("user", account["user"]!!.jsonPrimitive.content)
        assertEquals("pass", account["pass"]!!.jsonPrimitive.content)
    }

    /** The probe measures the tunnel, so it rides it whatever the routing mode says. */
    @Test
    fun `the probe is routed through the balancer even in direct mode`() {
        val config = build(
            node(),
            settings = settings.copy(routingMode = RoutingMode.Direct),
            probe = ProbeEndpoint(1080, "u", "p"),
        )
        val rule = config.rules().first { rule ->
            rule["inboundTag"]?.jsonArray?.any {
                it.jsonPrimitive.content == XrayConfigFactory.PROBE_TAG
            } == true
        }
        assertEquals(XrayConfigFactory.BALANCER_TAG, rule["balancerTag"]!!.jsonPrimitive.content)
    }

    // ------------------------------------------------------------------ Statistics

    /** Without both of these the outbound handler registers no counters and the speed stays at zero. */
    @Test
    fun `the document asks the core to count bytes`() {
        val config = build(node())
        assertNotNull(config["stats"])
        val system = config["policy"]!!.jsonObject["system"]!!.jsonObject
        assertEquals(true, system["statsOutboundUplink"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(true, system["statsOutboundDownlink"]!!.jsonPrimitive.content.toBoolean())
    }

    /** Nothing above is worth anything if the document does not parse. */
    @Test
    fun `the document is valid json with the sections the core requires`() {
        val config = build(node(), probe = ProbeEndpoint(1080, "u", "p"))
        listOf("log", "dns", "inbounds", "outbounds", "routing", "stats", "policy").forEach {
            assertNotNull("missing section $it", config[it])
        }
        assertTrue(config["inbounds"] is JsonArray)
        assertTrue(config["outbounds"] is JsonArray)
        assertTrue(config["log"]!!.jsonObject["loglevel"]!!.jsonPrimitive is JsonPrimitive)
    }

    // ------------------------------------------------------------------ Groups

    /**
     * A group is every member under a tag of its own, the tunnel starts on the first, and a member
     * that is also listed alone does not produce a second outbound with the same tag — which the
     * core refuses, taking every other server with it.
     */
    @Test
    fun `a group is all its members, pinned to the first, with no tag twice`() {
        val first = node(id = "m1", server = "a.example")
        val second = node(id = "m2", server = "b.example")
        val group = node(id = "g", name = "Auto").copy(group = NodeGroup(listOf(first, second)))
        val alone = node(id = "m2", server = "b.example")

        val document = XrayConfigFactory.build(
            nodes = listOf(group, alone),
            selected = group,
            settings = settings,
        )
        val config = Json.parseToJsonElement(document.json).jsonObject
        val tags = config.outbounds().mapNotNull { it["tag"]?.jsonPrimitive?.content }

        assertEquals(tags.size, tags.toSet().size)
        assertTrue(XrayConfigFactory.nodeTag("g-0") in tags)
        assertTrue(XrayConfigFactory.nodeTag("g-1") in tags)
        assertTrue(XrayConfigFactory.nodeTag("m2") in tags)
        assertEquals(XrayConfigFactory.nodeTag("g-0"), document.pinnedTag)
        assertEquals(XrayConfigFactory.nodeTag("g"), document.nodeTags.first())
        assertTrue("a.example" in config.outboundNamed(XrayConfigFactory.nodeTag("g-0")).toString())
    }

    @Test
    fun `a group keeps the members the core can carry and drops the ones it cannot`() {
        val carried = node(id = "m1", server = "a.example")
        val refused = node(id = "m2", server = "b.example", settings = ProxySettings.Tuic(uuid = "u", password = "p"))
        val group = node(id = "g", name = "Auto").copy(group = NodeGroup(listOf(carried, refused)))

        val result = XrayConfigFactory.carriable(group)

        assertNotNull(result)
        assertNull(result!!.group)
        assertEquals("a.example", result.server)
        assertEquals("Auto", result.name)
    }

    // ------------------------------------------------------------------ Audit Hardening

    @Test
    fun `domain directDns gets bootstrap server and rules mode scopes direct dns to category-ru`() {
        val config = build(
            node(),
            settings = settings.copy(
                routingMode = RoutingMode.Rules,
                remoteDns = "https://1.1.1.1/dns-query",
                directDns = "https://dns.yandex.ru/dns-query",
            ),
            geoAvailable = true,
        )
        val servers = config["dns"]!!.jsonObject["servers"]!!.jsonArray
        val scopedDirect = servers.firstOrNull {
            it is JsonObject && it["address"]?.jsonPrimitive?.content == "https://dns.yandex.ru/dns-query"
        } as? JsonObject
        assertNotNull(scopedDirect)
        assertEquals(
            listOf("geosite:category-ru"),
            scopedDirect!!["domains"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        val bootstrap = servers.firstOrNull {
            it is JsonObject && it["address"]?.jsonPrimitive?.content == "1.1.1.1"
        } as? JsonObject
        assertNotNull(bootstrap)
        assertEquals(
            listOf("full:dns.yandex.ru"),
            bootstrap!!["domains"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `disabling ipv6 emits default ipv6 block rule and enabling ipv6 omits it`() {
        val disabled = build(node(), settings = settings.copy(enableIpv6 = false)).rules()
        assertTrue(
            disabled.any { rule ->
                rule["outboundTag"]?.jsonPrimitive?.content == XrayConfigFactory.BLOCK_TAG &&
                    rule["ip"]?.jsonArray?.any { it.jsonPrimitive.content == "::/0" } == true
            },
        )
        val enabled = build(node(), settings = settings.copy(enableIpv6 = true)).rules()
        assertFalse(
            enabled.any { rule ->
                rule["outboundTag"]?.jsonPrimitive?.content == XrayConfigFactory.BLOCK_TAG &&
                    rule["ip"]?.jsonArray?.any { it.jsonPrimitive.content == "::/0" } == true
            },
        )
    }

    @Test
    fun `unsupported rejects socks4, invalid wireguard key, unknown vless flow, bad reality keys and shortIds`() {
        assertNotNull(XrayConfigFactory.unsupported(node(settings = ProxySettings.Socks(version = "4"))))
        assertNotNull(XrayConfigFactory.unsupported(node(settings = ProxySettings.WireGuard(privateKey = "", peerPublicKey = "pub"))))
        assertNotNull(XrayConfigFactory.unsupported(node(settings = ProxySettings.WireGuard(privateKey = "short", peerPublicKey = "pub"))))
        assertNotNull(XrayConfigFactory.unsupported(node(settings = ProxySettings.Vless(uuid = "u", flow = "xtls-rprx-direct"))))
        assertNotNull(
            XrayConfigFactory.unsupported(
                node(tls = TlsOptions(reality = RealityOptions(publicKey = "too-short"))),
            ),
        )
        assertNotNull(
            XrayConfigFactory.unsupported(
                node(tls = TlsOptions(reality = RealityOptions(publicKey = validRealityKey(1), shortId = "zzzz"))),
            ),
        )
        assertNotNull(
            XrayConfigFactory.unsupported(
                node(tls = TlsOptions(reality = RealityOptions(publicKey = validRealityKey(1), shortId = "123"))),
            ),
        )
        assertNotNull(
            XrayConfigFactory.unsupported(
                node(tls = TlsOptions(reality = RealityOptions(publicKey = validRealityKey(1), shortId = "0123456789abcdef00"))),
            ),
        )
    }

    @Test
    fun `buildReality normalizes publicKey, shortId, and prepends slash to spiderX`() {
        val rawBytes = ByteArray(32) { (it + 11).toByte() }
        val stdBase64 = java.util.Base64.getEncoder().encodeToString(rawBytes)
        val urlSafeBase64 = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(rawBytes)
        val config = build(
            node(
                tls = TlsOptions(
                    serverName = "decoy.example.com",
                    reality = RealityOptions(publicKey = stdBase64, shortId = "AB:CD", spiderX = "path?x=1"),
                ),
            ),
        )
        val reality = config.outboundNamed(XrayConfigFactory.nodeTag("n1"))["streamSettings"]!!
            .jsonObject["realitySettings"]!!.jsonObject
        assertEquals(urlSafeBase64, reality["publicKey"]!!.jsonPrimitive.content)
        assertEquals("abcd", reality["shortId"]!!.jsonPrimitive.content)
        assertEquals("/path?x=1", reality["spiderX"]!!.jsonPrimitive.content)
    }

    // ------------------------------------------------------------------ XHTTP Sanitization Parity (yumi#11)

    @Test
    fun `xhttp drops uplinkDataPlacement header and cookie outside packet-up but preserves them in packet-up`() {
        for (mode in listOf("auto", "stream-up", "stream-one")) {
            for (placement in listOf("header", "cookie")) {
                val xNode = node(
                    id = "x-$mode-$placement",
                    transport = TransportOptions.Xhttp(
                        path = "/x",
                        host = "cdn.example.com",
                        mode = mode,
                        extraJson = """{"uplinkDataPlacement":"$placement","xPaddingBytes":"100-200"}""",
                    ),
                )
                val full = build(node(id = "primary"), xNode)
                val xhttpFull = full.outboundNamed(XrayConfigFactory.nodeTag(xNode.id))["streamSettings"]!!
                    .jsonObject["xhttpSettings"]!!.jsonObject
                val extraFull = xhttpFull["extra"]!!.jsonObject
                assertNull("mode=$mode must strip uplinkDataPlacement=$placement", extraFull["uplinkDataPlacement"])
                assertEquals("100-200", extraFull["xPaddingBytes"]!!.jsonPrimitive.content)

                val desktopOut = XrayConfigFactory.buildDesktopOutbound(xNode, settings)
                val desktopExtra = desktopOut["streamSettings"]!!.jsonObject["xhttpSettings"]!!
                    .jsonObject["extra"]!!.jsonObject
                assertNull(desktopExtra["uplinkDataPlacement"])
                assertEquals("100-200", desktopExtra["xPaddingBytes"]!!.jsonPrimitive.content)
            }

            // "body" and "auto" remain valid outside packet-up.
            for (allowed in listOf("body", "auto")) {
                val okNode = node(
                    id = "ok-$mode-$allowed",
                    transport = TransportOptions.Xhttp(
                        path = "/x",
                        mode = mode,
                        extraJson = """{"uplinkDataPlacement":"$allowed"}""",
                    ),
                )
                val out = XrayConfigFactory.buildDesktopOutbound(okNode, settings)
                val extra = out["streamSettings"]!!.jsonObject["xhttpSettings"]!!.jsonObject["extra"]!!.jsonObject
                assertEquals(allowed, extra["uplinkDataPlacement"]!!.jsonPrimitive.content)
            }
        }

        // In packet-up mode, header and cookie MUST be preserved.
        for (placement in listOf("header", "cookie")) {
            val packetUp = node(
                id = "pu-$placement",
                transport = TransportOptions.Xhttp(
                    path = "/x",
                    mode = "packet-up",
                    extraJson = """{"uplinkDataPlacement":"$placement","uplinkHTTPMethod":"GET","uplinkChunkSize":"1024-2048"}""",
                ),
            )
            val out = XrayConfigFactory.buildDesktopOutbound(packetUp, settings)
            val xhttp = out["streamSettings"]!!.jsonObject["xhttpSettings"]!!.jsonObject
            assertEquals("packet-up", xhttp["mode"]!!.jsonPrimitive.content)
            val extra = xhttp["extra"]!!.jsonObject
            assertEquals(placement, extra["uplinkDataPlacement"]!!.jsonPrimitive.content)
            assertEquals("GET", extra["uplinkHTTPMethod"]!!.jsonPrimitive.content)
            assertEquals("1024-2048", extra["uplinkChunkSize"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `xhttp drops GET uplinkHTTPMethod outside packet-up and downloadSettings in stream-one`() {
        for (mode in listOf("auto", "stream-up", "stream-one")) {
            val getNode = node(
                id = "get-$mode",
                transport = TransportOptions.Xhttp(
                    path = "/x",
                    mode = mode,
                    extraJson = """{"uplinkHTTPMethod":"get","noGRPCHeader":true}""",
                ),
            )
            val extra = XrayConfigFactory.buildDesktopOutbound(getNode, settings)["streamSettings"]!!
                .jsonObject["xhttpSettings"]!!.jsonObject["extra"]!!.jsonObject
            assertNull("GET must be dropped in mode=$mode", extra["uplinkHTTPMethod"])
            assertEquals(true, extra["noGRPCHeader"]!!.jsonPrimitive.content.toBoolean())
        }

        val streamOneWithDownload = node(
            id = "so-ds",
            transport = TransportOptions.Xhttp(
                path = "/x",
                mode = "stream-one",
                extraJson = """{"downloadSettings":{"address":"dl.example.com","port":443,"network":"xhttp"},"xPaddingBytes":"64-128"}""",
            ),
        )
        val soExtra = XrayConfigFactory.buildDesktopOutbound(streamOneWithDownload, settings)["streamSettings"]!!
            .jsonObject["xhttpSettings"]!!.jsonObject["extra"]!!.jsonObject
        assertNull("downloadSettings is rejected by Xray in stream-one", soExtra["downloadSettings"])
        assertEquals("64-128", soExtra["xPaddingBytes"]!!.jsonPrimitive.content)

        // Outside stream-one, downloadSettings is kept and nested xhttpSettings + its extra are sanitized too.
        val autoWithNestedBadDownload = node(
            id = "auto-ds",
            transport = TransportOptions.Xhttp(
                path = "/x",
                mode = "auto",
                extraJson = """{
                    "downloadSettings": {
                        "address": "dl.example.com",
                        "port": 443,
                        "network": "xhttp",
                        "sockopt": {"dialerProxy": "unknown-tag"},
                        "xhttpSettings": {
                            "path": "/dl",
                            "mode": "bogus-mode",
                            "uplinkDataPlacement": "header",
                            "extra": {
                                "uplinkDataPlacement": "cookie",
                                "uplinkHTTPMethod": "GET",
                                "xPaddingBytes": "80-160",
                                "xmux": {"maxConnections": "2", "maxConcurrency": "4"}
                            }
                        }
                    }
                }""",
            ),
        )
        val autoExtra = XrayConfigFactory.buildDesktopOutbound(autoWithNestedBadDownload, settings)["streamSettings"]!!
            .jsonObject["xhttpSettings"]!!.jsonObject["extra"]!!.jsonObject
        val ds = autoExtra["downloadSettings"]!!.jsonObject
        assertNull("desktop outbound must strip sockopt from downloadSettings", ds["sockopt"])
        val nestedXh = ds["xhttpSettings"]!!.jsonObject
        assertNull("unknown nested mode must normalize to auto (omitted)", nestedXh["mode"])
        assertNull("nested uplinkDataPlacement=header must be stripped outside packet-up", nestedXh["uplinkDataPlacement"])
        val nestedExtra = nestedXh["extra"]!!.jsonObject
        assertNull(nestedExtra["uplinkDataPlacement"])
        assertNull(nestedExtra["uplinkHTTPMethod"])
        assertEquals("80-160", nestedExtra["xPaddingBytes"]!!.jsonPrimitive.content)
        val nestedXmux = nestedExtra["xmux"]!!.jsonObject
        assertEquals("2", nestedXmux["maxConnections"]!!.jsonPrimitive.content)
        assertNull(nestedXmux["maxConcurrency"])
    }

    @Test
    fun `xhttp sanitizes unknown mode, invalid ranges, placements, sessionIDTable, xmux, negative maxHeaderBytes, and wrong types`() {
        val badNode = node(
            id = "bad-xhttp",
            transport = TransportOptions.Xhttp(
                path = "/x",
                mode = "definitely-invalid-mode",
                extraJson = """{
                    "uplinkDataPlacement": "header",
                    "xPaddingBytes": "0-100",
                    "xPaddingPlacement": "bogus",
                    "xPaddingMethod": "bogus",
                    "xPaddingObfsMode": "not-a-bool",
                    "sessionIDPlacement": "bogus",
                    "seqPlacement": "bogus",
                    "sessionIDTable": "hex",
                    "sessionIDLength": "4",
                    "serverMaxHeaderBytes": -5,
                    "scMaxBufferedPosts": "not-a-number",
                    "noGRPCHeader": 123,
                    "headers": {"Host": "evil.com", "X-Bad": 42, "X-Good": "ok"},
                    "xmux": {"maxConnections": "2-4", "maxConcurrency": "8", "hKeepAlivePeriod": "bad", "cMaxReuseTimes": "10-20"},
                    "unknownVendorField": "should-be-dropped"
                }""",
            ),
        )
        val xhttp = XrayConfigFactory.buildDesktopOutbound(badNode, settings)["streamSettings"]!!
            .jsonObject["xhttpSettings"]!!.jsonObject
        assertNull("unknown mode must normalize to auto", xhttp["mode"])
        val extra = xhttp["extra"]!!.jsonObject
        assertNull(extra["uplinkDataPlacement"])
        assertNull(extra["xPaddingBytes"])
        assertNull(extra["xPaddingPlacement"])
        assertNull(extra["xPaddingMethod"])
        assertNull(extra["xPaddingObfsMode"])
        assertNull(extra["sessionIDPlacement"])
        assertNull(extra["seqPlacement"])
        assertNull(extra["sessionIDTable"])
        assertNull(extra["sessionIDLength"])
        assertNull(extra["serverMaxHeaderBytes"])
        assertNull(extra["scMaxBufferedPosts"])
        assertNull(extra["noGRPCHeader"])
        assertNull(extra["unknownVendorField"])
        assertEquals(mapOf("X-Good" to JsonPrimitive("ok")), extra["headers"]!!.jsonObject.toMap())
        val xmux = extra["xmux"]!!.jsonObject
        assertEquals("2-4", xmux["maxConnections"]!!.jsonPrimitive.content)
        assertNull(xmux["maxConcurrency"])
        assertNull(xmux["hKeepAlivePeriod"])
        assertEquals("10-20", xmux["cMaxReuseTimes"]!!.jsonPrimitive.content)

        // Valid sessionIDTable + room >= 2^31 + ASCII is preserved; non-ASCII is dropped.
        val validSession = node(
            id = "good-sid",
            transport = TransportOptions.Xhttp(
                path = "/x",
                mode = "auto",
                extraJson = """{"sessionIDTable":"hex","sessionIDLength":"16","serverMaxHeaderBytes":8192}""",
            ),
        )
        val validExtra = XrayConfigFactory.buildDesktopOutbound(validSession, settings)["streamSettings"]!!
            .jsonObject["xhttpSettings"]!!.jsonObject["extra"]!!.jsonObject
        assertEquals("hex", validExtra["sessionIDTable"]!!.jsonPrimitive.content)
        assertEquals("16", validExtra["sessionIDLength"]!!.jsonPrimitive.content)
        assertEquals(8192, validExtra["serverMaxHeaderBytes"]!!.jsonPrimitive.content.toInt())

        val nonAsciiSession = node(
            id = "non-ascii-sid",
            transport = TransportOptions.Xhttp(
                path = "/x",
                mode = "auto",
                extraJson = """{"sessionIDTable":"абвгдеёжзийклмнопрстуфхцчшщ","sessionIDLength":"16"}""",
            ),
        )
        val nonAsciiXhttp = XrayConfigFactory.buildDesktopOutbound(nonAsciiSession, settings)["streamSettings"]!!
            .jsonObject["xhttpSettings"]!!.jsonObject
        assertNull("empty sanitized extra must be omitted", nonAsciiXhttp["extra"])
    }

    @Test
    fun `xhttp canonicalizes mixed-case keys, drops orphaned uplink fields, and strips unbuildable downloadSettings`() {
        val mixedCaseAuto = node(
            id = "mixed-auto",
            transport = TransportOptions.Xhttp(
                path = "/x",
                mode = "auto",
                extraJson = """{
                    "UplinkDataPlacement": "header",
                    "UplinkDataKey": "X-Up",
                    "UplinkChunkSize": "4096",
                    "UplinkHTTPMethod": "GET",
                    "XPaddingBytes": "100-200",
                    "DownloadSettings": {"network": "quic", "address": "dl.example.com", "port": 443}
                }""",
            ),
        )
        val autoExtra = XrayConfigFactory.buildDesktopOutbound(mixedCaseAuto, settings)["streamSettings"]!!
            .jsonObject["xhttpSettings"]!!.jsonObject["extra"]!!.jsonObject
        assertNull(autoExtra["uplinkDataPlacement"])
        assertNull(autoExtra["uplinkDataKey"])
        assertNull(autoExtra["uplinkChunkSize"])
        assertNull(autoExtra["uplinkHTTPMethod"])
        assertNull("removed quic downloadSettings must be dropped", autoExtra["downloadSettings"])
        assertEquals("100-200", autoExtra["xPaddingBytes"]!!.jsonPrimitive.content)

        val mixedCasePacketUp = node(
            id = "mixed-packet-up",
            transport = TransportOptions.Xhttp(
                path = "/x",
                mode = "PACKET-UP",
                extraJson = """{
                    "UplinkDataPlacement": "header",
                    "UplinkDataKey": "X-Up",
                    "UplinkHTTPMethod": "GET",
                    "DownloadSettings": {"network": "xhttp", "security": "reality", "realitySettings": {"serverName": "dl.example.com"}}
                }""",
            ),
        )
        val pktXhttp = XrayConfigFactory.buildDesktopOutbound(mixedCasePacketUp, settings)["streamSettings"]!!
            .jsonObject["xhttpSettings"]!!.jsonObject
        assertEquals("packet-up", pktXhttp["mode"]!!.jsonPrimitive.content)
        val pktExtra = pktXhttp["extra"]!!.jsonObject
        assertEquals("header", pktExtra["uplinkDataPlacement"]!!.jsonPrimitive.content)
        assertEquals("X-Up", pktExtra["uplinkDataKey"]!!.jsonPrimitive.content)
        assertEquals("GET", pktExtra["uplinkHTTPMethod"]!!.jsonPrimitive.content)
        assertNull("reality downloadSettings without publicKey must be dropped", pktExtra["downloadSettings"])

        // Malformed reality publicKey (not 32 bytes) must drop downloadSettings; masterKeyLog must be dropped.
        val badRealityKey = node(
            id = "bad-dl-reality-key",
            transport = TransportOptions.Xhttp(
                path = "/x",
                mode = "auto",
                extraJson = """{
                    "downloadSettings": {
                        "network": "xhttp",
                        "security": "reality",
                        "realitySettings": {"serverName": "dl.example.com", "publicKey": "not-32-bytes", "masterKeyLog": "/tmp/keys.log"}
                    },
                    "xPaddingBytes": "64-128"
                }""",
            ),
        )
        val badKeyExtra = XrayConfigFactory.buildDesktopOutbound(badRealityKey, settings)["streamSettings"]!!
            .jsonObject["xhttpSettings"]!!.jsonObject["extra"]!!.jsonObject
        assertNull("reality downloadSettings with malformed publicKey must be dropped", badKeyExtra["downloadSettings"])

        val goodRealityKey = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { (it + 1).toByte() })
        val expectedUrlSafeKey = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 1).toByte() })
        val goodRealityDownload = node(
            id = "good-dl-reality-key",
            transport = TransportOptions.Xhttp(
                path = "/x",
                mode = "auto",
                extraJson = """{
                    "downloadSettings": {
                        "network": "xhttp",
                        "security": "reality",
                        "realitySettings": {"serverName": "dl.example.com", "publicKey": "$goodRealityKey", "shortId": "zz-bad", "masterKeyLog": "/tmp/keys.log"}
                    }
                }""",
            ),
        )
        val goodRel = XrayConfigFactory.buildDesktopOutbound(goodRealityDownload, settings)["streamSettings"]!!
            .jsonObject["xhttpSettings"]!!.jsonObject["extra"]!!.jsonObject["downloadSettings"]!!
            .jsonObject["realitySettings"]!!.jsonObject
        assertEquals(expectedUrlSafeKey, goodRel["publicKey"]!!.jsonPrimitive.content)
        assertNull("invalid shortId must be dropped", goodRel["shortId"])
        assertNull("masterKeyLog must never pass through from untrusted subscription", goodRel["masterKeyLog"])
    }

    @Test
    fun `xhttp sanitizes downloadSettings tls pins, alpn fromMitm, kcp ws httpupgrade, padded GET, and emptied extra with outer headers`() {
        val validSha = "aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99:aa:bb:cc:dd:ee:ff:00:11:22:33:44:55:66:77:88:99"

        // 1. downloadSettings.tlsSettings: invalid pinnedPeerCertSha256 & multi-entry fromMitm alpn dropped; valid pin kept.
        val badTlsDl = node(
            id = "bad-tls-dl",
            transport = TransportOptions.Xhttp(
                path = "/x",
                mode = "auto",
                extraJson = """{
                    "downloadSettings": {
                        "network": "ws",
                        "security": "tls",
                        "tlsSettings": {
                            "serverName": "dl.example.com",
                            "alpn": ["fromMitm", "h2"],
                            "pinnedPeerCertSha256": "not-hex"
                        },
                        "wsSettings": {"path": "/ws", "headers": {"X-Ok": "1", "X-Bad": 42}},
                        "httpupgradeSettings": {"path": "/up", "headers": {"Host": "evil.example", "X-Keep": "ok", "X-Num": 7}},
                        "kcpSettings": {"mtu": 1350, "header": {"type": "srtp"}, "seed": "legacy-seed"}
                    }
                }""",
            ),
        )
        val ds = XrayConfigFactory.buildDesktopOutbound(badTlsDl, settings)["streamSettings"]!!
            .jsonObject["xhttpSettings"]!!.jsonObject["extra"]!!.jsonObject["downloadSettings"]!!.jsonObject
        val tls = ds["tlsSettings"]!!.jsonObject
        assertNull("alpn with >1 entry containing fromMitm must be dropped", tls["alpn"])
        assertNull("malformed pinnedPeerCertSha256 must be dropped", tls["pinnedPeerCertSha256"])
        assertEquals(mapOf("X-Ok" to JsonPrimitive("1")), ds["wsSettings"]!!.jsonObject["headers"]!!.jsonObject.toMap())
        assertEquals(mapOf("X-Keep" to JsonPrimitive("ok")), ds["httpupgradeSettings"]!!.jsonObject["headers"]!!.jsonObject.toMap())
        val kcp = ds["kcpSettings"]!!.jsonObject
        assertEquals(1350, kcp["mtu"]!!.jsonPrimitive.content.toInt())
        assertNull("removed kcpSettings.header must be stripped", kcp["header"])
        assertNull("removed kcpSettings.seed must be stripped", kcp["seed"])

        // Valid OpenSSL colon-formatted SHA-256 pin + single-entry fromMitm alpn preserved.
        val goodTlsDl = node(
            id = "good-tls-dl",
            transport = TransportOptions.Xhttp(
                path = "/x",
                mode = "auto",
                extraJson = """{
                    "downloadSettings": {
                        "network": "xhttp",
                        "security": "tls",
                        "tlsSettings": {
                            "serverName": "dl.example.com",
                            "alpn": ["fromMitm"],
                            "pinnedPeerCertSha256": "$validSha"
                        }
                    }
                }""",
            ),
        )
        val goodTls = XrayConfigFactory.buildDesktopOutbound(goodTlsDl, settings)["streamSettings"]!!
            .jsonObject["xhttpSettings"]!!.jsonObject["extra"]!!.jsonObject["downloadSettings"]!!
            .jsonObject["tlsSettings"]!!.jsonObject
        assertEquals(listOf("fromMitm"), goodTls["alpn"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(validSha, goodTls["pinnedPeerCertSha256"]!!.jsonPrimitive.content)

        // 3. Whitespace-padded " GET " dropped outside packet-up, and emptied extra is omitted even with outer headers.
        val emptiedExtraWithOuterHeaders = node(
            id = "emptied-extra-headers",
            transport = TransportOptions.Xhttp(
                path = "/x",
                mode = "auto",
                headers = mapOf("X-Outer" to "keep-on-outer"),
                extraJson = """{"uplinkHTTPMethod": " GET ", "uplinkDataPlacement": "header"}""",
            ),
        )
        val xh = XrayConfigFactory.buildDesktopOutbound(emptiedExtraWithOuterHeaders, settings)["streamSettings"]!!
            .jsonObject["xhttpSettings"]!!.jsonObject
        assertNull("emptied extra must be omitted instead of copying outer headers into extra", xh["extra"])
        assertEquals(mapOf("X-Outer" to JsonPrimitive("keep-on-outer")), xh["headers"]!!.jsonObject.toMap())
    }
}
