<div align="center">

<h1><img src="assets/banner.svg" alt="ENTROPIC — .: disordering the order back into disordered order :. — ENTROPIC LINUX" width="880"></h1>

**A rootless, bare-metal ARM64 Linux execution handler for stock Android — 22 distros, direct Hardware Composer display, and zero-copy GPU conduits with no VNC, no root, and no emulation.**

![Platform](https://img.shields.io/badge/Platform-Android%2011%2B%20(API%2030--36)-191B1E?style=flat-square&labelColor=111214&color=474C54)
![Privilege](https://img.shields.io/badge/Privilege-100%25%20Rootless-191B1E?style=flat-square&labelColor=111214&color=7DA678)
![Stack](https://img.shields.io/badge/Stack-Kotlin%20%2B%20C%2FJNI%20%2B%20guest%20C-191B1E?style=flat-square&labelColor=111214&color=474C54)
![Build](https://img.shields.io/badge/Build-CodeAssist%20%7C%20Gradle-191B1E?style=flat-square&labelColor=111214&color=D4A14A)
![Release](https://img.shields.io/badge/Release-v1.0.0-191B1E?style=flat-square&labelColor=111214&color=474C54)
![Suite Role](https://img.shields.io/badge/Suite%20Role-Execution%20%26%20Conduits-191B1E?style=flat-square&labelColor=111214&color=E05A2B)

</div>

> Stock Android already runs an ARM64 Linux kernel on desktop-capable silicon. EntropicLinux acts as an unrooted desktop hypervisor handler: every guest distro gets its own isolated node, and every data stream (display, 3D, shared memory, audio, video, camera) gets a dedicated C/JNI hardware conduit. It refuses to rely on VNC tile streams, brittle shell wrappers, redundant CPU emulation, or hardcoded phone-model tables.

<img src="assets/rule.svg" alt="" width="880">

<a name="1-the-entropic-suite"></a>
<h2><img src="assets/sections/01.svg" alt="1. The Entropic Suite" width="880"></h2>

Modern smartphones ship with desktop-grade ARM64 silicon and a native Linux kernel, yet mobile software traps them behind stretched phone grids, remote-desktop lag, and vendor-locked casting silos. **Entropic Suite** is a trio of rootless, standalone-capable Android workstation components built to turn stock unrooted hardware into a modular Linux + Android desktop:

| Pillar | Role | Architecture Spine |
| :--- | :--- | :--- |
| **[EntropicLinux](https://github.com/chiefentropyofficer/EntropicLinux)** *(this repo)* | Bare-metal ARM64 Linux execution & hardware conduit handler | Multi-Hydrant nodes, direct HWC/Wayland & KGSL Turnip+Zink, 9-slot GPU ConduitCube |
| **[EntropicCast](https://github.com/chiefentropyofficer/EntropicCast)** | High-fidelity, low-latency wireless display sender | 8-slot algebraic ConduitCube v2, brand-blind media pipelines, open protocols only |
| **[EntropicUI](https://github.com/chiefentropyofficer/EntropicUI)** | Multi-distro + native Android desktop workspace shell | Real-time reactive sensing, pointer+keyboard with touch parity, zero-bloat modular grid |

> **EntropicLinux (this repo)** runs 100% standalone with zero hard dependency on the other two. Peer features appear only when the peer app is installed (see [§7](#7-suite-integration-contracts)).

<img src="assets/rule.svg" alt="" width="880">

<a name="2-background--purpose"></a>
<h2><img src="assets/sections/02.svg" alt="2. Background &amp; Purpose" width="880"></h2>

- **The Wall in Conventional Stacks:**
  - **VNC / RFB** serializes the desktop into compressed image tiles over loopback TCP — software encoding burns CPU and adds latency and dropped frames.
  - **Generic X11 wrappers** treat display, audio, GPU drivers, and process lifecycles as loosely coupled shell scripts, leaving apps exposed to seccomp `SIGSYS`, broken `DRI3` / `FBConfig` paths, glibc/Mesa ABI skew, and black GPU-rendered windows.
  - **System V shared memory** (`shmget` / `shmat`) is blocked by the Android kernel, so `MIT-SHM`, Qt, GTK, and Electron fall back to sockets or crash.
  - **Full emulators (QEMU / VM)** emulate virtual hardware on top of a kernel that is *already running natively* on the device.
- **The Entropic Stance:** Android already exposes a real Linux kernel with direct userspace access to the GPU node, shared-memory arenas, Hardware Composer overlays, hardware codecs, and low-latency audio. Instead of wrapping Linux behind remote-desktop protocols, EntropicLinux is a deterministic host handler that builds one single-purpose conduit per data stream while keeping each distribution isolated in its own execution plane.

| Dimension | Conventional VNC / Termux:X11 | Full Emulation (QEMU / VM) | **EntropicLinux** |
| :--- | :--- | :--- | :--- |
| **Execution** | Single flat chroot / manual scripts | Full virtualized MMU & devices | Native ARM64 via `uProot` / `PRoot`, one isolated node per distro |
| **Display** | VNC tile encoding or generic X11 bridge | Virtual framebuffer / virtio-gpu | Direct Android HWC (`ASurfaceControl` + `AHardwareBuffer`) + DPU hardware cursor plane |
| **3D** | Manual env overrides or `llvmpipe` | Software / nested paravirt | `/dev/kgsl-3d0` Turnip (Vulkan 1.4) + Zink (OpenGL 4.6) in isolated vaults, `libglvnd` EGL present proxy |
| **Hardware quirks** | Global downgrades / phone lists | N/A | ConduitCube adapter with live pixel-CRC verification + per-app Glovebox quarantine |
| **Multi-distro** | Manual start/stop; PID & socket collisions | Heavy RAM duplication | Multi-Hydrant Stop Valve: isolated display/SHM arenas, `SIGSTOP`/`SIGCONT` 0% CPU suspension |
| **IPC / toolkits** | `MIT-SHM` fails or trips seccomp | Full virtual kernel | SysV SHM → `/dev/shm` arena shim + rootless `bwrap` stand-in |
| **Media / peripherals** | PulseAudio TCP loops; no camera/HW video | Paravirtualized | AAudio 48 kHz FIFO, `MediaCodec` VA-API, CameraX → V4L2, host Wi-Fi/BT/clipboard bridges |

<img src="assets/rule.svg" alt="" width="880">

<a name="3-engineering-methodology"></a>
<h2><img src="assets/sections/03.svg" alt="3. Engineering Methodology" width="880"></h2>

EntropicLinux is where the Suite's central pattern originated: the **ConduitCube** ("Rubik's Cube"). Mobile GPUs differ sharply even within one vendor (Adreno 710/720/740/830 differ in GMEM tiling, UBWC compression, and DMA-BUF alignment), so hardcoded phone tables always lag new hardware. Instead of classifying a phone by name, the cube **measures** it and **assembles** an adapter from pre-engineered blocks across **9 orthogonal slots** (`CtorSlot`):

| # | Slot | # | Slot | # | Slot |
| :-: | :--- | :-: | :--- | :-: | :--- |
| 0 | `KMD` Kernel GPU bus | 3 | `GMEM` Tile binning / Glovebox | 6 | `WSI` Display presentation |
| 1 | `UMA` Memory & cache | 4 | `UBWC` Texture compression | 7 | `DSP` Hardware video |
| 2 | `ICD` Shader ICD | 5 | `GL` OpenGL translator | 8 | `AUD` Audio & stream pacer |

**Operational loop:**

1. **Probe** — measure silicon axes independently (kernel GPU interface, UMA headroom, Vulkan ICD, GMEM binning, UBWC behavior, Zink capability, WSI paths, DMA-BUF alignment, codecs, audio timing).
2. **Compose** — the compiler recursively evaluates constructor combinations per slot.
3. **Verify** — a **live rendered-pixel CRC probe** confirms real pixels reach the display surface; driver strings are never trusted.
4. **Quarantine** — quirks go into a bi-directional shared-memory **Glovebox** scoped to the affected process/lane, so acceleration is never globally downgraded.
5. **Persist** — the sealed Primary Adapter becomes the device's **Master Silicon Blueprint**; every other distro gets a clone with zero redundant probing (per-distro overrides stay available in the Advanced Workbench).
6. **Eliminate** — the post-adapter **Elimination Chamber** live-tests every GPU pipeline and display transport, hard-eliminating failures with their measured reason.

### How the GPU Cube Is Solved From the Device's Working Feature Set

Nothing is looked up by phone model. The solver (`ConduitCubeCompiler.solveAndBuild`) works on what the device **demonstrably does**:

1. **Measure → `SiliconVector`.** The probe records independent hardware facts: KGSL/Mali node, UMA headroom, Vulkan ICD availability, GMEM binning, UBWC behavior, Zink capability, WSI paths, DMA-BUF export and pitch alignment, codecs, audio timing.
2. **Every constructor declares a contract.** Each `CtorRecipe` (one per slot option, e.g. `ICD_TURNIP_KGSL`, `ICD_PANVK_MALI`) states what it `requires` from the vector and from upstream slots, what capability tokens it `provides`, what it `conflictsWith`, and which live `probeKernel` proves it.
3. **Depth-first solve across the 9 slots (`KMD → UMA → ICD → GMEM → UBWC → GL → WSI → DSP → AUD`).** At each slot, candidates are filtered by: not banned or already failed, `requires` satisfied by the vector plus tokens provided by earlier slots, and no conflict with anything already chosen.
4. **Each candidate is run, not trusted.** The partial assembly is merged into a guest environment and executed on-device by its probe kernel. A pass returns measured latency, the renderer string, and a rendered-pixel CRC. A fail is recorded with its exact reason and the constructor is eliminated.
5. **Backtrack on downstream failure.** If a later slot cannot be satisfied, the solver rotates the earlier choice (for example, a GMEM split whose later kernels fail falls back to a contained-sysmem variant).
6. **Quirks are quarantined, not fatal.** Recipes with scoped quirk flags pass as `quarantined` (Glovebox) so the rest of the pipeline stays hardware-accelerated.
7. **Score and seal.** The winning assignment gets a Potential-vs-Actual scorecard, is sealed as the Primary Adapter (with `.prev` rollback), saved as the Master Silicon Blueprint, and cloned to other distros.

Two devices with different silicon therefore solve to different slot assignments (Turnip+Zink on Adreno, PanVK on Mali, software fallback if nothing else verifies) from the same code.

<img src="assets/rule.svg" alt="" width="880">

<a name="4-architectural-walls"></a>
<h2><img src="assets/sections/04.svg" alt="4. Architectural Walls" width="880"></h2>

| Wall | Reason |
| :--- | :--- |
| **Rootless, public Android SDK (API 30–36, target 36), ARM64-v8a** | Runs on stock, unrooted hardware |
| **Dependency Floor** | Kotlin host app (AndroidX, Material, Coroutines, OkHttp per `app/module.toml`) + prebuilt C/JNI host engines + guest-side C compiled inside each rootfs |
| **On-Device Buildability** | CodeAssist (`app/module.toml`) and Gradle; all host native libs ship prebuilt in `jniLibs/arm64-v8a`, so **no NDK is needed to build the APK** |
| **Never mutate guest `/usr/lib`** | GPU stacks live in ABI-keyed, read-only `/opt/entropic/gpu` vaults; `musl` distros get isolated vaults |
| **Zero VNC, zero root** | Pixels go straight to Android HWC; no RFB, no `su`, no kernel modules |
| **No hardcoded device tables** | Capabilities are probed and verified, never assumed from model names |

<img src="assets/rule.svg" alt="" width="880">

<a name="5-system-architecture"></a>
<h2><img src="assets/sections/05.svg" alt="5. System Architecture" width="880"></h2>

```mermaid
%%{init: {'theme':'base','themeVariables':{'background':'#111214','primaryColor':'#191B1E','primaryBorderColor':'#474C54','primaryTextColor':'#ECEAE4','secondaryColor':'#0A0B0C','tertiaryColor':'#0A0B0C','lineColor':'#9E9C94','textColor':'#ECEAE4','clusterBkg':'#0A0B0C','clusterBorder':'#2A2D32','edgeLabelBackground':'#111214','fontFamily':'Liberation Mono, ui-monospace, monospace','noteBkgColor':'#191B1E','noteTextColor':'#ECEAE4'}}}%%
flowchart TB
    subgraph HOST["CONTROL PLANE — Android Host Execution Handler"]
        SUP["Session Supervisor and Multi-Hydrant Stop Valve"]
        PROBE["Silicon Probe and ConduitCube Compiler"]
        CHAMBER["Elimination Chamber and Self-Healing Forensics"]
        UI["Launchpad, Workstation Cockpit and Desktop HUD"]
    end

    subgraph PILLARS["HARDWARE CONDUITS — Zero-Copy C / JNI Pillars"]
        DISP["Display: X11 presentd / Wayland compositor<br/>memfd + SCM_RIGHTS + VSync credits to ASurfaceControl HWC + DPU cursor"]
        GPU["3D Silicon: /dev/kgsl-3d0 to /opt/entropic/gpu vault<br/>Turnip + Zink + libglvnd EGL proxy + UMA VRAM layer"]
        SHM["IPC and Sandbox: SysV SHM to /dev/shm shim + bwrap stand-in"]
        MEDIA["Media and I/O: AAudio, MediaCodec VA-API, CameraX V4L2, radio, clipboard"]
    end

    subgraph GUESTS["GUEST PLANES — Multi-Hydrant Linux Nodes"]
        N1["Hydrant: Devuan / Debian / Kali"]
        N2["Hydrant: Ubuntu 24.04 / Rolling (FatGUI)"]
        N3["Hydrant: Alpine / Arch / Void / Fedora / ..."]
    end

    HOST <--> PILLARS
    DISP <--> GUESTS
    GPU <--> GUESTS
    SHM <--> GUESTS
    MEDIA <--> GUESTS
```

### Core Subsystems

#### 5.1 Multi-Hydrant & Stop Valve
- **Problem:** one shared chroot means PID, socket, and X11-lock collisions between distros.
- **Mechanism:** each distro is a **Hydrant** with its own display slot, runtime socket root, `/dev/shm` arena, and synthetic `/proc`. Switching unplugs the outgoing display/audio conduits and `SIGSTOP`s its process tree (0% CPU, state kept in RAM); switching back sends `SIGCONT` and hot-attaches the compositor. Execution engine is probed per deploy: `uProot` first, `PRoot` fallback. Phantom-process daemons (GVFS, AT-SPI, portals, audio autospawners) are suppressed, and Android's real `settings_enable_monitor_phantom_procs` gate is read to lift the concurrency ceiling.
- **Invariant:** two running distros never share a lock, socket, or SHM segment.

#### 5.2 Direct HWC + Native Wayland + DPU Cursor
- **Problem:** VNC-style encode/copy pipelines cost CPU and frames.
- **Mechanism:** frames are submitted to Android HWC via `ASurfaceControl` / `AHardwareBuffer` at the panel's native rate. The pointer lives on its own hardware plane (`cursor_sc`), so mouse motion never redraws the desktop. `entropic-presentd` tracks XDamage regions and hands `memfd` descriptors over a Unix socket (`SCM_RIGHTS`) with VSync frame credits. `entropic-wl-presentd` is a pure-C Wayland compositor (`wl_compositor`, `wl_shm`, `zwp_linux_dmabuf_v1`, `xdg_wm_base`, `wl_seat`) feeding the same `libentropic_hwc` backend.
- **Invariant:** HWC-safe geometry (≤ 2560 px width, 8-pixel alignment, aspect preserved) with presets `720p`, `1080p`, `Cast 16:10`, and `Device Native`.

#### 5.3 KGSL Turnip + Zink Vaults, libglvnd Proxy & UMA VRAM Layer
- **Problem:** driver access, glibc/Mesa ABI contamination, and headless-X11 presentation.
- **Mechanism:** `/dev/kgsl-3d0` is bound into the guest so Turnip and Zink dispatch directly to Adreno. Driver stacks sit in read-only `/opt/entropic/gpu` vaults. A per-ABI `libEGL_entropic.so` `libglvnd` vendor proxy blits backbuffers to X11 windows via `MIT-SHM` with no global `LD_PRELOAD`. A `VK_LAYER_ENTROPIC_vram` Vulkan layer exposes policy-enforced VRAM budgets so LMKD never kills the container.
- **Invariant:** guest `/usr/lib` is never overwritten; shell chrome runs on stock distro libraries.

#### 5.4 ConduitCube, Elimination Chamber & Self-Healing Forensics
- **Problem:** per-device GPU/display quirks.
- **Mechanism:** `SiliconVector` → `ConduitCubeCompiler` → `EliminationChamber` → `ConduitAdapterStore` (see [§3](#3-engineering-methodology)). The chamber live-tests `Turnip+Zink`, `Freedreno`, `PanVK`, `Venus`, `VirGL`, `Software` and the display transports (`Wayland DMA-BUF`, `Wayland SHM`, `X11 Turnip/Zink HWC`, `Safe 2D HWC`, `Hardware WebView`). The forensics engine (`RenderForensicsRunner`) exercises ALSA, VA-API, SHM, EGL, the VRAM layer, vault `ldd` integrity, and Qt `xcb_egl` without needing any specific app installed, then self-remediates.
- **Invariant:** failed pipelines are greyed out in Settings with their exact measured failure reason.

#### 5.5 Rootless IPC, Media & Peripheral Conduits
- **SHM:** `libentropic_shm.so` redirects SysV SHM onto per-hydrant `/dev/shm` arenas.
- **Sandbox:** a POSIX `sh` `bwrap` stand-in keeps `gdk-pixbuf` / Glycin from crashing panels on rolling distros.
- **Audio:** 48 kHz S16_LE ALSA plug → Android **AAudio** FIFO; no PulseAudio daemon.
- **Video:** guest VA-API (`LIBVA_DRIVER_NAME=termuxva`) → Unix socket → Android `MediaCodec`.
- **Camera / clipboard / radio:** CameraX → `/dev/video0` V4L2 ring (`libentropic_v4l2.so`); bidirectional clipboard; `entropic-wifi` and `entropic-bt`.

#### 5.6 Plato's Cave Init Neutralization & ThinGUI / FatGUI
- **Problem:** distros assume they own PID 1; on Android, PID 1 is Android `init`.
- **Mechanism:** an init-family shadow adapter per distro (`systemd`, `sysvinit`, `openrc`, `runit`, `dinit`; `s6` ships dormant) keeps post-install hooks for all 8 package managers from hanging. **ThinGUI** is the minimal-RAM floor; **FatGUI** is the distro-authentic desktop (e.g. Ubuntu 24.04: left Dock, Yaru-Dark bar, Noble wallpapers). Switch in place from **Manage Distro** with `/home` preserved.

<img src="assets/rule.svg" alt="" width="880">

<a name="6-coverage--capabilities-matrix"></a>
<h2><img src="assets/sections/06.svg" alt="6. Coverage &amp; Capabilities Matrix" width="880"></h2>

**22 ARM64 distros · 8 package managers (`apt`, `apk`, `xbps`, `pacman`, `dnf`, `zypper`, `portage`, `nix`) · 5 active init families + dormant `s6` · `glibc` and `musl`.**

### Core Systems (12)

| Distribution | Init | Pkg | Libc | Default Desktop |
| :--- | :--- | :--- | :--- | :--- |
| **Devuan 6 Excalibur** | `sysvinit` | `apt` | `glibc` | XFCE4 |
| **Ubuntu 24.04 LTS Noble** | `systemd` | `apt` | `glibc` | MATE (Full Ubuntu FatGUI) |
| **Ubuntu Rolling** | `systemd` | `apt` | `glibc` | MATE (Full Ubuntu FatGUI) |
| **Debian 13 Trixie** | `systemd` | `apt` | `glibc` | LXQt + Openbox |
| **Debian Testing** | `systemd` | `apt` | `glibc` | LXQt + Openbox |
| **Kali Linux ARM64** | `systemd` | `apt` | `glibc` | XFCE4 |
| **Parrot OS ARM64** | `systemd` | `apt` | `glibc` | MATE |
| **Linux Mint / LMDE Cinnamon** | `systemd` | `apt` | `glibc` | XFCE4 / Cinnamon 2D |
| **elementary OS 8.1 Pantheon** | `systemd` | `apt` | `glibc` | XFCE4 / Wingpanel + Plank |
| **Arch Linux ARM** | `systemd` | `pacman` | `glibc` | XFCE4 |
| **Void Linux ARM64** | `runit` | `xbps` | `glibc` | XFCE4 |
| **Alpine Linux ARM64** | `openrc` | `apk` | `musl` | XFCE4 |

### Experimental Systems (10)

| Distribution | Init | Pkg | Libc | Default Desktop |
| :--- | :--- | :--- | :--- | :--- |
| **Pop!_OS / COSMIC ARM64** | `systemd` | `apt` | `glibc` | XFCE4 |
| **Chimera Linux ARM64** | `dinit` | `apk` | `musl` | XFCE4 |
| **Fedora 44 ARM64** | `systemd` | `dnf` | `glibc` | XFCE4 |
| **openSUSE Tumbleweed** | `systemd` | `zypper` | `glibc` | XFCE4 |
| **Rocky Linux 9 ARM64** | `systemd` | `dnf` | `glibc` | XFCE4 |
| **AlmaLinux 10 ARM64** | `systemd` | `dnf` | `glibc` | XFCE4 |
| **Oracle Linux 9 ARM64** | `systemd` | `dnf` | `glibc` | XFCE4 |
| **Void Linux (musl)** | `runit` | `xbps` | `musl` | XFCE4 |
| **Gentoo ARM64 (OpenRC)** | `openrc` | `portage` | `glibc` | XFCE4 (ARM64 binhost) |
| **NixOS 26.05 ARM64** | `systemd` | `nix` | `glibc` | XFCE4 |

### Hardware Focus

| Tier | Silicon | Path |
| :--- | :--- | :--- |
| **Primary (v1.0)** | Qualcomm Snapdragon / Adreno (stress-tested on Adreno 720; 6xx/7xx/8xx families) | `/dev/kgsl-3d0` + Turnip + Zink |
| **Modular slot** | ARM Mali (`PanVK`), Exynos, other 4 GB+ ARM64 SoCs | Same probe → blueprint → Elimination Chamber pipeline |

<img src="assets/rule.svg" alt="" width="880">

<a name="7-suite-integration-contracts"></a>
<h2><img src="assets/sections/07.svg" alt="7. Suite Integration Contracts" width="880"></h2>

**Standalone Mode.** EntropicLinux runs on any Android launcher. Without the peers, it renders no companion controls.

**Paired with EntropicUI** (`com.entropic.ui`) — implemented contracts:

| Surface | Contract |
| :--- | :--- |
| **Telemetry provider** | `content://com.entropic.linux.provider/distros` (also `distros/*`, `icons/*`), `DistroContentProvider` schema v1.0.0 — deployed distros, Hydrant running/suspended phase, GUI tier, adapter score, PID/RSS metrics, custom PNG icons via `openFile()`. Signature-gated by `com.entropic.linux.permission.CONTROL_SESSION`. |
| **Push channel** | `ContentObserver` / `notifyChange` on every state, alias, icon, or install delta |
| **Quick controls** | `DistroLaunchTrampolineActivity` (exported; authorizes verified callers) and the signature-gated `DistroControlTrampolineActivity`, driven by `EXTRA_UI_ACTION` ∈ `LAUNCH`, `SAFE_2D`, `SUSPEND`, `STOP`, `OPEN_CONSOLE`; callers must be `com.entropic.ui` with a matching signature, or carry the pinned launch token |
| **Launcher aliases** | `<activity-alias>` entries carrying `com.entropic.linux.DISTRO_ID` metadata for "Show in App Drawer" |
| **Return flow** | Systems Quick-Dropdown (`Systems (N Live) ▾`) and a 1-click **EntropicUI** return button (`EntropicUiCompanion`) keep Hydrants alive in the background |

**Paired with EntropicCast** (`com.entropic.cast`) — **viewport-level, no direct IPC** (`[Pre-wired]` by geometry only; neither app calls the other's code for this):
- EntropicLinux's display presets (`720p Fast`, `1080p Cast / Monitor`, `Cast 16:10 Workstation` at 1920×1200 @ 120 DPI, `Device Native`) size the HWC surface for a casting target.
- Because Linux pixels are composed on the Android display via HWC, EntropicCast's screen-capture lane (`MediaProjection`) projects them like any other Android content.
- Launching or stopping a cast is driven from EntropicCast itself, or from EntropicUI's top-bar Cast pill.

<img src="assets/rule.svg" alt="" width="880">

<a name="8-design-language-entropic--datum"></a>
<h2><img src="assets/sections/08.svg" alt="8. Design Language (ENTROPIC // DATUM)" width="880"></h2>

<img src="assets/datum-palette.svg" alt="ENTROPIC // DATUM palette" width="880">

- **Surfaces:** `#111214` ground · `#191B1E` plate · `#0A0B0C` well · `#22252A` hover · `#2A2D32` rule · `#474C54` active rule
- **Accents:** `#E05A2B` signal (`#24E05A2B` wash) · `#7DA678` proven · `#D4A14A` caution · `#C94A4A` stop
- **Ink:** `#ECEAE4` primary · `#9E9C94` secondary · `#63615A` muted

**In-repo implementation:** `res/values/colors.xml` (`datum_ground`, `datum_signal`, `datum_signal_wash`, `datum_proven`, …), `ui/datum/DatumTokens.kt`, and the generator pipeline in [`datum/`](datum/) (`datum-tokens.json` → `compile_datum.py` → generated C headers and bundled overlay asset).

<img src="assets/rule.svg" alt="" width="880">

<a name="9-repository-layout--building"></a>
<h2><img src="assets/sections/09.svg" alt="9. Repository Layout &amp; Building" width="880"></h2>

```text
EntropicLinux/
├── app/
│   ├── module.toml                 # CodeAssist build definition
│   └── src/main/
│       ├── kotlin/com/entropic/linux/
│       │   ├── conduit/            # SiliconVector, ConduitCubeCompiler, EliminationChamber, AdapterStore
│       │   ├── runtime/            # Supervisor, HWC/Wayland bridges, AAudio, MediaCodec VA, forensics, GPU vaults
│       │   ├── deploy/             # Rootfs extraction, DATUM overlay, launcher aliases, permission gate
│       │   ├── data/               # Distro catalog, registry resolver, prefs
│       │   ├── provider/           # DistroContentProvider
│       │   └── ui/                 # console, desktop HUD, landing/onboarding, trampolines, datum
│       ├── assets/scripts/         # Guest C conduits, session entry, FatGUI engine, init-adapters, 22 distro-hooks
│       ├── cpp/                    # entropic_hwc.c, entropic_wl.c
│       ├── jniLibs/arm64-v8a/      # Prebuilt: hwc, wl, proot, proot-loader, uproot, bsdtar, busybox
│       └── res/                    # Layouts, vector chrome, DATUM colors, distro emblems
├── datum/                          # DATUM tokens, fonts, compiler, generated headers and binaries
├── native/                         # Optional rebuild scripts for JNI libs and presentd binaries
└── updater/                        # On-device CodeAssist patch helper (java-lib)
```

### Build Contract
- **Package ID:** `com.entropic.linux` (`versionName 1.0.0`, `versionCode 100`)
- **SDK / ABI / Java:** `minSdk 30`, `compileSdk 36`, `targetSdk 36`, ARM64-v8a, Java 8, `nonTransitiveRClass = true`
- **Build Environment:** Android CodeAssist (`app/module.toml`) or Gradle. No NDK required for the APK; `native/` scripts are only for regenerating the prebuilt libraries.
- **Guest conduits:** `entropic-presentd`, `entropic-wl-presentd`, `entropic-egl-present`, `entropic-shm-shim`, `entropic-vk-vram-layer`, `entropic-v4l2-shim`, `entropic-render-probe`, and `entropic-cube-bench` compile inside each guest against its native `glibc` or `musl` headers on first launch, with checksum-tracked rebuilds.
- **Recommended Host Settings:** Android **Developer Options → Disable child process restrictions** lifts the default phantom-process cap for 3+ concurrent distros and heavy workloads.

<img src="assets/rule.svg" alt="" width="880">

<a name="10-deep-dive-docs--status"></a>
<h2><img src="assets/sections/10.svg" alt="10. Deep-Dive Docs &amp; Status" width="880"></h2>

- Guest and host contracts: [`app/src/main/assets/scripts/`](app/src/main/assets/scripts/) and [`native/JNI_MANIFEST.sha256`](native/JNI_MANIFEST.sha256) (checksums for prebuilt native libraries).
- DATUM source of truth: [`datum/datum-tokens.json`](datum/datum-tokens.json).
- Sibling repos: [EntropicCast](https://github.com/chiefentropyofficer/EntropicCast) · [EntropicUI](https://github.com/chiefentropyofficer/EntropicUI).

<div align="center">

**Desktop-class Linux on mobile silicon — zero VNC, zero root, zero compromise.**

</div>
