#pragma once

#include <stdint.h>

static inline int32_t android_atomic_inc(volatile int32_t *value) {
    return __atomic_fetch_add(value, 1, __ATOMIC_SEQ_CST);
}

static inline int32_t android_atomic_dec(volatile int32_t *value) {
    return __atomic_fetch_sub(value, 1, __ATOMIC_SEQ_CST);
}
