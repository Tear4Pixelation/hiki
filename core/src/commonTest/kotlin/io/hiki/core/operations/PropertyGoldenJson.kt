package io.hiki.core.operations

import io.hiki.core.model.ChoiceId
import io.hiki.core.model.ElementId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.operations.OperationFixtures.Companion.position
import io.hiki.core.operations.OperationFixtures.Companion.uuid

/**
 * Golden JSON of the property kinds (docs/properties.md §2). These strings are the wire format: a failing test means
 * the format changed, which must never happen for a released kind.
 */
object PropertyGoldenJson {
    private val pageId = PageId(uuid(1))
    private val typeId = TypeId(uuid(4))
    private val otherTypeId = TypeId(uuid(5))
    private val propertyId = PropertyId(uuid(6))
    private val elementId = ElementId(uuid(7))
    private val choiceId = ChoiceId(uuid(8))
    private val path = ValuePath.of(PathSegment.Property(propertyId), PathSegment.Element(elementId), PathSegment.Name("city"))
    private const val PATH_JSON = """["p:00000000-0000-7000-8000-000000000006","e:00000000-0000-7000-8000-000000000007","n:city"]"""
    private const val MARK = "00000000-0000-7000-8000-00000000000a#2"

    val golden: Map<String, Pair<Change, String>> = mapOf(
        "type.create" to (Change.TypeCreate(typeId, "Book") to """{"kind":"type.create","typeId":"${uuid(4)}","name":"Book"}"""),
        "type.rename" to (Change.TypeRename(typeId, "Novel") to """{"kind":"type.rename","typeId":"${uuid(4)}","name":"Novel"}"""),
        "type.delete" to (Change.TypeDelete(typeId) to """{"kind":"type.delete","typeId":"${uuid(4)}"}"""),
        "type.restore" to (Change.TypeRestore(typeId) to """{"kind":"type.restore","typeId":"${uuid(4)}"}"""),
        "type.createDescription" to (
            Change.TypeCreateDescription(typeId, descriptionPageIdOf(typeId)) to
                """{"kind":"type.createDescription","typeId":"${uuid(4)}","pageId":"${descriptionPageIdOf(typeId)}"}"""
            ),
        "page.copyBlocks" to (
            Change.PageCopyBlocks(pageId, PageId(uuid(2))) to
                """{"kind":"page.copyBlocks","fromPageId":"${uuid(1)}","toPageId":"${uuid(2)}"}"""
            ),
        "type.setIcon" to (
            Change.TypeSetIcon(typeId, "menu_book") to """{"kind":"type.setIcon","typeId":"${uuid(4)}","icon":"menu_book"}"""
            ),
        "page.moveType" to (
            Change.PageMoveType(pageId, typeId, position("a1")) to
                """{"kind":"page.moveType","pageId":"${uuid(1)}","typeId":"${uuid(4)}","position":"a1"}"""
            ),
        "value.declare" to (
            Change.ValueDeclare(pageId, ValuePath.of(PathSegment.Name("pages")), ValueType.Number) to
                """{"kind":"value.declare","pageId":"${uuid(1)}","path":["n:pages"],"valueType":{"kind":"number"}}"""
            ),
        "type.releaseValues" to (
            Change.TypeReleaseValues(typeId, keepValues = true) to """{"kind":"type.releaseValues","typeId":"${uuid(4)}","keepValues":true}"""
            ),
        "property.create" to (
            Change.PropertyCreate(
                propertyId, typeId, "reviews", ValueType.ListOf(ValueType.TypeRef(otherTypeId)),
                mayBeEmpty = true, shareable = false, defaultValue = PropertyValue.ListValue, position = position("a0"),
            ) to """{"kind":"property.create","propertyId":"${uuid(6)}","typeId":"${uuid(4)}","name":"reviews",""" +
                """"valueType":{"kind":"list","element":{"kind":"type","typeId":"${uuid(5)}"}},"mayBeEmpty":true,""" +
                """"shareable":false,"defaultValue":{"kind":"list"},"position":"a0"}"""
            ),
        "property.createChild" to (
            Change.PropertyCreateChild(
                PropertyId(uuid(9)), propertyId, "num", ValueType.Text,
                mayBeEmpty = false, shareable = true, defaultValue = PropertyValue.Text("0"), position = position("a1"),
            ) to """{"kind":"property.createChild","propertyId":"${uuid(9)}","parentId":"${uuid(6)}","name":"num",""" +
                """"valueType":{"kind":"text"},"mayBeEmpty":false,"shareable":true,"defaultValue":{"kind":"text","text":"0"},""" +
                """"position":"a1"}"""
            ),
        "property.setPreviewName" to (
            Change.PropertySetPreviewName(propertyId, "KA number") to
                """{"kind":"property.setPreviewName","propertyId":"${uuid(6)}","previewName":"KA number"}"""
            ),
        "property.rename" to (
            Change.PropertyRename(propertyId, "due") to """{"kind":"property.rename","propertyId":"${uuid(6)}","name":"due"}"""
            ),
        "property.renameWithValues" to (
            Change.PropertyRenameWithValues(propertyId, "deadline") to
                """{"kind":"property.renameWithValues","propertyId":"${uuid(6)}","name":"deadline"}"""
            ),
        "property.setValueType" to (
            Change.PropertySetValueType(propertyId, ValueType.Select(listOf(SelectChoice(choiceId, "High")))) to
                """{"kind":"property.setValueType","propertyId":"${uuid(6)}",""" +
                """"valueType":{"kind":"select","choices":[{"id":"${uuid(8)}","label":"High"}]}}"""
            ),
        "property.moveChoice" to (
            Change.PropertyMoveChoice(propertyId, choiceId, ChoiceId(uuid(9))) to
                """{"kind":"property.moveChoice","propertyId":"${uuid(6)}","choiceId":"${uuid(8)}","afterChoiceId":"${uuid(9)}"}"""
            ),
        "property.setChoiceColor" to (
            Change.PropertySetChoiceColor(propertyId, choiceId, "#3a7bd5") to
                """{"kind":"property.setChoiceColor","propertyId":"${uuid(6)}","choiceId":"${uuid(8)}","color":"#3a7bd5"}"""
            ),
        "property.renameChoice" to (
            Change.PropertyRenameChoice(propertyId, choiceId, "Doing") to
                """{"kind":"property.renameChoice","propertyId":"${uuid(6)}","choiceId":"${uuid(8)}","label":"Doing"}"""
            ),
        "property.setChoiceIcon" to (
            Change.PropertySetChoiceIcon(propertyId, choiceId, "🔥") to
                """{"kind":"property.setChoiceIcon","propertyId":"${uuid(6)}","choiceId":"${uuid(8)}","icon":"🔥"}"""
            ),
        "property.setMayBeEmpty" to (
            Change.PropertySetMayBeEmpty(propertyId, true) to
                """{"kind":"property.setMayBeEmpty","propertyId":"${uuid(6)}","mayBeEmpty":true}"""
            ),
        "property.setShareable" to (
            Change.PropertySetShareable(propertyId, true) to
                """{"kind":"property.setShareable","propertyId":"${uuid(6)}","shareable":true}"""
            ),
        "property.setDefault" to (
            Change.PropertySetDefault(propertyId, PropertyValue.Number("2.5")) to
                """{"kind":"property.setDefault","propertyId":"${uuid(6)}","defaultValue":{"kind":"number","number":"2.5"}}"""
            ),
        "property.move" to (
            Change.PropertyMove(propertyId, position("a1")) to """{"kind":"property.move","propertyId":"${uuid(6)}","position":"a1"}"""
            ),
        "property.delete" to (Change.PropertyDelete(propertyId) to """{"kind":"property.delete","propertyId":"${uuid(6)}"}"""),
        "property.restore" to (Change.PropertyRestore(propertyId) to """{"kind":"property.restore","propertyId":"${uuid(6)}"}"""),
        "property.fillMissing" to (
            Change.PropertyFillMissing(propertyId, PropertyValue.Empty) to
                """{"kind":"property.fillMissing","propertyId":"${uuid(6)}","value":{"kind":"empty"}}"""
            ),
        "property.deleteValues" to (
            Change.PropertyDeleteValues(propertyId) to """{"kind":"property.deleteValues","propertyId":"${uuid(6)}"}"""
            ),
        "property.convertValues" to (
            Change.PropertyConvertValues(propertyId, ValueType.Text, ValueType.Number) to
                """{"kind":"property.convertValues","propertyId":"${uuid(6)}","fromType":{"kind":"text"},"toType":{"kind":"number"}}"""
            ),
        "property.nestValues" to (
            Change.PropertyNestValues(propertyId, ValueType.Text, PropertyId(uuid(7))) to
                """{"kind":"property.nestValues","propertyId":"${uuid(6)}","fromType":{"kind":"text"},"childId":"${uuid(7)}"}"""
            ),
        "property.setNestedInto" to (
            Change.PropertySetNestedInto(propertyId, PropertyId(uuid(7))) to
                """{"kind":"property.setNestedInto","propertyId":"${uuid(6)}","childId":"${uuid(7)}"}"""
            ),
        // Computed properties (docs/databases.md D5.2).
        "property.setFormula" to (
            Change.PropertySetFormula(propertyId, io.hiki.core.databases.StoredCode("this.writtenWeight * 2")) to
                """{"kind":"property.setFormula","propertyId":"${uuid(6)}","formula":{"text":"this.writtenWeight * 2","v":1}}"""
            ),
        "property.releaseValues" to (
            Change.PropertyReleaseValues(propertyId, keepValues = true) to
                """{"kind":"property.releaseValues","propertyId":"${uuid(6)}","keepValues":true}"""
            ),
        "property.relocateValues" to (
            Change.PropertyRelocateValues(propertyId, toShareable = true) to
                """{"kind":"property.relocateValues","propertyId":"${uuid(6)}","toShareable":true}"""
            ),
        "property.adoptValues" to (
            Change.PropertyAdoptValues(propertyId, pageId) to
                """{"kind":"property.adoptValues","propertyId":"${uuid(6)}","pageId":"${uuid(1)}"}"""
            ),
        "property.setPreview" to (
            Change.PropertySetPreview(propertyId, preview = true) to
                """{"kind":"property.setPreview","propertyId":"${uuid(6)}","preview":true}"""
            ),
        "page.setPreview" to (
            Change.PageSetPreview(pageId, ValuePath.of(PathSegment.Shared("due", "date")), show = false) to
                """{"kind":"page.setPreview","pageId":"${uuid(1)}","path":["s:date:due"],"show":false}"""
            ),
        "value.revertBulk" to (Change.ValueRevertBulk(MARK) to """{"kind":"value.revertBulk","mark":"$MARK"}"""),
        "page.addType" to (
            Change.PageAddType(pageId, typeId) to """{"kind":"page.addType","pageId":"${uuid(1)}","typeId":"${uuid(4)}"}"""
            ),
        "page.removeType" to (
            Change.PageRemoveType(pageId, typeId) to """{"kind":"page.removeType","pageId":"${uuid(1)}","typeId":"${uuid(4)}"}"""
            ),
        "value.set" to (
            Change.ValueSet(pageId, path, PropertyValue.Text("Berlin"), position = null, baseVersion = 3) to
                """{"kind":"value.set","pageId":"${uuid(1)}","path":$PATH_JSON,"value":{"kind":"text","text":"Berlin"},""" +
                """"position":null,"baseVersion":3}"""
            ),
        "value.move" to (
            Change.ValueMove(pageId, path, position("a2")) to
                """{"kind":"value.move","pageId":"${uuid(1)}","path":$PATH_JSON,"position":"a2"}"""
            ),
        "value.delete" to (Change.ValueDelete(pageId, path) to """{"kind":"value.delete","pageId":"${uuid(1)}","path":$PATH_JSON}"""),
        "value.restore" to (Change.ValueRestore(pageId, path) to """{"kind":"value.restore","pageId":"${uuid(1)}","path":$PATH_JSON}"""),
        "value.rekey" to (
            Change.ValueRekey(pageId, ValuePath.of(PathSegment.Name("adress")), ValuePath.of(PathSegment.Name("address"))) to
                """{"kind":"value.rekey","pageId":"${uuid(1)}","fromPath":["n:adress"],"toPath":["n:address"]}"""
            ),
    )
}
