package io.hiki.app.spelling

/** The functions of `libhiki_spelling.so` (tools/spelling/native/spelling_jni.c), for desktop and Android. Texts are UTF-8. */
internal object NativeSpelling {
    @JvmStatic
    external fun store(source: ByteArray, part: Int, destination: ByteArray): Boolean

    @JvmStatic
    external fun load(tokenizer: ByteArray, rules: ByteArray, language: ByteArray): Long

    @JvmStatic
    external fun unload(checker: Long)

    @JvmStatic
    external fun check(checker: Long, text: ByteArray): ByteArray?

    @JvmStatic
    external fun detect(text: ByteArray, candidates: ByteArray): ByteArray?
}

/** The library has to be loaded before. */
internal object JniSpellingLibrary : SpellingLibrary {
    override fun store(source: String, part: Int, destination: String): Boolean =
        NativeSpelling.store(source.encodeToByteArray(), part, destination.encodeToByteArray())

    override fun load(tokenizer: String, rules: String, code: String): Long =
        NativeSpelling.load(tokenizer.encodeToByteArray(), rules.encodeToByteArray(), code.encodeToByteArray())

    override fun unload(checker: Long) = NativeSpelling.unload(checker)

    // Half of an emoji becomes one "?", so the offsets stay right.
    override fun check(checker: Long, text: String): String? = NativeSpelling.check(checker, text.encodeToByteArray())?.decodeToString()

    override fun detect(text: String, candidates: String): String? =
        NativeSpelling.detect(text.encodeToByteArray(), candidates.encodeToByteArray())?.decodeToString()
}
