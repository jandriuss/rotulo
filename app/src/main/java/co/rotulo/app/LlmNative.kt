package co.rotulo.app

/** Funciones nativas del modelo de lenguaje (llama.cpp), en la misma librería que la voz (rotulo_whisper). */
object LlmNative {
    @JvmStatic external fun nInit(path: String, nCtx: Int, threads: Int): Long
    @JvmStatic external fun nFree(h: Long)
    @JvmStatic external fun nCancel()
    @JvmStatic external fun nGenerate(h: Long, prompt: ByteArray, maxTokens: Int, temp: Float): ByteArray
}
