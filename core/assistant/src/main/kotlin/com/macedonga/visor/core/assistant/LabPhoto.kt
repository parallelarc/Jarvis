package com.macedonga.visor.core.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal data class LabCameraResult(val status: String, val jpeg: ByteArray? = null, val json: String? = null)

/** One verified voice turn. A retransmitted request id must not fire the shutter twice. */
internal class LabPhoto(
    val session: String,
    private val enabled: () -> Boolean,
    private val current: () -> Boolean,
    private val shutter: suspend () -> LabCameraResult,
    private val view: suspend () -> ByteArray?,
    private val device: (suspend (String, JSONObject) -> LabCameraResult)? = null,
) {
    private val received = mutableSetOf<String>()
    val tools = if (enabled()) listOf("take_photo", "look_at_view") else emptyList()

    val deviceTools = if (device == null) emptyList() else listOf("get_status", "list_device_tools", "call_device_tool")

    fun available() = tools.isNotEmpty() && enabled() && current()

    suspend fun request(id: String, tool: String, arguments: JSONObject? = null): LabCameraResult {
        currentCoroutineContext().ensureActive()
        if (!current() || !received.add(id)) return LabCameraResult("rejected")
        val native = tool in deviceTools
        if (!native && (tool !in tools || !enabled())) return LabCameraResult("disabled")
        val result = try {
            when (tool) {
                "take_photo" -> shutter()
                "look_at_view" -> view()?.let { LabCameraResult("view", it) } ?: LabCameraResult("no_image")
                in deviceTools -> checkNotNull(device)(tool, arguments ?: JSONObject())
                else -> LabCameraResult("rejected")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            LabCameraResult(when (e.message) {
                VOICE_PHOTOS_OFF -> "disabled"
                VOICE_PHOTOS_PENDING -> "not_ready"
                else -> "unconfirmed"
            })
        } catch (_: Exception) {
            LabCameraResult("unconfirmed")
        }
        currentCoroutineContext().ensureActive()
        if (!current() || (!native && !enabled())) return LabCameraResult("disabled")
        return result
    }
}

const val VOICE_PHOTOS_PENDING = "the glasses are not set up for voice photos yet; try again in a minute"
