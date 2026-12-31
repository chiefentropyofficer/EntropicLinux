<div align="center">

# ENTROPIC LINUX

### A Rootless Bare-Metal Hardware Conduit & Multi-Distro Execution Handler for Android ARM64

[![Version](https://img.shields.io/badge/Release-v1.0.0-22C55E?style=flat-square)](https://github.com/chiefentropyofficer/entropiclinux)
[![Platform](https://img.shields.io/badge/Platform-Android%2011%2B%20(API%2030--36)-00E5FF?style=flat-square&logo=android&logoColor=080C12)](https://developer.android.com)
[![Architecture](https://img.shields.io/badge/ABI-ARM64--v8a-10B981?style=flat-square)](https://github.com/chiefentropyofficer/entropiclinux)
[![Privilege](https://img.shields.io/badge/Privilege-100%25%20Rootless-F59E0B?style=flat-square)](https://github.com/chiefentropyofficer/entropiclinux)
[![GPU](https://img.shields.io/badge/Primary%20Silicon-Snapdragon%20Adreno%20KGSL%20%E2%80%A2%20Turnip%20%2B%20Zink-E95420?style=flat-square)](https://github.com/chiefentropyofficer/entropiclinux)
[![Distros](https://img.shields.io/badge/Linux%20Targets-18%20ARM64%20Distros-6366F1?style=flat-square)](#supported-linux-distributions)
[![Transport](https://img.shields.io/badge/Display-Direct%20HWC%20%2B%20Wayland%20(Zero%20VNC)-00E5FF?style=flat-square)](#2-direct-display-conduit-hardware-composer--zero-vnc-transport)

**EntropicLinux is not a terminal wrapper, not a VNC client, and not an emulator.**  
It is an unprivileged **userspace execution agent and hardware-conduit handler** that behaves like a lightweight desktop hypervisor—turning a stock, unrooted Android device into a 3D-accelerated, multi-distro Linux workstation engineered to run demanding native desktop workloads (such as Kdenlive, Qt6/OpenGL/Vulkan applications, and full native desktop environments) at hardware speed.

</div>

---

## Why EntropicLinux Exists

Every conventional Linux-on-Android stack breaks down at the exact same point: **too many translation wrappers sitting between Linux userspace and mobile silicon.**

- **VNC / RFB stacks** serialize desktops into compressed image tiles over loopback TCP sockets, burning CPU cycles on software encoding while introducing latency and frame drops.
- **Generic X11 app wrappers** treat display, audio, GPU drivers, and process lifecycles as loosely coupled shell scripts—leaving applications exposed to Android seccomp crashes (`SIGSYS`), broken `DRI3` / `FBConfig` paths, glibc/Mesa ABI skew, and black hardware-rendered windows.
- **Full CPU/VM emulators** waste RAM and compute emulating virtual hardware on top of an ARM64 Linux kernel that is *already running natively on the device*.

**EntropicLinux takes the opposite stance.**  
Android already runs a real Linux kernel directly on ARM64 silicon with direct userspace access to the GPU device node, high-speed memory arenas, Hardware Composer overlays, hardware video codecs, and low-latency audio pipelines. Instead of wrapping Linux behind remote-desktop protocols, EntropicLinux acts as a **deterministic host handler** that builds a dedicated, single-purpose **hardware conduit ("pillar")** for every independent data stream—display, pointer, 3D GPU, VRAM accounting, shared memory, audio, video decode/encode, camera, and host radio—while keeping every Linux distribution isolated inside its own clean execution plane.

| Capability | Conventional VNC / Termux:X11 Wrappers | Full Emulation (QEMU / VM) | **EntropicLinux Hypervisor Handler** |
| :--- | :--- | :--- | :--- |
| **Execution Overhead** | Single flat chroot / manual scripts | Full virtualized MMU & devices | Native ARM64 execution (`uProot` / `PRoot`) managed per isolated node |
| **Display Pipeline** | VNC tile encoding or generic X11 bridge | Virtual framebuffer / virtio-gpu | Direct **Android HWC (`ASurfaceControl` + `AHardwareBuffer`)** + dedicated DPU hardware cursor plane |
| **3D Acceleration** | Fragile manual env overrides or software `llvmpipe` | Software or nested paravirt | Direct **`/dev/kgsl-3d0` Turnip (Vulkan 1.4) + Zink (OpenGL 4.6)** via isolated driver vaults & `libglvnd` EGL present proxy |
| **Hardware Quirk Handling** | Global downgrades / hardcoded phone lists | N/A | **Reductionist Conduit Adapter ("Rubik's Cube")** with live pixel-CRC verification & per-app **Glovebox quarantine** |
| **Multi-Distro Concurrency** | Manual start/stop; PID & socket collisions | Heavy RAM duplication | **Multi-Hydrant Stop Valve**: isolated display/SHM arenas + `SIGSTOP`/`SIGCONT` 0% CPU background suspension |
| **IPC & Modern Toolkits** | `MIT-SHM` fails or triggers Android seccomp | Full virtual kernel | Rootless **SysV SHM → `/dev/shm` arena shim** + rootless `bwrap` passthrough for modern GTK4/Glycin loaders |
| **Media & Peripherals** | PulseAudio TCP loops; no camera/HW video | Paravirtualized | Direct **AAudio 48 kHz FIFO**, **MediaCodec VA-API**, **CameraX → `/dev/video0` V4L2**, and host Wi-Fi/BT/Clipboard bridges |

---

## System Architecture

EntropicLinux cleanly separates responsibilities into three planes—mirroring the architecture of a Type-2 workstation hypervisor without requiring kernel modules or root privileges:

```mermaid
flowchart TB
    subgraph HOST["CONTROL PLANE — Android Host Execution Handler"]
        SUP["Session Supervisor & Multi-Hydrant Stop Valve"]
        PROBE["Reductionist Silicon Probe & Conduit Cube Compiler"]
        CHAMBER["Post-Adapter Elimination Chamber & Self-Healing Forensics"]
        UI["Desktop-First Workstation Cockpit & Casting Viewport"]
    end

    subgraph PILLARS["HARDWARE CONDUITS — Dedicated Zero-Copy C / JNI Pillars"]
        DISP["Display Pillar\nX11 Presentd / Native Wayland Compositor\nmemfd + SCM_RIGHTS + VSync Credits -> ASurfaceControl HWC + DPU Cursor"]
        GPU["3D Silicon Pillar\n/dev/kgsl-3d0 Direct GPUOBJ -> Isolated /opt/entropic/gpu Vault\nTurnip + Zink + libglvnd EGL Present Proxy + UMA VRAM Budget Layer"]
        SHM["IPC & Sandbox Pillar\nRootless SysV SHM -> /dev/shm Arena Shim + POSIX bwrap Passthrough"]
        MEDIA["Media & I/O Pillars\nAAudio 48kHz PCM • MediaCodec VA-API • CameraX V4L2 • Radio/Clipboard"]
    end

    subgraph GUESTS["ISOLATED GUEST PLANES — Multi-Hydrant Linux Nodes"]
        N1["Hydrant :10/:11/:14 — Devuan / Debian / Kali\n(SysVinit / systemd shadow • glibc)"]
        N2["Hydrant :12/:15 — Ubuntu 24.04 / Rolling\n(Native FatGUI Desktop • MATE / Yaru)"]
        N3["Hydrant :19/:20 — Alpine / Arch (apk / pacman)\nHydrant :18/:24 — Void / Fedora (xbps / dnf)"]
    end

    HOST <--> PILLARS
    DISP <--> GUESTS
    GPU <--> GUESTS
    SHM <--> GUESTS
    MEDIA <--> GUESTS
```

---

## How It Works — Granular Mechanics

### 1. The Multi-Hydrant Execution Handler & Stop Valve

Rather than treating Android as a single shared chroot, EntropicLinux models every installed distribution as an independent guest node called a **Hydrant**:

- **Isolated Node Topology:** Each distribution receives its own deterministic display slot (`:10`, `:12`, `:14`, ...), dedicated runtime socket root, isolated `/dev/shm` arena, and private synthetic `/proc` state. Two running distributions never collide over X11 locks, D-Bus sockets, or shared memory segments.
- **Process-Tree Suspension (The Stop Valve):** Switching between installed Linux systems does not force you to shut down your work. The host handler unplugs the outgoing display/audio conduits and suspends the background Hydrant's process tree (`SIGSTOP`), dropping it to **0% CPU utilization** while preserving its live application state in memory. Switching back sends `SIGCONT` and hot-attaches the display compositor instantly.
- **Dual Execution Engines:** Every deployment automatically probes host kernel compatibility for `uProot` (low-overhead path interception) and transparently falls back to `PRoot` where required—never stranding a device on an incompatible syscall trap.
- **Android Phantom Process Defense:** Background daemons that cannot function meaningfully inside rootless Android (such as GVFS FUSE monitors, AT-SPI accessibility buses, portal daemons, and PulseAudio/PipeWire autospawners) are deterministically suppressed, keeping steady-state process counts compact across concurrent distros while dynamically reading Android's real `settings_enable_monitor_phantom_procs` gate to unlock 96+ concurrent processes when enabled.

---

### 2. Direct Display Conduit (Hardware Composer & Zero-VNC Transport)

Smooth desktop interaction and stutter-free video playback require eliminating unnecessary frame copies and synchronizing guest rendering with the physical screen's refresh cadence.

- **Hardware Composer Direct Submission:** Guest pixels are never JPEG/PNG encoded or streamed over VNC. The host display engine submits frames straight into Android's **Hardware Composer (HWC)** via `ASurfaceControl` and `AHardwareBuffer` transactions—bypassing Android's software view hierarchy and matching the physical display refresh rate (`60 Hz` / `90 Hz` / `120 Hz`).
- **Dedicated Hardware Cursor Plane (`cursor_sc`):** The pointer is composited on its own independent hardware overlay plane directly by the Display Processing Unit (DPU). Moving the mouse never forces a full desktop redraw or invalidates dirty regions.
- **Damage-Tracked Frame Credits & FD Passing:** On the X11 HWC lane, a lean native C presenter (`entropic-presentd`) tracks XDamage dirty regions directly inside the shared framebuffer arena and signals the Android HWC engine over a Unix domain socket with `memfd` / `SCM_RIGHTS` descriptor handoff and VSync frame-credit pacing—preventing producer-consumer frame pileups under load.
- **Native Wayland Stacking Compositor Lane:** EntropicLinux also bundles a pure-C, zero-dependency Wayland compositor (`entropic-wl-presentd`) speaking `wl_compositor`, `wl_shm`, `zwp_linux_dmabuf_v1`, `xdg_wm_base`, and `wl_seat`—bridging Wayland clients straight into the same unified `libentropic_hwc` Hardware Composer backend without spinning up an X server.
- **HWC-Safe Native Geometry Enforcement:** Mobile display controllers (such as Qualcomm single-SSPP MDSS/SDE pipelines) enforce strict hardware overlay width ceilings (`<= 2560px`) and alignment rules. EntropicLinux dynamically queries the device's physical panel mode, preserves exact aspect ratio within HWC-safe bounds, enforces 8-pixel alignment, sizes `/dev/shm` arenas accordingly, and provides instant casting presets (`720p`, `1080p`, `Cast 16:10`, and `Device Native`).

---

### 3. Direct 3D Silicon Acceleration & Isolated GPU Vaults

Running desktop OpenGL 4.6 and Vulkan 1.4 workloads (such as Kdenlive's Qt6/MLT OpenGL timeline and effects pipeline) inside an unrooted container requires solving three classic failures: driver access, ABI contamination, and window-system presentation.

- **Direct KGSL Silicon Passthrough:** On Qualcomm Snapdragon devices, EntropicLinux binds `/dev/kgsl-3d0` directly into the guest execution space, allowing Mesa's **Turnip** (open-source Adreno Vulkan 1.4 ICD) and **Zink** (OpenGL-on-Vulkan translation layer) to dispatch command buffers directly to the Adreno GPU without root.
- **Isolated `/opt/entropic/gpu` Driver Vaults:** EntropicLinux **never overwrites `/usr/lib`** inside your distribution. GPU driver stacks are staged inside ABI-keyed vaults mounted read-only at `/opt/entropic/gpu`. Desktop shell chrome (window managers and panels) can execute cleanly against the distro's stock libraries while user applications, terminals, and creative suites receive full hardware Turnip+Zink acceleration—preventing rolling-release glibc/Mesa skew from crashing the desktop. On `musl` distros (Alpine, Chimera), glibc GPU vaults are never installed (Tier 2 `gpu_vault_supported = false`), so native `musl` Mesa ICDs remain uncorrupted and users are never prompted to download a driver pack the deploy path would refuse.
- **The `libglvnd` EGL Presentation Proxy:** Headless X11 servers lack hardware `DRI3` buffer sharing, which causes standard Mesa/Zink builds to render valid GPU frames off-screen that never appear inside application windows (leading to blank or transparent OpenGL canvases). EntropicLinux compiles a native `libglvnd` EGL Vendor Proxy ICD (`libEGL_entropic.so`) per guest ABI that intercepts EGL swap calls and blits Turnip+Zink GPU backbuffers straight onto the X11 window via zero-copy `MIT-SHM`—with **zero `LD_PRELOAD` blast radius** on non-GL system processes.
- **UMA VRAM Budget & Pressure Layer:** Mobile SoCs share unified physical RAM between CPU and GPU. Unchecked OpenGL/Vulkan video editors can allocate until Android's Low Memory Killer Daemon (LMKD) terminates the entire container. EntropicLinux compiles a native Vulkan layer (`VK_LAYER_ENTROPIC_vram`) matching each distro's libc that exposes realistic, policy-enforced VRAM budgets to guest applications while keeping Android system headroom intact.

---

### 4. The Hardware Conduit Adapter ("Rubik's Cube" Architecture)

Mobile GPUs vary dramatically even within the same chipset vendor—an Adreno 710, Adreno 720, Adreno 740, and Adreno 830 do not share identical GMEM tiling, UBWC compression, or DMA-BUF alignment behavior. Hardcoding phone model tables is brittle and always falls behind new hardware.

EntropicLinux replaces device tables with a **reductionist, compositional adapter builder**:

1. **Silicon Component Probing:** Instead of classifying a phone by marketing name, the probe measures real hardware axes independently—kernel GPU interface (`KGSL` / `Mali`), UMA memory headroom, Vulkan ICD availability, on-chip GMEM tile binning, UBWC compression behavior, OpenGL/Zink capability, WSI presentation paths, DMA-BUF export alignment, hardware video codec availability, and audio timing.
2. **Compositional Constructor Assembly & Live Pixel Verification:** Like assembling faces of a Rubik's Cube from pre-engineered mechanical blocks, the compiler recursively evaluates candidate constructor combinations and validates them with a **live rendered-pixel CRC probe**—confirming that actual visible pixels emerge from the GPU backbuffer onto the display surface, not merely trusting driver string queries.
3. **Bi-Directional Glovebox Quarantine:** When a specific chipset exhibits a quirk (for example, an Adreno 720 `SYSMEM` or `UBWC` edge case triggered by a specific toolkit), EntropicLinux does **not** throw away hardware acceleration globally. Instead, quirk flags are placed inside a shared-memory **Glovebox quarantine** scoped to the affected process/lane—allowing bi-directional interaction while keeping the rest of the graphics stack running at full hardware speed.
4. **Master Silicon Blueprint (Build Once, Clone Everywhere):** Once the physical silicon is probed and a Primary Adapter is sealed with a verified capability score (actual vs. silicon potential), it is preserved as the device's **Master Silicon Blueprint**. Every other installed or future Linux distribution automatically receives a tailored clone of that blueprint with zero redundant probing—while still allowing per-distro overrides in the Advanced Workbench.

---

### 5. Elimination Chamber & Self-Healing Forensics

- **Post-Adapter Elimination Chamber:** Immediately after sealing the Hardware Conduit Adapter, EntropicLinux runs an on-device **Elimination Chamber** that live-tests each GPU pipeline (`Turnip+Zink`, `Freedreno`, `PanVK`, `Venus`, `VirGL`, `Software`) and each Display Transport (`Wayland DMA-BUF`, `Wayland SHM`, `X11 Turnip/Zink HWC`, `Safe 2D HWC`, `Hardware WebView`). Any transport or pipeline that fails real on-device validation is **hard-eliminated and greyed out in Settings with its exact measured failure reason**, automatically stepping active configurations onto the highest-ranked verified survivor.
- **Kdenlive-Agnostic Self-Healing Forensics:** Tucked inside Settings and targetable at any installed distribution, the forensics engine synthetically exercises every subsystem required by demanding desktop creative apps—ALSA 48 kHz conduit, VA-API bridge, `libentropic_shm.so`, `libEGL_entropic.so`, `libVkLayer_entropic_vram.so`, GPU vault `ldd` ABI integrity, Qt6/Qt5 `xcb_egl` integration, and multi-mode windowed Desktop-GL / GLES / GLX pixel readback—**without requiring Kdenlive or any specific app to be installed**. When a fault is detected, it executes closed-loop remediation automatically (recompiling shims, repairing configs, rebuilding and sealing the adapter + Glovebox, and refreshing the Elimination Chamber).

---

### 6. Dedicated IPC, Media & Peripheral Conduits

Every non-graphics stream has its own isolated, rootless pillar:

- **Rootless SysV SHM Conduit (`libentropic_shm.so`):** Android's kernel blocks traditional System V shared memory syscalls (`shmget`/`shmat`), causing X11 `MIT-SHM`, Qt, GTK, and Electron apps to either crawl over TCP/socket fallbacks or crash under seccomp `SIGSYS`. EntropicLinux redirects SysV SHM operations cleanly onto per-hydrant `/dev/shm` memory-mapped arenas.
- **Rootless Bubblewrap Passthrough:** Modern rolling distributions (Ubuntu 26.04+, Debian Forky, Kali) rely on `gdk-pixbuf` / `Glycin` spawning `bwrap` with user namespaces to decode PNG/SVG icons—which fails inside unprivileged Android kernels and crashes desktop panels on their first icon load. EntropicLinux installs a lightweight POSIX `sh` `bwrap` stand-in that honors environment/working-directory/FD contracts while cleanly negotiating un-sandboxed fallback.
- **Hardware Audio Conduit:** Direct 48 kHz S16_LE stereo ALSA plug routing into an Android **AAudio** FIFO sink—zero PulseAudio daemon bloat, zero network audio jitter.
- **Hardware Video Codec Bridge:** Guest VA-API requests (`LIBVA_DRIVER_NAME=termuxva`) route over Unix domain socket directly to Android's native **`MediaCodec`** hardware decoders and encoders.
- **Camera, Clipboard & Radio Bridges:** Android CameraX streams frames into a rootless `/dev/video0` V4L2 ring shim (`libentropic_v4l2.so`) with live front/back lens switching; Android clipboard syncs bidirectionally with X11/Wayland; host Wi-Fi and Bluetooth telemetry expose cleanly via `entropic-wifi` and `entropic-bt`.

---

### 7. Plato's Cave Init Neutralization & Native Desktop Tiers

Linux distributions assume their native init system owns PID 1. Inside rootless Android, PID 1 belongs to Android `init`.

- **Modular Init-System Shadowing ("Plato's Cave"):** Rather than forcing fake `systemd` stubs onto non-systemd distros, EntropicLinux arms an init-family-specific shadow adapter matching each distribution's real init architecture (`systemd`, `sysvinit`, `openrc`, `runit`, `dinit`; the `s6` adapter ships dormant with no catalog distro using it), ensuring package post-install hooks across all 7 package managers (`apt`, `apk`, `xbps`, `pacman`, `dnf`, `zypper`, `portage`) complete without hanging.
- **ThinGUI vs. FatGUI (Switchable In-Place):**
  - **ThinGUI:** Ultra-fast, minimal-RAM desktop floor for rapid boot and maximum headroom on heavy workloads.
  - **FatGUI:** Genuine full native desktop experience—complete with distro-authentic window chrome, themes, icons, fonts, native wallpapers, searchable application launchers, opaque uncomposited-safe docks, and full desktop utility suites (for example, Ubuntu 24.04 FatGUI delivers the full-height left vertical Ubuntu-Dark Dock, Yaru-Dark top bar with Brisk Activities launcher, circular Ubuntu orange window controls, native Noble wallpapers, Settings, System Monitor, and Synaptic). Switch freely between FatGUI and ThinGUI in-place from **Manage Distro** while preserving `/home`.

---

## Supported Linux Distributions

EntropicLinux ships with bespoke runtime hooks, init adapters, and FatGUI/ThinGUI profiles for **18 ARM64 distributions** spanning **7 package managers**, **5 init systems** (`systemd`, `sysvinit`, `openrc`, `runit`, `dinit` — the `s6` adapter ships dormant, no catalog distro uses it), and both **`glibc`** and **`musl`**. The catalog is tiered by real ARM64 binary-repo and rootless-PRoot capability, and every entry carries honest GPU-vault metadata (`gpu_vault_supported` + ABI notes in `registry-fallback.json`):

### Tier 1A — Guaranteed Core Workstations (10)

GPU-vault-supported glibc workstations with full desktop profiles:

| Distribution | Init System | Package Manager | Libc | Default Desktop | GPU Vault |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Debian 13 Trixie** | `systemd` | `apt` | `glibc` | LXQt + Openbox | native trixie vault |
| **Devuan 6 Excalibur** | `sysvinit` | `apt` | `glibc` | XFCE4 | trixie-class vault |
| **Ubuntu 24.04 LTS** | `systemd` | `apt` | `glibc` | MATE (Full Ubuntu FatGUI) | native noble vault |
| **Void Linux ARM64** | `runit` | `xbps` | `glibc` | XFCE4 | native void vault |
| **Arch Linux ARM** | `systemd` | `pacman` | `glibc` | XFCE4 | compat-mapped (resolute) |
| **openSUSE Tumbleweed** | `systemd` | `zypper` | `glibc` | XFCE4 | native openSUSE vault |
| **openSUSE Leap 16.0** | `systemd` | `zypper` | `glibc` | XFCE4 | compat-mapped (trixie) |
| **Debian Testing** | `systemd` | `apt` | `glibc` | LXQt + Openbox | native testing vault |
| **Kali Linux ARM64** | `systemd` | `apt` | `glibc` | XFCE4 | testing-class vault |
| **Parrot OS 7 ARM64** | `systemd` | `apt` | `glibc` | MATE | trixie-class vault |

### Tier 1B — Extended / Specialized glibc Workstations (5)

Fully supported glibc desktops outside the core recommendation order:

| Distribution | Init System | Package Manager | Libc | Default Desktop | GPU Vault |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Ubuntu 26.04 LTS Resolute** | `systemd` | `apt` | `glibc` | MATE (Full Ubuntu FatGUI) | native resolute vault |
| **Fedora 44 ARM64** | `systemd` | `dnf` | `glibc` | XFCE4 | native fedora_44 vault (lockstep) |
| **Rocky Linux 9 ARM64** | `systemd` | `dnf` | `glibc` | XFCE4 (EPEL 9) | none — EL9 glibc 2.34 predates all vault builds; Xvfb + Xfce software lanes |
| **elementary OS 8.1 Pantheon** | `systemd` | `apt` | `glibc` | XFCE4 / Wingpanel + Plank | noble-class vault |
| **Pop!_OS / COSMIC ARM64** | `systemd` | `apt` | `glibc` | XFCE4 (COSMIC FatGUI) | noble-class vault |

### Tier 2 — Lightweight / Software-Only Desktops (2)

`musl` guests; glibc GPU vaults are never installed (`gpu_vault_supported = false`), so these distros never prompt for a driver pack — the software/ThinGUI/DATUM lane is the supported configuration:

| Distribution | Init System | Package Manager | Libc | Default Desktop | GPU Vault |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Alpine Linux ARM64** | `openrc` | `apk` | `musl` | XFCE4 | none (musl) |
| **Chimera Linux ARM64** | `dinit` | `apk` | `musl` | XFCE4 | none (musl) |

### Tier 3 — Specialized / Thin-Desktop & Toolchain (1)

| Distribution | Init System | Package Manager | Libc | Default Desktop | GPU Vault |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Gentoo ARM64 (OpenRC)** | `openrc` | `portage` | `glibc` | XFCE4 (ARM64 binhost) | compat-mapped (trixie) |

---

## EntropicUI Companion Coexistence (Optional)

EntropicLinux runs **100% standalone** on any Android launcher, and automatically unlocks bidirectional desktop integration when paired with **[EntropicUI](https://github.com/chiefentropyofficer/EntropicUI)** (`com.entropic.ui`):

- **Live Telemetry & Custom Icon Provider (`DistroContentProvider` v1.0.0):** Exposes deployed distributions, live Hydrant running/suspended status, GUI tier (`FatGUI`/`ThinGUI`), adapter score, RAM/PID metrics, and custom PNG icons via `openFile()` with real-time `ContentObserver` push updates (`notifyChange`) on every state delta.
- **Authorized Companion Quick Controls:** `DistroLaunchTrampolineActivity` authorizes verified calls from `EntropicUI` for 1-click **Launch**, **Safe 2D**, **Suspend**, **Stop**, and **Open Console** directly from EntropicUI's bottom-right Start Menu / Ubuntu App Collection and Top-Bar Linux dropdown.
- **In-App Quick Switcher & Desktop Home Return:** Both the EntropicLinux Launchpad/Cockpit titlebar and the fullscreen Desktop HUD expose a live **Systems Quick-Dropdown** (`Systems (N Live) ▾`) plus a 1-click **EntropicUI** return button that drops back to your desktop shell while keeping active Linux Hydrants running cleanly.

---

## Hardware Focus & Requirements

- **Primary Silicon Target (v1.0):** **Qualcomm Snapdragon / Adreno GPUs** via direct `/dev/kgsl-3d0` + Turnip/Zink—actively stress-tested on challenging hardware such as **Adreno 720** alongside broader Snapdragon 6xx/7xx/8xx families. The Conduit Cube architecture is intentionally modular so **ARM Mali (`PanVK`)**, **Exynos**, and other 4 GB+ RAM ARM64 mobile/tablet chipsets plug cleanly into the exact same probing, blueprint, and Elimination Chamber pipeline.
- **OS & ABI:** Android 11 or newer (`minSdk 30`, `compileSdk 36`, `targetSdk 36`), **ARM64-v8a** (`aarch64`), **no root required**.
- **Recommended System Toggle:** Enabling **Developer Options → Disable child process restrictions** lets Android lift its default 32-process cap so EntropicLinux can run 3+ concurrent desktop distributions and multi-threaded workloads (e.g., video editing/rendering) without phantom-process termination.

---

## Repository Structure & Building

```text
EntropicLinux/
├── app/src/main/
│   ├── kotlin/com/entropic/linux/
│   │   ├── conduit/      # Silicon probe, Rubik's Cube compiler, Glovebox, Blueprint & Elimination Chamber
│   │   ├── runtime/      # Multi-hydrant supervisor, HWC/Wayland bridges, AAudio, MediaCodec VA, Self-Healing Forensics
│   │   ├── deploy/       # Rootfs extraction (bsdtar), GPU vaults, permissions & launcher aliases
│   │   ├── data/         # Distro catalog, registry resolver & reactive state models
│   │   └── ui/           # Desktop-first Launchpad, Workstation Cockpit, Adapter Workbench & Fullscreen Desktop HUD
│   ├── assets/scripts/   # Pure-C guest conduits, session orchestrator, FatGUI engine, init adapters & 18 distro hooks
│   ├── jniLibs/arm64-v8a/# Prebuilt host/container native engines (HWC, Wayland, PRoot, uProot, bsdtar, busybox)
│   └── res/              # Workstation dark layouts, vector chrome & distro emblems
└── updater/              # Standalone on-device CodeAssist patch helper (dev-time console UI patcher)
```

### Build Notes
- Designed to build cleanly directly on-device in **Android CodeAssist** as well as standard Android Gradle environments (`compileSdk = 36`, `targetSdk = 36`, `minSdk = 30`, Java 8 source/target, `nonTransitiveRClass = true`).
- All host native libraries (`libentropic_hwc.so`, `libentropic_wl.so`, `libproot.so`, `libuproot.so`, `libbsdtar.so`, `libbusybox.so`) are prebuilt in `app/src/main/jniLibs/arm64-v8a/`—**no NDK toolchain is required to build the APK**.
- Guest-side C conduits (`entropic-presentd.c`, `entropic-wl-presentd.c`, `entropic-egl-present.c`, `entropic-shm-shim.c`, `entropic-vk-vram-layer.c`, `entropic-v4l2-shim.c`, `entropic-render-probe.c`, `entropic-cube-bench.c`) compile automatically inside each guest rootfs against its exact native `glibc` or `musl` headers on first launch, with checksum-tracked auto-rebuilds whenever updated.

---

<div align="center">

**Built for desktop-class Linux on mobile silicon — zero VNC, zero root, zero compromise.**

</div>
