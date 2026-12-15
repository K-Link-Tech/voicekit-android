package cloud.voicekit

import cloud.voicekit.sip.SipMessage
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PhoneFlowTest {
    private val transports = java.util.Collections.synchronizedList(mutableListOf<FakeTransport>())
    private lateinit var media: FakeMediaEngine
    private lateinit var phone: Phone
    private lateinit var listener: RecordingListener
    @Volatile private var tokenCalls = 0
    private val transport get() = transports.last()

    private fun makePhone(callWaiting: CallWaiting = CallWaiting.ALLOW, reconnectMinDelay: Double = 0.05) {
        media = FakeMediaEngine()
        val config = Phone.Config(
            tokenProvider = { tokenCalls++; testToken },
            displayName = "Agent One",
            reconnectMinDelay = reconnectMinDelay,
            qualityInterval = 0.0,
            callWaiting = callWaiting,
        )
        phone = Phone(config, media) { FakeTransport().also { transports.add(it) } }
        listener = RecordingListener()
        phone.listener = listener
    }

    @BeforeTest fun setUp() = makePhone()
    @AfterTest fun tearDown() = phone.stop()

    private fun register() {
        phone.start()
        waitUntil(phone) { transports.lastOrNull()?.requests("REGISTER")?.size == 1 }
        val first = transport.requests("REGISTER")[0]
        assertEquals("sip:t1.sip.example.com", first.requestUri)
        assertTrue(first.header("contact")!!.contains(";transport=ws>;+sip.ice;reg-id=1;+sip.instance=\"<urn:uuid:"))
        assertNull(first.header("authorization"))
        transport.deliver(reply(first, 401, "Unauthorized", "r1", listOf("WWW-Authenticate" to "Digest realm=\"t1.sip.example.com\", nonce=\"abc\"")))
        waitUntil(phone) { transport.requests("REGISTER").size == 2 }
        val second = transport.requests("REGISTER")[1]
        assertEquals(2, second.cseq?.first)
        assertEquals(first.callId, second.callId)
        assertNotEquals(first.topBranch, second.topBranch)
        assertTrue(second.header("authorization")!!.contains("username=\"1999999999:1000\""))
        transport.deliver(reply(second, 200, "OK", "r1", listOf("Contact" to second.header("contact")!!.replace("expires=300", "expires=120"))))
        waitUntil(phone) { phone.state.registration == RegistrationState.REGISTERED }
    }

    @Test fun registers() {
        register()
        assertEquals("1000", phone.state.extension)
        assertEquals(1, tokenCalls)
    }

    @Test fun pushTokenIsSentAfterRegistering() {
        val http = FakePushHttp()
        phone.pushHttp = http
        phone.setPushToken(PushRegistration("tok-1", "com.example.app", PushPlatform.FCM))
        Thread.sleep(100)
        assertTrue(http.sent.isEmpty())
        register()
        waitUntil(phone) { http.sent.size == 1 }
        val (method, url, auth, json) = http.sent[0]
        assertEquals("PUT", method)
        assertEquals("https://api.voicekit.cloud/v1/sdk/push-device", url)
        assertEquals("Basic " + java.util.Base64.getEncoder().encodeToString("${testToken.sipUsername}:${testToken.sipPassword}".toByteArray()), auth)
        assertTrue(json.contains("\"token\":\"tok-1\""), json)
        assertTrue(json.contains("\"platform\":\"fcm\""), json)
        assertTrue(json.contains("\"app_id\":\"com.example.app\""), json)
        assertTrue(json.contains("\"sandbox\":false"), json)
        waitUntil(phone) { "push:true" in listener.events }

        // The same token again sends nothing; a new one is sent at once.
        phone.setPushToken(PushRegistration("tok-1", "com.example.app", PushPlatform.FCM))
        phone.setPushToken(PushRegistration("tok-2", "com.example.app", PushPlatform.FCM))
        waitUntil(phone) { http.sent.size == 2 }
        assertTrue(http.sent[1][3].contains("tok-2"))

        phone.removePushToken()
        waitUntil(phone) { http.sent.size == 3 }
        assertEquals("DELETE", http.sent[2][0])
        assertTrue(!http.sent[2][3].contains("token"))
    }

    @Test fun pushWithoutAKeyIsReported() {
        val http = FakePushHttp(body = "{\"push_ready\":false}")
        phone.pushHttp = http
        register()
        phone.setPushToken(PushRegistration("tok-1", "com.example.app", PushPlatform.FCM))
        waitUntil(phone) { "push:false" in listener.events }
    }

    @Test fun parsesPushData() {
        val data = mapOf("vk_type" to "call", "vk_call_id" to "c1", "vk_from" to "+14155550123",
            "vk_name" to "Ann", "vk_extension" to "1000", "vk_queue" to "", "vk_sent_at" to "1700000000000")
        assertTrue(PushMessage.isVoiceKit(data))
        val m = assertNotNull(PushMessage.parse(data))
        assertTrue(m.isCall)
        assertEquals("c1", m.callId)
        assertEquals("Ann", m.name)
        assertNull(m.queue)
        assertEquals(1700000000000, m.sentAt)
        assertNull(PushMessage.parse(mapOf("title" to "hi")))
    }

    @Test fun refusedTwiceFails() {
        phone.start()
        for (round in 0 until 2) {
            waitUntil(phone) { transports.lastOrNull()?.requests("REGISTER")?.size == 2 * round + 1 }
            transport.deliver(reply(transport.requests("REGISTER").last(), 401, "Unauthorized", "x",
                listOf("WWW-Authenticate" to "Digest realm=\"r\", nonce=\"n$round\"")))
            waitUntil(phone) { transport.requests("REGISTER").size == 2 * round + 2 }
            transport.deliver(reply(transport.requests("REGISTER").last(), 403, "Forbidden", "x"))
        }
        waitUntil(phone) { phone.state.registration == RegistrationState.FAILED }
        assertEquals(2, tokenCalls)
        assertEquals(PhoneError.Code.REGISTRATION_REFUSED, phone.state.error?.code)
    }

    @Test fun outgoingCallWithAuthRingingAnswerAndHangup() {
        register()
        val call = phone.call("+1 (415) 555-0123", mapOf("X-Ticket" to "42"))
        waitUntil(phone) { transport.requests("INVITE").size == 1 }
        val invite = transport.requests("INVITE")[0]
        assertEquals("sip:+14155550123@t1.sip.example.com", invite.requestUri)
        assertEquals("42", invite.header("x-ticket"))
        assertEquals("Agent One", invite.from?.displayName)
        transport.deliver(reply(invite, 407, "Proxy Authentication Required", "p1",
            listOf("Proxy-Authenticate" to "Digest realm=\"t1.sip.example.com\", nonce=\"n2\", qop=\"auth\"")))
        waitUntil(phone) { transport.requests("INVITE").size == 2 }
        val ack407 = transport.requests("ACK").first()
        assertEquals(invite.topBranch, ack407.topBranch)
        assertEquals("p1", ack407.to?.tag)
        val invite2 = transport.requests("INVITE")[1]
        assertEquals(2, invite2.cseq?.first)
        assertTrue(invite2.header("proxy-authorization")!!.contains("qop=auth"))
        transport.deliver(reply(invite2, 100, "Trying"))
        transport.deliver(reply(invite2, 180, "Ringing", "fs1", listOf("X-VK-Call-Id" to "vk-1")))
        waitUntil(phone) { call.info.status == CallStatus.CONNECTING }
        assertEquals("vk-1", call.info.callId)
        transport.deliver(reply(invite2, 200, "OK", "fs1",
            listOf("Record-Route" to "<sip:edge1;lr>", "Record-Route" to "<sip:edge2;lr;transport=ws>",
                "Contact" to "<sip:mod_sofia@10.0.0.9:5080;alias=1~2~1>"), "v=0\r\ns=answer\r\n"))
        waitUntil(phone) { call.info.status == CallStatus.TALKING }
        val ack = transport.requests("ACK").last()
        assertEquals("sip:mod_sofia@10.0.0.9:5080;alias=1~2~1", ack.requestUri)
        assertEquals(listOf("<sip:edge2;lr;transport=ws>", "<sip:edge1;lr>"), ack.values("route"))
        assertEquals(2, ack.cseq?.first)
        call.hangup()
        waitUntil(phone) { transport.requests("BYE").size == 1 }
        val bye = transport.requests("BYE")[0]
        assertEquals(3, bye.cseq?.first)
        assertEquals("fs1", bye.to?.tag)
        waitUntil(phone) { "ended:LOCAL:Terminated" in listener.events }
        assertTrue(phone.state.calls.isEmpty())
        assertTrue(media.sessions[0].closed)
    }

    @Test fun outgoingCancelAfterRinging() {
        register()
        val call = phone.call("1001")
        waitUntil(phone) { transport.requests("INVITE").size == 1 }
        val invite = transport.requests("INVITE")[0]
        transport.deliver(reply(invite, 180, "Ringing", "x"))
        waitUntil(phone) { call.info.status == CallStatus.CONNECTING }
        call.hangup()
        waitUntil(phone) { transport.requests("CANCEL").size == 1 }
        val cancel = transport.requests("CANCEL")[0]
        assertEquals(invite.topBranch, cancel.topBranch)
        assertNull(cancel.to?.tag)
        transport.deliver(reply(cancel, 200, "OK"))
        transport.deliver(reply(invite, 487, "Request Terminated", "x"))
        waitUntil(phone) { transport.requests("ACK").size == 1 }
        assertTrue("ended:LOCAL:Canceled" in listener.events)
    }

    @Test fun outgoingBusy() {
        register()
        val call = phone.call("1001")
        waitUntil(phone) { transport.requests("INVITE").size == 1 }
        transport.deliver(reply(transport.requests("INVITE")[0], 486, "Busy Here", "x"))
        waitUntil(phone) { call.info.status == CallStatus.ENDED }
        assertEquals("Busy", call.info.end?.cause)
        assertEquals(486, call.info.end?.statusCode)
    }

    private fun incomingInvite(callId: String = "in-1", branch: String = "z9hG4bKin1", body: String = "v=0\r\ns=fs-offer\r\n") =
        "INVITE sip:abc@x.invalid;transport=ws SIP/2.0\r\n" +
            "Via: SIP/2.0/WSS 203.0.113.1:443;branch=$branch\r\n" +
            "Via: SIP/2.0/UDP 10.0.0.9:5080;branch=z9hG4bKfs\r\n" +
            "Record-Route: <sip:203.0.113.1:443;transport=ws;r2=on;lr>\r\n" +
            "Record-Route: <sip:10.0.0.1;r2=on;lr>\r\n" +
            "From: \"Support:Jane\" <sip:+14155550123@t1.sip.example.com>;tag=fstag\r\n" +
            "To: <sip:1000@t1.sip.example.com>\r\n" +
            "Call-ID: $callId\r\nCSeq: 10 INVITE\r\nContact: <sip:mod_sofia@10.0.0.9:5080>\r\n" +
            "X-VK-Call-Id: vk-in\r\nX-VK-Queue: Support\r\nContent-Type: application/sdp\r\n" +
            "Content-Length: ${body.toByteArray().size}\r\n\r\n$body"

    private fun inDialog(method: String, localTag: String, cseq: Int, callId: String = "in-1", extra: String = "", body: String = "") =
        "$method sip:abc@x.invalid;transport=ws SIP/2.0\r\n" +
            "Via: SIP/2.0/WSS 203.0.113.1:443;branch=z9hG4bK${method.lowercase()}$cseq\r\n" +
            "From: <sip:+14155550123@t1.sip.example.com>;tag=fstag\r\n" +
            "To: <sip:1000@t1.sip.example.com>;tag=$localTag\r\n" +
            "Call-ID: $callId\r\nCSeq: $cseq $method\r\n$extra" +
            "Content-Length: ${body.toByteArray().size}\r\n\r\n$body"

    @Test fun incomingCallAnswerAndRemoteHangup() {
        register()
        transport.deliver(incomingInvite())
        waitUntil(phone) { transport.responses(180).size == 1 }
        val ringing = transport.responses(180)[0]
        val localTag = ringing.to?.tag!!
        assertEquals(2, ringing.values("via").size)
        assertEquals(2, ringing.values("record-route").size)
        waitUntil(phone) { listener.incoming.size == 1 }
        val call = listener.incoming[0]
        assertEquals("+14155550123", call.info.number)
        assertEquals("Jane", call.info.name)
        assertEquals("Support", call.info.queue)
        assertEquals("vk-in", call.info.callId)
        call.answer()
        waitUntil(phone) { transport.responses(200).any { it.cseq?.second == "INVITE" } }
        val ok = transport.responses(200).first { it.cseq?.second == "INVITE" }
        assertEquals(localTag, ok.to?.tag)
        assertEquals("v=0\r\ns=answer\r\n", ok.body)
        assertEquals(CallStatus.TALKING, call.info.status)
        transport.deliver(inDialog("ACK", localTag, 10))
        Thread.sleep(700)
        assertEquals(1, transport.responses(200).count { it.cseq?.second == "INVITE" }, "no retransmission after the ACK")
        transport.deliver(inDialog("BYE", localTag, 11))
        waitUntil(phone) { call.info.status == CallStatus.ENDED }
        assertEquals(EndOriginator.REMOTE, call.info.end?.originator)
    }

    @Test fun incomingRetransmits200UntilAck() {
        register()
        transport.deliver(incomingInvite())
        waitUntil(phone) { listener.incoming.size == 1 }
        listener.incoming[0].answer()
        waitUntil(phone, 3000) { transport.responses(200).count { it.cseq?.second == "INVITE" } >= 3 }
    }

    @Test fun incomingCancelled() {
        register()
        transport.deliver(incomingInvite())
        waitUntil(phone) { listener.incoming.size == 1 }
        transport.deliver("CANCEL sip:abc@x.invalid;transport=ws SIP/2.0\r\n" +
            "Via: SIP/2.0/WSS 203.0.113.1:443;branch=z9hG4bKin1\r\n" +
            "From: <sip:+14155550123@t1.sip.example.com>;tag=fstag\r\nTo: <sip:1000@t1.sip.example.com>\r\n" +
            "Call-ID: in-1\r\nCSeq: 10 CANCEL\r\nContent-Length: 0\r\n\r\n")
        waitUntil(phone) { transport.responses(487).size == 1 }
        assertTrue(transport.responses(200).any { it.cseq?.second == "CANCEL" })
        waitUntil(phone) { "ended:REMOTE:Canceled" in listener.events }
    }

    private fun cancelPush(callId: String, sentAt: Long?) =
        PushMessage("cancel", callId, "", null, "1000", null, "ended", sentAt)

    @Test fun cancelPushEndsAStuckRingingCall() {
        // The SIP CANCEL was lost: the cancel push ends the call, so later calls are not refused Busy.
        phone.stop()
        makePhone(CallWaiting.REJECT)
        register()
        transport.deliver(incomingInvite())
        waitUntil(phone) { listener.incoming.size == 1 }
        val call = listener.incoming[0]
        phone.handleCancelPush(cancelPush("other-call", System.currentTimeMillis() + 1000))
        Thread.sleep(200)
        assertEquals(CallStatus.RINGING, call.info.status, "a cancel for another call changes nothing")
        phone.handleCancelPush(cancelPush("vk-in", System.currentTimeMillis() + 1000))
        waitUntil(phone) { call.info.status == CallStatus.ENDED }
        assertEquals(1, transport.responses(487).size)
        assertTrue("ended:REMOTE:Canceled" in listener.events)
        transport.deliver(incomingInvite("in-2", "z9hG4bKin2"))
        waitUntil(phone) { listener.incoming.size == 2 }
        assertEquals(0, transport.responses(486).size, "the next call rings")
    }

    @Test fun cancelPushKeepsACallThatCameAfterIt() {
        // The next queue round's INVITE for the same VoiceKit call came after the cancel was sent.
        register()
        val sent = System.currentTimeMillis() - 1000
        transport.deliver(incomingInvite())
        waitUntil(phone) { listener.incoming.size == 1 }
        val call = listener.incoming[0]
        phone.handleCancelPush(cancelPush("vk-in", sent))
        Thread.sleep(300)
        assertEquals(CallStatus.RINGING, call.info.status)
        assertEquals(0, transport.responses(487).size)
    }

    @Test fun cancelPushEndsOnlyTheRoundItWasSentFor() {
        // The notification layer asks the same question: a late cancel from round 1 must leave
        // round 2 (same VoiceKit call id, INVITE after the cancel was sent) alone.
        register()
        transport.deliver(incomingInvite())
        waitUntil(phone) { listener.incoming.size == 1 }
        val call = listener.incoming[0]
        val now = System.currentTimeMillis()
        assertTrue(phone.cancelPushEnds(call, cancelPush("vk-in", now + 1000), now + 1000))
        assertTrue(phone.cancelPushEnds(call, cancelPush("vk-in", null), now + 1000), "no sent time: trust arrival")
        assertFalse(phone.cancelPushEnds(call, cancelPush("vk-in", now - 5000), now + 1000), "sent before this round rang")
        assertFalse(phone.cancelPushEnds(call, cancelPush("vk-in", now + 1000), now - 5000), "arrived before this round rang")
        assertFalse(phone.cancelPushEnds(call, cancelPush("other-call", now + 1000), now + 1000))
        val ring = PushMessage("call", "vk-in", "", null, "1000", null, null, now + 1000)
        assertFalse(phone.cancelPushEnds(call, ring, now + 1000), "only cancel pushes")
    }

    @Test fun incomingReject() {
        register()
        transport.deliver(incomingInvite())
        waitUntil(phone) { listener.incoming.size == 1 }
        listener.incoming[0].reject()
        waitUntil(phone) { transport.responses(486).size == 1 }
    }

    @Test fun callWaitingReject() {
        phone.stop()
        makePhone(CallWaiting.REJECT)
        register()
        transport.deliver(incomingInvite())
        waitUntil(phone) { listener.incoming.size == 1 }
        transport.deliver(incomingInvite("in-2", "z9hG4bKin2"))
        waitUntil(phone) { transport.responses(486).size == 1 }
    }

    private fun connectedOutgoing(): Pair<Call, SipMessage> {
        register()
        val call = phone.call("1001")
        waitUntil(phone) { transport.requests("INVITE").size == 1 }
        val invite = transport.requests("INVITE")[0]
        transport.deliver(reply(invite, 200, "OK", "fs1", listOf("Contact" to "<sip:fs@10.0.0.9>"), "v=0\r\ns=a\r\n"))
        waitUntil(phone) { call.info.status == CallStatus.TALKING }
        return call to invite
    }

    @Test fun holdAndUnhold() {
        val (call, _) = connectedOutgoing()
        call.hold()
        waitUntil(phone) { transport.requests("INVITE").size == 2 }
        val reinvite = transport.requests("INVITE")[1]
        assertEquals("fs1", reinvite.to?.tag)
        assertEquals("sip:fs@10.0.0.9", reinvite.requestUri)
        assertTrue(reinvite.body.contains("a=sendonly"))
        assertEquals(CallStatus.HOLD, call.info.status)
        assertTrue(media.sessions[0].mutedNow)
        transport.deliver(reply(reinvite, 200, "OK", extra = listOf("Contact" to "<sip:fs@10.0.0.9>"), body = "v=0\r\ns=held\r\n"))
        waitUntil(phone) { transport.requests("ACK").size == 2 }
        assertEquals(reinvite.cseq?.first, transport.requests("ACK")[1].cseq?.first)
        call.unhold()
        waitUntil(phone) { transport.requests("INVITE").size == 3 }
        assertTrue(transport.requests("INVITE")[2].body.contains("a=sendrecv"))
        transport.deliver(reply(transport.requests("INVITE")[2], 500, "Server Error"))
        waitUntil(phone) { call.info.status == CallStatus.HOLD }
        assertEquals(1, media.sessions[0].rolledBack)
    }

    @Test fun incomingReinviteGetsAnAnswer() {
        val (call, invite) = connectedOutgoing()
        val tag = invite.from!!.tag!!
        transport.deliver("INVITE sip:abc@x.invalid;transport=ws SIP/2.0\r\n" +
            "Via: SIP/2.0/WSS 203.0.113.1:443;branch=z9hG4bKre\r\n" +
            "From: <sip:1001@t1.sip.example.com>;tag=fs1\r\nTo: <sip:1000@t1.sip.example.com>;tag=$tag\r\n" +
            "Call-ID: ${invite.callId}\r\nCSeq: 20 INVITE\r\nContact: <sip:fs@10.0.0.10>\r\n" +
            "Content-Type: application/sdp\r\nContent-Length: 12\r\n\r\nv=0\r\ns=moh\r\n")
        waitUntil(phone) { transport.responses(200).any { it.cseq?.first == 20 } }
        assertEquals(CallStatus.TALKING, call.info.status)
        call.hangup()
        waitUntil(phone) { transport.requests("BYE").size == 1 }
        assertEquals("sip:fs@10.0.0.10", transport.requests("BYE")[0].requestUri)
    }

    @Test fun blindTransfer() {
        val (call, _) = connectedOutgoing()
        call.blindTransfer("1002")
        waitUntil(phone) { transport.requests("REFER").size == 1 }
        val refer = transport.requests("REFER")[0]
        assertEquals("<sip:1002@t1.sip.example.com>", refer.header("refer-to"))
        transport.deliver(reply(refer, 202, "Accepted"))
        transport.deliver("NOTIFY sip:abc@x.invalid;transport=ws SIP/2.0\r\n" +
            "Via: SIP/2.0/WSS 203.0.113.1:443;branch=z9hG4bKn\r\n" +
            "From: <sip:1001@t1.sip.example.com>;tag=fs1\r\nTo: <sip:1000@t1.sip.example.com>;tag=${refer.from!!.tag}\r\n" +
            "Call-ID: ${refer.callId}\r\nCSeq: 30 NOTIFY\r\nEvent: refer\r\nSubscription-State: terminated\r\n" +
            "Content-Type: message/sipfrag\r\nContent-Length: 14\r\n\r\nSIP/2.0 200 OK")
        waitUntil(phone) { transport.requests("BYE").size == 1 }
        waitUntil(phone) { "transfer:true" in listener.events }
        assertEquals("Transferred", call.info.end?.cause)
    }

    @Test fun attendedTransferSendsReplaces() {
        val (call, _) = connectedOutgoing()
        val transfer = call.attendedTransfer("1003")
        waitUntil(phone) { transport.requests("INVITE").size == 3 }
        val consultInvite = transport.requests("INVITE").last { it.requestUri.startsWith("sip:1003") }
        transport.deliver(reply(consultInvite, 200, "OK", "c1", listOf("Contact" to "<sip:fs@10.0.0.9>"), "v=0\r\n"))
        waitUntil(phone) { transfer.consult.info.status == CallStatus.TALKING }
        transfer.complete()
        waitUntil(phone) { transport.requests("REFER").size == 1 }
        assertEquals("<sip:1003@t1.sip.example.com?Replaces=${consultInvite.callId}%3Bto-tag%3Dc1%3Bfrom-tag%3D${consultInvite.from!!.tag}>",
            transport.requests("REFER")[0].header("refer-to"))
    }

    @Test fun dtmfFallsBackToInfo() {
        val (call, _) = connectedOutgoing()
        media.sessions[0].dtmfWorks = false
        call.sendDtmf("1#x")
        waitUntil(phone) { transport.requests("INFO").size == 2 }
        assertEquals("Signal=1\r\nDuration=160\r\n", transport.requests("INFO")[0].body)
    }

    @Test fun answersKeepAliveOptions() {
        register()
        transport.deliver("OPTIONS sip:abc@x.invalid;transport=ws SIP/2.0\r\n" +
            "Via: SIP/2.0/WSS 203.0.113.1:443;branch=z9hG4bKo\r\nFrom: <sip:edge@t1.sip.example.com>;tag=k\r\n" +
            "To: <sip:abc@x.invalid>\r\nCall-ID: ka-1\r\nCSeq: 1 OPTIONS\r\nContent-Length: 0\r\n\r\n")
        waitUntil(phone) { transport.responses(200).any { it.cseq?.second == "OPTIONS" } }
    }

    @Test fun reconnectReregistersAndMovesCalls() {
        val (call, _) = connectedOutgoing()
        transport.drop()
        waitUntil(phone) { transports.size == 2 && transports[1].requests("REGISTER").size == 1 }
        assertEquals(CallStatus.TALKING, call.info.status)
        val t2 = transports[1]
        t2.deliver(reply(t2.requests("REGISTER")[0], 200, "OK", "r"))
        waitUntil(phone) { t2.requests("INVITE").size == 1 }
        assertEquals(1, media.sessions[0].iceRestarts)
        assertEquals("fs1", t2.requests("INVITE")[0].to?.tag)
    }

    @Test fun reconnectNowSkipsTheBackoff() {
        phone.stop()
        makePhone(reconnectMinDelay = 60.0)
        register()
        transport.drop()
        waitUntil(phone) { phone.state.registration == RegistrationState.RECONNECTING }
        Thread.sleep(200)
        assertEquals(1, transports.size, "waits out its 60 s backoff")
        phone.reconnectNow()
        waitUntil(phone) { transports.size == 2 && transports[1].requests("REGISTER").size == 1 }
    }

    @Test fun reconnectNowLeavesAWorkingPhoneAndItsCallAlone() {
        val (call, _) = connectedOutgoing()
        phone.reconnectNow()
        Thread.sleep(200)
        assertEquals(1, transports.size)
        assertEquals(CallStatus.TALKING, call.info.status)
        assertEquals(RegistrationState.REGISTERED, phone.state.registration)
    }

    @Test fun reconnectNowStartsAnIdlePhone() {
        phone.reconnectNow()
        waitUntil(phone) { transports.lastOrNull()?.requests("REGISTER")?.size == 1 }
    }

    @Test fun networkChangeReconnects() {
        register()
        phone.onNetworkChanged("wifi")
        phone.onNetworkChanged("cellular")
        waitUntil(phone) { transports.size == 2 && transports[1].requests("REGISTER").size == 1 }
    }

    @Test fun stopUnregisters() {
        register()
        phone.stop()
        waitUntil(phone) { transport.requests("REGISTER").size == 3 }
        assertEquals("0", transport.requests("REGISTER")[2].header("expires"))
        waitUntil(phone) { phone.state.registration == RegistrationState.IDLE }
    }

    @Test fun callBeforeStartThrows() {
        val e = assertFailsWith<PhoneError> { phone.call("1001") }
        assertEquals(PhoneError.Code.NOT_STARTED, e.code)
        assertNotNull(e.message)
    }
}
