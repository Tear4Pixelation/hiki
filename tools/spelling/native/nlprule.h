/* The part of nlprule's C interface (ffi/src in the fork) which the apps use. Texts and paths are UTF-8. */
#ifndef HIKI_NLPRULE_H
#define HIKI_NLPRULE_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

typedef struct NlpruleChecker NlpruleChecker;

typedef struct {
    uint8_t *data;
    size_t length;
} NlpruleBuffer;

bool nlprule_store(const uint8_t *source, size_t source_length, uint32_t part, const uint8_t *destination, size_t destination_length);

NlpruleChecker *nlprule_load_stored(const uint8_t *tokenizer, size_t tokenizer_length, const uint8_t *rules, size_t rules_length,
                                    const uint8_t *language, size_t language_length);

void nlprule_unload(NlpruleChecker *checker);

NlpruleBuffer *nlprule_check(const NlpruleChecker *checker, const uint8_t *text, size_t length);

NlpruleBuffer *nlprule_detect(const uint8_t *text, size_t length, const uint8_t *candidates, size_t candidates_length);

void nlprule_buffer_free(NlpruleBuffer *buffer);

#endif
