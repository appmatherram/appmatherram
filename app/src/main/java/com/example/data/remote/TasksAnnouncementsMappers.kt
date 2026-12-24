package com.example.data.remote

import com.example.domain.model.AnnouncementAudience
import com.example.domain.model.AnnouncementItem
import com.example.domain.model.AnnouncementPriority
import com.example.domain.model.AnnouncementReadReceipt
import com.example.domain.model.InternalInboxBadges
import com.example.domain.model.MATHERRAM_ORG_ID
import com.example.domain.model.TaskAssignment
import com.example.domain.model.TaskAssignmentStatus
import com.example.domain.model.TaskEvent
import com.example.domain.model.TaskEvidence
import com.example.domain.model.TaskItem
import com.example.domain.model.TaskPriority
import com.example.domain.model.TaskStatus
import org.json.JSONArray
import org.json.JSONObject

object TasksAnnouncementsMappers {

    fun parseTasksPage(rawJson: String): List<TaskItem> {
        val root = JSONObject(rawJson)
        val arr = root.optJSONArray("items") ?: return emptyList()
        return parseTasksArray(arr)
    }

    fun parseTasksArray(arr: JSONArray): List<TaskItem> =
        List(arr.length()) { idx -> arr.optJSONObject(idx)?.toTaskItem() }.filterNotNull()

    fun JSONObject.toTaskItem(): TaskItem {
        val assignmentsArr = optJSONArray("assignments") ?: JSONArray()
        val eventsArr = optJSONArray("events") ?: JSONArray()
        return TaskItem(
            id = optString("id", ""),
            organizationId = optString("organization_id", MATHERRAM_ORG_ID),
            title = optString("title", ""),
            description = optString("description", ""),
            priority = TaskPriority.fromRaw(optString("priority", "NORMAL")),
            status = TaskStatus.fromRaw(optString("status", "ACTIVE")),
            requiresPhotoEvidence = optBoolean("requires_photo_evidence", true),
            dueAtIso = optString("due_at", "").takeIf { it.isNotBlank() && it != "null" },
            createdByUid = optString("created_by_uid", ""),
            createdByName = optString("created_by_name", ""),
            cancellationReason = optString("cancellation_reason", "").takeIf { it.isNotBlank() && it != "null" },
            version = optInt("version", 1),
            createdAtIso = optString("created_at", ""),
            updatedAtIso = optString("updated_at", ""),
            assignments = List(assignmentsArr.length()) { i ->
                assignmentsArr.optJSONObject(i)?.toTaskAssignment()
            }.filterNotNull(),
            events = List(eventsArr.length()) { i ->
                eventsArr.optJSONObject(i)?.toTaskEvent()
            }.filterNotNull(),
        )
    }

    fun JSONObject.toTaskAssignment(): TaskAssignment {
        val evArr = optJSONArray("evidences") ?: JSONArray()
        return TaskAssignment(
            id = optString("id", ""),
            taskId = optString("task_id", ""),
            assigneeUid = optString("assignee_uid", ""),
            assigneeName = optString("assignee_name", ""),
            status = TaskAssignmentStatus.fromRaw(optString("status", "PENDING")),
            startedAtIso = optString("started_at", "").takeIf { it.isNotBlank() && it != "null" },
            submittedAtIso = optString("submitted_at", "").takeIf { it.isNotBlank() && it != "null" },
            reviewedAtIso = optString("reviewed_at", "").takeIf { it.isNotBlank() && it != "null" },
            reviewedByUid = optString("reviewed_by_uid", "").takeIf { it.isNotBlank() && it != "null" },
            reviewedByName = optString("reviewed_by_name", "").takeIf { it.isNotBlank() && it != "null" },
            reviewComment = optString("review_comment", "").takeIf { it.isNotBlank() && it != "null" },
            employeeComment = optString("employee_comment", "").takeIf { it.isNotBlank() && it != "null" },
            version = optInt("version", 1),
            updatedAtIso = optString("updated_at", ""),
            evidences = List(evArr.length()) { i ->
                evArr.optJSONObject(i)?.toTaskEvidence()
            }.filterNotNull(),
        )
    }

    fun JSONObject.toTaskEvidence(): TaskEvidence = TaskEvidence(
        id = optString("id", ""),
        assignmentId = optString("assignment_id", ""),
        driveRowId = optString("drive_row_id", "").takeIf { it.isNotBlank() && it != "null" },
        driveFileId = optString("drive_file_id", "").takeIf { it.isNotBlank() && it != "null" },
        storagePath = optString("storage_path", ""),
        sha256Hash = optString("sha256_hash", ""),
        compressedBytes = optLong("compressed_bytes", 0L),
        mimeType = optString("mime_type", "image/jpeg"),
        caption = optString("caption", "").takeIf { it.isNotBlank() && it != "null" },
        uploadedByUid = optString("uploaded_by_uid", ""),
        uploadedByName = optString("uploaded_by_name", ""),
        createdAtIso = optString("created_at", ""),
    )

    fun JSONObject.toTaskEvent(): TaskEvent = TaskEvent(
        id = optString("id", ""),
        assignmentId = optString("assignment_id", "").takeIf { it.isNotBlank() && it != "null" },
        eventType = optString("event_type", ""),
        actorUid = optString("actor_uid", ""),
        actorName = optString("actor_name", ""),
        actorRole = optString("actor_role", ""),
        comment = optString("comment", "").takeIf { it.isNotBlank() && it != "null" },
        createdAtIso = optString("created_at", ""),
    )

    fun parseAnnouncementsPage(rawJson: String): List<AnnouncementItem> {
        val root = JSONObject(rawJson)
        val arr = root.optJSONArray("items") ?: return emptyList()
        return parseAnnouncementsArray(arr)
    }

    fun parseAnnouncementsArray(arr: JSONArray): List<AnnouncementItem> =
        List(arr.length()) { idx -> arr.optJSONObject(idx)?.toAnnouncementItem() }.filterNotNull()

    fun JSONObject.toAnnouncementItem(): AnnouncementItem {
        val targetsArr = optJSONArray("target_uids") ?: JSONArray()
        val readsArr = optJSONArray("reads") ?: JSONArray()
        val myRead = optJSONObject("my_read")
        return AnnouncementItem(
            id = optString("id", ""),
            organizationId = optString("organization_id", MATHERRAM_ORG_ID),
            title = optString("title", ""),
            message = optString("message", ""),
            priority = AnnouncementPriority.fromRaw(optString("priority", "NORMAL")),
            audienceType = AnnouncementAudience.fromRaw(optString("audience_type", "ALL")),
            requiresReadConfirmation = optBoolean("requires_read_confirmation", false),
            isActive = optBoolean("is_active", true),
            createdByUid = optString("created_by_uid", ""),
            createdByName = optString("created_by_name", ""),
            createdAtIso = optString("created_at", ""),
            updatedAtIso = optString("updated_at", ""),
            targetUids = List(targetsArr.length()) { i -> targetsArr.optString(i, "") }.filter { it.isNotBlank() },
            readCount = optInt("read_count", 0),
            myReadAtIso = myRead?.optString("read_at", "")?.takeIf { it.isNotBlank() && it != "null" },
            myConfirmedAtIso = myRead?.optString("confirmed_at", "")?.takeIf { it.isNotBlank() && it != "null" },
            reads = List(readsArr.length()) { i ->
                val r = readsArr.optJSONObject(i) ?: return@List null
                AnnouncementReadReceipt(
                    userId = r.optString("user_id", ""),
                    userName = r.optString("user_name", ""),
                    readAtIso = r.optString("read_at", ""),
                    confirmedAtIso = r.optString("confirmed_at", "").takeIf { it.isNotBlank() && it != "null" },
                )
            }.filterNotNull(),
        )
    }

    fun parseBadges(rawJson: String): InternalInboxBadges {
        val obj = JSONObject(rawJson)
        return InternalInboxBadges(
            pendingTasks = obj.optInt("pending_tasks", 0),
            reviewTasks = obj.optInt("review_tasks", 0),
            unreadAnnouncements = obj.optInt("unread_announcements", 0),
            pendingConfirmAnnouncements = obj.optInt("pending_confirm_announcements", 0),
        )
    }
}
