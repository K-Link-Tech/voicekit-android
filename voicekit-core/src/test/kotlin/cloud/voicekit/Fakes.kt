package cloud.voicekit

import cloud.voicekit.sip.SipMessage
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.fail

class FakeTransport : SipTransport {
    override var onOpen: (() -> Unit)? = null
    override var onClose: ((Throwable?) -> Unit)? = null
    override var onMessage: ((String) -> Unit)? = null
    private var executor: Executor? = null
    private val _sent = mutableListOf<SipMessage>()
    var closed = false

    val sent: List<SipMessage> get() = synchronized(_sent) { _sent.toList() }

    override fun connect(url: String, executor: Executor) {
        this.executor = executor
        executor.execute { onOpen?.invoke() }
    }

    override fun send(text: String) {
        val m = SipMessage.parse(text) ?: fail("unparsable message sent:\n$text")
        assertEquals(m.serialized(), SipMessage.parse(m.serialized())!!.serialized())
        synchronized(_sent) { _sent.add(m) }
    }

    override fun close() { closed = true }

    fun deliver(text: String) { executor!!.execute { onMessage?.invoke(text) } }
    fun drop() { executor!!.execute { onClose?.invoke(null) } }

    fun requests(method: String) = sent.filter { it.isRequest && it.method == method }
    fun responses(code: Int) = sent.filter { !it.isRequest && it.statusCode == code }
}

class FakeMediaSession : MediaSession {
    @Volatile var offers = 0
    val answersSet = java.util.Collections.synchronizedList(mutableListOf<String>())
    val offersAnswered = java.util.Collections.synchronizedList(mutableListOf<String>())
    @Volatile var held = false
    @Volatile var mutedNow = false
    @Volatile var closed = false
    @Volatile var rolledBack = 0
    @Volatile var iceRestarts = 0
    @Volatile var dtmfWorks = true
    private val bg = Executors.newSingleThreadExecutor()

    override fun createOffer(iceRestart: Boolean, done: (Result<String>) -> Unit) {
        offers++
        if (iceRestart) iceRestarts++
        val sdp = "v=0\r\no=- 1 $offers IN IP4 0.0.0.0\r\ns=offer\r\na=${if (held) "sendonly" else "sendrecv"}\r\n"
        bg.execute { done(Result.success(sdp)) }
    }

    override fun createAnswer(offer: String, done: (Result<String>) -> Unit) {
        offersAnswered.add(offer)
        bg.execute { done(Result.success("v=0\r\ns=answer\r\n")) }
    }

    override fun setAnswer(sdp: String, done: (Throwable?) -> Unit) {
        answersSet.add(sdp)
        bg.execute { done(null) }
    }

    override fun rollback() { rolledBack++ }
    override fun setHold(held: Boolean) { this.held = held }
    override fun setMuted(muted: Boolean) { mutedNow = muted }
    override fun sendDtmf(tones: String) = dtmfWorks
    override fun quality(done: (CallQuality?) -> Unit) = done(CallQuality(0.01, 0.0, 0.05, 4.3, "opus"))
    override fun close() { closed = true }
}

class FakeMediaEngine : MediaEngine {
    val sessions = java.util.Collections.synchronizedList(mutableListOf<FakeMediaSession>())
    override fun makeSession(): MediaSession = FakeMediaSession().also { sessions.add(it) }
}

class RecordingListener : PhoneListener {
    val events = java.util.Collections.synchronizedList(mutableListOf<String>())
    val incoming = java.util.Collections.synchronizedList(mutableListOf<Call>())
    override fun onRegistrationChanged(phone: Phone, state: RegistrationState) { events.add("reg:$state") }
    override fun onIncomingCall(phone: Phone, call: Call) { incoming.add(call); events.add("incoming:${call.info.number}") }
    override fun onCallEnded(phone: Phone, call: Call, info: CallEndInfo) { events.add("ended:${info.originator}:${info.cause}") }
    override fun onTransferResult(phone: Phone, call: Call, succeeded: Boolean, statusCode: Int?) { events.add("transfer:$succeeded") }
    override fun onError(phone: Phone, error: PhoneError) { events.add("error:${error.code}") }
    override fun onPushRegistered(phone: Phone, ready: Boolean) { events.add("push:$ready") }
}

val testToken = SdkToken("1999999999:1000", "secret", "t1.sip.example.com", "1000", "wss://edge.example.com/ws",
    Instant.now().plusSeconds(3600))

fun waitUntil(phone: Phone, timeoutMs: Long = 3000, condition: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (phone.sync(condition)) return
        Thread.sleep(10)
    }
    fail("condition not met in ${timeoutMs}ms")
}

fun reply(req: SipMessage, code: Int, reason: String, toTag: String? = null, extra: List<Pair<String, String>> = emptyList(), body: String = ""): String {
    val res = SipMessage.response(code, reason)
    for (v in req.values("via")) res.add("Via", "$v;received=203.0.113.5")
    res.add("From", req.header("from")!!)
    var to = req.header("to")!!
    if (toTag != null && !to.contains("tag=")) to += ";tag=$toTag"
    res.add("To", to)
    res.add("Call-ID", req.callId)
    res.add("CSeq", req.header("cseq")!!)
    for ((k, v) in extra) res.add(k, v)
    if (body.isNotEmpty()) {
        res.add("Content-Type", "application/sdp")
        res.body = body
    }
    return res.serialized()
}

class FakePushHttp(var status: Int = 200, var body: String = "{\"push_ready\":true}") : PushHttp {
    val sent = java.util.Collections.synchronizedList(mutableListOf<List<String>>())
    override fun send(method: String, url: String, authorization: String, json: String): Pair<Int, String> {
        sent.add(listOf(method, url, authorization, json))
        return status to body
    }
}
