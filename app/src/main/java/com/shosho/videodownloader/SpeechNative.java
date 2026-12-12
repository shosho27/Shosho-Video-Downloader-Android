package com.shosho.videodownloader;
/** The Whisper speech engine (native/speech.cpp, built by Scripts/build_native.sh). */
final class SpeechNative {
    static { System.loadLibrary("vbwhisper"); }
    static native void reset();
    static native void cancel();
    static native int progress();
    /** Reads mono 16 kHz float PCM from audio; writes output.txt and output.srt. */
    static native void transcribe(String model, String audio, String output) throws java.io.IOException;
}
