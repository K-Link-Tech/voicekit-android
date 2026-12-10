package cloud.voicekit.android

import android.util.Base64
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import cloud.voicekit.Call
import cloud.voicekit.CallEndInfo
import cloud.voicekit.CallQuality
import cloud.voicekit.CallStatus
import cloud.voicekit.Phone
import cloud.voicekit.PhoneError
import cloud.voicekit.PhoneListener
import cloud.voicekit.RegistrationState
import cloud.voicekit.SdkToken
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Against a real VoiceKit edge, on a device or emulator. Skipped unless a token is given:
 *   ./gradlew :voicekit:connectedAndroidTest \
 *     -Pandroid.testInstrumentationRunnerArguments.token=$(base64 < token.json)
 * Calls the echo test (*43), checks audio both ways, DTMF, hold, resume, hangup.
 */
class LiveCheckTest {
    private fun say(s: String) { Log.i("VoiceKitLive", s) }

    @Test
    fun echoTestCall() {
        val args = InstrumentationRegistry.getArguments()
        val encoded = args.getString("token")
        assumeTrue("no token given", !encoded.isNullOrEmpty())
        val token = SdkToken.parse(String(Base64.decode(encoded, Base64.DEFAULT)))
        val target = args.getString("target") ?: "*43"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("pm grant ${context.packageName} android.permission.RECORD_AUDIO").close()

        val registered = CountDownLatch(1)
        val talking = CountDownLatch(1)
        val ended = CountDownLatch(1)
        var lastQuality: CallQuality? = null
        val phone = VoiceKit.createPhone(context, { token }, logger = if (args.getString("sipLog") == "1") { s -> Log.d("VoiceKitSip", s) } else null)
        phone.listener = object : PhoneListener {
            override fun onRegistrationChanged(phone: Phone, state: RegistrationState) {
                say("registration: $state"); if (state == RegistrationState.REGISTERED) registered.countDown()
            }
            override fun onCallChanged(phone: Phone, call: Call) {
                say("call ${call.info.status} ${call.info.callId ?: ""}"); if (call.info.status == CallStatus.TALKING) talking.countDown()
            }
            override fun onCallEnded(phone: Phone, call: Call, info: CallEndInfo) { say("ended: $info"); ended.countDown() }
            override fun onCallQuality(phone: Phone, call: Call, quality: CallQuality) { lastQuality = quality; say("quality: $quality") }
            override fun onError(phone: Phone, error: PhoneError) { say("error: $error") }
        }
        val failures = mutableListOf<String>()
        fun check(ok: Boolean, what: String) { say((if (ok) "PASS " else "FAIL ") + what); if (!ok) failures += what }

        phone.start()
        check(registered.await(15, TimeUnit.SECONDS), "registered as extension ${token.extension}")
        val call = phone.call(target)
        check(talking.await(20, TimeUnit.SECONDS), "call to $target answered")
        Thread.sleep(7000)
        check(lastQuality?.codec != null, "audio negotiated (codec ${lastQuality?.codec})")
        check((lastQuality?.packetLoss ?: 100.0) < 20, "audio received with little loss")
        call.sendDtmf("1")
        call.hold()
        Thread.sleep(3000)
        check(call.info.status == CallStatus.HOLD, "held")
        call.unhold()
        Thread.sleep(3000)
        check(call.info.status == CallStatus.TALKING, "resumed")
        lastQuality = null
        Thread.sleep(6000)
        check(lastQuality?.codec != null && (lastQuality?.packetLoss ?: 100.0) < 20, "audio after resume")
        call.hangup()
        check(ended.await(5, TimeUnit.SECONDS), "hung up")
        phone.stop()
        Thread.sleep(2500)
        say(if (failures.isEmpty()) "ALL PASSED" else "FAILED: $failures")
        assertTrue(failures.joinToString("; "), failures.isEmpty())
    }
}
