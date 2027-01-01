#!/usr/bin/env python3
"""Structural gates for the C display stack (D-series) and native shims (N-series).
Functional verification was done during implementation (per-fix harnesses, -Werror
compiles on two architectures); this pins the defect patterns so they cannot revert."""
import os, re, sys
REPO = os.environ.get("REPO", ".")
S = lambda *p: os.path.join(REPO, "app/src/main/assets/scripts", *p)
CPP = lambda *p: os.path.join(REPO, "app/src/main/cpp", *p)
failures = []
def need(cond, msg):
    if not cond: failures.append(msg)
def read(p): return open(p, encoding="utf-8", errors="replace").read()

wlp = read(S("entropic-wl-presentd.c"))
pres = read(S("entropic-presentd.c"))
x11 = read(S("entropic-x11-shell.c"))
egl = read(S("entropic-egl-present.c"))
shim = read(S("entropic-shm-shim.c"))
vk = read(S("entropic-vk-vram-layer.c"))
hwc = read(CPP("entropic_hwc.c"))

need("invalid_stride" in wlp, "D1: wl_shm invalid_stride protocol error missing")
need(re.search(r'create_buffer\(id', wlp) and "uint64_t" in wlp[re.search(r'create_buffer\(id', wlp).start():re.search(r'create_buffer\(id', wlp).start()+6000], "D1: 64-bit create_buffer validation missing")
need("src_cap" in wlp, "D1: consumer bounds-defense missing")
need("hwc_rx" in pres, "D16: presentd hwc_rx ring missing")
need(re.search(r'send_msg|flush_part|partial', hwc) and "EINTR" in hwc, "N6: hwc partial-send handling missing")
need("extra_words" in x11, "D10: x11-shell reply drain missing")
need("__atomic_load_n" in wlp or "__atomic_store_n" in wlp, "D5: wl-presentd atomics missing")
need("accept4" in wlp or "SOCK_CLOEXEC" in wlp, "D3: accept4 CLOEXEC missing")
need("XA_STRING" in pres and re.search(r'latin|transcode|unencodable|0x[0-9A-Fa-f]{2}', pres, re.I), "D19: XA_STRING Latin-1 transcoding missing")
need("drain_gl_error" in egl or len(re.findall(r'glGetError\s*\(', egl)) >= 3, "D22: glGetError drain missing")
pipe2_m = re.search(r'pipe2\s*\(([^)]*)\)', shim)
if pipe2_m and "O_NONBLOCK" in pipe2_m.group(1):
    need(re.search(r'~O_NONBLOCK', shim), "N1: read-end O_NONBLOCK not cleared")
else:
    need(pipe2_m is not None and "O_CLOEXEC" in pipe2_m.group(1), "N1: CLOEXEC pipe missing")
need("EINTR" in shim, "N1: EINTR retry missing")
need(re.search(r'\*\(void\s*\*\*\)', vk), "N8: Khronos dispatch key missing")
need(not os.path.exists(CPP("entropic_wl.c")) and not os.path.exists(os.path.join(REPO, "app/src/main/jniLibs/arm64-v8a/libentropic_wl.so")), "N4: dead wl lib still shipped")
need(not os.path.exists(os.path.join(REPO, "app/src/main/kotlin/com/entropic/linux/runtime/EntropicWlNative.kt")), "N4: EntropicWlNative.kt remains")
cmake = read(os.path.join(REPO, "native/CMakeLists.txt")); manifest = read(os.path.join(REPO, "native/JNI_MANIFEST.sha256"))
need("entropic_wl" not in cmake and "entropic_wl" not in manifest, "N4: wl target/manifest entries remain")
need("eventfd" in hwc and re.search(r'eventfd[^;]{0,120}(<\s*0|==\s*-1|fail|fallback|timed)', hwc, re.I | re.S) or hwc.count("eventfd") >= 3, "N15: eventfd return check missing")
bp = read(os.path.join(REPO, "native/build-presentd.sh")); bx = read(os.path.join(REPO, "native/build-x11-shell.sh"))
pm = re.search(r'MUSL_AARCH64_PREFIX:-([^"]*)', bp); xm = re.search(r'MUSL_AARCH64_PREFIX:-([^"]*)', bx)
need(pm and xm and pm.group(1) != xm.group(1), "N16: shared musl sysroot prefix")

# ---- Third-round (V-series) pins: each pins the exact defect shape fixed in
# rev 5 so a revert of any of them fails this gate. Functional coverage for
# V6 lives in test_v4l2_camflag_sizing.sh; V9/V13 in test_suse_deps_gates.sh.

# R1/V1: create_pool AND resize must both clamp to the fd's real size and
# fail CLOSED (remap only when fstat succeeded and the verified size is
# strictly larger than the current mapping).
need(re.search(r'fstat\(fd, &st\) == 0 && st\.st_size > 0', wlp),
     "R1: create_pool fstat fail-closed clamp missing")
need(re.search(r'fstat\(p->fd, &st\) == 0\s*&&\s*\(uint64_t\)st\.st_size > \(uint64_t\)p->size', wlp),
     "V1: resize fail-closed remap condition missing (fail-open SIGBUS hole)")
# V5: pool rejections post an immediate, specific wl_shm error.
need(wlp.count("wl_shm.error.invalid_fd") >= 3 and "pool table full" in wlp,
     "V5: create_pool rejection protocol errors missing")
# R2/V2: partial reads are stashed in wire order, never discarded. (W5: pin
# the REAL append form — the old alternation's dead branch admitted a
# regressed shape that dropped every stashed partial.)
need("read_all_poll" in x11 and "part_tail" in x11 and re.search(r'x->ev_len \+= part_tail_len;', x11),
     "V2: x11-shell partial-packet stash missing (event-stream misframing)")
# V3: protocol deadlines on the monotonic clock.
need("mono_ms" in x11 and "CLOCK_MONOTONIC" in x11,
     "V3: x11-shell monotonic deadline clock missing")
# V6: scratch capacity derived from the camflag snapshot, fill count
# authoritative for the eventfd slot.
need(re.search(r'camflag_snap \? \(nfds - cam_cnt\) : nfds', read(S("entropic-v4l2-shim.c")))
     and "const nfds_t filled = si;" in read(S("entropic-v4l2-shim.c")),
     "V6: v4l2 scratch sizing not derived from the camflag snapshot")
# V7: guest arenas unmapped (and published) under surf_mtx.
need(re.search(r'pthread_mutex_lock\(&ctx->surf_mtx\);\s*unmap_guest_arenas\(ctx\);\s*pthread_mutex_unlock\(&ctx->surf_mtx\);', hwc),
     "V7: worker-teardown arena unmap not under surf_mtx")
# V8: fd ownership re-verified each worker iteration.
need("sock_still_owned" in hwc and re.search(r'ctx->sock_fd == fd', hwc),
     "V8: stale-fd ownership re-check missing in hwc worker loop")
# POLLNVAL: the N6 close path must break the poll loop instead of spinning.
need("POLLNVAL" in hwc and re.search(r'pfds\[0\]\.revents & POLLNVAL', hwc),
     "N6/R-native: POLLNVAL break missing (worker hot-spin on closed fd)")

# ---- Fourth-round (W-series + R7) pins: rev-6 fixes. Functional coverage
# for the SIGBUS recovery lives in test_c_unit_fixes.sh
# (test_r7_sigbus_pool_recovery.c compiles the real TU).

# W1: nested x_query_wm_name defers while ev_buf holds a partial.
need("x_evbuf_has_partial" in x11 and re.search(r'if \(x_evbuf_has_partial\(x\)\) return false;', x11),
     "W1: x11-shell nested-query partial deferral missing")
# W2: every revents deterministically set on return (loop top + 2 timeout paths).
need(len(re.findall(r'for \(nfds_t i = 0; i < nfds; i\+\+\) fds\[i\]\.revents = 0;',
                    read(S("entropic-v4l2-shim.c")))) >= 3,
     "W2: v4l2 revents zeroing (poll contract) missing")
# W3+W7: all three unmap_guest_arenas sites under surf_mtx (head, teardown, destroy).
need(len(re.findall(r'pthread_mutex_lock\(&ctx->surf_mtx\);\s*unmap_guest_arenas\(ctx\);\s*pthread_mutex_unlock\(&ctx->surf_mtx\);',
                    hwc)) >= 3,
     "W3/W7: hwc arena-unmap lock coverage incomplete (need head+teardown+destroy)")
# W4: hostile-reply discard is loud, not silent.
need(re.search(r'exceeds the %zu-byte stash', x11),
     "W4: x11-shell hostile-reply discard diagnostic missing")
# W6: the blocking setup handshake is bounded by a socket timeout. (Anchor on
# the handshake's own timeval — the dbus paths already set SO_RCVTIMEO, so
# the socket option alone is not distinguishing.)
need(re.search(r'setsockopt\(fd, SOL_SOCKET, SO_RCVTIMEO, &r7_tv', x11),
     "W6: x11-shell handshake socket timeout missing")
# R7: registered-range SIGBUS recovery — handler + all three guard sites +
# all four registration call sites.
need("r7_sigbus_handler" in wlp and "siglongjmp" in wlp
     and wlp.count("sigsetjmp(g_r7_jmp[g_r7_depth], 1) == 0") >= 3,
     "R7: wl-presentd SIGBUS guard sites missing (need cursor+thumbnail+composite)")
need(re.search(r'r7_range_add\(m, sz, ci\);', wlp) and re.search(r'r7_range_add\(nm, want, ci\);', wlp)
     and re.search(r'r7_range_add\(dma_map, dma_len, ci\);', wlp),
     "R7: pool/dmabuf registration call sites missing")

if failures:
    for f in failures: print(f"DISPLAY/NATIVE-GATE-FAIL: {f}")
    sys.exit(1)
print("D/N structural gates OK: D1 D3 D5 D10 D16 D19 D22 N1 N4 N6 N8 N15 N16 + R1 V1 V2 V3 V5 V6 V7 V8 POLLNVAL + W1 W2 W3 W4 W6 W7 R7 pins present")
