package com.ethan.localagent.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

enum class ComputeBackend(val label: String) { CPU("CPU"), GPU("GPU"), NPU("NPU") }

enum class PermissionMode(val title: String, val subtitle: String) {
    ASK("Ask first", "Approve every edit and command"),
    EDITS("Allow edits", "Edit files freely, ask before commands"),
    ALWAYS("Always allow", "Never ask. Fastest, least safe"),
}

enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Who does the work in Code mode. */
enum class CodeEngine(val label: String) { LOCAL("On this phone"), OPENCODE("OpenCode") }

/** How the phone answers a question asked on the watch. */
enum class WearReply(val label: String) { TEXT("Text"), VOICE("Voice"), BOTH("Both") }

data class Settings(
    val activeModelId: String? = null,
    val backend: ComputeBackend = ComputeBackend.GPU,
    val temperature: Float = 0.8f,
    val contextTokens: Int = 4096,
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    val hfToken: String = "",
    val voiceName: String? = null,
    val speechRate: Float = 1.0f,
    /** Which of its own voices a speech-to-speech model uses: "female" or "male". */
    val modelVoice: String = "female",
    val talkOver: Boolean = true,
    val permissionMode: PermissionMode = PermissionMode.ASK,
    val allowedCommands: Set<String> = setOf("git", "ls", "cat", "rg", "grep", "find"),
    val keepWorking: Boolean = true,
    val notifyApprovals: Boolean = true,
    val phoneControl: Boolean = false,
    val onboardingDone: Boolean = false,
    val codeFolder: String? = null,
    val codeModelId: String? = null,
    val codeEngine: CodeEngine = CodeEngine.LOCAL,
    /** "provider/model" as OpenCode names it. */
    val openCodeModel: String? = null,
    val webAccess: Boolean = true,
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val wearEnabled: Boolean = true,
    val wearReply: WearReply = WearReply.BOTH,
    val wearShort: Boolean = true,
) {
    companion object {
        const val DEFAULT_SYSTEM_PROMPT =
            "You are a helpful assistant running fully on the user's phone. Be concise and friendly."
    }
}

private val Context.dataStore by preferencesDataStore("settings")

class Prefs(private val context: Context) {
    private object K {
        val activeModel = stringPreferencesKey("active_model")
        val backend = stringPreferencesKey("backend")
        val temperature = floatPreferencesKey("temperature")
        /** Written by older versions on every save, chosen or not, so 4096 here means nothing. */
        val contextTokens = intPreferencesKey("context_tokens")
        val contextChosen = intPreferencesKey("context_chosen")
        val systemPrompt = stringPreferencesKey("system_prompt")
        val hfToken = stringPreferencesKey("hf_token")
        val voice = stringPreferencesKey("voice")
        val speechRate = floatPreferencesKey("speech_rate")
        val modelVoice = stringPreferencesKey("model_voice")
        val talkOver = booleanPreferencesKey("talk_over")
        val permissionMode = stringPreferencesKey("permission_mode")
        val allowed = stringSetPreferencesKey("allowed_commands")
        val keepWorking = booleanPreferencesKey("keep_working")
        val notifyApprovals = booleanPreferencesKey("notify_approvals")
        val phoneControl = booleanPreferencesKey("phone_control")
        val onboarding = booleanPreferencesKey("onboarding_done")
        val codeFolder = stringPreferencesKey("code_folder")
        val codeModel = stringPreferencesKey("code_model")
        val codeEngine = stringPreferencesKey("code_engine")
        val openCodeModel = stringPreferencesKey("opencode_model")
        val webAccess = booleanPreferencesKey("web_access")
        val theme = stringPreferencesKey("theme")
        val dynamicColor = booleanPreferencesKey("dynamic_color")
        val wearEnabled = booleanPreferencesKey("wear_enabled")
        val wearReply = stringPreferencesKey("wear_reply")
        val wearShort = booleanPreferencesKey("wear_short")
    }

    /** As much model memory as this phone has room for. */
    private val roomyContext: Int by lazy {
        val info = android.app.ActivityManager.MemoryInfo().also { context.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it) }
        defaultContext(info.totalMem)
    }

    val settings: Flow<Settings> = context.dataStore.data.map { it.toSettings() }

    suspend fun current(): Settings = settings.first()

    private fun Preferences.toSettings(): Settings {
        val d = Settings()
        return Settings(
            activeModelId = this[K.activeModel],
            backend = this[K.backend]?.let { runCatching { ComputeBackend.valueOf(it) }.getOrNull() } ?: d.backend,
            temperature = this[K.temperature] ?: d.temperature,
            contextTokens = this[K.contextChosen] ?: this[K.contextTokens]?.takeIf { it != d.contextTokens } ?: roomyContext,
            systemPrompt = this[K.systemPrompt] ?: d.systemPrompt,
            hfToken = this[K.hfToken] ?: "",
            voiceName = this[K.voice],
            speechRate = this[K.speechRate] ?: d.speechRate,
            modelVoice = this[K.modelVoice] ?: d.modelVoice,
            talkOver = this[K.talkOver] ?: d.talkOver,
            permissionMode = this[K.permissionMode]?.let { runCatching { PermissionMode.valueOf(it) }.getOrNull() }
                ?: d.permissionMode,
            allowedCommands = this[K.allowed] ?: d.allowedCommands,
            keepWorking = this[K.keepWorking] ?: d.keepWorking,
            notifyApprovals = this[K.notifyApprovals] ?: d.notifyApprovals,
            phoneControl = this[K.phoneControl] ?: d.phoneControl,
            onboardingDone = this[K.onboarding] ?: false,
            codeFolder = this[K.codeFolder],
            codeModelId = this[K.codeModel],
            codeEngine = this[K.codeEngine]?.let { runCatching { CodeEngine.valueOf(it) }.getOrNull() } ?: d.codeEngine,
            openCodeModel = this[K.openCodeModel],
            webAccess = this[K.webAccess] ?: d.webAccess,
            theme = this[K.theme]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: d.theme,
            dynamicColor = this[K.dynamicColor] ?: d.dynamicColor,
            wearEnabled = this[K.wearEnabled] ?: d.wearEnabled,
            wearReply = this[K.wearReply]?.let { runCatching { WearReply.valueOf(it) }.getOrNull() } ?: d.wearReply,
            wearShort = this[K.wearShort] ?: d.wearShort,
        )
    }

    suspend fun update(block: (Settings) -> Settings) {
        context.dataStore.edit { p ->
            val s = block(p.toSettings())
            fun <T> set(key: Preferences.Key<T>, value: T?) {
                if (value == null) p.remove(key) else p[key] = value
            }
            set(K.activeModel, s.activeModelId)
            set(K.backend, s.backend.name)
            set(K.temperature, s.temperature)
            // Only a real choice is stored, so the default can keep following the phone's memory.
            if (s.contextTokens != p.toSettings().contextTokens) set(K.contextChosen, s.contextTokens)
            set(K.systemPrompt, s.systemPrompt)
            set(K.hfToken, s.hfToken)
            set(K.voice, s.voiceName)
            set(K.speechRate, s.speechRate)
            set(K.modelVoice, s.modelVoice)
            set(K.talkOver, s.talkOver)
            set(K.permissionMode, s.permissionMode.name)
            set(K.allowed, s.allowedCommands)
            set(K.keepWorking, s.keepWorking)
            set(K.notifyApprovals, s.notifyApprovals)
            set(K.phoneControl, s.phoneControl)
            set(K.onboarding, s.onboardingDone)
            set(K.codeFolder, s.codeFolder)
            set(K.codeModel, s.codeModelId)
            set(K.codeEngine, s.codeEngine.name)
            set(K.openCodeModel, s.openCodeModel)
            set(K.webAccess, s.webAccess)
            set(K.theme, s.theme.name)
            set(K.dynamicColor, s.dynamicColor)
            set(K.wearEnabled, s.wearEnabled)
            set(K.wearReply, s.wearReply.name)
            set(K.wearShort, s.wearShort)
        }
    }
}

/** Phones report a little less than the size on the box, hence the slack. */
internal fun defaultContext(ramBytes: Long): Int = when (ramBytes shr 30) { in 11..Long.MAX_VALUE -> 16_384; in 7..10 -> 8_192; else -> 4_096 }
