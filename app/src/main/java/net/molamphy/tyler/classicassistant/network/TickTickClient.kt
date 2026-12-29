package net.molamphy.tyler.classicassistant.network

import java.time.Instant
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

@Serializable
data class TickTickProject(
    val id: String,
    val name: String = "",
    val closed: Boolean? = null,
    val kind: String? = null,
    val permission: String? = null
)

/** Dates are as in [TickTickTask]. */
@Serializable
data class TickTickSubtask(
    val title: String? = null,
    val sortOrder: Long? = null,
    val isAllDay: Boolean? = null,
    val startDate: String? = null,
    val timeZone: String? = null
)

/**
 * Dates use `yyyy-MM-dd'T'HH:mm:ssZ`. A null [projectId] means the inbox. The description is in [desc] if
 * there are [items], which are subtasks, and in [content] otherwise.
 */
@Serializable
data class TickTickTask(
    val id: String? = null,
    val projectId: String? = null,
    val title: String = "",
    val content: String? = null,
    val desc: String? = null,
    val isAllDay: Boolean? = null,
    val startDate: String? = null,
    val dueDate: String? = null,
    val timeZone: String? = null,
    val items: List<TickTickSubtask>? = null
) {
    /**
     * When the task was created, or null if unknown. The API doesn't return this, but task ids
     * are MongoDB ObjectIds, whose first 8 hex digits are the creation time in seconds.
     */
    val createdAt: Instant?
        get() = id?.takeIf { it.length == 24 }
            ?.take(8)?.toLongOrNull(16)?.let(Instant::ofEpochSecond)

    val isUndated: Boolean get() = startDate.isNullOrBlank() && dueDate.isNullOrBlank()
}

/** TickTick Open API, authorised with the user's personal API token. */
class TickTickClient(
    private val http: OkHttpClient,
    private val token: String,
    baseUrl: String = "https://api.ticktick.com/open/v1"
) {
    private val base = baseUrl.toHttpUrl()

    /** Lists the user can add tasks to (excludes archived, note and read-only lists). */
    suspend fun getProjects(): List<TickTickProject> =
        decode(ListSerializer(TickTickProject.serializer()), http.send(SERVICE, request("project").get().build()))
            .filter { it.closed != true && it.kind != "NOTE" && (it.permission ?: "write") == "write" }

    suspend fun createTask(task: TickTickTask): TickTickTask {
        val body = ServiceJson.encodeToString(TickTickTask.serializer(), task).toRequestBody(JSON_MEDIA_TYPE)
        return decode(TickTickTask.serializer(), http.send(SERVICE, request("task").post(body).build()))
    }

    /** Open tasks in [projectId], or in the inbox when null. */
    suspend fun getOpenTasks(projectId: String?): List<TickTickTask> =
        decode(
            ProjectData.serializer(),
            http.send(SERVICE, request("project", projectId ?: "inbox", "data").get().build())
        ).tasks.orEmpty()

    suspend fun deleteTask(projectId: String, taskId: String) {
        http.send(SERVICE, request("project", projectId, "task", taskId).delete().build()) { code, _ ->
            if (code == 404) ServiceException("It's no longer in that $SERVICE list.", retryable = false)
            else httpError(SERVICE, code)
        }
    }

    private fun request(vararg path: String): Request.Builder {
        val url = base.newBuilder().apply { path.forEach { addPathSegment(it) } }.build()
        return Request.Builder().url(url).header("Authorization", "Bearer $token")
    }

    private fun <T> decode(type: DeserializationStrategy<T>, text: String): T = try {
        ServiceJson.decodeFromString(type, text)
    } catch (e: IllegalArgumentException) {
        throw ServiceException("$SERVICE sent an unexpected reply.", retryable = true, cause = e)
    }

    @Serializable
    private data class ProjectData(val tasks: List<TickTickTask>? = null)

    private companion object {
        const val SERVICE = "TickTick"
    }
}
