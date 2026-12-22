@file:OptIn(ExperimentalForeignApi::class)

package io.hiki.app

import io.hiki.app.data.KeyValueStorage
import io.hiki.storage.iosDataDirectory
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.writeToFile

/**
 * iOS [KeyValueStorage]: `settings.json` beside the databases, held in memory and replaced atomically on each write.
 * Not `NSUserDefaults`, which is part of every backup: restored on another device it would name accounts and databases
 * that aren't there. One instance per process ([shared]), used on the main thread.
 */
internal class IosFileStorage private constructor(private val path: String) : KeyValueStorage {
    private val values: MutableMap<String, String> = load()

    override fun read(key: String): String? = values[key]

    override fun write(key: String, value: String?) {
        val previous = if (value == null) values.remove(key) else values.put(key, value)
        if (previous == value) return
        val written = Json.encodeToString(SERIALIZER, values).encodeToByteArray().toNSData().writeToFile(path, atomically = true)
        if (!written) println("Hiki: could not write the settings file")
    }

    private fun load(): MutableMap<String, String> {
        val data: NSData = NSFileManager.defaultManager.contentsAtPath(path) ?: return mutableMapOf()
        return try {
            Json.decodeFromString(SERIALIZER, data.toByteArray().decodeToString()).toMutableMap()
        } catch (failure: SerializationException) {
            println("Hiki: the settings file is damaged; starting with defaults")
            mutableMapOf()
        }
    }

    companion object {
        private val SERIALIZER = MapSerializer(String.serializer(), String.serializer())

        val shared: IosFileStorage by lazy { IosFileStorage("${iosDataDirectory()}/settings.json") }
    }
}
