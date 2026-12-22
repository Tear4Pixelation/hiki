package io.hiki.core.reminders

import kotlinx.serialization.Serializable

/*
 * The signed-in user's own reminders (docs/scheduler.md §2.6, Q3 "Reminders" in the Inbox), hosted mode only:
 *
 * | Route | Answers |
 * |---|---|
 * | `GET /api/v1/me/reminders` | [RemindersResponse]: the user's tag and their reminders on pages they can View now (done ones too; cancelled ones are gone) |
 * | `POST /api/v1/me/reminders/snooze` [ReminderSnoozeRequest] | [ReminderItem]; 404 when it isn't the caller's, or its page isn't visible to them now |
 * | `POST /api/v1/me/reminders/done` [ReminderIdRequest] | [ReminderItem]; 404 likewise |
 * | `POST /api/v1/me/reminders/undone` [ReminderIdRequest] | [ReminderItem] back to upcoming (time ahead) or fired; 404 likewise |
 *
 * State lives on the server (§2.2): marking a reminder done or snoozing it never edits the page.
 */
object RemindersApi {
    const val PATH: String = "/api/v1/me/reminders"
    const val SNOOZE_PATH: String = "/api/v1/me/reminders/snooze"
    const val DONE_PATH: String = "/api/v1/me/reminders/done"

    /** Scheduler review round 1: "Mark as not done" (an older server answers 404; the app then shows the server's state). */
    const val UNDONE_PATH: String = "/api/v1/me/reminders/undone"

    /** Review round 1: Remind me on a date property's value ([ValueReminderRequest]); answers [ValueReminderResponse]. */
    const val VALUE_PATH: String = "/api/v1/me/reminders/value"
}

/** A reminder's lifecycle as its recipient sees it (§2.6). Wire value: the lowercase name. */
enum class ReminderState {
    Upcoming, Snoozed, Fired, Done;

    val wire: String get() = name.lowercase()

    companion object {
        fun fromWire(value: String?): ReminderState? = entries.firstOrNull { it.wire == value }
    }
}

/**
 * One reminder: [id] is its job id and Inbox source key (`reminder:<ws>:<chipId>`); [url] the chip's `hiki:date/…` as
 * last committed; [dueAt] the chip's time, [nextAt] when it fires next (a snooze moves only this); [pageTitle] as the
 * user sees it now (in the list; null in the answer to a change). Only reminders on pages the user can View now are
 * listed or answered (security fix 2026-12-05): one whose page or workspace they lost is left out, its id 404, until
 * access comes back.
 */
@Serializable
data class ReminderItem(
    val id: String,
    val workspaceId: String,
    val pageId: String,
    val blockId: String,
    val url: String,
    val state: String,
    val dueAt: Long,
    val nextAt: Long,
    val excerpt: String? = null,
    val pageTitle: String? = null,
    val firedAt: Long? = null,
    /**
     * Set for a date property's reminder (review round 1): the value row's id (`<pageId>:<path>`), whose date it
     * follows; [blockId] is then empty.
     */
    val valueId: String? = null,
)

@Serializable
data class RemindersResponse(
    /** The user's reminder tag (`&remind=<tag>` in their chips). */
    val tag: String,
    val items: List<ReminderItem> = emptyList(),
)

@Serializable
data class ReminderSnoozeRequest(val id: String, val until: Long)

@Serializable
data class ReminderIdRequest(val id: String)

/**
 * Turns the caller's reminder on a date property's value on or off (review round 1). The value stays a plain date for
 * everyone (nothing is written into it: the reminder is the caller's own, as a chip's opaque tag makes it, §8); the
 * server keeps it in the caller's scheduler row, re-times it when the value changes and cancels it when the value is
 * cleared or isn't a date any more. [url] is the value as a `hiki:date/…` link in the caller's zone (all day: 09:00 at
 * its offset), [valueId] the value row (`<pageId>:<path>`), [excerpt] what the Inbox row says (the property's name).
 */
@Serializable
data class ValueReminderRequest(
    val workspaceId: String,
    val pageId: String,
    val valueId: String,
    val on: Boolean,
    val url: String? = null,
    val excerpt: String? = null,
)

@Serializable
data class ValueReminderResponse(val item: ReminderItem? = null)
