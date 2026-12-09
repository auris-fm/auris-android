// Host-only probe: the SpeechStarted event's onset stamp is the CAPTURE time of the frame
// that triggered the onset, on the host's monotonic clock — monotonic across events, close
// to "now" when the event is raised, and never the uninitialised garbage a broken stamp
// path would produce. This is the value the per-speech tail gate compares against the
// cloud sink's render time, so a stamp from the wrong clock domain (or an unset field)
// would misclassify fresh speech as a late tail or the reverse.
//
// WHAT IT PINS: raisedAtMs is positive, lies within a sane window around CLOCK_MONOTONIC
// "now" at raise, and does not go backwards between two utterances' events. With the
// capture-clock observation unavailable (the host fake exposes no Oboe stream), the stamp
// exercises the fallback path (ring-read time minus one frame), which must still land in
// the same monotonic domain.
//
// Run it with: src/test/cpp/run.sh
//
// Same shape as the other host targets: a fake capture scripts the audio; sileroVadPredict
// / sileroVadResetState are extern and defined here.

#include "NativeVadProcessor.h"
#include "OboeAudioCapture.h"

#include <chrono>
#include <cstdint>
#include <cstdio>
#include <atomic>
#include <deque>
#include <thread>
#include <vector>

float sileroVadPredict(const int16_t* samples, int32_t count) {
    (void)count;
    if (samples == nullptr || count <= 0) return 0.0f;
    int64_t sum = 0;
    for (int32_t i = 0; i < count; i++) {
        sum += static_cast<int64_t>(samples[i]) * samples[i];
    }
    const double rms = count > 0 ? __builtin_sqrt(static_cast<double>(sum) / count) : 0.0;
    return rms >= 200.0 ? 1.0f : 0.0f;
}

void sileroVadResetState() {}

namespace {

constexpr int32_t kFrame = 1024;  // NativeVadProcessor::kVadFrameSize

class FakeCapture : public OboeAudioCapture {
public:
    std::deque<int16_t> script;
    int served = 0;

    // The host fake has no baselined stream, so the base continuity check is false; present
    // as continuous so the stamp exercises the ring-backlog fallback the device path uses.
    bool sampleAccountingContinuous() const override { return true; }

    int32_t readRingBuffer(int16_t* outData, int32_t maxSamples, int32_t timeoutMs) override {
        (void)timeoutMs;
        if (maxSamples < kFrame || script.empty()) return 0;
        served++;
        const int16_t amplitude = script.front();
        script.pop_front();
        for (int32_t i = 0; i < kFrame; i++) outData[i] = amplitude;
        return kFrame;
    }
};

int64_t monotonicNowMs() {
    timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000 + ts.tv_nsec / 1000000;
}

int gFailures = 0;
void check(bool ok, const char* what) {
    std::printf("%s %s\n", ok ? "  ok  " : "FAIL  ", what);
    std::fflush(stdout);
    if (!ok) gFailures++;
}

void append(std::deque<int16_t>& script, int count, int16_t amplitude) {
    for (int i = 0; i < count; i++) script.push_back(amplitude);
}

}  // namespace

int main() {
    std::printf("native VAD: SpeechStarted onset stamp is monotonic and near the host monotonic clock\n");

    FakeCapture capture;
    NativeVadProcessor processor(&capture);
    int32_t generation = -1;
    int64_t raisedAtMs = -1;

    bool started = processor.start();
    check(started, "processor started");

    // First utterance: speech then silence to close the segment.
    append(capture.script, 6, 4000);
    append(capture.script, 12, 0);

    // The onset's stamp must exist, sit in the monotonic domain, and be within a couple of
    // seconds of "now" at the read: an uninitialised value, an epoch-wall conversion, or a
    // clock from another domain fails this long before a real misclassification could.
    int event = 0;
    int64_t firstOnsetMs = -1;
    for (int attempt = 0; attempt < 100 && event != 1; attempt++) {
        event = processor.waitForEvent(200, &generation, &raisedAtMs);
        if (event == 1) firstOnsetMs = raisedAtMs;
    }
    check(event == 1, "a SpeechStarted event was raised");
    check(firstOnsetMs > 0, "the onset stamp is set (not the timeout sentinel, not garbage)");
    const int64_t nowBefore = monotonicNowMs();
    check(firstOnsetMs < nowBefore, "the onset stamp is not ahead of the host monotonic clock");
    check(nowBefore - firstOnsetMs < 5'000, "the onset stamp is within 5s of now (same clock domain)");

    // Second utterance: a later onset must never stamp EARLIER than the first — the tail
    // gate's ordering rests on onset times moving forward.
    append(capture.script, 6, 5000);
    append(capture.script, 12, 0);
    int64_t secondOnsetMs = -1;
    event = 0;
    for (int attempt = 0; attempt < 100 && event != 1; attempt++) {
        event = processor.waitForEvent(200, &generation, &raisedAtMs);
        if (event == 1) secondOnsetMs = raisedAtMs;
    }
    check(event == 1, "a second SpeechStarted event was raised");
    check(secondOnsetMs >= firstOnsetMs, "onset stamps are monotonic across utterances");

    processor.stop();

    // OBSERVABLE-PATH RING DROP: the timestamp mapping is gated by the same continuity
    // check. A capture that EXPOSES a stream clock but has dropped samples would otherwise
    // map the diverged read cursor onto the stream's frame position and stamp an invented
    // early time — on the path most devices take.
    std::printf("native VAD: a ring drop stamps the observable path UNKNOWN too\n");
    class ObservableDiscontinuousCapture : public FakeCapture {
    public:
        bool sampleAccountingContinuous() const override { return false; }
        CaptureClock captureClock() const override {
            CaptureClock c;
            c.observable = true;
            c.timestampNs = static_cast<int64_t>(monotonicNowMs()) * 1'000'000LL;
            c.framePosition = 48;
            c.sampleRate = 16000;
            return c;
        }
    } observableDroppedCapture;
    NativeVadProcessor observableDroppedProcessor(&observableDroppedCapture);
    check(observableDroppedProcessor.start(), "the observable dropped-ring processor started");
    append(observableDroppedCapture.script, 6, 4000);
    append(observableDroppedCapture.script, 12, 0);
    event = 0;
    raisedAtMs = -1;
    for (int attempt = 0; attempt < 100 && event != 1; attempt++) {
        event = observableDroppedProcessor.waitForEvent(200, &generation, &raisedAtMs);
    }
    check(event == 1, "the observable-path SpeechStarted event was raised");
    check(raisedAtMs == 0, "the observable-path dropped-ring onset stamp is UNKNOWN (0), not a mapped stream time");
    observableDroppedProcessor.stop();

    // RING DROP: once sample accounting is discontinuous, the ring cursor and the stream
    // position have diverged and the backlog fallback would stamp an INVENTED time that can
    // only err early -- an early stamp makes speech after the failure's render look like the
    // interrupted turn's tail and silently discards it. The stamp must be the UNKNOWN
    // sentinel (0) instead: the engine maps it to a null onset and the sink submits, so a
    // genuine follow-up is never lost to a broken estimate.
    std::printf("native VAD: a ring drop stamps the onset UNKNOWN, not invented\n");
    class DiscontinuousCapture : public FakeCapture {
    public:
        bool sampleAccountingContinuous() const override { return false; }
    } droppedCapture;
    NativeVadProcessor droppedProcessor(&droppedCapture);
    check(droppedProcessor.start(), "the dropped-ring processor started");
    append(droppedCapture.script, 6, 4000);
    append(droppedCapture.script, 12, 0);
    event = 0;
    raisedAtMs = -1;
    for (int attempt = 0; attempt < 100 && event != 1; attempt++) {
        event = droppedProcessor.waitForEvent(200, &generation, &raisedAtMs);
    }
    check(event == 1, "the dropped-ring SpeechStarted event was raised");
    check(raisedAtMs == 0, "the dropped-ring onset stamp is UNKNOWN (0), not an invented early time");
    droppedProcessor.stop();

    std::printf(gFailures == 0 ? "PASS\n" : "FAIL (%d)\n", gFailures);
    return gFailures == 0 ? 0 : 1;
}
