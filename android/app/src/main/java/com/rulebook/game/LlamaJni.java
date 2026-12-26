package com.rulebook.game;

public class LlamaJni {
    static {
        System.loadLibrary("rulebook_llama");
    }
    public static native void nativeBackendInit();
    public static native long nativeLoad(String modelPath, int nCtx, int nThreads);
    public static native String nativeGenerate(long sessionPtr, String prompt, int maxTokens, float temperature);
    public static native void nativeFree(long sessionPtr);
    public static native long[] nativeLastStats(long sessionPtr);
}
