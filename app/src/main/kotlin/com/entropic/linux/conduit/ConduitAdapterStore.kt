package com.entropic.linux.conduit

import android.content.Context
import android.os.Build
import com.entropic.linux.EntropicContracts
import com.entropic.linux.data.DisplayDriver
import com.entropic.linux.data.GpuPipe
import com.entropic.linux.runtime.DeviceCaps
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class SubsystemScoreEntry(
    val slot: CtorSlot,
    val recipeId: String,
    val recipeTitle: String,
    val potentialPoints: Int,
    val actualPoints: Int,
    val status: String,
    val detail: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("slot", slot.name)
        put("recipe_id", recipeId)
        put("title", recipeTitle)
        put("potential", potentialPoints)
        put("actual", actualPoints)
        put("status", status)
        put("detail", detail)
    }

    companion object {
        fun fromJson(o: JSONObject): SubsystemScoreEntry {
            val rawSlot = o.optString("slot")
            val parsedSlot = CtorSlot.fromName(rawSlot)
            val baseDetail = o.optString("detail", "")
            val detail = if (parsedSlot == null && rawSlot.isNotBlank()) {
                "[unknown_slot=$rawSlot] $baseDetail".trim()
            } else {
                baseDetail
            }
            return SubsystemScoreEntry(
                slot = parsedSlot ?: CtorSlot.KMD_BUS,
                recipeId = o.optString("recipe_id", ""),
                recipeTitle = o.optString("title", ""),
                potentialPoints = o.optInt("potential", 0),
                actualPoints = o.optInt("actual", 0),
                status = o.optString("status", "OK"),
                detail = detail
            )
        }
    }
}

data class CapabilityScorecard(
    val potentialTotal: Int,
    val actualTotal: Int,
    val percentage: Int,
    val pixelGatePassed: Boolean,
    val entries: List<SubsystemScoreEntry>
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("potential_total", potentialTotal)
        put("actual_total", actualTotal)
        put("percentage", percentage)
        put("pixel_gate_passed", pixelGatePassed)
        put("entries", JSONArray().apply { entries.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject): CapabilityScorecard {
            val arr = o.optJSONArray("entries")
            val list = buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let { add(SubsystemScoreEntry.fromJson(it)) }
                    }
                }
            }
            return CapabilityScorecard(
                potentialTotal = o.optInt("potential_total", 100),
                actualTotal = o.optInt("actual_total", 0),
                percentage = o.optInt("percentage", 0),
                pixelGatePassed = o.optBoolean("pixel_gate_passed", false),
                entries = list
            )
        }
    }
}

/**
 * Immutable, preserved bespoke adapter produced by ConduitCubeCompiler.
 * Serialized to files/distros/<distroId>/conduit/conduit-adapter.json so updates, reboots,
 * and runtime scrubs never lose the sealed Primary adapter.
 */
data class ResolvedConduitAdapter(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val distroId: String,
    val fingerprint: String,
    val builtAtMs: Long,
    val buildMode: String, // "quick" | "advanced" | "first_launch"
    val silicon: SiliconVector,
    val chosenRecipeIds: Map<CtorSlot, String>,
    val compiledEnvSet: Map<String, String>,
    val compiledEnvUnset: Set<String>,
    val compiledDriconf: Map<String, String>,
    val gloveboxGlobalMask: Int,
    val gloveboxEntries: List<GloveboxEntryRecord>,
    val resolvedGpuPipe: GpuPipe,
    val resolvedDisplayDriver: DisplayDriver,
    val verifiedRenderer: String,
    val scorecard: CapabilityScorecard
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("schema_version", schemaVersion)
        put("distro_id", distroId)
        put("fingerprint", fingerprint)
        put("built_at_ms", builtAtMs)
        put("build_mode", buildMode)
        put("silicon", silicon.toJson())
        put("chosen_recipes", JSONObject().apply {
            chosenRecipeIds.forEach { (slot, id) -> put(slot.name, id) }
        })
        put("env_set", JSONObject().apply {
            compiledEnvSet.forEach { (k, v) -> put(k, v) }
        })
        put("env_unset", JSONArray(compiledEnvUnset.toList()))
        put("driconf", JSONObject().apply {
            compiledDriconf.forEach { (k, v) -> put(k, v) }
        })
        put("glovebox_global_mask", gloveboxGlobalMask)
        put("glovebox_entries", JSONArray().apply { gloveboxEntries.forEach { put(it.toJson()) } })
        put("gpu_pipe", resolvedGpuPipe.wireValue)
        put("display_driver", resolvedDisplayDriver.wireValue)
        put("verified_renderer", verifiedRenderer)
        put("scorecard", scorecard.toJson())
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1

        fun fromJson(o: JSONObject): ResolvedConduitAdapter? = runCatching {
            val recipesObj = o.optJSONObject("chosen_recipes") ?: JSONObject()
            val recipes = LinkedHashMap<CtorSlot, String>()
            recipesObj.keys().forEach { k ->
                val slot = CtorSlot.fromName(k) ?: return@forEach
                val v = recipesObj.optString(k)
                if (v.isNotBlank()) recipes[slot] = v
            }
            val envObj = o.optJSONObject("env_set") ?: JSONObject()
            val envSet = LinkedHashMap<String, String>()
            envObj.keys().forEach { k -> envSet[k] = envObj.optString(k) }

            val unsetArr = o.optJSONArray("env_unset")
            val envUnset = LinkedHashSet<String>()
            if (unsetArr != null) {
                for (i in 0 until unsetArr.length()) {
                    unsetArr.optString(i).takeIf { it.isNotBlank() }?.let { envUnset += it }
                }
            }
            val driObj = o.optJSONObject("driconf") ?: JSONObject()
            val driconf = LinkedHashMap<String, String>()
            driObj.keys().forEach { k -> driconf[k] = driObj.optString(k) }

            val gbArr = o.optJSONArray("glovebox_entries")
            val gbEntries = buildList {
                if (gbArr != null) {
                    for (i in 0 until gbArr.length()) {
                        gbArr.optJSONObject(i)?.let { add(GloveboxEntryRecord.fromJson(it)) }
                    }
                }
            }
            val scObj = o.optJSONObject("scorecard") ?: return@runCatching null
            val silObj = o.optJSONObject("silicon") ?: return@runCatching null

            ResolvedConduitAdapter(
                schemaVersion = o.optInt("schema_version", 0),
                distroId = o.optString("distro_id", ""),
                fingerprint = o.optString("fingerprint", ""),
                builtAtMs = o.optLong("built_at_ms", 0L),
                buildMode = o.optString("build_mode", "quick"),
                silicon = SiliconVector.fromJson(silObj),
                chosenRecipeIds = recipes,
                compiledEnvSet = envSet,
                compiledEnvUnset = envUnset,
                compiledDriconf = driconf,
                gloveboxGlobalMask = o.optInt("glovebox_global_mask", 0),
                gloveboxEntries = gbEntries,
                resolvedGpuPipe = GpuPipe.fromWire(o.optString("gpu_pipe", "software")),
                resolvedDisplayDriver = DisplayDriver.fromWire(o.optString("display_driver", "x11_sw_hwc")),
                verifiedRenderer = o.optString("verified_renderer", ""),
                scorecard = CapabilityScorecard.fromJson(scObj)
            )
        }.getOrNull()
    }
}

object ConduitAdapterStore {

    fun primaryFile(context: Context, distroId: String): File =
        File(EntropicContracts.distroConduitDir(context, distroId), EntropicContracts.FILE_CONDUIT_ADAPTER)

    fun previousFile(context: Context, distroId: String): File =
        File(EntropicContracts.distroConduitDir(context, distroId), EntropicContracts.FILE_CONDUIT_PREV)

    fun blueprintFile(context: Context): File =
        File(EntropicContracts.conduitRepoDir(context), EntropicContracts.FILE_SILICON_BLUEPRINT)

    /** Pure physical silicon signature (independent of distroId or mesaAbiKey). */
    fun computeHardwareSignature(caps: DeviceCaps): String =
        "${Build.BOARD}|${Build.HARDWARE}|api${Build.VERSION.SDK_INT}|ram${caps.totalRamBytes / (1024L * 1024L)}|kgsl${caps.kgslRw}|mali${caps.maliRw}|s${ResolvedConduitAdapter.CURRENT_SCHEMA_VERSION}"

    fun saveAsBlueprint(context: Context, adapter: ResolvedConduitAdapter, hardwareSignature: String): Boolean = runCatching {
        val dst = blueprintFile(context)
        dst.parentFile?.mkdirs()
        val obj = adapter.toJson().apply {
            put("hardware_signature", hardwareSignature)
        }
        val tmp = File(dst.parentFile, "${dst.name}.tmp")
        tmp.writeText(obj.toString(2), Charsets.UTF_8)
        tmp.renameTo(dst)
    }.getOrDefault(false)

    fun loadBlueprint(context: Context, expectedHardwareSignature: String? = null): ResolvedConduitAdapter? {
        val f = blueprintFile(context)
        if (!f.isFile || f.length() < 16L) return null
        return runCatching {
            val obj = JSONObject(f.readText(Charsets.UTF_8))
            val sig = obj.optString("hardware_signature", "")
            // R9-24: a blank signature must fail CLOSED — the old isNotBlank() conjunct
            // let an unsigned/corrupted blueprint pass the device-fingerprint gate on
            // ANY device and then be cloned onto it with the wrong silicon vector.
            if (!expectedHardwareSignature.isNullOrBlank() && sig != expectedHardwareSignature) {
                return@runCatching null
            }
            val ad = ResolvedConduitAdapter.fromJson(obj) ?: return@runCatching null
            if (ad.schemaVersion < ResolvedConduitAdapter.CURRENT_SCHEMA_VERSION || !ad.scorecard.pixelGatePassed) {
                return@runCatching null
            }
            ad
        }.getOrNull()
    }

    fun hasValidBlueprint(context: Context, expectedHardwareSignature: String? = null): Boolean =
        loadBlueprint(context, expectedHardwareSignature) != null

    fun loadPrimary(context: Context, distroId: String): ResolvedConduitAdapter? {
        val f = primaryFile(context, distroId)
        if (!f.isFile || f.length() < 16L) return null
        return runCatching {
            ResolvedConduitAdapter.fromJson(JSONObject(f.readText(Charsets.UTF_8)))
        }.getOrNull()
    }

    fun hasPrevious(context: Context, distroId: String): Boolean {
        val f = previousFile(context, distroId)
        return f.isFile && f.length() >= 16L
    }

    /**
     * Direct directory/file + schema + hardware-fingerprint check.
     * Automatically triggers first-launch Adapter Setup both for brand-new installs AND existing
     * users updating the APK onto an already-installed distro.
     */
    fun needsBuild(context: Context, distroId: String): Boolean {
        val adapter = loadPrimary(context, distroId) ?: return true
        if (adapter.schemaVersion < ResolvedConduitAdapter.CURRENT_SCHEMA_VERSION) return true
        if (!adapter.scorecard.pixelGatePassed) return true
        // R14 (audit CC-6): removed the dead expectedFingerprint parameter — no caller
        // ever passed one and nothing else reads adapter.fingerprint, so the "expected
        // fingerprint" check was write-only dead code. Vault-state changes are handled
        // by RootfsManager.recordVaultUpdate re-cloning the blueprint.
        return false
    }

    fun saveAsPrimary(context: Context, adapter: ResolvedConduitAdapter): Boolean = runCatching {
        val primary = primaryFile(context, adapter.distroId)
        val prev = previousFile(context, adapter.distroId)
        primary.parentFile?.mkdirs()
        // R14 (audit M-20/CC-3): write the NEW generation to a temp file FIRST, and only
        // once it is fully durable rotate .prev and the primary. The old order copied the
        // current primary over .prev BEFORE the new adapter was written — a crash between
        // the copy and the rename destroyed the genuine previous generation, and the
        // automatic boot-failure rollback (EntropicSessionService attempt-1 recovery)
        // then "rolled back" to the exact broken adapter it was trying to escape.
        val tmp = File(primary.parentFile, "${primary.name}.tmp.${android.os.Process.myPid()}.${Thread.currentThread().id}")
        tmp.writeText(adapter.toJson().toString(2), Charsets.UTF_8)
        if (primary.isFile && primary.length() >= 16L) {
            primary.copyTo(prev, overwrite = true)
        }
        tmp.renameTo(primary)
    }.getOrDefault(false)

    fun rollbackToPrevious(context: Context, distroId: String): ResolvedConduitAdapter? {
        val primary = primaryFile(context, distroId)
        val prev = previousFile(context, distroId)
        if (!prev.isFile || prev.length() < 16L) return null
        val restored = runCatching {
            ResolvedConduitAdapter.fromJson(JSONObject(prev.readText(Charsets.UTF_8)))
        }.getOrNull() ?: return null
        val ok = runCatching {
            val tmp = File(primary.parentFile, "${primary.name}.tmp.${android.os.Process.myPid()}.${Thread.currentThread().id}")
            prev.copyTo(tmp, overwrite = true)
            if (!tmp.renameTo(primary)) {
                tmp.delete()
                false
            } else {
                true
            }
        }.getOrDefault(false)
        return if (ok) restored else null
    }
}
