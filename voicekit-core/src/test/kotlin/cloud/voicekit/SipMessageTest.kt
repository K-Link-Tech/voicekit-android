package cloud.voicekit

import cloud.voicekit.sip.Digest
import cloud.voicekit.sip.DigestChallenge
import cloud.voicekit.sip.NameAddr
import cloud.voicekit.sip.SipMessage
import cloud.voicekit.sip.SipUri
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SipMessageTest {
    @Test
    fun parsesRequestWithCompactAndRepeatedHeaders() {
        val text = "INVITE sip:1000@t1.sip.example.com SIP/2.0\r\n" +
            "v: SIP/2.0/WSS a.invalid;branch=z9hG4bKone, SIP/2.0/UDP 10.0.0.1:5060;branch=z9hG4bKtwo\r\n" +
            "Via: SIP/2.0/UDP 10.0.0.2;branch=z9hG4bKthree\r\n" +
            "f: \"Sales: Ann \\\"A\\\"\" <sip:+14155550123@t1.sip.example.com>;tag=abc\r\n" +
            "t: <sip:1000@t1.sip.example.com>\r\n" +
            "i: call-1\r\n" +
            "CSeq: 7 INVITE\r\n" +
            "m: <sip:fs@10.0.0.1:5060;alias=1.2.3.4~5060~1>\r\n" +
            "Record-Route: <sip:edge;lr;r2=on>, <sip:edge2;lr>\r\n" +
            "X-VK-Call-Id: 4f2e\r\n" +
            "Subject: long\r\n folded\r\n" +
            "c: application/sdp\r\n" +
            "l: 5\r\n\r\nhello extra"
        val m = SipMessage.parse(text)!!
        assertEquals("INVITE", m.method)
        assertEquals(3, m.values("via").size)
        assertEquals("z9hG4bKone", m.topBranch)
        assertEquals("Sales: Ann \"A\"", m.from?.displayName)
        assertEquals("abc", m.from?.tag)
        assertEquals("+14155550123", m.from?.user)
        assertNull(m.to?.tag)
        assertEquals(7, m.cseq?.first)
        assertEquals(listOf("<sip:edge;lr;r2=on>", "<sip:edge2;lr>"), m.values("record-route"))
        assertEquals("long folded", m.header("subject"))
        assertEquals("hello", m.body)
        assertTrue(m.hasSdp)
        assertEquals("sip:fs@10.0.0.1:5060;alias=1.2.3.4~5060~1", NameAddr.parse(m.header("contact")!!)?.uri)
    }

    @Test
    fun responseRoundTripAndContentLength() {
        val m = SipMessage.response(180, "Ringing")
        m.add("Via", "SIP/2.0/WSS a.invalid;branch=z9hG4bKx")
        m.add("CSeq", "1 INVITE")
        m.body = "ü"
        assertTrue(m.serialized().contains("Content-Length: 2\r\n"))
        val back = SipMessage.parse(m.serialized())!!
        assertEquals(180, back.statusCode)
        assertEquals("INVITE", back.method)
        assertEquals("ü", back.body)
    }

    @Test
    fun nameAddrForms() {
        val plain = NameAddr.parse("sip:1000@example.com;tag=x")!!
        assertEquals("sip:1000@example.com", plain.uri)
        assertEquals("x", plain.tag)
        val p = NameAddr.parse("<sip:a@b;transport=ws>;expires=300;+sip.ice")!!
        assertEquals("sip:a@b;transport=ws", p.uri)
        assertEquals("300", p.param("expires"))
        assertEquals("", p.param("+sip.ice"))
        assertEquals("\"A \\\"B\\\"\" <sip:x@y>;tag=t", NameAddr("A \"B\"", "sip:x@y", emptyList()).withTag("t").serialized())
        assertEquals("+1415", SipUri.user("sip:%2B1415@x"))
        assertEquals("+1415", SipUri.user("sip:+1415@x"))
    }

    @Test
    fun digestMatchesRfc2617() {
        val ch = DigestChallenge.parse("Digest realm=\"testrealm@host.com\", qop=\"auth,auth-int\", nonce=\"dcd98b7102dd2f0e8b11d0f600bfb0c093\", opaque=\"5ccc069c403ebaf9f0171e9517f40e41\"")!!
        val h = Digest.authorization(ch, "GET", "/dir/index.html", "Mufasa", "Circle Of Life", 1, "0a4f113b")
        assertTrue(h.contains("response=\"6629fae49393a05397450978507c4ef1\""), h)
        assertTrue(h.contains("qop=auth, nc=00000001"))
    }

    @Test
    fun digestWithoutQop() {
        val ch = DigestChallenge.parse("Digest realm=\"r\", nonce=\"n\"")!!
        val h = Digest.authorization(ch, "REGISTER", "sip:r", "u", "p")
        val ha1 = Digest.md5("u:r:p"); val ha2 = Digest.md5("REGISTER:sip:r")
        assertTrue(h.contains("response=\"${Digest.md5("$ha1:n:$ha2")}\""))
        assertFalse(h.contains("qop"))
        assertNull(DigestChallenge.parse("Digest realm=\"r\", nonce=\"n\", algorithm=SHA-256"))
    }

    @Test
    fun tokenParsesWrappedAndPlain() {
        val json = """{"sip_username":"1:1000","sip_password":"p","sip_domain":"d","extension":"1000","ws_url":"wss://e/ws","expires_at":"2026-12-09T10:00:00.123Z","dial_country":"US","x":[1,true,null]}"""
        val a = SdkToken.parse(json)
        assertEquals("1000", a.extension)
        assertEquals("US", a.dialCountry)
        assertEquals(a, SdkToken.parse("""{"token":$json}"""))
        assertFalse(a.toString().contains("\"p\""), "toString never shows the password")
    }

    @Test
    fun callerParsing() {
        val req = SipMessage.request("INVITE", "sip:1000@d")
        req.add("From", "\"Support:Jane\" <sip:+14155550123@d>;tag=a")
        req.add("X-VK-Queue", "Support")
        req.add("X-VK-Call-Id", "c1")
        var c = Call.parseCaller(req)
        assertEquals("Support", c.queue)
        assertEquals("Jane", c.name)
        assertEquals("c1", c.headers["x-vk-call-id"])
        req.remove("X-VK-Queue")
        req.set("From", "\"+1415:Jane\" <sip:+14155550123@d>;tag=a")
        c = Call.parseCaller(req)
        assertNull(c.queue)
    }

    @Test
    fun mos() {
        assertNull(CallQuality.mos(null, null, null))
        assertEquals(4.39, CallQuality.mos(0.05, 0.005, 0.0))
    }
}
