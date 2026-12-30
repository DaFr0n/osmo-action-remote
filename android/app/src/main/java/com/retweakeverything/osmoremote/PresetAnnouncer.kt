package com.retweakeverything.osmoremote

import android.content.Context
import android.speech.tts.TextToSpeech
import com.retweakeverything.osmoremote.core.Logger
import com.retweakeverything.osmoremote.core.preset.Preset
import com.retweakeverything.osmoremote.protocol.CameraStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Says the name of the preset when the camera changes slot. The camera's own
 * voice only knows "C1" to "C5", and an Action 4 cannot rename them.
 */
class PresetAnnouncer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val status: StateFlow<CameraStatus?>,
    private val presets: StateFlow<List<Preset>>,
    private val enabled: () -> Boolean,
    private val logger: Logger,
) {
    private var tts: TextToSpeech? = null
    private var ready = false
    private var waiting: String? = null

    fun start() {
        scope.launch {
            var before: Pair<Int, String>? = null
            status.map { s -> s?.let { it.customMode to it.modeLabel } }.distinctUntilChanged().collectLatest { now ->
                val previous = before
                before = now
                // The first status after connecting is not a change.
                if (now == null || previous == null || !enabled()) return@collectLatest
                // Says only the last one while cycling quickly, and nothing when the app is about to disconnect.
                delay(SETTLE_MS)
                val (slot, mode) = now
                say(if (slot == 0) mode else presets.value.firstOrNull { it.slot == slot }?.name ?: "C $slot")
            }
        }
    }

    fun say(text: String) {
        if (tts == null) {
            waiting = text
            tts = TextToSpeech(context) { result ->
                ready = result == TextToSpeech.SUCCESS
                if (!ready) logger.log("speech is not available on this phone ($result)")
                waiting?.let { if (ready) speak(it) }
                waiting = null
            }
        } else if (ready) speak(text) else waiting = text
    }

    private fun speak(text: String) { tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "preset") }

    private companion object { const val SETTLE_MS = 250L }
}
