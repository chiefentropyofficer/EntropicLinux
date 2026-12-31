package com.entropic.linux.ui.trampoline

/**
 * Signature-permission-protected companion control trampoline (`com.entropic.linux.permission.CONTROL_SESSION`).
 *
 * Only callers signed with the same signing certificate as EntropicLinux (such as EntropicLinux
 * itself or EntropicUI) can launch this activity to issue privileged session control actions
 * (SUSPEND, STOP, SAFE_2D, OPEN_CONSOLE) across all supported Android versions (API 30–36).
 */
class DistroControlTrampolineActivity : DistroLaunchTrampolineActivity()
