// Host-only test for the production VAD segment accounting.
//
// It exists because the end-of-speech sample must be in the *emitted segment's* coordinates: the
// engine compares it against the segment it receives, and an absolute frame count throws there by
// the second utterance or after a long idle stretch. An engine test with fabricated sample values
// cannot catch that, so this drives the real NativeVadProcessor frame loop instead.
//
// Run it with: src/test/cpp/run.sh (optionally: run.sh <build-dir>)
//
// How it works without Oboe or Silero: NativeVadProcessor only ever calls readRingBuffer on its
// capture, so a fake subclass supplies the audio; and sileroVadPredict / sileroVadResetState are
// extern, so this translation unit defines them.

#include "NativeVadProcessor.h"
// The fake derives from this, so the complete type must be visible — NativeVadProcessor.h only
// forward-declares the capture.
#include "OboeAudioCapture.h"

#include <cerrno>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <sys/wait.h>
#include <unistd.h>
#include <chrono>
#include <deque>
#include <thread>
#include <vector>

// --- The two externs NativeVadProcessor links against ------------------------

// Stands in for the model: the frames this test feeds are unambiguous, so speech is simply
// "loud enough to have passed the energy gate". Silence stays below kSpeechThreshold.
float sileroVadPredict(const int16_t* samples, int32_t count) {
    (void)count;
    if (samples == nullptr || count <= 0) return 0.0f;
    int64_t sum = 0;
    for (int32_t i = 0; i < count; i++) {
        sum += static_cast<int64_t>(samples[i]) * samples[i];
    }
    const double rms = count > 0 ? __builtin_sqrt(static_cast<double>(sum) / count) : 0.0;
    return rms >= 200.0 ? 1.0f : 0.0f;  // kRmsThreshold in the processor
}

void sileroVadResetState() {}

// None of these are defined here any more: RingBuffer's members, OboeAudioCapture's members and the
// base `readRingBuffer` all come from the real OboeAudioCapture.cpp compiled into this target. The
// fake below overrides `readRingBuffer` through the vtable, which is why the base still has to exist
// -- and it does, from the real translation unit.

// --- A capture that serves a scripted sequence of VAD frames -----------------

namespace {

constexpr int32_t kFrame = 1024;  // NativeVadProcessor::kVadFrameSize

// OboeAudioCapture is only needed as a base for the fake, and NativeVadProcessor calls exactly one
// method on it — now virtual, which is what makes this substitution possible. The constructor and
// destructor are defined here because the real ones live in OboeAudioCapture.cpp, which calls the
// Oboe API.
class FakeCapture : public OboeAudioCapture {
public:
    // loud = speech; quiet = silence. Consumed in order, one frame per readRingBuffer.
    std::deque<bool> script;
    // Optional per-read wall-clock delay. The processor no longer discards frames after a
    // segment (the blind 1500ms cooldown is removed), so no test needs this to pass; it is kept
    // only as a lever for timing-sensitive scripts.
    int pauseAfterFrames = -1;
    std::chrono::milliseconds pauseFor{0};
    int served = 0;

    bool exitOnEmpty = false;

    int32_t readRingBuffer(int16_t* outData, int32_t maxSamples, int32_t timeoutMs) override {
        (void)timeoutMs;
        if (maxSamples < kFrame || script.empty()) {
            // OPT-IN real stream-inactive: NEGATIVE makes the runLoop break and EXIT (the stuck
            // case joins on worker completion). Default 0 keeps the retry-timeout semantics the
            // other scripted cases were written against.
            if (exitOnEmpty) return -1;
            return 0;
        }
        // Sleep on every read from pauseAfterFrames onward, so the wall-clock cooldown elapses no
        // matter where the segment happens to close. The cost is wall time — the pause stretches
        // the whole script — which is why waitForEvent's timeout has to be generous above.
        if (pauseAfterFrames >= 0 && served >= pauseAfterFrames) {
            std::this_thread::sleep_for(pauseFor);
        }
        served++;
        const bool loud = script.front();
        script.pop_front();
        const int16_t amplitude = loud ? 4000 : 0;  // far above / below the RMS gate
        for (int32_t i = 0; i < kFrame; i++) outData[i] = amplitude;
        return kFrame;
    }
};

int gFailures = 0;
void check(bool ok, const char* what) {
    std::printf("%s %s\n", ok ? "  ok  " : "FAIL  ", what);
    // FLUSH EVERY CHECK: a deadlock in the code under test shows up as a hang, and buffered output
    // would make the hang look like "no output at all" -- hiding which check was reached. A control
    // for a hang has to stay legible precisely when it hangs.
    std::fflush(stdout);
    if (!ok) gFailures++;
}

// Feed a script, collect the segments the loop emits, and report each one's accounting.
struct Segment {
    int32_t onset = 0;
    int32_t end = 0;
    int32_t pcmSize = 0;
};
std::vector<Segment> run(const std::deque<bool>& script, int pauseAfter = -1,
                        std::chrono::milliseconds pauseFor = std::chrono::milliseconds(0)) {
    FakeCapture capture;
    capture.script = script;
    capture.pauseAfterFrames = pauseAfter;
    capture.pauseFor = pauseFor;
    NativeVadProcessor processor(&capture);
    int32_t gen = -1;
    std::vector<Segment> segments;
    if (!processor.start()) return segments;
    // waitForEvent: 1 = speech started, 2 = speech ended, 0 = timeout, -1 = stopped.
    while (true) {
        const int event = // Generous on purpose: the per-read pause stretches the script to ~10s, and a timeout here
        // aborts mid-script rather than failing a check — which is exactly what an 8s value did.
        processor.waitForEvent(30000, &gen, nullptr);
        if (event == 2) {
            segments.push_back({processor.getSpeechOnsetSample(), processor.getSpeechEndSample(),
                                processor.getSpeechPcmSize()});
            std::printf("      close #%zu onset=%d end=%d pcm=%d\n", segments.size(),
                        segments.back().onset, segments.back().end, segments.back().pcmSize);
        } else if (event <= 0) {
            // 0 = timeout, -1 = stopped. A timeout means the loop is still spinning without an event,
            // which points at the frame script rather than the VAD.
            std::printf("      waitForEvent returned %d after %zu segment(s); %zu script frames unserved\n",
                        event, segments.size(), capture.script.size());
            break;
        }
    }
    processor.stop();
    return segments;
}

std::deque<bool> frames(int count, bool loud) {
    std::deque<bool> f;
    for (int i = 0; i < count; i++) f.push_back(loud);
    return f;
}

}  // namespace

// Defined at file scope: a member definition must sit in a namespace that encloses the class, and
// OboeAudioCapture.cpp is COMPILED into this target (see CMakeLists), so its constructor,
// destructor and callbacks -- including the late-callback guard and the device clear in
// `onErrorAfterClose` -- are the code under test rather than stubs supplied here. Only
// `readRingBuffer` is overridden below, because it is virtual and the cases script its frames; and
// the Oboe LIBRARY entry points are stubbed in OboeLibraryStubs.cpp, since the host links no Oboe.

// A minimal AudioStream, so the REAL start() branch can be driven. installStreamForTest() marks its
// placeholder as a test stream and start() returns early for it -- which is exactly how the
// start()/sampleXrunContinuity deadlock went unnoticed: no control ever reached that line. This
// subclass implements the ten pure virtuals so OboeAudioCapture::start() takes its production path,
// calling requestStart() and then the xrun baseline.
class ScriptedStream : public oboe::AudioStream {
public:
    std::atomic<int32_t> xruns{0};
    std::atomic<bool> xrunSupported{true};
    std::atomic<bool> started{false};
    std::atomic<bool> failQuery{false};
    // An xrun the HAL recorded DURING start. Advancing it inside requestStart is the only way to
    // distinguish a correct pre-start baseline from a late one: a baseline taken after start would
    // read the already-advanced count and call the epoch continuous.
    std::atomic<int32_t> xrunsDuringStart{0};

    oboe::Result requestStart() override {
        started.store(true);
        if (xrunsDuringStart.load() != 0) {
            xruns.store(xrunsDuringStart.load());
        }
        return oboe::Result::OK;
    }
    oboe::Result requestPause() override { return oboe::Result::OK; }
    oboe::Result requestFlush() override { return oboe::Result::OK; }
    oboe::Result requestStop() override { return oboe::Result::OK; }
    oboe::StreamState getState() override { return oboe::StreamState::Started; }
    oboe::Result waitForStateChange(oboe::StreamState, oboe::StreamState*, int64_t) override {
        return oboe::Result::OK;
    }
    bool isXRunCountSupported() const override { return xrunSupported.load(); }
    oboe::ResultWithValue<int32_t> getXRunCount() override {
        if (failQuery.load()) {
            return oboe::ResultWithValue<int32_t>(oboe::Result::ErrorDisconnected);
        }
        return oboe::ResultWithValue<int32_t>(xruns.load());
    }
    oboe::AudioApi getAudioApi() const override { return oboe::AudioApi::AAudio; }
    void updateFramesWritten() override {}
    void updateFramesRead() override {}
};
// Waits up to [timeoutMs] for [pid] to exit, WITHOUT blocking indefinitely: a hung child must become
// an observable failure rather than a hung harness. Returns false on timeout (child still alive).
bool waitForChild(pid_t pid, int timeoutMs, int* status) {
    const int sliceUs = 5 * 1000;
    for (int waited = 0; waited < timeoutMs; waited += sliceUs / 1000) {
        const pid_t r = waitpid(pid, status, WNOHANG);
        if (r == pid) return true;
        if (r < 0 && errno != EINTR) return true;   // cannot wait further; treat as exited
        std::this_thread::sleep_for(std::chrono::microseconds(sliceUs));
    }
    return false;
}

int main() {
    int32_t gen = -1;
    std::printf("native VAD segment accounting\n");

    // (0) UNTHREAD-U1: the stuck-detector branch. A detector stuck
    // speech-classified past kStuckDetectorFrameLimit must surface the FAULT sentinel (kFaultEvent,
    // not the stop sentinel) and must NOT emit a completed segment. The script is 4000 loud frames
    // (limit 3750): the frames are served as fast as the loop reads them, so the script runs in
    // wall-fast time despite the 240s equivalent length.
    {
        std::deque<bool> script = frames(4000, true);
        FakeCapture capture;
        capture.script = script;  // 4000 > 3750: a finite script already exceeds the ceiling.
        capture.exitOnEmpty = true;  // the loop EXITS at script end, so worker completion is joinable
        NativeVadProcessor processor(&capture);
        check(processor.start(), "stuck-case capture starts");
        bool sawFault = false;
        bool timedOut = false;
        int segmentsEmitted = 0;
        // DELAYED-CONSUMER BARRIER: hold EVERY consumer wait until the worker has exited (the fake
        // signals runLoop completion), so the fault is read after the exit block has run -- the
        // notification race is excluded by construction, not by repeated passes.
        int lastEvent = 0;
        bool synced = false;
        while (true) {
            // WORKER-COMPLETION BOUNDARY (U1): before reading any event, block until the runLoop
            // thread has exited by itself -- no stop(), no touching the pending event. The terminal
            // cause is only read AFTER that synchronization succeeds, so the notification race is
            // excluded by construction.
            if (!synced) {
                // HOLD ALL CONSUMER DELIVERY until the worker has completed on its own.
                synced = processor.awaitRunLoopExitForTest(30000);
                check(synced, "synchronization: the worker must complete before the terminal read");
            }
            const int event = processor.waitForEvent(60000, &gen, nullptr);
            lastEvent = event;
            if (event == NativeVadProcessor::kFaultEvent) { sawFault = true; break; }  // TERMINAL
            if (event == 2) { segmentsEmitted++; continue; }
            if (event == 1 || event == 3 || event == 4) { continue; }  // ordinary mid-run events; 3/4 = early-wake
            if (event == 0) { timedOut = true; break; }
            if (event == -1) { break; }
            std::printf("      stuck-case unexpected event=%d\n", event);
            break;
        }
        check(!timedOut, "the stuck run must terminate on the fault, never on a timeout");
        std::printf("      stuck-case last event=%d timedOut=%d\n", lastEvent, (int)timedOut);
        processor.stop();
        // SYNCHRONIZED observation after worker shutdown: how many frames did the loop actually
        // consume?
        std::printf("      stuck-case served=%d after join\n", capture.served);
        check(!timedOut, "the stuck case must terminate on events, never on the wait timeout");
        check(capture.served >= NativeVadProcessor::stuckFrameLimitForTest(),
            "premise: the script must reach the stuck ceiling before the fault assertion");
        check(sawFault, "a stuck detector surfaces the FAULT sentinel, not the stop sentinel");
        check(segmentsEmitted == 0, "a stuck detector emits NO completed segment");
    }

    // (1) A single timed utterance: the end sample is the end of the last *speech* frame, in the
    // segment's coordinates — which is also what makes it fit inside the emitted PCM.
    {
        std::deque<bool> script = frames(3, false);   // pre-roll, retained
        const std::deque<bool> speech = frames(5, true);
        script.insert(script.end(), speech.begin(), speech.end());
        const std::deque<bool> trailing = frames(80, false);  // well past the silence timeout
        script.insert(script.end(), trailing.begin(), trailing.end());

        const std::vector<Segment> segs = run(script);
        check(segs.size() >= 1, "one utterance produces a segment");
        if (!segs.empty()) {
            const Segment& s = segs[0];
            std::printf("      onset=%d end=%d pcmSize=%d\n", s.onset, s.end, s.pcmSize);
            // Read as the engine does: the end sample must be addressable in the segment it came with.
            check(s.end > 0, "end sample is set");
            check(s.end <= s.pcmSize, "end sample is inside the emitted segment");
            check(s.end == s.onset + 5 * 1024, "end sample is exactly the last speech frame's end");
        }
    }

    // (1b) The endpoint is the silence timeout and nothing after it. The script ends the moment the
    // 448ms timeout (kSilenceTimeoutFrames) has elapsed, so a loop that keeps collecting audio
    // after it -- waiting for real frames to pad the utterance to ~3.5s -- never
    // closes the segment and the wait below times out. The spec's end-of-speech wait is about
    // 0.45s, which the timeout alone gives.
    {
        std::deque<bool> script = frames(3, false);
        const std::deque<bool> speech = frames(5, true);
        script.insert(script.end(), speech.begin(), speech.end());
        const std::deque<bool> timeout = frames(NativeVadProcessor::silenceTimeoutFramesForTest(), false);
        script.insert(script.end(), timeout.begin(), timeout.end());

        FakeCapture capture;
        capture.script = script;
        NativeVadProcessor processor(&capture);
        int32_t gen = -1;
        check(processor.start(), "the processor starts");
        int event = 0;
        // 1 = speech started, 3 = trailing silence began, 2 = speech ended.
        do { event = processor.waitForEvent(2000, &gen, nullptr); } while (event == 1 || event == 3);
        check(event == 2, "the utterance ends at the silence timeout, with no further audio needed");
        processor.stop();
    }

    // (2) The case that breaks an absolute cursor: a completed segment, a long silent gap, then
    // another segment. With a run-wide counter the second segment's end sample counts the silence
    // and lands outside its own PCM.
    {
        std::deque<bool> script;
        const std::deque<bool> first = frames(5, true);
        script.insert(script.end(), first.begin(), first.end());
        const std::deque<bool> gap = frames(120, false);  // long idle, far past kMaxContextFrames
        script.insert(script.end(), gap.begin(), gap.end());
        const std::deque<bool> second = frames(5, true);
        script.insert(script.end(), second.begin(), second.end());
        const std::deque<bool> trailing = frames(80, false);
        script.insert(script.end(), trailing.begin(), trailing.end());

        // No wall-clock pause: the blind 1500ms discard cooldown is gone, so a second utterance
        // after a long silent gap must close on framing alone. (This case previously needed a
        // ~50ms-per-read pause purely to let the cooldown elapse, which also hid its removal.)
        const std::vector<Segment> segs = run(script);
        check(segs.size() >= 2, "a second utterance after a long gap produces a second segment");
        if (segs.size() >= 2) {
            const Segment& s = segs[1];
            std::printf("      second: onset=%d end=%d pcmSize=%d\n", s.onset, s.end, s.pcmSize);
            check(s.end <= s.pcmSize, "second segment's end sample is inside its own segment");
            check(s.end > 0, "second segment's end sample is set");
        }
    }

    // (3) RETENTION: unbroken speech longer than the old ~5s forced endpoint (kMaxSpeechFrames = 78)
    // must be retained whole. The bound used to finalise here as an ORDINARY speech-end, so the
    // remainder was silently dropped and the truncated audio reached ASR indistinguishable from a
    // natural end. Internal framing retains and joins until the natural endpoint instead.
    {
        std::deque<bool> script = frames(3, false);            // small pre-roll
        const std::deque<bool> speech = frames(150, true);     // 150 * 64ms = 9.6s, far past 5s
        script.insert(script.end(), speech.begin(), speech.end());
        const std::deque<bool> trailing = frames(80, false);   // close
        script.insert(script.end(), trailing.begin(), trailing.end());

        const std::vector<Segment> segs = run(script);
        check(segs.size() == 1, "long unbroken speech closes exactly once");
        if (!segs.empty()) {
            const Segment& s = segs[0];
            std::printf("      long: onset=%d end=%d pcmSize=%d frames=%d\n",
                        s.onset, s.end, s.pcmSize, s.pcmSize / kFrame);
            // Every one of the 150 speech frames must survive inside the emitted PCM: 3 pre-roll
            // + 150 speech + the close, and nothing may be dropped at the 5s mark.
            check(s.pcmSize >= 153 * kFrame,
                  "all speech frames are retained (no truncation at the ~5s bound)");
            check(s.end == s.onset + 150 * kFrame,
                  "end sample is the last speech frame, not the old bound");
        }
    }

    // (4) RETENTION: speech that resumes within the pause tolerance is part of the SAME utterance.
    // The tolerance is the silence timeout (kSilenceTimeoutFrames, 7 frames) and nothing else: a
    // pause of 6 silent frames is bridged, so the resumed run joins instead of becoming a second
    // segment or being lost.
    {
        std::deque<bool> script;
        const std::deque<bool> first = frames(5, true);
        script.insert(script.end(), first.begin(), first.end());
        const std::deque<bool> pause = frames(NativeVadProcessor::silenceTimeoutFramesForTest() - 1, false);
        script.insert(script.end(), pause.begin(), pause.end());
        const std::deque<bool> resumed = frames(5, true);
        script.insert(script.end(), resumed.begin(), resumed.end());
        const std::deque<bool> trailing = frames(80, false);
        script.insert(script.end(), trailing.begin(), trailing.end());

        const std::vector<Segment> segs = run(script);
        check(segs.size() == 1, "a pause within the tolerance then resumed speech is one utterance, not two");
        if (!segs.empty()) {
            const Segment& s = segs[0];
            std::printf("      resumed: onset=%d end=%d pcmSize=%d frames=%d\n",
                        s.onset, s.end, s.pcmSize, s.pcmSize / kFrame);
            // The resumed run joins the same utterance. Its end sample is the position of the
            // last speech frame in the retained buffer, so it is past the first run's 5 frames.
            check(s.pcmSize >= 16 * kFrame,
                  "resumed speech is retained in the same segment");
            check(s.end >= s.onset + 5 * kFrame,
                  "end sample advances past the first speech run into the resumed one");
        }
    }

    // (4b) A pause LONGER than the tolerance ends the utterance: the same speech, but the pause is
    // one frame past the silence timeout, so the resumed run is a second segment. This is the
    // trade the single tolerance makes -- every utterance waits the same short time, so a long
    // mid-sentence pause splits it.
    {
        std::deque<bool> script;
        const std::deque<bool> first = frames(5, true);
        script.insert(script.end(), first.begin(), first.end());
        const std::deque<bool> pause = frames(NativeVadProcessor::silenceTimeoutFramesForTest() + 1, false);
        script.insert(script.end(), pause.begin(), pause.end());
        const std::deque<bool> resumed = frames(5, true);
        script.insert(script.end(), resumed.begin(), resumed.end());
        const std::deque<bool> trailing = frames(80, false);
        script.insert(script.end(), trailing.begin(), trailing.end());

        const std::vector<Segment> segs = run(script);
        check(segs.size() == 2, "a pause longer than the tolerance splits the speech into two utterances");
    }

    // (6) `onErrorAfterClose` is the REAL compiled callback, not a stub: its late-callback guard and
    // its device clear were covered by nothing that executes, because the host target did not compile
    // OboeAudioCapture.cpp at all.
    //
    // 6a -- a REPLACED stream's late callback must not act on state that is no longer its own.
    {   OboeAudioCapture capture;
        auto* live = reinterpret_cast<oboe::AudioStream*>(0x1000);
        auto* replaced = reinterpret_cast<oboe::AudioStream*>(0x2000);
        capture.installStreamForTest(live, /*deviceId=*/42);
        check(capture.getRoutedDeviceId() == 42, "the live stream's device is observable");

        // The delayed callback from a stream that was already replaced.
        capture.onErrorAfterClose(replaced, oboe::Result::ErrorDisconnected);
        check(capture.getRoutedDeviceId() == 42,
              "a replaced stream's late callback must not clear the live observation");
        check(capture.isActive(), "a replaced stream's late callback must not stop the live capture");
    }

    // 6b -- the CURRENT stream's failure DOES clear it: the observation must not outlive its stream,
    // or a dead stream's routing reads as the live capture route.
    {   OboeAudioCapture capture;
        auto* live = reinterpret_cast<oboe::AudioStream*>(0x3000);
        capture.installStreamForTest(live, /*deviceId=*/43);
        check(capture.getRoutedDeviceId() == 43, "the live stream's device is observable");

        capture.onErrorAfterClose(live, oboe::Result::ErrorDisconnected);
        check(capture.getRoutedDeviceId() == oboe::kUnspecified,
              "the current stream's failure must clear the device observation");
        check(!capture.isActive(), "the current stream's failure must stop capture");
    }

    // (7) The capture-frame/time observation. It must report the producer's own counter as a position
    // even when no timestamp is available, and it must NOT invent a timestamp: an unavailable
    // observation has to stay unavailable, because a substituted value aligns confidently against the
    // wrong instant.
    {   OboeAudioCapture capture;
        OboeAudioCapture::CaptureClock idle = capture.captureClock();
        check(!idle.observable, "with no stream the timestamp is unavailable, not invented");
        check(idle.framePosition == 0, "and the position is the producer's own counter");
        check(idle.sampleRate == kSampleRate, "the clock carries the rate that converts position to time");

        // With a stream installed the counter still stands in: a test stream cannot report a timestamp,
        // so the observation must remain unavailable rather than reading through the placeholder.
        auto* live = reinterpret_cast<oboe::AudioStream*>(0x4000);
        capture.installStreamForTest(live, /*deviceId=*/7);

        // A stream that CANNOT report: the observation must stay unavailable rather than substitute
        // the counter for a timestamp.
        OboeAudioCapture::CaptureClock unavailable = capture.captureClock();
        check(!unavailable.observable,
              "a stream that cannot report keeps the observation unavailable");

        // A stream that CAN report: the observation is the stream's own frame/time pair, and the
        // conversion it implies must place a later sample correctly in time.
        capture.setStreamTimestampForTest(/*available=*/true, /*framePosition=*/48'000,
                                          /*timestampNs=*/2'000'000'000);
        OboeAudioCapture::CaptureClock observed = capture.captureClock();
        check(observed.observable, "a stream that reports gives an observable clock");
        check(observed.framePosition == 48'000, "the frame position is the stream's");
        check(observed.timestampNs == 2'000'000'000, "the timestamp is the stream's");
        // One second later is 16000 frames further on, so it must be 1e9 ns further in time. This is
        // the conversion the alignment depends on, checked as arithmetic rather than asserted.
        const int64_t oneSecondLaterFrames = observed.framePosition + observed.sampleRate;
        const int64_t laterNs = observed.timestampNs +
            ((oneSecondLaterFrames - observed.framePosition) * 1'000'000'000LL) / observed.sampleRate;
        check(laterNs == observed.timestampNs + 1'000'000'000LL,
              "a sample one second later maps to one second later on the shared clock");
        capture.clearStreamForTest();
    }

    // (8) READ-CURSOR BINDING (reviewer round 3): the segment's accounted end position must be the
    // ring's actual READ cursor at the chunk that completed the segment -- bound to what the
    // consumer has read, not to how much the producer has written. Driven through the REAL ring:
    // onAudioReady (the compiled producer callback) writes it, the real readRingBuffer consumes it.
    {
        OboeAudioCapture capture;
        auto* stream = reinterpret_cast<oboe::AudioStream*>(0x5000);
        capture.installStreamForTest(stream, /*deviceId=*/1);

        int16_t quiet[kFrame] = {0};
        std::vector<int16_t> loud(kFrame, 4000);
        auto push = [&](const int16_t* data) {
            return capture.onAudioReady(stream, const_cast<int16_t*>(data), kFrame);
        };
        // Pre-roll 3 quiet + 5 loud, written before the consumer starts.
        for (int i = 0; i < 3; i++) push(quiet);
        for (int i = 0; i < 5; i++) push(loud.data());
        NativeVadProcessor processor(&capture);
        check(processor.start(), "ring-path capture starts");
        bool closed = false;
        // Feed the silence frame by frame, polling for the close, so the consumer stays
        // behind the writer -- exactly the delivery lag the binding must be immune to. The script
        // must reach the silence timeout for the endpoint to close.
        for (int i = 0; i < 60 && !closed; i++) {
            push(quiet);
            if (processor.waitForEvent(5, &gen, nullptr) == 2) closed = true;
        }
        while (!closed) {
            const int e = processor.waitForEvent(30000, &gen, nullptr);
            if (e == 2) closed = true;
            else if (e != 1 && e != 3 && e != 4) break;  // 3/4: non-terminal early-wake events
        }
        check(closed, "the ring-path script produces a segment");
        if (closed) {
            const int64_t endPos = processor.getSpeechEndStreamPosition();
            std::printf("      ring-path: endPos=%lld writeCursor=%lld\n",
                (long long)endPos, (long long)capture.writeCursorForTest());
            // The anchor is a CHUNK position: the read cursor after a whole 1024-sample read.
            check(endPos % kFrame == 0, "the anchor is chunk-aligned (a read-cursor position)");
            check(endPos >= 8 * kFrame,
                "the anchor is at least the speech's own end (3 pre-roll + 5 speech frames)");
            check(endPos <= capture.writeCursorForTest(),
                "the anchor cannot exceed what the producer actually wrote");
            // DELAYED DELIVERY: advance the writer past the anchor; the recorded anchor is a
            // snapshot of the finalizing read and must not move.
            const int64_t anchorBefore = endPos;
            for (int i = 0; i < 4; i++) push(quiet);
            check(processor.getSpeechEndStreamPosition() == anchorBefore,
                "later producer progress does not move the recorded anchor");
        }
        processor.stop();
        capture.clearStreamForTest();
    }

    // (8b) READ CURSOR, NOT A PRODUCER-CURSOR SNAPSHOT (reviewer round 4): chunk-alignment, >=
    // speech-end and <= write-cursor bounds are also satisfied by a snapshot of the PRODUCER cursor
    // taken at finalization. To discriminate, the consumer is held SLOW (20 ms per read) while the
    // producer runs ahead: at finalization the write cursor is provably past the read cursor, so
    // the accounted end must be strictly BELOW the write cursor. A mutant that records the write
    // cursor at read time lands ON it and fails.
    {
        struct SlowCapture : OboeAudioCapture {
            std::atomic<int> readCount{0};
            int32_t readRingBuffer(int16_t* outData, int32_t maxSamples, int32_t timeoutMs) override {
                const int32_t read = OboeAudioCapture::readRingBuffer(outData, maxSamples, timeoutMs);
                readCount.fetch_add(1);
                std::this_thread::sleep_for(std::chrono::milliseconds(30));
                return read;
            }
        };
        SlowCapture capture;
        auto* stream = reinterpret_cast<oboe::AudioStream*>(0x5100);
        capture.installStreamForTest(stream, /*deviceId=*/1);
        // A real start() establishes the xrun baseline; these cases drive the drain directly, so the
        // precondition is set here. Without it continuity is unavailable by design -- an epoch with
        // no evidence is not "continuous".
        capture.sampleXrunContinuity();
        int16_t quiet[kFrame] = {0};
        std::vector<int16_t> loud(kFrame, 4000);

        // Pre-load a PARTIAL backlog (16 frames: 3 pre-roll + 5 speech + 8 trailing), then run the
        // consumer SLOW (30 ms per chunk) against a FASTER writer (25 ms per frame): the backlog
        // grows at +1 frame per 150 ms and peaks around 26 of the ring's 32 frames -- the producer
        // is provably ahead at finalization, with no overflow and no drop.
        for (int i = 0; i < 3; i++) capture.onAudioReady(stream, quiet, kFrame);
        for (int i = 0; i < 5; i++) capture.onAudioReady(stream, loud.data(), kFrame);
        for (int i = 0; i < 8; i++) capture.onAudioReady(stream, quiet, kFrame);
        check(capture.sampleAccountingContinuous(),
            "premise: the exact-capacity backlog did not drop anything");

        NativeVadProcessor processor(&capture);
        check(processor.start(), "slow-consumer capture starts");
        bool closed = false;
        // Let the consumer drain two chunks before feeding again: the first trailing write must
        // not land on a full ring (that would latch a drop, which is case 9's scenario, not this
        // one). With the 25 ms cadence the consumer then stays 15 ms behind per chunk -- provably
        // behind without overflowing.
        for (int i = 0; i < 500 && processor.getFramesConsumed() < 2; i++) {
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        check(processor.getFramesConsumed() >= 2, "premise: the slow consumer is draining the backlog");
        // The writer runs the FULL script before polling for the close. Per chunk the writer
        // (25 ms) outpaces the consumer (30 ms), so the backlog grows -- bounded below the ring's
        // 32-frame capacity -- and the producer is provably ahead at finalization.
        for (int i = 0; i < 60; i++) {
            capture.onAudioReady(stream, quiet, kFrame);
            check(capture.sampleAccountingContinuous(), "premise: no drop during the slow-consumer drain");
            std::this_thread::sleep_for(std::chrono::milliseconds(25));
        }
        while (!closed) {
            const int e = processor.waitForEvent(30000, &gen, nullptr);
            if (e == 2) { closed = true; }
            else if (e != 1 && e != 3 && e != 4) break;  // 3/4: trailing-silence/cutoff, non-terminal
        }
        check(closed, "the slow-consumer script produces a segment");
        if (closed) {
            const int64_t endPos = processor.getSpeechEndStreamPosition();
            const int64_t writeAtEvent = capture.writeCursorForTest();
            const int64_t consumedBound =
                static_cast<int64_t>(capture.readCount.load()) * kFrame;
            std::printf("      slow: endPos=%lld consumedBound=%lld writeCursor=%lld\n",
                (long long)endPos, (long long)consumedBound, (long long)writeAtEvent);
            check(endPos > 0, "the anchor is available (no drop latched in this scenario)");
            // PRODUCER PROVABLY AHEAD: the writer is well past everything the consumer has read.
            check(consumedBound < writeAtEvent,
                "premise: at finalization the write cursor is past every consumed chunk");
            // The anchor must come from CONSUMED chunks. A mutant that snapshots the producer's
            // write cursor lands far beyond consumedBound (the consumer is held ~10 ms per chunk
            // behind the writer) and fails here.
            check(endPos <= consumedBound,
                "the anchor is a consumed-chunk position, not a producer-cursor snapshot");
            check(endPos % kFrame == 0, "the anchor is chunk-aligned");
            check(processor.getSpeechEndStreamPosition() == endPos,
                "the recorded anchor stays stable after finalization");
        }
        // The consumer only halts after the assertions: stop() resets the snapshot, and reading
        // readCount/writeCursor for the controls above requires the values as of finalization
        // plus the already-terminated consumer's counters (stop() joins the loop first).
        processor.stop();
        capture.clearStreamForTest();
    }

    // (9) PARTIAL DROP -> UNAVAILABLE ANCHOR (reviewer round 3): when a write cannot fit, the ring
    // drops the remainder and the cursors' continuity with real stream positions is broken. Every
    // segment finalized after that must report the position as UNAVAILABLE (0), never a value that
    // only looks right. 8 frames fit; a 30-frame write drops 6 -> the flag must latch.
    {
        OboeAudioCapture capture;
        auto* stream = reinterpret_cast<oboe::AudioStream*>(0x6000);
        capture.installStreamForTest(stream, /*deviceId=*/1);
        capture.setXrunCountForTest(/*supported=*/true, /*count=*/0);
        // The baseline a real start() would have taken. Continuity now REQUIRES an established
        // baseline, so an epoch with no evidence is unavailable rather than assumed good.
        capture.sampleXrunContinuity();
        int16_t quiet[kFrame] = {0};
        std::vector<int16_t> loud(kFrame, 4000);
        auto push = [&](const int16_t* data, int32_t frames) {
            return capture.onAudioReady(stream, const_cast<int16_t*>(data), frames);
        };
        for (int i = 0; i < 3; i++) push(quiet, kFrame);
        for (int i = 0; i < 5; i++) push(loud.data(), kFrame);
        check(capture.sampleAccountingContinuous(),
            "premise: continuity holds before any drop");
        // 32768 - 8192 = 24576 samples free; a 30720-sample (30-frame) write must drop 6144.
        std::vector<int16_t> big(30 * kFrame, 0);
        push(big.data(), 30 * kFrame);
        check(capture.sampleAccountingContinuous() == false,
            "a partial write latches the continuity break");

        NativeVadProcessor processor(&capture);
        check(processor.start(), "the post-drop capture starts");
        bool closed = false;
        // The ring already holds 32 frames (8 + the 24 the partial write kept); feed enough
        // additional silence for the endpoint (the silence timeout) while polling for the close.
        for (int i = 0; i < 30 && !closed; i++) {
            push(quiet, kFrame);
            if (processor.waitForEvent(5, &gen, nullptr) == 2) closed = true;
        }
        while (!closed) {
            const int e = processor.waitForEvent(30000, &gen, nullptr);
            if (e == 2) closed = true;
            else if (e != 1 && e != 3 && e != 4) break;  // 3/4: non-terminal early-wake events
        }
        check(closed, "audio still forms a segment after a drop");
        if (closed) {
            std::printf("      post-drop endPos=%lld\n",
                (long long)processor.getSpeechEndStreamPosition());
            check(processor.getSpeechEndStreamPosition() == 0,
                "a segment finalized after a drop reports its position UNAVAILABLE, not wrong");
        }
        processor.stop();
        capture.clearStreamForTest();
    }

    // (10) FULL DROP latches the same way, and CLOSE/RESTART resets the epoch: cursors and
    // continuity restart together, matching the fresh stream's fresh timestamp epoch -- the
    // correspondence that lets a new session's positions mean its own stream again.
    {
        OboeAudioCapture capture;
        auto* stream = reinterpret_cast<oboe::AudioStream*>(0x7000);
        capture.installStreamForTest(stream, /*deviceId=*/1);
        capture.setXrunCountForTest(/*supported=*/true, /*count=*/0);
        capture.sampleXrunContinuity();
        std::vector<int16_t> loud(kFrame, 4000);
        for (int i = 0; i < 32; i++) {
            capture.onAudioReady(stream, loud.data(), kFrame);  // exactly fills the ring
        }
        check(!capture.sampleAccountingContinuous() == false,
            "a full ring without drops keeps continuity");
        capture.onAudioReady(stream, loud.data(), kFrame);  // nothing free: a full drop
        check(capture.sampleAccountingContinuous() == false,
            "a write with no free space latches the continuity break");
        check(capture.writeCursorForTest() == 32 * (int64_t)kFrame,
            "the write cursor still counts only what the ring actually accepted");

        capture.close();
        check(capture.writeCursorForTest() == 0 && capture.readCursorForTest() == 0,
            "close resets the position epoch to zero");
        // close() resets the position epoch AND voids the xrun baseline -- a closed capture has no
        // stream to measure. The next session's continuity begins when its own stream starts, which
        // is what installing one here represents.
        capture.installStreamForTest(stream, /*deviceId=*/1);
        capture.setXrunCountForTest(/*supported=*/true, /*count=*/0);
        capture.sampleXrunContinuity();
        check(capture.sampleAccountingContinuous(),
            "close restores continuity for the next session once its baseline is taken");

        // A FRESH capture (what a capture restart builds) starts its own epoch: position 0,
        // continuous -- so a new session's anchor means ITS stream, not the previous one.
        OboeAudioCapture fresh;
        fresh.installStreamForTest(stream, /*deviceId=*/1);
        fresh.setXrunCountForTest(/*supported=*/true, /*count=*/0);
        fresh.sampleXrunContinuity();
        check(fresh.sampleAccountingContinuous(), "a fresh capture is continuous once baselined");
        check(fresh.lastReadEndPosition() == 0, "a fresh capture's read position starts at zero");
    }

    // THE ENTIRE XRUN SECTION RUNS IN A CHILD PROCESS. Every case here calls start(), and a
    // regression that deadlocks start() would hang the harness before any in-process guard runs --
    // the guard for one call cannot protect the calls before it. Forking the section makes "did not
    // finish" an observable exit status, and a hung child is killed without the parent ever touching
    // objects the child was using.
    {
        std::fflush(stdout);
        pid_t child = fork();
        if (child == 0) {
        // (9) XRUN CONTINUITY: the ring flag only catches drops the
        // RING performed. An AAudio overrun discards input in the HAL before it ever reaches
        // RingBuffer::write, so the ring stays self-consistent -- cursors keep advancing, no drop is
        // recorded -- while they fall behind real stream positions. A ring-only continuity check calls
        // that epoch continuous and the anchor derived from it is confidently wrong. The xrun counter is
        // the evidence the ring cannot see.
        {
            OboeAudioCapture capture;
            auto* stream = reinterpret_cast<oboe::AudioStream*>(0x6100);
            capture.installStreamForTest(stream, /*deviceId=*/1);
            capture.setXrunCountForTest(/*supported=*/true, /*count=*/0);

            // An epoch whose xrun count never moves stays continuous. This is the COMPLEMENT case: if
            // the control only ever asserted "unavailable", a mutant that always reports unavailable
            // would pass it, and "conservative" would be indistinguishable from "broken".
            capture.sampleXrunContinuity();
            capture.sampleXrunContinuity();
            check(capture.sampleAccountingContinuous(),
                "a stable xrun count keeps the epoch continuous");

            // The count advances with NO ring drop: this is the case the ring flag cannot distinguish.
            // Audio is flowing and the ring wrote everything it was handed, so
            // ring.samplesDropped() is still false -- only the counter can reveal the discontinuity.
            int16_t quiet[kFrame] = {0};
            for (int i = 0; i < 3; i++) capture.onAudioReady(stream, quiet, kFrame);
            capture.setXrunCountForTest(/*supported=*/true, /*count=*/4);
            capture.sampleXrunContinuity();

            check(!capture.sampleAccountingContinuous(),
                "an xrun advance breaks continuity even though the ring dropped nothing");

            // LATCHED for the rest of the epoch: recovering the count to its baseline must not re-open
            // continuity. Samples already discarded left a permanent hole in the position sequence.
            capture.setXrunCountForTest(/*supported=*/true, /*count=*/0);
            capture.sampleXrunContinuity();
            check(!capture.sampleAccountingContinuous(),
                "continuity stays broken for the epoch once an xrun has been observed");

            // A RESTART is a NEW epoch: a fresh stream gets a fresh counter, so the previous epoch's
            // break must not carry over.
            capture.start();
            capture.setXrunCountForTest(/*supported=*/true, /*count=*/0);
            capture.sampleXrunContinuity();
            check(capture.sampleAccountingContinuous(),
                "a stream restart begins a new continuity epoch");
            capture.close();
        }

        // (9a2) THE QUERY-ERROR PATH, isolated. A stream that SUPPORTS the count but fails the query
        // must land in the same unavailable state as an unsupported one -- and critically must not stay
        // "continuous" because some other flag happened to be set. This is the case that discriminates
        // "unknown is unavailable" on its own, without the baseline flag masking the difference.
        {
            ScriptedStream stream;
            stream.xrunSupported.store(true);
            stream.failQuery.store(false);   // the baseline below must SUCCEED
            OboeAudioCapture capture;
            capture.installRealStreamForTest(&stream);
            // start() baselines while the query SUCCEEDS, so a valid baseline exists. Only then is the
            // failing query the single reason continuity cannot be claimed.
            capture.start();
            check(capture.sampleAccountingContinuous(), "premise: a successfully baselined epoch is continuous");

            // Now the query fails. There IS a baseline, so a mutant that keys only on the baseline or
            // treats an error as "unchanged" reports continuous here. The error means the evidence for
            // this epoch is unknown, and unknown is unavailable.
            stream.failQuery.store(true);
            capture.sampleXrunContinuity();
            check(!capture.sampleAccountingContinuous(),
                "a failing xrun query leaves timing unavailable despite a valid baseline");
            capture.close();
            stream.failQuery.store(false);
        }

        // (9b) UNKNOWN EVIDENCE IS NOT CONTINUITY. A backend that cannot report xruns, or a query that
        // errors, leaves continuity UNESTABLISHED. Reporting it as continuous is the same bug in a
        // different disguise: the anchor would be published with false confidence.
        {
            OboeAudioCapture capture;
            auto* stream = reinterpret_cast<oboe::AudioStream*>(0x6200);
            capture.installStreamForTest(stream, /*deviceId=*/1);
            capture.setXrunCountForTest(/*supported=*/false, /*count=*/0);
            capture.sampleXrunContinuity();
            check(!capture.sampleAccountingContinuous(),
                "an unsupported xrun count leaves timing unavailable, not continuous");
            capture.close();
        }

        // (9c) A STALE OLD-STREAM OBSERVATION must not judge the current epoch. After a restart the
        // previous stream's count belongs to a dead stream; sampling it would either invent a break or
        // erase a real one. The epoch guard is what makes the restart above meaningful rather than
        // lucky.
        {
            OboeAudioCapture capture;
            auto* stream = reinterpret_cast<oboe::AudioStream*>(0x6300);
            capture.installStreamForTest(stream, /*deviceId=*/1);
            capture.setXrunCountForTest(/*supported=*/true, /*count=*/2);
            capture.sampleXrunContinuity();
            check(capture.sampleAccountingContinuous(), "baseline taken at 2 is continuous");
            capture.setXrunCountForTest(/*supported=*/true, /*count=*/5);
            capture.sampleXrunContinuity();
            check(!capture.sampleAccountingContinuous(), "an advance from that baseline breaks it");
            capture.close();
        }



        // (10) THE REAL start() PATH. start() holds mStreamMutex for its
        // whole body and then baselines; the locking entry point would re-lock a non-recursive mutex and
        // hang every real start. Every earlier control used installStreamForTest(), which start()
        // short-circuits, so none of them reached that line.
        //
        // The deadlock is checked in a CHILD PROCESS. An in-process bounded wait was not enough: when the
        // wait expired, the hung thread still owned the mutex, so the very next call (sampleXrunContinuity
        // or close) blocked forever and a DETACHED thread went on referencing stack objects that were
        // being destroyed. A fork-and-join makes "start() did not return" an observable exit status, and
        // the parent then never touches the dead capture at all.
        {
            std::fflush(stdout);
            pid_t child = fork();
            if (child == 0) {
                // Child: run the real start() and exit by its outcome. Any later hang cannot reach the
                // parent's objects.
                ScriptedStream stream;
                OboeAudioCapture capture;
                capture.installRealStreamForTest(&stream);
                capture.start();
                _exit(0);
            }
            check(child > 0, "premise: the deadlock probe forked");
            if (child > 0) {
                int status = 0;
                const bool exited = waitForChild(child, /*timeoutMs=*/5000, &status);
                check(exited, "a real start() completes instead of deadlocking on its own stream lock");
                if (!exited) {
                    // The child is hung inside start(). Kill it and FAIL the run here rather than
                    // continuing: everything after this point would block on the same mutex.
                    kill(child, SIGKILL);
                    waitpid(child, &status, 0);
                    std::printf("%d CHECK(S) FAILED\n", ++gFailures);
                    std::fflush(stdout);
                    return 1;
                }
                check(WIFEXITED(status) && WEXITSTATUS(status) == 0, "the child's start() returned success");
            }
        }

        // (10a) AN XRUN DURING requestStart IS NOT ABSORBED. The count advances INSIDE requestStart, so a
        // baseline taken before start sees 0 and the later observation sees 3; a baseline taken after
        // start would read 3 and call the epoch continuous. This is what makes the pre-start ordering
        // observable rather than merely stated.
        {
            ScriptedStream stream;
            stream.xrunsDuringStart.store(3);
            OboeAudioCapture capture;
            capture.installRealStreamForTest(&stream);
            capture.start();
            check(stream.started.load(), "premise: the production path called requestStart()");
            capture.sampleXrunContinuity();
            check(!capture.sampleAccountingContinuous(),
                "an xrun recorded during requestStart is not absorbed by a late baseline");
            capture.close();
        }

        // (10b) A QUERY ERROR is not zero. The stream reports a count it cannot support; continuity must
        // stay unavailable rather than being read as a benign unchanged count.
        {
            ScriptedStream stream;
            stream.xrunSupported.store(false);
            OboeAudioCapture capture;
            capture.installRealStreamForTest(&stream);
            capture.start();
            capture.sampleXrunContinuity();
            check(!capture.sampleAccountingContinuous(),
                "a stream that cannot report xruns leaves timing unavailable");
            capture.close();
        }

        // (10c) RESTART OPENS A NEW EPOCH, and a STALE observation from the dead stream cannot judge it.
        // Break continuity on the first epoch, restart, then confirm the new epoch is continuous -- so
        // the previous epoch's evidence provably did not carry over.
        {
            ScriptedStream stream;
            OboeAudioCapture capture;
            capture.installRealStreamForTest(&stream);
            capture.start();
            stream.xruns.store(5);
            capture.sampleXrunContinuity();
            check(!capture.sampleAccountingContinuous(), "first epoch breaks on an xrun");

            capture.close();
            stream.xruns.store(0);
            capture.installRealStreamForTest(&stream);
            capture.start();
            capture.sampleXrunContinuity();
            check(capture.sampleAccountingContinuous(),
                "the restarted stream starts continuous despite the dead stream's count");
            capture.close();
        }

        // (11) AN XRUN DURING SEGMENT EXTRACTION. NativeVadProcessor revalidates the
        // xrun evidence AFTER collecting the segment and before publishing the anchor. A poll taken only
        // on the way in would miss an overrun during the extraction -- the exact window that displaces the
        // position -- and the anchor would be published as though continuous.
        //
        // The count advances on a read that falls INSIDE the segment's own delivery, driven through the real
        // processor loop. Removing the final sampleXrunContinuity() call makes this control fail, because
        // the epoch is then still marked continuous when the anchor is recorded.
        {
            // Counts reads and advances the xrun count at a chosen read: past the pre-roll, so the
            // segment is already open and being collected.
            struct ExtractionCapture : OboeAudioCapture {
                std::atomic<int> reads{0};
                int advanceAtRead = -1;
                int32_t readRingBuffer(int16_t* outData, int32_t maxSamples, int32_t timeoutMs) override {
                    const int32_t read = OboeAudioCapture::readRingBuffer(outData, maxSamples, timeoutMs);
                    if (read > 0 && advanceAtRead >= 0 && (int)reads.load() == advanceAtRead) {
                        // The HAL discarded input at this moment: only the counter knows.
                        setXrunCountForTest(/*supported=*/true, /*count=*/7);
                    }
                    if (read > 0) reads.fetch_add(1);
                    return read;
                }
            };

            ExtractionCapture capture;
            auto* stream = reinterpret_cast<oboe::AudioStream*>(0x9000);
            capture.installStreamForTest(stream, /*deviceId=*/1);
            capture.setXrunCountForTest(/*supported=*/true, /*count=*/0);
            capture.sampleXrunContinuity();          // the baseline a real start() takes

            int16_t quiet[kFrame] = {0};
            std::vector<int16_t> loud(kFrame, 4000);
            auto push = [&](const int16_t* data) {
                return capture.onAudioReady(stream, const_cast<int16_t*>(data), kFrame);
            };
            for (int i = 0; i < 3; i++) push(quiet);
            for (int i = 0; i < 5; i++) push(loud.data());

            // Advance on a read that lands after the segment has opened but before it is finalized.
            capture.advanceAtRead = 4;

            NativeVadProcessor processor(&capture);
            check(processor.start(), "extraction-capture starts");
            bool closed = false;
            for (int i = 0; i < 60 && !closed; i++) {
                push(quiet);
                const int e = processor.waitForEvent(5, &gen, nullptr);
                if (e == 2) closed = true;
            }
            while (!closed) {
                const int e = processor.waitForEvent(30000, &gen, nullptr);
                if (e == 2) closed = true;
                else if (e != 1 && e != 3 && e != 4) break;  // 3/4: non-terminal early-wake events
            }
            check(closed, "the extraction script produces a segment");
            if (closed) {
                check((int)capture.reads.load() > capture.advanceAtRead,
                    "premise: the xrun advance happened during extraction, not after it");
                check(processor.getSpeechEndStreamPosition() == 0,
                    "an xrun during extraction reports the anchor UNAVAILABLE rather than wrong");
            }
            processor.stop();
            capture.clearStreamForTest();
        }
            _exit(gFailures == 0 ? 0 : 1);
        }
        check(child > 0, "premise: the xrun controls forked");
        if (child > 0) {
            int status = 0;
            const bool finished = waitForChild(child, /*timeoutMs=*/20000, &status);
            if (!finished) {
                kill(child, SIGKILL);
                waitpid(child, &status, 0);
                std::printf("FAIL  the xrun controls did not finish (start() deadlocked)\n");
                std::printf("%d CHECK(S) FAILED\n", ++gFailures);
                std::fflush(stdout);
                return 1;
            }
            check(WIFEXITED(status) && WEXITSTATUS(status) == 0,
                "every xrun control passed in the isolated child");
        }
    }

    std::printf(gFailures == 0 ? "all checks passed\n" : "%d CHECK(S) FAILED\n", gFailures);
    return gFailures == 0 ? 0 : 1;
}
