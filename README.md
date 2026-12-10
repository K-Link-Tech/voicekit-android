# VoiceKit for Android

Kotlin library (Android 7.0+, API 24). Two modules:
- `voicekit`: the SDK (WebRTC audio, audio routing, network watching). Use this one.
- `voicekit-core`: signalling only, plain Kotlin/JVM, with a pluggable `MediaEngine` (used by the tests).

```kotlin
import cloud.voicekit.*
import cloud.voicekit.android.VoiceKit

val phone = VoiceKit.createPhone(context, tokenProvider = {
    // Runs on a background thread. Ask YOUR backend, which calls
    // POST /v1/tenants/{tenant}/agents/{user}/sdk-token with its VoiceKit API key.
    SdkToken.parse(myBackend.fetchVoiceKitToken())   // the JSON as is
})
phone.listener = object : PhoneListener {                // callbacks run on the main thread
    override fun onRegistrationChanged(phone: Phone, state: RegistrationState) { }
    override fun onIncomingCall(phone: Phone, call: Call) { /* show UI, then call.answer() or call.reject() */ }
    override fun onCallChanged(phone: Phone, call: Call) { /* call.info.status: RINGING, CALLING, TALKING, HOLD, ... */ }
    override fun onCallEnded(phone: Phone, call: Call, info: CallEndInfo) { }
}
phone.start()

val call = phone.call("+14155550123")   // or "1002", or "*43" for the echo test
call.mute(); call.hold(); call.unhold(); call.sendDtmf("1#")
call.blindTransfer("1003")
call.hangup()
VoiceKit.setSpeaker(context, true)
```

Ask for `RECORD_AUDIO` at run time before the first call (`VoiceKit.hasMicrophonePermission`).
The library's manifest already declares INTERNET, RECORD_AUDIO, MODIFY_AUDIO_SETTINGS,
ACCESS_NETWORK_STATE and BLUETOOTH_CONNECT.

## Develop

Needs JDK 17 and the Android SDK (`local.properties` with `sdk.dir=...`).

```sh
./gradlew :voicekit-core:test          # SIP, registration and call-flow tests (fake edge)
./gradlew :voicekit:assembleRelease    # the AAR, in voicekit/build/outputs/aar/
# Real edge, echo test *43, on a device or emulator (skipped without a token):
./gradlew :voicekit:connectedAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.token=$(base64 < token.json | tr -d '\n')
adb logcat -s VoiceKitLive
```
