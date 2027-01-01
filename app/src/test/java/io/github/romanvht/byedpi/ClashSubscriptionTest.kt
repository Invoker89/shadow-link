package io.github.romanvht.byedpi

import com.shadow.linknet.ClashSubscription
import com.shadow.linknet.VlessConfig
import com.shadow.linknet.VlessSubscription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Разбор подписок Clash/Mihomo YAML: вложенные поля VLESS (REALITY, ws/grpc),
 * flow-записи, якоря и потоковый разбор в [VlessSubscription.parseStreaming].
 */
class ClashSubscriptionTest {

    private val uuid1 = "11111111-2222-3333-4444-555555555555"
    private val uuid2 = "66666666-7777-8888-9999-000000000000"

    @Test
    fun `clash yaml с reality и ws разбирается в vless конфиги`() {
        val yaml = """
            port: 7890
            mode: rule
            proxies:
              - name: "NL Reality"
                type: vless
                server: nl.example.com
                port: 443
                uuid: $uuid1
                network: tcp
                tls: true
                flow: xtls-rprx-vision
                servername: www.example.com
                client-fingerprint: chrome
                reality-opts:
                  public-key: abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG
                  short-id: 1a2b
                alpn:
                  - h2
                  - http/1.1
              - name: WS node
                type: vless
                server: ws.example.com
                port: 8443
                uuid: $uuid2
                network: ws
                tls: true
                skip-cert-verify: true
                ws-opts:
                  path: /ray
                  headers:
                    Host: cdn.example.com
              - name: slow vmess
                type: vmess
                server: vm.example.com
                port: 443
                uuid: 12345678-1234-1234-1234-123456789012
            proxy-groups:
              - name: Proxy
                type: select
        """.trimIndent()

        val configs = ClashSubscription.parse(yaml)
        assertEquals(2, configs.size)

        val nl = configs[0]
        assertEquals("nl.example.com", nl.host)
        assertEquals(443, nl.port)
        assertEquals(uuid1, nl.uuid)
        assertEquals("NL Reality", nl.remark)
        assertEquals("reality", nl.security)
        assertEquals("tcp", nl.network)
        assertEquals("www.example.com", nl.sni)
        assertEquals("xtls-rprx-vision", nl.flow)
        assertEquals("abcdefghijklmnopqrstuvwxyz0123456789ABCDEFG", nl.realityPublicKey)
        assertEquals("1a2b", nl.realityShortId)
        assertEquals(listOf("h2", "http/1.1"), nl.alpn)
        assertEquals("chrome", nl.fingerprint)

        val ws = configs[1]
        assertEquals("ws.example.com", ws.host)
        assertEquals(8443, ws.port)
        assertEquals(uuid2, ws.uuid)
        assertEquals("ws", ws.network)
        assertEquals("/ray", ws.path)
        assertEquals("cdn.example.com", ws.hostHeader)
        assertEquals("tls", ws.security)
        assertTrue(ws.allowInsecure)
    }

    @Test
    fun `якоря flow-записи и ipv6 в server поддерживаются`() {
        val yaml = """
            x-common: &common
              type: vless
              server: common.example.com
              port: 443
              uuid: $uuid1
              tls: true
            proxies:
              - <<: *common
                name: Anchor node
                network: grpc
                grpc-opts:
                  grpc-service-name: svc
                alpn: [h2]
              - name: Flow node
                type: vless
                server: 2001:db8::1
                port: 8443
                uuid: $uuid2
                tls: true
                servername: flow.example.com
                ws-opts: {path: /ws, headers: {Host: flow-host.example.com}}
        """.trimIndent()

        val configs = ClashSubscription.parse(yaml)
        assertEquals(2, configs.size)

        val first = configs[0]
        assertEquals("common.example.com", first.host)
        assertEquals(443, first.port)
        assertEquals(uuid1, first.uuid)
        assertEquals("tls", first.security)
        assertEquals("Anchor node", first.remark)
        assertEquals("grpc", first.network)
        assertEquals("svc", first.serviceName)
        assertEquals(listOf("h2"), first.alpn)

        val second = configs[1]
        assertEquals("2001:db8::1", second.host)
        assertEquals(8443, second.port)
        assertEquals("tls", second.security)
        assertEquals("flow.example.com", second.sni)
        assertEquals("/ws", second.path)
        assertEquals("flow-host.example.com", second.hostHeader)
    }

    @Test
    fun `потоковый разбор yaml считает профили других протоколов и соблюдает лимит`() {
        val yaml = """
            proxies:
              - name: A
                type: vless
                server: a.example.com
                port: 443
                uuid: $uuid1
                tls: true
              - name: B
                type: vless
                server: b.example.com
                port: 443
                uuid: $uuid2
                tls: true
              - name: C
                type: vless
                server: c.example.com
                port: 443
                uuid: 33333333-4444-5555-6666-777777777777
                tls: true
              - name: D
                type: trojan
                server: d.example.com
                port: 443
                password: secret
            proxy-groups:
              - name: grp
                type: select
        """.trimIndent()

        val all = ArrayList<VlessConfig>()
        val stats = VlessSubscription.parseStreaming(yaml.reader().buffered()) { all.add(it) }
        assertEquals(3, all.size)
        assertEquals(3, stats.kept)
        assertEquals(0, stats.invalid)
        assertEquals(1, stats.skippedByProtocol["trojan"])
        assertEquals("a.example.com", all[0].host)
        assertEquals("c.example.com", all[2].host)

        val limited = ArrayList<VlessConfig>()
        val limitedStats = VlessSubscription.parseStreaming(
            yaml.reader().buffered(),
            limit = 2,
            stopWhenFull = true,
        ) { limited.add(it) }
        assertEquals(2, limited.size)
        assertTrue(limitedStats.stoppedEarly)
    }

    @Test
    fun `первая строка yaml определяется по ключу а не по ссылке или base64`() {
        assertTrue(ClashSubscription.looksLikeYamlStart("port: 7890"))
        assertTrue(ClashSubscription.looksLikeYamlStart("proxies:"))
        assertTrue(!ClashSubscription.looksLikeYamlStart("vless://$uuid1@example.com:443?type=tcp#x"))
        assertTrue(!ClashSubscription.looksLikeYamlStart("dmx1ZXNzOi8v..."))
        assertTrue(!ClashSubscription.looksLikeYamlStart("{\"proxies\":[]}"))
    }

    @Test
    fun `неполный vless без uuid отбрасывается`() {
        val yaml = """
            proxies:
              - name: broken
                type: vless
                server: broken.example.com
                port: 443
        """.trimIndent()
        assertTrue(ClashSubscription.parse(yaml).isEmpty())
        assertNotNull(VlessConfig.parse("vless://$uuid1@example.com:443?type=tcp#ok"))
    }
}
