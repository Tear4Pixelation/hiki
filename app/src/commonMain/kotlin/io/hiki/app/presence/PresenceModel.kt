package io.hiki.app.presence

import io.hiki.core.sync.PresenceColors
import io.hiki.core.sync.PresenceViewer
import io.hiki.core.sync.isAnonymousLinkGuestName
import io.hiki.core.sync.typedLinkGuestName

/*
 * Presence's facepile (hiki/docs/ui-presence.md, alternative A, approved 2026-11-18): who else is on the open page,
 * as overlapping 28 dp avatars in the content top bar before Share. This file is the pure part: viewers → what the
 * facepile shows. The composables are in PresenceFacepile.kt.
 */

/** How many avatars show before "+N": 3 on desktop, 2 on a phone (four people show all four: "+1" takes the same room). */
object FacepileLimits {
    const val WIDE: Int = 3
    const val COMPACT: Int = 2

    fun of(compact: Boolean): Int = if (compact) COMPACT else WIDE
}

/** One person in the facepile or its list. */
data class FacepilePerson(
    val id: String,
    /** "Anna Novak", "Visitor", "Lukas (visitor)". */
    val name: String,
    /** The one letter in the circle (a named guest: of the name they typed); empty for an anonymous guest (`person` glyph). */
    val letter: String,
    /** 0 until [PresenceColors.COUNT]; unused for guests (they take the grey guest circle). */
    val colorIndex: Int,
    val guest: Boolean,
) {
    /** An anonymous link holder: the grey circle with the `person` glyph. */
    val anonymous: Boolean get() = guest && letter.isEmpty()

    /** The list's subline: "Viewing now", or "Visitor via a link". */
    val subline: String get() = if (guest) "Visitor via a link" else "Viewing now"
}

/**
 * What the facepile shows: [shown] avatars, then "+[overflow]" standing for [overflowNames]; [selfHidden] adds the
 * `visibility_off` glyph ("Others don't see you here"). [everyone] is the list behind a click, in arrival order.
 */
data class FacepileModel(
    val everyone: List<FacepilePerson>,
    val shown: List<FacepilePerson>,
    val overflow: Int,
    val selfHidden: Boolean,
) {
    val overflowNames: List<String> get() = everyone.drop(shown.size).map { it.name }

    /** The button's one accessible label: "On this page: Anna Novak, Ben Hartmann, Mira Okafor". */
    val label: String get() = "On this page: " + everyone.joinToString(", ") { it.name }

    /** The menu's group label: "On this page · 3". */
    val listLabel: String get() = "On this page · ${everyone.size}"
}

/**
 * The facepile for [viewers] (`SessionSync.viewersOf`, arrival order); null when nobody else is there (nothing shows,
 * not even the `visibility_off` glyph). One avatar per person: a repeated id keeps its first place. [showMe] is
 * "Show others when I'm on a page"; off adds the glyph.
 */
fun facepileModel(viewers: List<PresenceViewer>, compact: Boolean, showMe: Boolean): FacepileModel? {
    // Anonymous link guests are numbered in arrival order: "Visitor", "Visitor 2" (ui-rtc-carets.md OQ 5).
    var anonymousGuests = 0
    val everyone = viewers.distinctBy { it.id }.map(::facepilePerson).map { person ->
        if (!person.anonymous) return@map person
        anonymousGuests++
        person.copy(name = if (anonymousGuests == 1) "Visitor" else "Visitor $anonymousGuests")
    }
    if (everyone.isEmpty()) return null
    val limit = FacepileLimits.of(compact)
    val shown = if (everyone.size > limit + 1) everyone.take(limit) else everyone
    return FacepileModel(everyone = everyone, shown = shown, overflow = everyone.size - shown.size, selfHidden = !showMe)
}

/** [viewer] as the facepile draws them: an anonymous link holder has no letter. */
fun facepilePerson(viewer: PresenceViewer): FacepilePerson {
    val anonymous = viewer.guest && isAnonymousLinkGuestName(viewer.displayName)
    val typedName = if (viewer.guest) typedLinkGuestName(viewer.displayName) else viewer.displayName
    return FacepilePerson(
        id = viewer.id,
        name = viewer.displayName,
        letter = if (anonymous) "" else presenceLetter(typedName),
        colorIndex = viewer.colorIndex.mod(PresenceColors.COUNT),
        guest = viewer.guest,
    )
}

/** The first letter or digit of [name], upper-cased ("?" when it has none): presence draws one letter (open question 2). */
fun presenceLetter(name: String): String {
    val character = name.firstOrNull { it.isLetterOrDigit() } ?: return "?"
    return character.uppercase()
}
