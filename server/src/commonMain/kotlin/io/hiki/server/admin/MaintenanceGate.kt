package io.hiki.server.admin

import io.hiki.server.admin.backups.Maintenance
import io.hiki.server.respondError
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.request.path
import io.ktor.server.response.header

class MaintenanceGateConfiguration {
    var maintenance: Maintenance? = null
}

/**
 * A33's maintenance mode during a whole-server restore: every request is answered 503 `maintenance` with
 * `Retry-After: 30` (a constant body made by the gate), except the static files the pages need. The restore's own request
 * is already past this point; sockets are closed by the restore.
 */
val MaintenanceGate = createApplicationPlugin("MaintenanceGate", ::MaintenanceGateConfiguration) {
    val maintenance = pluginConfig.maintenance
    onCall { call ->
        if (maintenance?.active != true) return@onCall
        val path = call.request.path()
        if (path.startsWith(AdminAssets.PREFIX) || path.startsWith("/_hiki/")) return@onCall
        call.response.header(HttpHeaders.RetryAfter, "30")
        call.respondError(HttpStatusCode.ServiceUnavailable, "maintenance")
    }
}
