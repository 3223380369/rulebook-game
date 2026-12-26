package com.rulebook.game;

public class LlamaJni {
    static {
        System.loadLibrary("rulebook_llama");
    }

    public static native void nativeBackendInit();
    public static native long nativeLoad(String modelPath, int nCtx, int nThreads);
    public static native String nativeGenerate(long sessionPtr, String systemPrompt, String userPrompt, int maxTokens, float temperature);
    public static native void nativeCancel(long sessionPtr);
    public static native void nativeFree(long sessionPtr);
    public static native long[] nativeLastStats(long sessionPtr);
}
