package io.hiki.app.select

/**
 * The emoji the choice icon picker offers (ui-select.md "Emoji picker"), by section, each with its search words. A first
 * curated set (the mockup's 181); a full CLDR list can replace [sections] without changing the picker.
 */
object EmojiCatalog {
    data class Emoji(val glyph: String, val words: String)

    /** [icon] is a Material Symbols name for the section's tab. */
    data class Section(val name: String, val icon: String, val emoji: List<Emoji>)

    private fun section(name: String, icon: String, entries: String): Section =
        Section(name, icon, entries.split('|').map { entry -> Emoji(entry.substringBefore(' '), entry.substringAfter(' ')) })

    val sections: List<Section> = listOf(
        section("Status", "check_circle", "✅ done check|☑️ check box|❌ cross no|⛔ blocked stop|🚫 forbidden|⏳ waiting hourglass|⌛ time|🕒 clock later|🔥 hot fire urgent|⭐ star|🌟 star glow|💡 idea|🚀 launch rocket|🎯 goal target|📌 pin|🏁 finish flag|🚩 flag|⚠️ warning|❗ important|❓ question|💤 sleep backlog|🔒 locked|🧪 test|🐛 bug|🛠️ tools fix|📝 note todo|📦 package ship|📅 date|👀 review eyes"),
        section("Smileys & people", "sentiment_satisfied", "😀 grin|😃 smile|😄 happy|😁 beam|😆 laugh|😅 sweat|😂 joy|🙂 slight smile|😉 wink|😊 blush|😍 love|🤩 star struck|😎 cool|🤔 thinking|😐 neutral|😴 sleeping|😢 sad|😭 cry|😡 angry|🤯 mind blown|🥳 party|😇 angel|👍 thumbs up yes|👎 thumbs down no|👏 clap|🙌 hooray|🤝 deal|💪 strong|🙏 please|👋 wave|🧠 brain|👤 person|👥 people|🧑‍💻 developer|🧑‍🎓 student|🧑‍🏫 teacher"),
        section("Nature", "eco", "🌱 seedling new|🌿 herb|🍀 luck|🌳 tree|🌸 blossom|🌻 sunflower|🌙 moon night|☀️ sun|⛅ cloud|🌧️ rain|❄️ snow cold|🌊 wave water|🐶 dog|🐱 cat|🦊 fox|🐻 bear|🐼 panda|🐝 bee busy|🦋 butterfly|🐢 turtle slow"),
        section("Food", "restaurant", "🍎 apple|🍋 lemon|🍓 strawberry|🍇 grapes|🥑 avocado|🥕 carrot|🍞 bread|🧀 cheese|🍕 pizza|🍔 burger|🍜 noodles|🍣 sushi|🍰 cake|🍪 cookie|☕ coffee|🍵 tea|🍺 beer|🍷 wine"),
        section("Activities & travel", "sports_soccer", "⚽ football|🏀 basketball|🎾 tennis|🎮 game|🎲 dice|🎨 art design|🎵 music|🎬 film|📚 books docs|✈️ plane travel|🚗 car|🚲 bike|🏠 home|🏢 office|🏫 school|🏥 hospital|🗺️ map|🏖️ holiday"),
        section("Objects", "lightbulb", "💼 work|📁 folder|📎 clip|✏️ pencil|🖊️ pen|📐 ruler|💻 laptop|📱 phone|⌚ watch|📷 camera|🔑 key|🔔 bell|💰 money|💳 card|🧾 receipt|📊 chart|📈 up trend|📉 down trend|🧩 puzzle|🎁 gift"),
        section("Symbols", "emoji_symbols", "❤️ red heart|🧡 orange heart|💛 yellow heart|💚 green heart|💙 blue heart|💜 purple heart|🖤 black heart|🤍 white heart|🔴 red circle|🟠 orange circle|🟡 yellow circle|🟢 green circle|🔵 blue circle|🟣 purple circle|⚫ black circle|⚪ white circle|🟥 red square|🟩 green square|🟦 blue square|➕ plus|➖ minus|♻️ recycle|🔁 repeat|⬆️ up|⬇️ down|➡️ right|🆕 new|🆗 ok|🔝 top"),
        section("Flags", "flag", "🏳️ white flag|🏴 black flag|🏳️‍🌈 rainbow|🇩🇪 germany|🇬🇧 uk|🇺🇸 usa|🇫🇷 france|🇪🇸 spain|🇮🇹 italy|🇯🇵 japan|🇪🇺 europe"),
    )

    val count: Int get() = sections.sumOf { it.emoji.size }

    /** The emoji whose words contain [query] (lowercase, trimmed), in catalogue order. */
    fun search(query: String): List<Emoji> {
        val wanted = query.trim().lowercase()
        if (wanted.isEmpty()) return emptyList()
        return sections.flatMap { it.emoji }.filter { wanted in it.words }
    }
}
