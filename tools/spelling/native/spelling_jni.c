/* The functions of io.hiki.app.spelling.NativeSpelling (app/src/jniSpelling), for desktop and Android. */
#include <jni.h>

#include "nlprule.h"

typedef struct {
    jbyte *data;
    jsize length;
} Bytes;

/* Copies the content of the array. data is null if there is no memory left, then an exception is pending. */
static Bytes acquire(JNIEnv *env, jbyteArray array) {
    Bytes bytes = {(*env)->GetByteArrayElements(env, array, NULL), (*env)->GetArrayLength(env, array)};
    return bytes;
}

static void release(JNIEnv *env, jbyteArray array, Bytes bytes) {
    if (bytes.data != NULL) (*env)->ReleaseByteArrayElements(env, array, bytes.data, JNI_ABORT);
}

/* The content of the buffer, which is freed. Null for null. */
static jbyteArray take(JNIEnv *env, NlpruleBuffer *buffer) {
    if (buffer == NULL) return NULL;
    jbyteArray array = NULL;
    if (buffer->length <= INT32_MAX) array = (*env)->NewByteArray(env, (jsize)buffer->length);
    if (array != NULL) (*env)->SetByteArrayRegion(env, array, 0, (jsize)buffer->length, (const jbyte *)buffer->data);
    nlprule_buffer_free(buffer);
    return array;
}

JNIEXPORT jboolean JNICALL Java_io_hiki_app_spelling_NativeSpelling_store(JNIEnv *env, jclass type, jbyteArray source, jint part,
                                                                          jbyteArray destination) {
    (void)type;
    Bytes source_bytes = acquire(env, source);
    Bytes destination_bytes = source_bytes.data == NULL ? source_bytes : acquire(env, destination);
    jboolean stored = JNI_FALSE;
    if (destination_bytes.data != NULL) {
        stored = nlprule_store((const uint8_t *)source_bytes.data, (size_t)source_bytes.length, (uint32_t)part,
                               (const uint8_t *)destination_bytes.data, (size_t)destination_bytes.length);
        release(env, destination, destination_bytes);
    }
    release(env, source, source_bytes);
    return stored;
}

JNIEXPORT jlong JNICALL Java_io_hiki_app_spelling_NativeSpelling_load(JNIEnv *env, jclass type, jbyteArray tokenizer, jbyteArray rules,
                                                                      jbyteArray language) {
    (void)type;
    jbyteArray arrays[3] = {tokenizer, rules, language};
    Bytes parts[3] = {{NULL, 0}, {NULL, 0}, {NULL, 0}};
    int acquired = 0;
    while (acquired < 3 && (parts[acquired] = acquire(env, arrays[acquired])).data != NULL) acquired++;
    NlpruleChecker *checker = NULL;
    if (acquired == 3) {
        checker = nlprule_load_stored((const uint8_t *)parts[0].data, (size_t)parts[0].length, (const uint8_t *)parts[1].data,
                                      (size_t)parts[1].length, (const uint8_t *)parts[2].data, (size_t)parts[2].length);
    }
    for (int i = 0; i < acquired; i++) release(env, arrays[i], parts[i]);
    return (jlong)(intptr_t)checker;
}

JNIEXPORT void JNICALL Java_io_hiki_app_spelling_NativeSpelling_unload(JNIEnv *env, jclass type, jlong checker) {
    (void)env;
    (void)type;
    nlprule_unload((NlpruleChecker *)(intptr_t)checker);
}

JNIEXPORT jbyteArray JNICALL Java_io_hiki_app_spelling_NativeSpelling_check(JNIEnv *env, jclass type, jlong checker, jbyteArray text) {
    (void)type;
    Bytes bytes = acquire(env, text);
    if (bytes.data == NULL) return NULL;
    NlpruleBuffer *found = nlprule_check((const NlpruleChecker *)(intptr_t)checker, (const uint8_t *)bytes.data, (size_t)bytes.length);
    release(env, text, bytes);
    return take(env, found);
}

JNIEXPORT jbyteArray JNICALL Java_io_hiki_app_spelling_NativeSpelling_detect(JNIEnv *env, jclass type, jbyteArray text,
                                                                             jbyteArray candidates) {
    (void)type;
    Bytes text_bytes = acquire(env, text);
    if (text_bytes.data == NULL) return NULL;
    Bytes candidates_bytes = acquire(env, candidates);
    NlpruleBuffer *code = NULL;
    if (candidates_bytes.data != NULL) {
        code = nlprule_detect((const uint8_t *)text_bytes.data, (size_t)text_bytes.length, (const uint8_t *)candidates_bytes.data,
                              (size_t)candidates_bytes.length);
        release(env, candidates, candidates_bytes);
    }
    release(env, text, text_bytes);
    return take(env, code);
}
