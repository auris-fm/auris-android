package au.com.shiftyjelly.pocketcasts.voicecontrol.audio

import android.content.res.AssetManager

/**
 * Test-owned JNI binding for the NativeVad symbols in pocketcasts_voice_capture
 * (VadJni.cpp). The JNI lookup requires exactly this production class FQN.
 */
class NativeVad {
    private external fun nativeInit(assetManager: AssetManager): Boolean

    private external fun nativeIsSpeech(samples: ShortArray): Float

    fun init(assetManager: AssetManager): Boolean = nativeInit(assetManager)

    fun speechProbability(samples: ShortArray): Float = nativeIsSpeech(samples)

    companion object {
        init {
            System.loadLibrary("pocketcasts_voice_capture")
        }
    }
}
