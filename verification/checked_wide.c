#include "atto/checked_wide.h"
#include "wide_vectors.h"
#include "wide_emitted.h"

#ifdef HOST
#include <string.h>

// Use exact-size arrays so ASan can catch reads past the 128-bit boundary.
// Exercise a separate output, both alias directions, and identical operands.
static int check_buffers(const uint32_t *v, uint32_t *a, uint32_t *b, uint32_t *dest) {
    const unsigned n = v[0];
    const size_t bytes = n * sizeof(*a);
    uint32_t original[8];
    for (unsigned mode = 0; mode < 4; ++mode) {
        if (mode == 3 && memcmp(v+4, v+12, bytes)) continue;
        memcpy(a, v+4, bytes);
        memcpy(b, v+12, bytes);
        memset(dest, 0xa5, bytes);
        uint32_t *out = mode == 0 ? dest : mode == 2 ? b : a;
        memcpy(original, out, bytes);
        if (generated(out, a, mode == 3 ? a : b, n, v[1], v[2]) != v[3]) return 0;
        if (memcmp(out, v[3] ? original : v+20, bytes)) return 0;
        if (out != a && memcmp(a, v+4, bytes)) return 0;
        if (out != b && memcmp(b, v+12, bytes)) return 0;
    }
    return 1;
}
#endif

unsigned run(void) {
    // Generated (a+b)/b: success, early overflow, and late failure.
    uint32_t x[4] = {40}, y[4] = {2}, zero[4] = {0};
    uint32_t max[4] = {UINT32_MAX, UINT32_MAX, UINT32_MAX, 0x7fffffff};
    if (atto_wide_fn_20(x, x, y) != ATTO_WIDE_OK || x[0] != 21 || x[1] || x[2] || x[3]) return 1;
    if (atto_wide_fn_20(zero, x, zero) != ATTO_WIDE_ZERO_DIVISOR ||
        zero[0] || zero[1] || zero[2] || zero[3]) return 1;
    if (atto_wide_fn_20(0, x, y) != ATTO_WIDE_INVALID ||
        atto_wide_fn_20(x, 0, y) != ATTO_WIDE_INVALID ||
        atto_wide_fn_20(x, y, 0) != ATTO_WIDE_INVALID) return 1;
    if (atto_wide_fn_20(y, max, y) != ATTO_WIDE_OVERFLOW ||
        y[0] != 2 || y[1] || y[2] || y[3]) return 1;
    uint32_t tmp[8] = {0};
    if (atto_wide_checked(tmp,tmp,tmp,3,0,0) != ATTO_WIDE_INVALID ||
        atto_wide_checked(tmp,tmp,tmp,4,0,5) != ATTO_WIDE_INVALID ||
        atto_wide_checked(tmp,tmp,tmp,8,2,1) != ATTO_WIDE_INVALID) return 1;
#ifdef HOST
    uint32_t saved[8], a4[4], b4[4], d4[4], a8[8], b8[8], d8[8];
    memset(saved, 0xa5, sizeof saved);
    memcpy(tmp, saved, sizeof tmp);
    if (atto_wide_checked(NULL,tmp,tmp,4,0,0) != ATTO_WIDE_INVALID || memcmp(tmp, saved, sizeof tmp) ||
        atto_wide_checked(tmp,NULL,tmp,4,0,0) != ATTO_WIDE_INVALID || memcmp(tmp, saved, sizeof tmp) ||
        atto_wide_checked(tmp,tmp,NULL,4,0,0) != ATTO_WIDE_INVALID || memcmp(tmp, saved, sizeof tmp) ||
        atto_wide_checked(tmp,tmp,tmp,9,0,0) != ATTO_WIDE_INVALID || memcmp(tmp, saved, sizeof tmp) ||
        atto_wide_checked(tmp,tmp,tmp,4,2,0) != ATTO_WIDE_INVALID || memcmp(tmp, saved, sizeof tmp) ||
        atto_wide_checked(tmp,tmp,tmp,4,0,5) != ATTO_WIDE_INVALID ||
        memcmp(tmp, saved, sizeof tmp)) return 1;
#endif
    for (unsigned i=0; i<sizeof rows / sizeof *rows; ++i) {
        const uint32_t *v = rows[i];
        unsigned n = v[0];
        if (n != 4 && n != 8) return i+2;
#ifdef HOST
        if (!(n == 4 ? check_buffers(v,a4,b4,d4) : check_buffers(v,a8,b8,d8))) return i+2;
#endif
        for (unsigned j=0; j<8; ++j) tmp[j] = v[4+j];
        if (generated(tmp,tmp,v+12,n,v[1],v[2]) != v[3]) return i+2;
        for (unsigned j=0; j<8; ++j)
            if (tmp[j] != v[20+j]) return i+2;
    }
    return 0;
}
#ifdef HOST
#include <stdio.h>
int main(void) {
    unsigned failure = run();
    if (failure) fprintf(stderr,"failure %u\n",failure);
    return failure != 0;
}
#endif
