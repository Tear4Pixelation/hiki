package io.hiki.app.data

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

/**
 * Desktop [KeyValueStorage]: a small properties file in the data directory (`ui-settings.properties`
 * next to `client.db`). Loaded once; every write rewrites the file atomically (temp file + rename). The
 * settings are a few hundred bytes and change on user actions only, so writing synchronously is fine.
 */
class PropertiesFileStorage(private val file: File) : KeyValueStorage {
    private val properties = Properties().apply {
        try {
            if (file.isFile) file.inputStream().use(::load)
        } catch (failure: IOException) {
            println("Hiki: could not read ${file.path}: $failure")
        }
    }

    @Synchronized
    override fun read(key: String): String? = properties.getProperty(key)

    @Synchronized
    override fun write(key: String, value: String?) {
        if (value == null) properties.remove(key) else properties.setProperty(key, value)
        try {
            file.parentFile?.mkdirs()
            val temporary = File(file.parentFile, "${file.name}.tmp")
            temporary.outputStream().use { properties.store(it, "Hiki local UI settings (per device, not synced)") }
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (failure: IOException) {
            println("Hiki: could not write ${file.path}: $failure")
        }
    }

    companion object {
        const val FILE_NAME: String = "ui-settings.properties"
    }
}
