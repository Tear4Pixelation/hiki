package io.hiki.server.accounts

import io.hiki.core.access.UserId
import io.hiki.core.accounts.AccountPreferences
import io.hiki.core.accounts.PreferencesPatch
import io.hiki.core.accounts.PreferencesResponse
import io.hiki.core.accounts.SpellingAccountData
import io.hiki.core.accounts.SpellingPatch
import io.hiki.core.accounts.SpellingResponse
import io.hiki.core.sync.SyncErrors
import io.hiki.server.JsonLimits
import io.hiki.server.Principal
import io.hiki.server.hikiPrincipal
import io.hiki.server.respondError
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException

/**
 * The user's own preferences (ui-settings.md §8.2; hosted mode), and what they taught the spell checker (§8.2a). Registered inside `authenticated`, so the request
 * already carries a valid session (agents and link sessions never get here: their route allowlists refuse them first)
 * and `PATCH` counts against the access-command limit (120 a minute per user), like the consent routes. Only a signed-in
 * user ([Principal.User]) is answered, always about themselves; anyone else gets the generic 404.
 *
 * | Route | Answers |
 * |---|---|
 * | `GET /api/v1/me/preferences` | [PreferencesResponse] |
 * | `PATCH /api/v1/me/preferences` [PreferencesPatch] (JSON only) | [PreferencesResponse]; 400 `unknownPreference`, `preferenceTooLarge`, `invalidPreference`, `tooManyPreferences`, `invalidBody`; 415 `jsonRequired` |
 * | `GET /api/v1/me/spelling` | [SpellingResponse] |
 * | `PATCH /api/v1/me/spelling` [SpellingPatch] (JSON only) | [SpellingResponse]; 400 `tooManySpellingChanges`, `invalidBody`; 415 `jsonRequired` |
 */
internal fun Route.preferenceRoutes(accounts: Accounts) {
    get(AccountPreferences.PATH) {
        val user = call.preferenceUser() ?: return@get
        call.respondAuthJson(PreferencesResponse.serializer(), accounts.preferences.read(user))
    }
    patch(AccountPreferences.PATH) {
        val user = call.preferenceUser() ?: return@patch
        val patch = call.receivePatch(PreferencesPatch.serializer()) ?: return@patch
        when (val result = accounts.preferences.change(user, patch)) {
            is PreferenceChange.Done -> call.respondAuthJson(PreferencesResponse.serializer(), result.response)
            is PreferenceChange.Refused -> call.respondError(HttpStatusCode.BadRequest, result.error)
        }
    }
    get(SpellingAccountData.PATH) {
        val user = call.preferenceUser() ?: return@get
        call.respondAuthJson(SpellingResponse.serializer(), accounts.spelling.read(user))
    }
    patch(SpellingAccountData.PATH) {
        val user = call.preferenceUser() ?: return@patch
        val patch = call.receivePatch(SpellingPatch.serializer()) ?: return@patch
        val response = accounts.spelling.change(user, patch)
        if (response == null) {
            call.respondError(HttpStatusCode.BadRequest, SpellingAccountData.TOO_MANY_CHANGES)
        } else {
            call.respondAuthJson(SpellingResponse.serializer(), response)
        }
    }
}

private suspend fun ApplicationCall.preferenceUser(): UserId? {
    val user = (hikiPrincipal as? Principal.User)?.userId
    if (user == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    return user
}

/** The body as a [Patch]: JSON only (a cross-site form can't send it), depth-limited; else 415 or 400. */
private suspend fun <Patch> ApplicationCall.receivePatch(serializer: KSerializer<Patch>): Patch? {
    if (!request.contentType().match(ContentType.Application.Json)) {
        respondError(HttpStatusCode.UnsupportedMediaType, "jsonRequired")
        return null
    }
    val text = receiveText()
    if (JsonLimits.exceedsJsonDepth(text)) {
        respondError(HttpStatusCode.BadRequest, "invalidBody")
        return null
    }
    return try {
        authJson.decodeFromString(serializer, text)
    } catch (failure: SerializationException) {
        respondError(HttpStatusCode.BadRequest, "invalidBody")
        null
    } catch (failure: IllegalArgumentException) {
        respondError(HttpStatusCode.BadRequest, "invalidBody")
        null
    }
}
