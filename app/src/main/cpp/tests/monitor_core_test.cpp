// Host-side test for monitor_core.h. It runs on a normal computer, not on a phone:
//
//   g++ -std=c++17 -O1 -g -fsanitize=address,undefined -I.. monitor_core_test.cpp -o core_test && ./core_test
//
// It feeds synthetic "nursery" audio through the detector and the mixer and
// checks the behaviour the app depends on.

#include "monitor_core.h"

#include <cstdio>
#include <cstdlib>
#include <random>
#include <vector>

using namespace babyaware;

static const int kRate = 48000;
static int gFailures = 0;

#define CHECK(cond, msg)                                              \
    do {                                                              \
        if (!(cond)) {                                                \
            std::printf("  FAIL: %s (line %d)\n", msg, __LINE__);     \
            ++gFailures;                                              \
        } else {                                                      \
            std::printf("  ok:   %s\n", msg);                         \
        }                                                             \
    } while (0)

static std::mt19937 gRng(42);

static float dbToAmp(float db) { return std::pow(10.0f, db / 20.0f); }

// White noise at roughly `db` dBFS RMS.
static std::vector<float> noise(float seconds, float db) {
    std::normal_distribution<float> dist(0.0f, dbToAmp(db));
    std::vector<float> v(static_cast<size_t>(seconds * kRate));
    for (auto& s : v) s = dist(gRng);
    return v;
}

// A crude "cry": a 450 Hz tone with harmonics, pulsing about once a second,
// on top of quiet room noise.
static std::vector<float> cry(float seconds, float db) {
    std::vector<float> v = noise(seconds, -66.0f);
    const float amp = dbToAmp(db) * 1.4f;
    for (size_t i = 0; i < v.size(); ++i) {
        const float t = static_cast<float>(i) / kRate;
        const float wail = 0.5f * (1.0f - std::cos(2.0f * kPi * 1.1f * t));  // 0..1 pulsing
        const float tone = std::sin(2.0f * kPi * 450.0f * t) + 0.5f * std::sin(2.0f * kPi * 900.0f * t) +
                           0.3f * std::sin(2.0f * kPi * 1350.0f * t);
        v[i] += amp * wail * tone * 0.55f;
    }
    return v;
}

// Push audio through the core the way the phone does: small microphone
// buffers and small output buffers, interleaved. Returns the peak output level
// and, optionally, the time at which the alert first became active.
struct RunResult {
    float peakLeft = 0.0f;
    float peakRight = 0.0f;
    float firstActiveSec = -1.0f;
    bool activeAtEnd = false;
};

static RunResult run(MonitorCore& core, const std::vector<float>& in) {
    RunResult r;
    const size_t inBlock = 192;    // 4 ms microphone buffers
    const size_t outBlock = 480;   // 10 ms output buffers (deliberately different)
    std::vector<float> out(outBlock * 2);
    size_t inPos = 0;
    size_t outFramesOwed = 0;
    while (inPos < in.size()) {
        const size_t n = std::min(inBlock, in.size() - inPos);
        core.onInput(in.data() + inPos, n, kRate);
        inPos += n;
        outFramesOwed += n;
        if (r.firstActiveSec < 0.0f && core.alertActive()) {
            r.firstActiveSec = static_cast<float>(inPos) / kRate;
        }
        while (outFramesOwed >= outBlock) {
            core.onOutput(out.data(), outBlock, kRate);
            outFramesOwed -= outBlock;
            for (size_t i = 0; i < outBlock; ++i) {
                r.peakLeft = std::max(r.peakLeft, std::fabs(out[i * 2]));
                r.peakRight = std::max(r.peakRight, std::fabs(out[i * 2 + 1]));
            }
        }
    }
    r.activeAtEnd = core.alertActive();
    return r;
}

static std::vector<float> concat(std::initializer_list<std::vector<float>> parts) {
    std::vector<float> v;
    for (const auto& p : parts) v.insert(v.end(), p.begin(), p.end());
    return v;
}

int main() {
    std::printf("1. Quiet room, armed: no alert, earbuds stay silent\n");
    {
        MonitorCore core;
        core.setSensitivity(0.6f);
        core.setArmed(true);
        RunResult r = run(core, noise(20.0f, -66.0f));
        CHECK(r.firstActiveSec < 0.0f, "no alert in a quiet room");
        CHECK(r.peakLeft == 0.0f && r.peakRight == 0.0f, "output is exactly silent while idle");
    }

    std::printf("2. Crying starts: alert within about a second, audio and chime reach the earbuds\n");
    {
        MonitorCore core;
        core.setSensitivity(0.6f);
        core.setArmed(true);
        run(core, noise(8.0f, -66.0f));
        RunResult r = run(core, cry(6.0f, -30.0f));
        CHECK(r.firstActiveSec > 0.3f && r.firstActiveSec < 1.6f, "alert starts 0.3-1.6 s after the cry begins");
        std::printf("        (alert after %.2f s)\n", r.firstActiveSec);
        CHECK(r.peakLeft > 0.05f && r.peakRight > 0.05f, "nursery audio is played in both ears");
        CHECK(r.peakLeft <= 1.0f && r.peakRight <= 1.0f, "output never exceeds full scale");

        std::printf("3. Crying stops: alert ends after the 10 s hold, not before\n");
        RunResult early = run(core, noise(8.0f, -66.0f));
        CHECK(early.activeAtEnd, "still active 8 s after the cry stopped");
        RunResult late = run(core, noise(4.0f, -66.0f));
        CHECK(!late.activeAtEnd, "inactive 12 s after the cry stopped");
        RunResult after = run(core, noise(2.0f, -66.0f));
        CHECK(after.peakLeft == 0.0f && after.peakRight == 0.0f, "earbuds are silent again afterwards");
    }

    std::printf("4. A short bang (120 ms) does not trigger\n");
    {
        MonitorCore core;
        core.setSensitivity(0.6f);
        core.setArmed(true);
        RunResult r = run(core, concat({noise(6.0f, -66.0f), noise(0.12f, -20.0f), noise(6.0f, -66.0f)}));
        CHECK(r.firstActiveSec < 0.0f, "no alert for a single bang");
    }

    std::printf("5. Steady white-noise machine does not trigger, a cry over it still does\n");
    {
        MonitorCore core;
        core.setSensitivity(0.6f);
        core.setArmed(true);
        RunResult steady = run(core, noise(40.0f, -42.0f));
        CHECK(steady.firstActiveSec < 0.0f, "no alert for steady white noise at -42 dB");
        std::vector<float> mix = noise(6.0f, -42.0f);
        std::vector<float> c = cry(6.0f, -16.0f);   // peaks about 20 dB above the white noise
        for (size_t i = 0; i < mix.size(); ++i) mix[i] += c[i];
        RunResult r = run(core, mix);
        CHECK(r.firstActiveSec > 0.0f && r.firstActiveSec < 2.0f, "cry above the white noise triggers");
    }

    std::printf("6. Not armed: nothing triggers, even with loud sound\n");
    {
        MonitorCore core;
        core.setSensitivity(1.0f);
        run(core, noise(3.0f, -66.0f));
        RunResult r = run(core, cry(5.0f, -20.0f));
        CHECK(r.firstActiveSec < 0.0f, "no alert while disarmed");
        CHECK(r.peakLeft == 0.0f, "no audio while disarmed");
    }

    std::printf("7. Ear selection, manual listen, mute\n");
    {
        MonitorCore core;
        core.setManualListen(true);
        core.setEarMode(MonitorCore::kLeftEar);
        RunResult l = run(core, cry(2.0f, -30.0f));
        CHECK(l.peakLeft > 0.05f && l.peakRight == 0.0f, "left-ear mode: sound only on the left");
        core.setEarMode(MonitorCore::kRightEar);
        run(core, cry(0.5f, -30.0f));
        RunResult rr = run(core, cry(2.0f, -30.0f));
        CHECK(rr.peakRight > 0.05f && rr.peakLeft == 0.0f, "right-ear mode: sound only on the right");
        core.setOutputMuted(true);
        core.playChime(Chime::kAlert);
        RunResult m = run(core, cry(2.0f, -30.0f));
        CHECK(m.peakLeft == 0.0f && m.peakRight == 0.0f, "muted (no earbuds): nothing is played, not even chimes");
    }

    std::printf("8. Chime alone, and a very large output buffer\n");
    {
        MonitorCore core;
        core.playChime(Chime::kArmed);
        std::vector<float> big(20000 * 2, 1.0f);   // bigger than the internal scratch buffer
        core.onOutput(big.data(), 20000, kRate);
        float peak = 0.0f;
        for (float s : big) peak = std::max(peak, std::fabs(s));
        CHECK(peak > 0.1f && peak < 0.5f, "armed chime is audible and not too loud");
        core.onOutput(big.data(), 20000, kRate);
        peak = 0.0f;
        for (float s : big) peak = std::max(peak, std::fabs(s));
        CHECK(peak == 0.0f, "chime ends and output returns to silence");
    }

    std::printf("8b. Link-lost beeps are audible and end\n");
    {
        MonitorCore core;
        core.playChime(Chime::kLinkLost);
        std::vector<float> big(48000 * 2, 0.0f);    // 1 s
        core.onOutput(big.data(), 48000, kRate);
        float peak = 0.0f;
        for (float s : big) peak = std::max(peak, std::fabs(s));
        CHECK(peak > 0.1f, "link-lost beeps are audible");
        std::vector<float> after(48000 * 2, 0.0f);
        core.onOutput(after.data(), 48000, kRate);
        peak = 0.0f;
        for (float s : after) peak = std::max(peak, std::fabs(s));
        CHECK(peak == 0.0f, "link-lost beeps end within about a second");
    }

    std::printf("8c. Narrow-band (8 kHz Bluetooth) microphone still detects crying\n");
    {
        // A Bluetooth headset microphone delivers 8 or 16 kHz audio. Simulate
        // the result: the cry with everything above 3.4 kHz removed is what the
        // cry() signal already is (450-1350 Hz), so run the detector at 8 kHz.
        MonitorCore core;
        core.setSensitivity(0.6f);
        core.setArmed(true);
        std::vector<float> quiet = noise(8.0f, -66.0f);
        std::vector<float> c = cry(6.0f, -30.0f);
        std::vector<float> q8, c8;
        for (size_t i = 0; i < quiet.size(); i += 6) q8.push_back(quiet[i]);
        for (size_t i = 0; i < c.size(); i += 6) c8.push_back(c[i]);
        float first = -1.0f;
        for (size_t i = 0; i < q8.size(); i += 80) core.onInput(q8.data() + i, std::min<size_t>(80, q8.size() - i), 8000);
        for (size_t i = 0; i < c8.size(); i += 80) {
            core.onInput(c8.data() + i, std::min<size_t>(80, c8.size() - i), 8000);
            if (first < 0.0f && core.alertActive()) first = static_cast<float>(i) / 8000.0f;
        }
        CHECK(first > 0.3f && first < 1.6f, "alert at 8 kHz within 0.3-1.6 s");
    }

    std::printf("9. Low sensitivity ignores a quiet sound that high sensitivity catches\n");
    {
        MonitorCore low, high;
        low.setSensitivity(0.0f);
        high.setSensitivity(1.0f);
        low.setArmed(true);
        high.setArmed(true);
        run(low, noise(8.0f, -66.0f));
        run(high, noise(8.0f, -66.0f));
        // Peaks about 16 dB above the background: inside the 6-24 dB range the
        // sensitivity slider covers.
        RunResult rl = run(low, cry(5.0f, -46.0f));
        RunResult rh = run(high, cry(5.0f, -46.0f));
        CHECK(rl.firstActiveSec < 0.0f, "sensitivity 0: a faint sound is ignored");
        CHECK(rh.firstActiveSec > 0.0f, "sensitivity 100: the same faint sound triggers");
    }

    std::printf("\n%s (%d failure%s)\n", gFailures == 0 ? "ALL TESTS PASSED" : "TESTS FAILED", gFailures,
                gFailures == 1 ? "" : "s");
    return gFailures == 0 ? 0 : 1;
}
