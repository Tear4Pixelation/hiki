package io.hiki.app.sharing

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.PropertyAccess
import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.accounts.PersonKinds
import io.hiki.core.accounts.PersonSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Property access in the share dialog (ui-share.md §1.10) over the stub, which stores it with the entries like the server. */
class PropertyAccessTest {
    private fun ShareDialogState.anna() = response!!.people.first { it.subject.id == StubShareBackend.ANNA }
    private fun ShareDialogState.ben() = response!!.people.first { it.subject.id == StubShareBackend.BEN }

    @Test
    fun restrictionTextsFollowTheLevel() {
        assertEquals("Properties hidden", propertyRestrictionText(AccessLevel.View, PropertyAccess.Hidden))
        assertNull(propertyRestrictionText(AccessLevel.View, PropertyAccess.Read))
        assertEquals("Properties read-only", propertyRestrictionText(AccessLevel.Edit, PropertyAccess.Read))
        assertNull(propertyRestrictionText(AccessLevel.Edit, PropertyAccess.Edit))
        assertNull(propertyRestrictionText(AccessLevel.Full, PropertyAccess.Hidden))
        assertEquals("Can edit, properties read-only", accessSummary(AccessLevel.Edit, PropertyAccess.Read))
        assertEquals("Can view", accessSummary(AccessLevel.View, PropertyAccess.Edit))
        // View off takes edit with it.
        assertEquals(PropertyAccess.Hidden, propertyAccessOf(canView = false, canEdit = true))
    }

    @Test
    fun guestRowsCarryTheServersFieldsAndMembersStayAsBefore() {
        val state = stubDialogState()
        assertTrue(state.anna().outsideWorkspace)
        assertEquals(PropertyAccess.Read, state.anna().shownPropertyAccess) // a guest's default
        assertFalse(state.ben().hasPropertyPanel)
        state.setPersonPropertyAccess(state.anna(), PropertyAccess.Hidden)
        assertEquals(PropertyAccess.Hidden, state.anna().shownPropertyAccess)
        assertEquals("@anna.n · Properties hidden", personSupport(state.anna(), stubTitles::get))
        assertEquals("@ben.h · via Projects", personSupport(state.ben(), stubTitles::get))
    }

    @Test
    fun aLevelChangeKeepsTheStoredPropertyAccess() {
        val state = stubDialogState()
        state.setPersonPropertyAccess(state.anna(), PropertyAccess.Hidden)
        state.setPersonLevel(state.anna(), AccessLevel.Edit, keepMenuOpen = true)
        assertEquals(WireLevels.EDIT, state.anna().level)
        assertEquals(PropertyAccess.Hidden, state.anna().shownPropertyAccess)
    }

    @Test
    fun loweringPropertyAccessOffersUndo() {
        val host = RecordingShareHost().apply { useActions = true }
        val state = stubDialogState(host = host)
        val anna = state.anna()
        state.setPersonPropertyAccess(anna, PropertyAccess.Hidden)
        assertEquals("Anna Novak: ${accessSummary(levelOfWire(anna.level), PropertyAccess.Hidden)}" to "Undo", host.snackbars.last())
        assertEquals(PropertyAccess.Read, state.anna().shownPropertyAccess)
    }

    @Test
    fun aLevelPickKeepsTheMenuOpenForPeopleOutsideTheWorkspace() {
        val state = stubDialogState()
        state.openMenu = OpenMenu.Person(state.anna().subject)
        state.setPersonLevel(state.anna(), AccessLevel.Edit, keepMenuOpen = true)
        assertEquals(OpenMenu.Person(state.anna().subject), state.openMenu)
        state.setPersonLevel(state.anna(), null, keepMenuOpen = true)
        assertNull(state.openMenu)
    }

    @Test
    fun linksSayTheirRestrictionFirstAndStoreIt() {
        val state = stubDialogState()
        val link = state.response!!.links.first { it.linkId == "l1" }
        assertEquals(PropertyAccess.Hidden, link.shownPropertyAccess, "an Anyone link's default")
        assertFalse(link.propertyAccessExplicit)
        assertEquals("Properties hidden · Password · Until 1 December", linkSupport(link, stubTitles::get, ::dayMonth, "Properties hidden"))
        state.setLinkPropertyAccess(link, PropertyAccess.Read)
        val stored = state.response!!.links.first { it.linkId == "l1" }
        assertEquals(PropertyAccess.Read, stored.shownPropertyAccess)
        assertTrue(stored.propertyAccessExplicit, "set in the level menu: explicit")
    }

    /** §1.7 section 3 (decided by the user 2026-11-21): untouched the checkboxes follow the audience; touched they stick. */
    @Test
    fun theNewLinkEditorFollowsTheAudienceUntilTouched() {
        val backend = StubShareBackend()
        val state = stubDialogState(backend)
        state.openNewLink()
        val editor = state.linkEditor!!
        assertEquals(LinkAudiences.ORG_MEMBERS, editor.audience)
        assertEquals(PropertyAccess.Read, editor.propertyAccess, "Members: can view")
        state.chooseAudience(LinkAudiences.ANYONE)
        assertEquals(PropertyAccess.Hidden, editor.propertyAccess)
        state.chooseAudience(LinkAudiences.SIGNED_IN)
        assertEquals(PropertyAccess.Hidden, editor.propertyAccess)
        state.chooseAudience(LinkAudiences.ADMINS)
        assertEquals(PropertyAccess.Read, editor.propertyAccess)
        assertFalse(editor.propertyAccessExplicit)
        // Untouched: created without a value, the link keeps following its audience.
        state.createLink()
        val untouched = state.response!!.links.first { it.linkId == editor.linkId }
        assertFalse(untouched.propertyAccessExplicit)
        assertEquals(PropertyAccess.Read, untouched.shownPropertyAccess)
        state.closeLinkEditor()

        state.openNewLink()
        val touched = state.linkEditor!!
        state.chooseLinkLevel(WireLevels.EDIT)
        state.chooseLinkPropertyAccess(propertyAccessOf(canView = true, canEdit = true))
        assertEquals(PropertyAccess.Edit, touched.propertyAccess)
        state.chooseAudience(LinkAudiences.ANYONE)
        assertEquals(PropertyAccess.Edit, touched.propertyAccess, "touched: kept through audience changes")
        // View off takes edit with it; on again leaves edit off.
        state.chooseLinkPropertyAccess(propertyAccessOf(canView = false, canEdit = false))
        assertEquals(PropertyAccess.Hidden, touched.propertyAccess)
        state.chooseLinkPropertyAccess(propertyAccessOf(canView = true, canEdit = false))
        assertEquals(PropertyAccess.Read, touched.propertyAccess)
        state.chooseAudience(LinkAudiences.SIGNED_IN)
        state.createLink()
        val created = state.response!!.links.first { it.linkId == touched.linkId }
        assertTrue(created.propertyAccessExplicit)
        assertEquals(PropertyAccess.Read, created.shownPropertyAccess, "sent explicitly, not the Signed-in default")
    }

    @Test
    fun anExistingLinkFollowsItsAudienceUntilItsPropertyAccessIsSet() {
        val state = stubDialogState()
        state.openLinkSettings(state.response!!.links.first { it.linkId == "l1" })
        val editor = state.linkEditor!!
        assertEquals(PropertyAccess.Hidden, editor.propertyAccess)
        state.chooseAudience(LinkAudiences.ORG_MEMBERS)
        assertEquals(PropertyAccess.Read, editor.propertyAccess)
        assertEquals(PropertyAccess.Read, state.response!!.links.first { it.linkId == "l1" }.shownPropertyAccess, "the stub follows the audience too")
        state.chooseLinkPropertyAccess(PropertyAccess.Hidden)
        assertTrue(editor.propertyAccessExplicit)
        state.chooseAudience(LinkAudiences.ADMINS)
        assertEquals(PropertyAccess.Hidden, editor.propertyAccess)
        val link = state.response!!.links.first { it.linkId == "l1" }
        assertEquals(PropertyAccess.Hidden, link.shownPropertyAccess, "explicit: kept by the stub")
        assertTrue(link.propertyAccessExplicit)
    }

    @Test
    fun pickerDefaultsFollowWhoIsPickedAndAreSent() {
        val state = stubDialogState(StubShareBackend(people = StubShareBackend.defaultPeople() + StubPerson("u-nina", "Nina Berg", "nina.b", PersonKinds.ORG_MEMBER)))
        state.pick(PersonSummary("u-nina", "nina.b", "Nina Berg", PersonKinds.ORG_MEMBER))
        assertEquals(AccessLevel.Edit, state.picker.level)
        assertEquals(PropertyAccess.Edit, state.picker.propertyAccess)
        assertTrue(state.picker.anyOutsideWorkspace)
        state.pick(PersonSummary(StubShareBackend.SAM, "sam.reed", "Sam Reed", PersonKinds.USER))
        assertEquals(AccessLevel.View, state.picker.level)
        assertEquals(PropertyAccess.Read, state.picker.propertyAccess)
        state.openMenu = OpenMenu.PickerLevel
        state.choosePickerLevel(AccessLevel.Edit)
        assertEquals(OpenMenu.PickerLevel, state.openMenu)
        state.sharePicked()
        val nina = state.response!!.people.first { it.subject.id == "u-nina" }
        assertTrue(nina.fromOrganization)
        assertEquals(PropertyAccess.Read, nina.shownPropertyAccess) // what the button showed, sent explicitly
        assertEquals("@nina.b · Properties read-only", personSupport(nina, stubTitles::get))
    }

    @Test
    fun membersInThePickerGetNoPropertyOptions() {
        val state = stubDialogState()
        state.pick(PersonSummary(StubShareBackend.MIRA, "mira.k", "Mira Kovač", PersonKinds.MEMBER))
        assertFalse(state.picker.anyOutsideWorkspace)
        state.openMenu = OpenMenu.PickerLevel
        state.choosePickerLevel(AccessLevel.View)
        assertNull(state.openMenu)
    }
}
