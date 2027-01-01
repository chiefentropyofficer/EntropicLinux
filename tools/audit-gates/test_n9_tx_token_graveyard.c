/* N9 functional unit test: tx-complete token lifetime (graveyard contract).
 *
 * Compiles the UNMODIFIED production TU (app/src/main/cpp/entropic_hwc.c) on the
 * host with stub Android/Vulkan headers, under AddressSanitizer + UBSan, and
 * verifies the late-callback safety contract:
 *
 *  1. Two tokens submitted (linked into inflight_tx, each holding a cb_shared ref).
 *  2. The sweep retires the expired orphan to the graveyard WITHOUT freeing it
 *     (the rev-2 defect: the sweep freed after the 5 s grace, so a >5 s-late
 *     completion callback dereferenced freed memory at tok->shared before it
 *     could take the mutex — ASan aborts on exactly that in the mutated build).
 *  3. The late completion callback on the graveyarded token returns safely and
 *     leaves the token alive in the graveyard (nothing freed, refs unchanged).
 *  4. A normal callback still unlinks, frees its token and drops its ref.
 *  5. Teardown sequence (force-sweep + reap) frees the graveyard and restores
 *     the refcount so the final release frees the shared block. ASan's
 *     leak checker enforces the full cleanup.
 */
#include "entropic_hwc.c"

#include <assert.h>
#include <stdio.h>

static TxCompleteToken *make_token(HwcCallbackShared *s, uint64_t seq) {
    TxCompleteToken *tok = (TxCompleteToken *)calloc(1, sizeof(*tok));
    assert(tok != NULL);
    cb_shared_retain(s);
    tok->shared = s;
    tok->desktop_sc = NULL;
    tok->seq = seq;
    tok->prev_slot = -1;
    tok->valve_gen = s->valve_gen;
    tok->next = NULL;
    tok->orphan_deadline_ns = 0ull;
    pthread_mutex_lock(&s->mtx);
    tok->next = s->inflight_tx;
    s->inflight_tx = tok;
    pthread_mutex_unlock(&s->mtx);
    return tok;
}

static int refs_of(HwcCallbackShared *s) {
    return atomic_load_explicit(&s->refs, memory_order_relaxed);
}

int main(void) {
    HwcCallbackShared *s = (HwcCallbackShared *)calloc(1, sizeof(*s));
    assert(s != NULL);
    atomic_init(&s->refs, 1); /* the test's own reference (as the ctx holds) */
    atomic_init(&s->alive, true);
    s->ack_efd = -1;
    pthread_mutex_init(&s->mtx, NULL);
    for (uint32_t i = 0; i < DESKTOP_SLOTS; i++) s->release_fences[i] = -1;
    s->inflight_tx = NULL;
    s->graveyard_tx = NULL;
    atomic_init(&s->orphan_pending, false);

    /* 1. two in-flight tokens, each holding a cb_shared reference */
    TxCompleteToken *t1 = make_token(s, 1);
    TxCompleteToken *t2 = make_token(s, 2);
    assert(refs_of(s) == 3);

    /* t1's surface was destroyed: mark it orphaned with a deadline already past */
    pthread_mutex_lock(&s->mtx);
    t1->orphan_deadline_ns = 1ull;
    pthread_mutex_unlock(&s->mtx);

    /* 2. sweep retires t1 to the graveyard — WITHOUT freeing it */
    tx_token_sweep(s, 2ull);
    assert(s->graveyard_tx == t1);          /* retired, still allocated */
    assert(t1->next == NULL);
    assert(s->inflight_tx == t2);           /* live token untouched */
    assert(refs_of(s) == 3);                /* no reference dropped: token alive */

    /* 3. THE late completion callback (>grace after surface destruction):
     *    must return safely without freeing anything. Under the rev-2 code
     *    (sweep freed the token) this is the reported use-after-free — ASan
     *    aborts right here in a mutated build. */
    on_surface_tx_complete(t1, NULL);
    assert(s->graveyard_tx == t1);          /* token NOT freed by the callback */
    assert(s->inflight_tx == t2);
    assert(refs_of(s) == 3);

    /* 4. normal callback path: t2 unlinked, freed, its ref dropped */
    on_surface_tx_complete(t2, NULL);
    assert(s->inflight_tx == NULL);
    assert(s->graveyard_tx == t1);          /* graveyard unaffected */
    assert(refs_of(s) == 2);

    /* 5. teardown: force-sweep expires every remaining orphan... */
    tx_token_sweep(s, UINT64_MAX);
    assert(s->inflight_tx == NULL);
    assert(s->graveyard_tx == t1);
    /* ...then the reap frees the graveyard and drops its reference */
    tx_token_reap_graveyard(s);
    assert(s->graveyard_tx == NULL);
    assert(refs_of(s) == 1);
    /* final release of the caller's own reference frees the shared block
     * (ASan's exit-time leak check verifies everything was freed) */
    atomic_store_explicit(&s->alive, false, memory_order_release);
    cb_shared_release(s);

    printf("N9 OK: sweep retires orphans to the graveyard without freeing; late "
           "callback on a graveyarded token is safe (no UAF, no free, refs held); "
           "normal callback frees its own token; teardown reap frees the graveyard "
           "and restores the refcount\n");
    return 0;
}
