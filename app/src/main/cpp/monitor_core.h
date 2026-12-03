// BabyAware audio core.
//
// Everything in this file is plain C++ with no Android dependency, so it can be
// compiled and tested on a normal computer (see the host test described in
// README.md). native-lib.cpp only connects it to the phone's microphone and
// earbuds through Oboe.
//
// Two threads touch this code:
//   - the microphone thread calls MonitorCore::onInput()
//   - the earbud (output) thread calls MonitorCore::onOutput()
// Settings arrive from the app's main thread. Anything shared between threads
// is a std::atomic, and neither audio thread ever allocates memory or locks.

#pragma once

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <vector>

namespace babyaware {

constexpr float kPi = 3.14159265358979323846f;

// ---------------------------------------------------------------------------
// Single-writer / single-reader mono ring buffer.
// The microphone thread writes, the output thread reads.
// ---------------------------------------------------------------------------
class RingBuffer {
public:
    // capacity must be a power of two.
    explicit RingBuffer(size_t capacity) : mBuffer(capacity, 0.0f), mMask(capacity - 1) {}

    size_t capacity() const { return mBuffer.size(); }

    void write(const float* data, size_t frames) {
        uint64_t w = mWrite.load(std::memory_order_relaxed);
        for (size_t i = 0; i < frames; ++i) {
            mBuffer[static_cast<size_t>(w + i) & mMask] = data[i];
        }
        mWrite.store(w + frames, std::memory_order_release);
    }

    // Frames waiting to be read (never more than the capacity).
    size_t available() const {
        const uint64_t w = mWrite.load(std::memory_order_acquire);
        const uint64_t r = mRead.load(std::memory_order_relaxed);
        const uint64_t diff = w - r;
        return diff > mBuffer.size() ? mBuffer.size() : static_cast<size_t>(diff);
    }

    // Reader: throw away old audio so that at most `keep` frames remain.
    void keepNewest(size_t keep) {
        const uint64_t w = mWrite.load(std::memory_order_acquire);
        const uint64_t r = mRead.load(std::memory_order_relaxed);
        if (w - r > keep) {
            mRead.store(w - keep, std::memory_order_relaxed);
        }
    }

    // Reader: copy up to `frames` frames into `out`. Returns how many were copied.
    size_t read(float* out, size_t frames) {
        const uint64_t w = mWrite.load(std::memory_order_acquire);
        uint64_t r = mRead.load(std::memory_order_relaxed);
        if (w - r > mBuffer.size()) {
            // The writer lapped us; jump forward to the oldest audio still valid.
            r = w - mBuffer.size();
        }
        const uint64_t waiting = w - r;
        const size_t n = waiting < frames ? static_cast<size_t>(waiting) : frames;
        for (size_t i = 0; i < n; ++i) {
            out[i] = mBuffer[static_cast<size_t>(r + i) & mMask];
        }
        mRead.store(r + n, std::memory_order_relaxed);
        return n;
    }

private:
    std::vector<float> mBuffer;
    const size_t mMask;
    std::atomic<uint64_t> mWrite{0};
    std::atomic<uint64_t> mRead{0};
};

// ---------------------------------------------------------------------------
// Sound detector.
//
// This is a "sound-activated" detector like the one inside a classic baby
// monitor, not an AI that recognises crying. It answers one question:
// "has the room become clearly louder than its usual background for more than
// half a second?"
//
//  1. A high-pass filter removes low rumble (traffic, washing machine).
//  2. Loudness is measured in 50 ms slices.
//  3. A slowly moving "noise floor" follows the room's normal background, so a
//     white-noise machine or a fan does not count as a sound.
//  4. A slice is "loud" when it is `margin` dB above that floor.
//  5. About half a second of loud slices starts an alert. A single bang or a
//     cough is too short to do that.
//  6. The alert ends after ten quiet seconds.
// ---------------------------------------------------------------------------
class SoundDetector {
public:
    static constexpr float kSliceMs = 50.0f;
    static constexpr float kTriggerMs = 500.0f;      // loud time needed to start an alert
    static constexpr float kScoreMaxMs = 1500.0f;
    static constexpr float kHoldMs = 10000.0f;       // quiet time needed to end an alert
    static constexpr float kAbsoluteMinDb = -58.0f;  // never trigger below this level
    static constexpr float kFloorRiseDbPerSec = 0.5f;
    static constexpr float kFloorRiseActiveDbPerSec = 0.1f;

    // 0.0 = only loud sounds trigger, 1.0 = quiet sounds trigger.
    void setSensitivity(float sensitivity01) {
        const float s = std::clamp(sensitivity01, 0.0f, 1.0f);
        mMarginDb.store(24.0f - 18.0f * s, std::memory_order_relaxed);  // 24 dB .. 6 dB
    }

    void setArmed(bool armed) { mArmed.store(armed, std::memory_order_relaxed); }

    bool active() const { return mActive.load(std::memory_order_relaxed); }
    float levelDb() const { return mLevelDb.load(std::memory_order_relaxed); }
    float floorDb() const { return mFloorDb.load(std::memory_order_relaxed); }
    uint32_t eventCount() const { return mEvents.load(std::memory_order_relaxed); }

    // Microphone thread only.
    void process(const float* samples, size_t frames, int32_t sampleRate) {
        if (sampleRate <= 0) return;
        if (sampleRate != mSampleRate) configure(sampleRate);

        for (size_t i = 0; i < frames; ++i) {
            // 2nd-order high-pass, transposed direct form II.
            const float x = samples[i];
            const float y = mB0 * x + mZ1;
            mZ1 = mB1 * x - mA1 * y + mZ2;
            mZ2 = mB2 * x - mA2 * y;

            mSumSquares += static_cast<double>(y) * static_cast<double>(y);
            if (++mSliceCount >= mSliceLength) {
                const double meanSquare = mSumSquares / static_cast<double>(mSliceLength);
                finishSlice(10.0f * std::log10(static_cast<float>(meanSquare) + 1.0e-10f));
                mSumSquares = 0.0;
                mSliceCount = 0;
            }
        }
    }

private:
    void configure(int32_t sampleRate) {
        mSampleRate = sampleRate;
        mSliceLength = std::max<int32_t>(1, static_cast<int32_t>(sampleRate * kSliceMs / 1000.0f));
        mSliceCount = 0;
        mSumSquares = 0.0;
        mZ1 = mZ2 = 0.0f;

        // Butterworth high-pass at 300 Hz (standard "audio EQ cookbook" formulas).
        const float w0 = 2.0f * kPi * 300.0f / static_cast<float>(sampleRate);
        const float cosW0 = std::cos(w0);
        const float alpha = std::sin(w0) / (2.0f * 0.70710678f);
        const float a0 = 1.0f + alpha;
        mB0 = ((1.0f + cosW0) / 2.0f) / a0;
        mB1 = (-(1.0f + cosW0)) / a0;
        mB2 = ((1.0f + cosW0) / 2.0f) / a0;
        mA1 = (-2.0f * cosW0) / a0;
        mA2 = (1.0f - alpha) / a0;
    }

    void finishSlice(float levelDb) {
        bool active = mActive.load(std::memory_order_relaxed);

        // Noise floor: drops quickly towards quiet, rises only slowly, so it
        // settles on the background level between sounds.
        if (!mFloorReady) {
            mFloor = levelDb;
            mFloorReady = true;
        } else if (levelDb < mFloor) {
            mFloor += (levelDb - mFloor) * 0.25f;
        } else {
            const float perSec = active ? kFloorRiseActiveDbPerSec : kFloorRiseDbPerSec;
            mFloor += std::min(levelDb - mFloor, perSec * kSliceMs / 1000.0f);
        }

        const float margin = mMarginDb.load(std::memory_order_relaxed);
        const bool loud = levelDb > mFloor + margin && levelDb > kAbsoluteMinDb;

        if (!mArmed.load(std::memory_order_relaxed)) {
            mScoreMs = 0.0f;
            mQuietMs = 0.0f;
            active = false;
        } else {
            mScoreMs += loud ? kSliceMs : -kSliceMs * 0.5f;
            mScoreMs = std::clamp(mScoreMs, 0.0f, kScoreMaxMs);

            if (!active && mScoreMs >= kTriggerMs) {
                active = true;
                mQuietMs = 0.0f;
                mEvents.fetch_add(1, std::memory_order_relaxed);
            }
            if (active) {
                mQuietMs = loud ? 0.0f : mQuietMs + kSliceMs;
                if (mQuietMs >= kHoldMs) {
                    active = false;
                    mScoreMs = 0.0f;
                }
            }
        }

        mActive.store(active, std::memory_order_relaxed);
        mLevelDb.store(levelDb, std::memory_order_relaxed);
        mFloorDb.store(mFloor, std::memory_order_relaxed);
    }

    // Shared with other threads.
    std::atomic<float> mMarginDb{13.2f};
    std::atomic<bool> mArmed{false};
    std::atomic<bool> mActive{false};
    std::atomic<float> mLevelDb{-100.0f};
    std::atomic<float> mFloorDb{-100.0f};
    std::atomic<uint32_t> mEvents{0};

    // Microphone thread only.
    int32_t mSampleRate = 0;
    int32_t mSliceLength = 2400;
    int32_t mSliceCount = 0;
    double mSumSquares = 0.0;
    float mB0 = 1.0f, mB1 = 0.0f, mB2 = 0.0f, mA1 = 0.0f, mA2 = 0.0f;
    float mZ1 = 0.0f, mZ2 = 0.0f;
    float mFloor = -100.0f;
    bool mFloorReady = false;
    float mScoreMs = 0.0f;
    float mQuietMs = 0.0f;
};

// ---------------------------------------------------------------------------
// Short chimes played straight into the earbuds.
// ---------------------------------------------------------------------------
class Chime {
public:
    enum Kind : int32_t {
        kNone = -1,
        kArmed = 0,       // one soft note: "monitoring has started"
        kAlert = 1,       // two rising notes: "sound in the nursery"
        kSessionEnd = 2,  // three falling notes: "monitoring has stopped"
        kLinkLost = 3,    // three low beeps: "lost the nursery microphone"
        kKindCount = 4
    };

    // Any thread.
    void trigger(int32_t kind) {
        if (kind >= 0 && kind < kKindCount) {
            mPending.store(kind, std::memory_order_relaxed);
        }
    }

    // Output thread only. Returns one sample in [-1, 1].
    float next(int32_t sampleRate) {
        const int32_t pending = mPending.exchange(kNone, std::memory_order_relaxed);
        if (pending != kNone) {
            mKind = pending;
            mNote = 0;
            mPosition = 0;
        }
        if (mKind == kNone || sampleRate <= 0) return 0.0f;

        const Pattern& pattern = patterns()[mKind];
        if (mNote >= pattern.count) {
            mKind = kNone;
            return 0.0f;
        }
        const Note& note = pattern.notes[mNote];
        const float sr = static_cast<float>(sampleRate);
        const int64_t soundFrames = static_cast<int64_t>(note.soundMs * sr / 1000.0f);
        const int64_t totalFrames = soundFrames + static_cast<int64_t>(note.gapMs * sr / 1000.0f);

        float sample = 0.0f;
        if (mPosition < soundFrames) {
            const float t = static_cast<float>(mPosition) / sr;
            const float attack = std::min(1.0f, t / 0.010f);                         // 10 ms fade-in
            const float remaining = static_cast<float>(soundFrames - mPosition) / sr;
            const float release = std::min(1.0f, remaining / 0.040f);                // 40 ms fade-out
            sample = std::sin(2.0f * kPi * note.frequencyHz * t) * attack * release;
        }
        if (++mPosition >= totalFrames) {
            mPosition = 0;
            ++mNote;
        }
        return sample;
    }

private:
    struct Note {
        float frequencyHz;
        float soundMs;
        float gapMs;
    };
    struct Pattern {
        Note notes[3];
        int32_t count;
    };
    static const Pattern* patterns() {
        static constexpr Pattern kPatterns[kKindCount] = {
            {{{660.0f, 160.0f, 0.0f}, {0.0f, 0.0f, 0.0f}, {0.0f, 0.0f, 0.0f}}, 1},
            {{{880.0f, 150.0f, 90.0f}, {1175.0f, 200.0f, 0.0f}, {0.0f, 0.0f, 0.0f}}, 2},
            {{{784.0f, 150.0f, 80.0f}, {659.0f, 150.0f, 80.0f}, {523.0f, 240.0f, 0.0f}}, 3},
            {{{440.0f, 220.0f, 160.0f}, {440.0f, 220.0f, 160.0f}, {440.0f, 220.0f, 0.0f}}, 3},
        };
        return kPatterns;
    }

    std::atomic<int32_t> mPending{kNone};
    int32_t mKind = kNone;
    int32_t mNote = 0;
    int64_t mPosition = 0;
};

// ---------------------------------------------------------------------------
// The whole monitor: microphone in, earbuds out.
// ---------------------------------------------------------------------------
class MonitorCore {
public:
    enum EarMode : int32_t { kBothEars = 0, kLeftEar = 1, kRightEar = 2 };

    MonitorCore() : mRing(32768), mScratch(kScratchFrames, 0.0f) {}

    // ---- settings (any thread) ----
    void setSensitivity(float sensitivity01) { mDetector.setSensitivity(sensitivity01); }
    void setGain(float gain) { mGain.store(std::clamp(gain, 0.0f, 16.0f), std::memory_order_relaxed); }
    void setEarMode(int32_t mode) { mEarMode.store(mode, std::memory_order_relaxed); }
    void setArmed(bool armed) { mDetector.setArmed(armed); }
    void setManualListen(bool on) { mManualListen.store(on, std::memory_order_relaxed); }
    void setOutputMuted(bool muted) { mMuted.store(muted, std::memory_order_relaxed); }
    void playChime(int32_t kind) { mChime.trigger(kind); }

    // ---- state (any thread) ----
    bool alertActive() const { return mDetector.active(); }
    float levelDb() const { return mDetector.levelDb(); }
    float floorDb() const { return mDetector.floorDb(); }

    // ---- microphone thread ----
    void onInput(const float* mono, size_t frames, int32_t sampleRate) {
        if (!mono || frames == 0) return;
        mRing.write(mono, frames);
        const bool wasActive = mDetector.active();
        mDetector.process(mono, frames, sampleRate);
        if (!wasActive && mDetector.active()) {
            mChime.trigger(Chime::kAlert);
        }
    }

    // ---- output thread ----
    // `stereo` holds frames * 2 samples (left, right, left, right, ...).
    void onOutput(float* stereo, size_t frames, int32_t sampleRate) {
        if (!stereo || frames == 0) return;
        const float sr = sampleRate > 0 ? static_cast<float>(sampleRate) : 48000.0f;
        const size_t targetDelay = static_cast<size_t>(sr * 0.06f);  // keep ~60 ms buffered
        const size_t maxDelay = static_cast<size_t>(sr * 0.25f);     // never lag more than 250 ms
        const float gateStep = 1.0f / (sr * 0.03f);                  // 30 ms fade in / out

        const bool live = mDetector.active() || mManualListen.load(std::memory_order_relaxed);
        const bool muted = mMuted.load(std::memory_order_relaxed);
        const float gain = mGain.load(std::memory_order_relaxed);
        const int32_t ear = mEarMode.load(std::memory_order_relaxed);
        const float leftOn = ear == kRightEar ? 0.0f : 1.0f;
        const float rightOn = ear == kLeftEar ? 0.0f : 1.0f;

        size_t done = 0;
        while (done < frames) {
            const size_t chunk = std::min(frames - done, kScratchFrames);

            const bool needMic = live || mGate > 0.0f;
            size_t got = 0;
            if (needMic) {
                if (mRing.available() > maxDelay) mRing.keepNewest(targetDelay);
                got = mRing.read(mScratch.data(), chunk);
            } else {
                // Idle: stay close to "now" so the nursery is heard without a
                // long delay the moment an alert starts.
                mRing.keepNewest(targetDelay);
            }
            for (size_t i = got; i < chunk; ++i) mScratch[i] = 0.0f;

            for (size_t i = 0; i < chunk; ++i) {
                if (live) {
                    mGate = std::min(1.0f, mGate + gateStep);
                } else {
                    mGate = std::max(0.0f, mGate - gateStep);
                }
                const float mic = std::tanh(mScratch[i] * gain) * mGate;   // tanh = soft limiter
                const float chime = mChime.next(sampleRate) * kChimeGain;

                float left = mic * leftOn + chime;
                float right = mic * rightOn + chime;
                if (muted) {
                    left = 0.0f;
                    right = 0.0f;
                }
                stereo[(done + i) * 2] = std::clamp(left, -1.0f, 1.0f);
                stereo[(done + i) * 2 + 1] = std::clamp(right, -1.0f, 1.0f);
            }
            done += chunk;
        }
    }

private:
    static constexpr size_t kScratchFrames = 4096;
    static constexpr float kChimeGain = 0.35f;

    RingBuffer mRing;
    std::vector<float> mScratch;  // sized once in the constructor, never resized
    SoundDetector mDetector;
    Chime mChime;

    std::atomic<float> mGain{3.0f};
    std::atomic<int32_t> mEarMode{kBothEars};
    std::atomic<bool> mManualListen{false};
    std::atomic<bool> mMuted{false};

    float mGate = 0.0f;  // output thread only
};

}  // namespace babyaware
