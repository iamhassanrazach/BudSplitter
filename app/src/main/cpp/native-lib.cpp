// Connects the BabyAware audio core (monitor_core.h) to the phone:
//   phone microphone -> MonitorCore -> earbuds
// using Google's Oboe audio library, and exposes it to Kotlin (AudioEngine.kt).

#include <jni.h>
#include <android/log.h>
#include <oboe/Oboe.h>

#include <atomic>
#include <memory>
#include <mutex>

#include "monitor_core.h"

#define LOG_TAG "BabyAwareNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int32_t kSampleRate = 48000;

// One core for the whole app process. It keeps its settings and its learned
// background-noise level even when the audio streams are restarted (which
// happens every time earbuds connect or disconnect).
babyaware::MonitorCore gCore;

// The three callback objects below are globals on purpose: Oboe may still be
// inside one of them on its own thread while the Kotlin side is already
// restarting the engine, so they must never be destroyed.

std::atomic<bool> gNeedsRestart{false};

class InputCallback : public oboe::AudioStreamDataCallback {
public:
    oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream, void* audioData,
                                          int32_t numFrames) override {
        if (audioData && numFrames > 0) {
            gCore.onInput(static_cast<const float*>(audioData), static_cast<size_t>(numFrames),
                          stream->getSampleRate());
        }
        return oboe::DataCallbackResult::Continue;
    }
};

class OutputCallback : public oboe::AudioStreamDataCallback {
public:
    oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream, void* audioData,
                                          int32_t numFrames) override {
        if (audioData && numFrames > 0) {
            gCore.onOutput(static_cast<float*>(audioData), static_cast<size_t>(numFrames),
                           stream->getSampleRate());
        }
        return oboe::DataCallbackResult::Continue;
    }
};

class ErrorCallback : public oboe::AudioStreamErrorCallback {
public:
    // Oboe calls this (on its own thread) after a stream died, typically because
    // earbuds connected or disconnected. We only raise a flag here; the Kotlin
    // service notices it and restarts the engine from the main thread.
    void onErrorAfterClose(oboe::AudioStream* /*stream*/, oboe::Result error) override {
        LOGI("Audio stream closed (%s), restart requested", oboe::convertToText(error));
        gNeedsRestart.store(true);
    }
};

InputCallback gInputCallback;
OutputCallback gOutputCallback;
ErrorCallback gErrorCallback;

// Owns the two audio streams (microphone and earbuds).
class Engine {
public:
    ~Engine() { stop(); }

    // micDeviceId / outDeviceId: 0 = let Android choose.
    // voiceCommunication: use the "phone call" microphone path. Needed when the
    // microphone is a Bluetooth headset, which Android only opens in call mode.
    bool start(int32_t micDeviceId, int32_t outDeviceId, bool voiceCommunication) {
        gNeedsRestart.store(false);

        // ---- microphone ----
        oboe::AudioStreamBuilder in;
        in.setDirection(oboe::Direction::Input)
                ->setPerformanceMode(oboe::PerformanceMode::None)
                ->setSharingMode(oboe::SharingMode::Shared)
                ->setFormat(oboe::AudioFormat::Float)
                ->setFormatConversionAllowed(true)
                ->setChannelCount(oboe::ChannelCount::Mono)
                ->setChannelConversionAllowed(true)
                ->setSampleRate(kSampleRate)
                ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
                // VoiceRecognition = the plainest microphone signal Android offers
                // (no automatic gain control fighting the loudness detector).
                ->setInputPreset(voiceCommunication ? oboe::InputPreset::VoiceCommunication
                                                    : oboe::InputPreset::VoiceRecognition)
                ->setDataCallback(&gInputCallback)
                ->setErrorCallback(&gErrorCallback);
        if (micDeviceId > 0) {
            // Force the microphone that is in the nursery: the phone's own one,
            // or the earbuds' one in "earbuds in the nursery" mode.
            in.setDeviceId(micDeviceId);
        }
        oboe::Result result = in.openStream(mInput);
        if (result != oboe::Result::OK) {
            LOGE("Could not open the microphone: %s", oboe::convertToText(result));
            stop();
            return false;
        }

        // ---- earbuds ----
        oboe::AudioStreamBuilder out;
        out.setDirection(oboe::Direction::Output)
                ->setPerformanceMode(oboe::PerformanceMode::None)
                ->setSharingMode(oboe::SharingMode::Shared)
                ->setFormat(oboe::AudioFormat::Float)
                ->setFormatConversionAllowed(true)
                ->setChannelCount(oboe::ChannelCount::Stereo)
                ->setChannelConversionAllowed(true)
                ->setSampleRate(kSampleRate)
                ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
                // Media = the same route and volume as music, so it plays in the
                // earbuds in normal stereo quality.
                ->setUsage(oboe::Usage::Media)
                ->setContentType(oboe::ContentType::Speech)
                ->setDataCallback(&gOutputCallback)
                ->setErrorCallback(&gErrorCallback);
        if (outDeviceId > 0) {
            // "Earbuds in the nursery" mode: play on the phone's speaker, never
            // on the earbuds that are lying next to the baby.
            out.setDeviceId(outDeviceId);
        }
        result = out.openStream(mOutput);
        if (result != oboe::Result::OK) {
            LOGE("Could not open the output: %s", oboe::convertToText(result));
            stop();
            return false;
        }

        result = mOutput->requestStart();
        if (result == oboe::Result::OK) {
            result = mInput->requestStart();
        }
        if (result != oboe::Result::OK) {
            LOGE("Could not start audio: %s", oboe::convertToText(result));
            stop();
            return false;
        }

        LOGI("Audio running: mic %d Hz / %d ch, output %d Hz / %d ch",
             mInput->getSampleRate(), mInput->getChannelCount(),
             mOutput->getSampleRate(), mOutput->getChannelCount());
        return true;
    }

    void stop() {
        if (mInput) {
            mInput->stop();
            mInput->close();
            mInput.reset();
        }
        if (mOutput) {
            mOutput->stop();
            mOutput->close();
            mOutput.reset();
        }
    }

private:
    std::shared_ptr<oboe::AudioStream> mInput;
    std::shared_ptr<oboe::AudioStream> mOutput;
};

std::mutex gEngineMutex;
std::unique_ptr<Engine> gEngine;

}  // namespace

// The names below must match the Kotlin object
// io.github.iamhassanrazach.babyaware.AudioEngine exactly.
#define JNI_FN(name) Java_io_github_iamhassanrazach_babyaware_AudioEngine_##name

extern "C" {

JNIEXPORT jboolean JNICALL JNI_FN(nativeStart)(JNIEnv*, jobject, jint micDeviceId, jint outDeviceId,
                                                jboolean voiceCommunication) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    gEngine.reset();
    auto engine = std::make_unique<Engine>();
    if (!engine->start(micDeviceId, outDeviceId, voiceCommunication == JNI_TRUE)) {
        return JNI_FALSE;
    }
    gEngine = std::move(engine);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL JNI_FN(nativeStop)(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    gEngine.reset();
}

JNIEXPORT jboolean JNICALL JNI_FN(nativeNeedsRestart)(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    return (gEngine && gNeedsRestart.load()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL JNI_FN(nativeSetSensitivity)(JNIEnv*, jobject, jfloat sensitivity01) {
    gCore.setSensitivity(sensitivity01);
}

JNIEXPORT void JNICALL JNI_FN(nativeSetGain)(JNIEnv*, jobject, jfloat gain) {
    gCore.setGain(gain);
}

JNIEXPORT void JNICALL JNI_FN(nativeSetEarMode)(JNIEnv*, jobject, jint mode) {
    gCore.setEarMode(mode);
}

JNIEXPORT void JNICALL JNI_FN(nativeSetArmed)(JNIEnv*, jobject, jboolean armed) {
    gCore.setArmed(armed == JNI_TRUE);
}

JNIEXPORT void JNICALL JNI_FN(nativeSetManualListen)(JNIEnv*, jobject, jboolean on) {
    gCore.setManualListen(on == JNI_TRUE);
}

JNIEXPORT void JNICALL JNI_FN(nativeSetOutputMuted)(JNIEnv*, jobject, jboolean muted) {
    gCore.setOutputMuted(muted == JNI_TRUE);
}

JNIEXPORT void JNICALL JNI_FN(nativePlayChime)(JNIEnv*, jobject, jint kind) {
    gCore.playChime(kind);
}

JNIEXPORT jboolean JNICALL JNI_FN(nativeIsAlertActive)(JNIEnv*, jobject) {
    return gCore.alertActive() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloat JNICALL JNI_FN(nativeLevelDb)(JNIEnv*, jobject) {
    return gCore.levelDb();
}

JNIEXPORT jfloat JNICALL JNI_FN(nativeFloorDb)(JNIEnv*, jobject) {
    return gCore.floorDb();
}

}  // extern "C"
