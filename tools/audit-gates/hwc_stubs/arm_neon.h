/* Minimal NEON stub for host x86_64 unit-test compilation of entropic_hwc.c.
 * Scalar C equivalents of exactly the intrinsics the production TU uses; the
 * unit tests never execute the blit paths, so these only need to compile and
 * stay semantically sane. Production builds use the real aarch64 <arm_neon.h>. */
#ifndef _STUB_ARM_NEON_H
#define _STUB_ARM_NEON_H

#include <stdint.h>

typedef struct { uint8_t  v[16]; } uint8x16_t;
typedef struct { uint32_t v[4];  } uint32x4_t;

static inline uint8x16_t vld1q_u8(const uint8_t *p) {
    uint8x16_t r;
    for (int i = 0; i < 16; i++) r.v[i] = p[i];
    return r;
}

static inline void vst1q_u8(uint8_t *p, uint8x16_t a) {
    for (int i = 0; i < 16; i++) p[i] = a.v[i];
}

static inline uint8x16_t vorrq_u8(uint8x16_t a, uint8x16_t b) {
    uint8x16_t r;
    for (int i = 0; i < 16; i++) r.v[i] = (uint8_t)(a.v[i] | b.v[i]);
    return r;
}

static inline uint8x16_t vqtbl1q_u8(uint8x16_t idx, uint8x16_t tbl) {
    uint8x16_t r;
    for (int i = 0; i < 16; i++) r.v[i] = (idx.v[i] < 16) ? tbl.v[idx.v[i]] : 0;
    return r;
}

static inline uint8x16_t vreinterpretq_u8_u32(uint32x4_t a) {
    uint8x16_t r;
    for (int i = 0; i < 4; i++) {
        r.v[i * 4 + 0] = (uint8_t)(a.v[i]);
        r.v[i * 4 + 1] = (uint8_t)(a.v[i] >> 8);
        r.v[i * 4 + 2] = (uint8_t)(a.v[i] >> 16);
        r.v[i * 4 + 3] = (uint8_t)(a.v[i] >> 24);
    }
    return r;
}

static inline uint32x4_t vdupq_n_u32(uint32_t x) {
    uint32x4_t r;
    for (int i = 0; i < 4; i++) r.v[i] = x;
    return r;
}

#endif /* _STUB_ARM_NEON_H */
