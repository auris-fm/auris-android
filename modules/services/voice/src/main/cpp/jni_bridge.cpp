#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <mutex>
#include "OboeAudioCapture.h"
#include "NativeVadProcessor.h"
#include "RetireableProcessorHandle.h"

#define LOG_TAG "VoicePipeline"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "[VoicePipeline] " __VA_ARGS__)

// gCapture is protected by gCaptureMutex. gVadProcessor owns the NativeVadProcessor through a
// usage-counting handle: the VAD event getters run on the collector thread and can be parked in
// a blocking native call when another thread tears capture down, so deletion must wait for those
// in-flight users to leave (see RetireableProcessorHandle.h) rather than free a pointer in use.
// Combined start/stop (nativeStartCaptureAndVad / nativeStopCaptureAndVad) hold gCaptureMutex
// for the whole sequence, preventing races from concurrent route-change restarts and foreground
// transitions.
static OboeAudioCapture* gCapture = nullptr;
static RetireableProcessorHandle<NativeVadProcessor> gVadProcessor;
static std::mutex gCaptureMutex;

// Early-wake cutoff remembered across processor lifetimes (see nativeSetEarlyWakeCutoff).
static std::atomic<int32_t> gEarlyWakeCutoff {0};

// NARROW TEST SEAM (host ownership test only; see src/test/cpp/JniBridgeOwnershipTest.cpp).
// Counts every PUBLICATION of a VAD processor through gVadProcessor. The host test needs to
// observe attachment DIRECTLY -- an idle attached VAD emits no events and holds no speech PCM, so
// "no event" cannot distinguish "not attached" from "attached and quiet". This counter observes
// the publication sites themselves; it gates nothing and changes no production decision.
long long gVadAttachesForTest = 0;

// Test seam: installs [capture] as the live capture WITHOUT opening a real Oboe stream (a host
// cannot). Ownership is unchanged: open/start/attach still decide when audio flows and when VAD
// publishes; this only supplies the object those entries would have created. Null in production;
// a null argument restores the pristine state between scenarios.
static OboeAudioCapture* gCaptureFactoryOverrideForTest = nullptr;

void setCaptureFactoryOverrideForTest(OboeAudioCapture* capture) {
    std::lock_guard<std::mutex> lock(gCaptureMutex);
    gCaptureFactoryOverrideForTest = capture;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeIsCapturing(
    JNIEnv* /*env*/,
    jclass /*clazz*/)
{
    std::lock_guard<std::mutex> lock(gCaptureMutex);
    return (gCapture != nullptr && gCapture->isActive()) ? JNI_TRUE : JNI_FALSE;
}

// The device the live capture stream is routed to, or kUnspecified when no stream observes one.
// Read from the opened stream rather than from device enumeration: availability is not routing, and
// an enumerated device cannot stand in for the one capture actually uses.
extern "C" JNIEXPORT jint JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeRoutedCaptureDeviceId(
    JNIEnv* /*env*/,
    jclass /*clazz*/)
{
    std::lock_guard<std::mutex> lock(gCaptureMutex);
    return gCapture != nullptr ? gCapture->getRoutedDeviceId() : oboe::kUnspecified;
}

// The live stream's frame/time observation, as [framePosition, timestampNs, sampleRate, observable].
// Read on the polling thread rather than the audio callback: the platform documents that calling the
// timestamp API from a data callback is unreliable before Android R, and this value must describe the
// stream's actual progress rather than the last frame the callback happened to hand over.
extern "C" JNIEXPORT jlongArray JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeCaptureClock(
    JNIEnv* env,
    jclass /*clazz*/)
{
    OboeAudioCapture::CaptureClock clock;
    {
        std::lock_guard<std::mutex> lock(gCaptureMutex);
        if (gCapture != nullptr) {
            clock = gCapture->captureClock();
        }
    }

    jlongArray result = env->NewLongArray(4);
    if (result == nullptr) {
        return nullptr;
    }
    // The frames and the sample rate are reported even when no timestamp is observable, so a caller
    // can tell "no time known" from "no capture at all"; the observable flag carries that distinction.
    const jlong values[4] = {
        static_cast<jlong>(clock.framePosition),
        static_cast<jlong>(clock.timestampNs),
        static_cast<jlong>(clock.sampleRate),
        clock.observable ? 1 : 0,
    };
    env->SetLongArrayRegion(result, 0, 4, values);
    return result;
}

// Whether libonnxruntime.so is already loaded in this process. Uses the same RTLD_NOLOAD idiom the
// capture path uses, so a test can assert the ordering property directly: capture must succeed even
// when this returns false (i.e. when wake/embedding/transcriber setup has not run first).
extern "C" JNIEXPORT jboolean JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeIsOrtLoaded(
    JNIEnv* /*env*/,
    jclass /*clazz*/)
{
    void* ortLib = dlopen("libonnxruntime.so", RTLD_NOLOAD);
    if (ortLib != nullptr) {
        dlclose(ortLib);
        return JNI_TRUE;
    }
    return JNI_FALSE;
}

// ---------------------------------------------------------------------------
// Combined capture + VAD lifecycle — atomic start/stop to prevent races
// between route-change restarts and foreground transitions.
// ---------------------------------------------------------------------------

extern "C" bool vadEnsureInitialized(JNIEnv* env, jobject assetManager);
extern "C" const char* vadLastError();

// Logs the reason a start step failed. The combined entry is what production calls, so an opaque
// false here is a failure with no way to tell the asset, the ORT library and the model session
// apart — the sibling entry already reports its reason, and this one should not be less useful.
static void logStartFailure(const char* step, const char* reason) {
    if (reason != nullptr && reason[0] != '\0') {
        LOGE("Capture/VAD start failed at %s: %s", step, reason);
    } else {
        LOGE("Capture/VAD start failed at %s", step);
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeStartCaptureAndVad(
    JNIEnv* env,
    jclass /*clazz*/,
    jint sampleRate,
    jint channels,
    jobject assetManager)
{
    // Initialize the Silero VAD ONNX session before starting the VAD processor.
    // Uses std::call_once internally — repeated calls are cheap.
    if (!vadEnsureInitialized(env, assetManager)) {
        logStartFailure("vad init", vadLastError());
        return JNI_FALSE;
    }

    std::lock_guard<std::mutex> lock(gCaptureMutex);

    // The stream must already have been opened and started by the Kotlin confirmation path
    // (nativeOpenInputCapture -> device id confirmed external -> nativeStartInputStream).
    // Opening or starting here would bypass that confirmation and let capture begin on an
    // unconfirmed device, so this native entry point only attaches VAD to a confirmed,
    // already-running stream and fails closed otherwise.
    if (gCapture == nullptr || !gCapture->isActive()) {
        return JNI_FALSE;
    }

    // Retire any previous processor before replacing it: an in-flight getter must not have its
    // processor deleted out from under it.
    gVadProcessor.retire();
    auto* processor = new NativeVadProcessor(gCapture);
    // Apply the remembered cutoff BEFORE start: the VAD thread reads it from its first chunk on.
    processor->setEarlyWakeCutoff(gEarlyWakeCutoff.load());
    if (!processor->start()) {
        delete processor;
        // Capture is still valid — caller will stop/close it
        return JNI_FALSE;
    }
    gVadProcessor.publish(processor);
    gVadAttachesForTest++;

    return JNI_TRUE;
}

// Opens the input stream without starting it; returns the AAudio device id it selected,
// or -1 when the stream could not be opened. No audio flows until the stream is started.
extern "C" JNIEXPORT jint JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeOpenInputCapture(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jint /*sampleRate*/,
    jint /*channels*/)
{
    std::lock_guard<std::mutex> lock(gCaptureMutex);

    gVadProcessor.retire();
    delete gCapture;
    gCapture = nullptr;

    // The factory seam stands in for `new OboeAudioCapture()` + its real open() -- which a host
    // cannot perform -- and NOTHING else. The ordering decisions under test (does open start
    // audio? does the entry attach VAD?) remain entirely this function's own.
    auto* capture = gCaptureFactoryOverrideForTest != nullptr
        ? gCaptureFactoryOverrideForTest : new OboeAudioCapture();
    // The host supplies an already-open stream, but must exercise all ordering below open().
    // Returning early here would hide a premature start from the ownership control.
    if (gCaptureFactoryOverrideForTest == nullptr && !capture->open()) {
        logStartFailure("oboe open", nullptr);
        delete capture;
        return -1;
    }

    gCapture = capture;
    return capture->getDeviceId();
}

// Starts a stream opened by nativeOpenInputCapture. No-op (true) when already active.
extern "C" JNIEXPORT jboolean JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeStartInputStream(
    JNIEnv* /*env*/,
    jclass /*clazz*/)
{
    std::lock_guard<std::mutex> lock(gCaptureMutex);
    if (gCapture == nullptr) {
        return JNI_FALSE;
    }
    // Starts/reuses the input stream ONLY. The VAD processor belongs to the engine's combined
    // attach (nativeStartCaptureAndVad), which publishes it against the ALREADY-RUNNING stream
    // its guard requires. Creating it here would attach VAD before the engine, whose subsequent
    // attach would retire and recreate it, causing the observed double attachment.
    if (gCapture->isActive()) {
        return JNI_TRUE;
    }
    return gCapture->start() ? JNI_TRUE : JNI_FALSE;
}

// Closes any stream opened for acquisition. Idempotent.
extern "C" JNIEXPORT void JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeCloseInputCapture(
    JNIEnv* /*env*/,
    jclass /*clazz*/)
{
    std::lock_guard<std::mutex> lock(gCaptureMutex);
    gVadProcessor.retire();
    delete gCapture;
    gCapture = nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeStopCaptureAndVad(
    JNIEnv* /*env*/,
    jclass /*clazz*/)
{
    std::lock_guard<std::mutex> lock(gCaptureMutex);

    // Stop VAD before capture — VAD thread reads from capture's ring buffer. retire() waits for
    // any in-flight event getter to return, so the processor is never deleted while in use.
    gVadProcessor.retire();

    delete gCapture;
    gCapture = nullptr;
}

// ---------------------------------------------------------------------------
// VAD processor JNI — lifecycle and event access
// ---------------------------------------------------------------------------


extern "C" JNIEXPORT jint JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeWaitForVadEvent(
    JNIEnv* env,
    jclass /*clazz*/,
    jint timeoutMs,
    jlongArray generationOut,
    jlongArray raisedAtMsOut)
{
    NativeVadProcessor* processor = gVadProcessor.acquire();
    if (processor == nullptr) {
        return -1;
    }
    // Every event carries its utterance generation, so the Kotlin side can drop a delayed event
    // for a finished utterance instead of mistaking it for one about the utterance in progress.
    // It also carries the monotonic time the event was RAISED on the VAD thread: the consumer
    // may pop it seconds later (recognition in flight), and per-speech identity is the onset,
    // not the pop time.
    int32_t generation = -1;
    int64_t raisedAtMs = -1;
    const int result = processor->waitForEvent(static_cast<int32_t>(timeoutMs), &generation, &raisedAtMs);
    gVadProcessor.release();
    if (generationOut != nullptr && env->GetArrayLength(generationOut) > 0) {
        jlong value = static_cast<jlong>(generation);
        env->SetLongArrayRegion(generationOut, 0, 1, &value);
    }
    if (raisedAtMsOut != nullptr && env->GetArrayLength(raisedAtMsOut) > 0) {
        jlong value = static_cast<jlong>(raisedAtMs);
        env->SetLongArrayRegion(raisedAtMsOut, 0, 1, &value);
    }
    return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeGetSpeechPcm(
    JNIEnv* env,
    jclass /*clazz*/,
    jshortArray jBuffer)
{
    NativeVadProcessor* processor = gVadProcessor.acquire();
    if (processor == nullptr) {
        return 0;
    }

    jsize capacity = env->GetArrayLength(jBuffer);
    jshort* elements = env->GetShortArrayElements(jBuffer, nullptr);
    if (elements == nullptr) {
        gVadProcessor.release();
        return 0;
    }

    int32_t copied = processor->getSpeechPcm(
        reinterpret_cast<int16_t*>(elements),
        static_cast<int32_t>(capacity));

    env->ReleaseShortArrayElements(jBuffer, elements, 0); // copy back
    gVadProcessor.release();
    return static_cast<jint>(copied);
}

extern "C" JNIEXPORT jint JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeGetSpeechPcmRange(
    JNIEnv* env,
    jclass /*clazz*/,
    jshortArray jOut,
    jint fromSample)
{
    NativeVadProcessor* processor = gVadProcessor.acquire();
    if (processor == nullptr) {
        return 0;
    }

    jsize capacity = env->GetArrayLength(jOut);
    jshort* elements = env->GetShortArrayElements(jOut, nullptr);
    if (elements == nullptr) {
        gVadProcessor.release();
        return 0;
    }

    // EXACT-SIZE ranged copy: native writes directly into the caller's reserved array — no
    // whole-prefix temp, no second Kotlin-side copy.
    int32_t copied = processor->getSpeechPcmRange(
        reinterpret_cast<int16_t*>(elements),
        static_cast<int32_t>(fromSample),
        static_cast<int32_t>(capacity));

    env->ReleaseShortArrayElements(jOut, elements, 0); // copy back
    gVadProcessor.release();
    return static_cast<jint>(copied);
}

extern "C" JNIEXPORT jint JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeGetSpeechPcmSize(
    JNIEnv* /*env*/,
    jclass /*clazz*/)
{
    NativeVadProcessor* processor = gVadProcessor.acquire();
    if (processor == nullptr) {
        return 0;
    }
    const int result = processor->getSpeechPcmSize();
    gVadProcessor.release();
    return result;
}

// Narrow test seam (see JniBridgeOwnershipTest.cpp scenario D): the currently published VAD
// processor, or null. Observation only; gates nothing.
NativeVadProcessor* publishedVadProcessorForTest() {
    auto* processor = gVadProcessor.acquire();
    gVadProcessor.release();
    return processor;
}

extern "C" JNIEXPORT void JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeSetEarlyWakeCutoff(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jint samples)
{
    // Remember the cutoff across processor LIFETIMES, not just apply it to a live one: the Kotlin
    // attach path configures it BEFORE nativeStartCaptureAndVad creates the processor, so a
    // live-only write is a silent no-op and event 4 never fires. start applies the remembered
    // value to each processor it creates.
    gEarlyWakeCutoff.store(static_cast<int32_t>(samples));
    auto* processor = gVadProcessor.acquire();
    if (processor != nullptr) {
        processor->setEarlyWakeCutoff(static_cast<int32_t>(samples));
    }
    gVadProcessor.release();
}

// ONE call returns generation, onset and size AND copies the PCM, all under the speech mutex: a
// snapshot that cannot describe two different utterances is the whole point of replacing the three
// separate getters this used to be.
extern "C" JNIEXPORT jint JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeGetInProgressSnapshot(
    JNIEnv* env,
    jclass /*clazz*/,
    jshortArray jBuffer,
    jlongArray jHeader)
{
    NativeVadProcessor* processor = gVadProcessor.acquire();
    if (processor == nullptr) {
        return 0;
    }

    jsize capacity = env->GetArrayLength(jBuffer);
    jshort* elements = env->GetShortArrayElements(jBuffer, nullptr);
    if (elements == nullptr) {
        gVadProcessor.release();
        return 0;
    }
    jlong headerRaw[3] = {0, 0, 0};
    int32_t copied = processor->getInProgressSnapshot(
        reinterpret_cast<int16_t*>(elements),
        static_cast<int32_t>(capacity),
        headerRaw);

    env->ReleaseShortArrayElements(jBuffer, elements, 0); // copy back
    jlong header[3] = {
        static_cast<jlong>(headerRaw[0]),
        static_cast<jlong>(headerRaw[1]),
        static_cast<jlong>(headerRaw[2]),
    };
    env->SetLongArrayRegion(jHeader, 0, 3, header);
    gVadProcessor.release();
    return static_cast<jint>(copied);
}

// The ABSOLUTE stream frame of the active utterance's retained-buffer sample 0, for the
// generation the caller carries from its snapshot. Zeros when inactive, stale or unaccounted.
extern "C" JNIEXPORT void JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeGetInProgressOrigin(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong generation,
    jlongArray jOut)
{
    int64_t out[2] = {0, 0};
    auto* processor = gVadProcessor.acquire();
    if (processor != nullptr) {
        processor->getInProgressOrigin(generation, out);
        gVadProcessor.release();
    }
    jlong header[2] = {out[0], out[1]};
    env->SetLongArrayRegion(jOut, 0, 2, header);
}

// A cursor read of the ACTIVE utterance's retained PCM, for the generation the caller carries.
// Returns the number of samples copied; 0 when inactive, stale or out of range.
extern "C" JNIEXPORT jint JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeGetInProgressRange(
    JNIEnv* env,
    jclass /*clazz*/,
    jlong generation,
    jint fromSample,
    jshortArray jOut)
{
    jsize capacity = env->GetArrayLength(jOut);
    jshort* elements = env->GetShortArrayElements(jOut, nullptr);
    if (elements == nullptr) {
        return 0;
    }
    auto* processor = gVadProcessor.acquire();
    jint copied = 0;
    if (processor != nullptr) {
        copied = static_cast<jint>(processor->getInProgressRange(
            generation,
            static_cast<int32_t>(fromSample),
            reinterpret_cast<int16_t*>(elements),
            static_cast<int32_t>(capacity)));
        gVadProcessor.release();
    }
    env->ReleaseShortArrayElements(jOut, elements, 0); // copy back
    return copied;
}

// Frames the VAD has consumed from capture since start. Exposed so a test can assert captured audio
// reaches the VAD, which a liveness check alone cannot show while no speech event fires.
extern "C" JNIEXPORT jlong JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeGetFramesConsumed(
    JNIEnv* /*env*/,
    jclass /*clazz*/)
{
    auto* processor = gVadProcessor.acquire();
    if (processor == nullptr) {
        return 0;
    }
    const auto frames = processor->getFramesConsumed();
    gVadProcessor.release();
    return static_cast<jlong>(frames);
}

// The energy gate's input RMS for the most recent frame, scaled by 1000 (int16 domain). A level
// only — no audio is exported. Always collected, unlike the diagnostics aggregates: it feeds the
// onboarding wave's real input level.
extern "C" JNIEXPORT jlong JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeGetInputLevel(
    JNIEnv* /*env*/,
    jclass /*clazz*/)
{
    auto* processor = gVadProcessor.acquire();
    if (processor == nullptr) {
        return 0;
    }
    const double rms = processor->getLastInputLevel();
    gVadProcessor.release();
    return static_cast<jlong>(rms * 1000.0);
}

// Aggregate detector diagnosis for capture debugging, as a long array so ONE call carries the whole
// snapshot. NOTE: the fields are read INDEPENDENTLY -- there is no atomicity guarantee across them;
// the array shape is about call economy, not a consistent view. Order: rms, score, speechFrames,
// silentFrames, then the three
// booleans as 0/1 (gatePassed, isSpeech, speechActive). Aggregates only — no audio is exported.
// Collection is off unless nativeSetVadDiagnosticsEnabled(true) was called, which release builds do
// not do.
extern "C" JNIEXPORT jlongArray JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeGetVadDiagnostics(
    JNIEnv* env,
    jclass /*clazz*/)
{
    auto* processor = gVadProcessor.acquire();
    jlong values[7] = {0, 0, 0, 0, 0, 0, 0};
    if (processor != nullptr) {
        NativeVadProcessor::VadDiagnostics d = processor->getDiagnostics();
        // The RMS and score are scaled to integers: a level and a probability do not need float
        // precision to answer "did the loopback reach the detector".
        values[0] = static_cast<jlong>(d.lastRms * 1000.0);
        values[1] = static_cast<jlong>(d.lastScore * 1000.0f);
        values[2] = d.speechFrames;
        values[3] = d.silentFrames;
        values[4] = d.lastGatePassed ? 1 : 0;
        values[5] = d.lastIsSpeech ? 1 : 0;
        values[6] = d.speechActive ? 1 : 0;
    }
    gVadProcessor.release();
    jlongArray out = env->NewLongArray(7);
    if (out != nullptr) {
        env->SetLongArrayRegion(out, 0, 7, values);
    }
    return out;
}

extern "C" JNIEXPORT void JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeSetVadDiagnosticsEnabled(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jboolean enabled)
{
    auto* processor = gVadProcessor.acquire();
    if (processor != nullptr) {
        processor->setDiagnosticsEnabled(enabled == JNI_TRUE);
    }
    gVadProcessor.release();
}

extern "C" JNIEXPORT jint JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeGetSpeechOnsetSample(
    JNIEnv* /*env*/,
    jclass /*clazz*/)
{
    NativeVadProcessor* processor = gVadProcessor.acquire();
    if (processor == nullptr) {
        return 0;
    }
    const int result = processor->getSpeechOnsetSample();
    gVadProcessor.release();
    return result;
}

// The absolute consumed-stream sample position of the last completed segment's end, recorded by the
// VAD thread when it finalized the segment. The onset anchor must come from this accounting rather
// than a later clock read: the audio callback and ring advance while the delivery loop delivers the
// segment, and folding that lag into the anchor misplaces every delayed segment.
extern "C" JNIEXPORT jlong JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeGetSpeechEndStreamPosition(
    JNIEnv* /*env*/,
    jclass /*clazz*/)
{
    NativeVadProcessor* processor = gVadProcessor.acquire();
    if (processor == nullptr) {
        return 0;
    }
    const int64_t position = processor->getSpeechEndStreamPosition();
    gVadProcessor.release();
    return static_cast<jlong>(position);
}

extern "C" JNIEXPORT jint JNICALL
Java_au_com_shiftyjelly_pocketcasts_voicecontrol_audio_OboeNative_nativeGetSpeechEndSample(
    JNIEnv* /*env*/,
    jclass /*clazz*/)
{
    NativeVadProcessor* processor = gVadProcessor.acquire();
    if (processor == nullptr) {
        return 0;
    }
    const int result = processor->getSpeechEndSample();
    gVadProcessor.release();
    return result;
}
