package dev.astoris.ursa.core.network

import dev.astoris.ursa.data.model.CertInfo
import dev.astoris.ursa.data.model.Heartbeat
import dev.astoris.ursa.data.model.ManagedPushNotification
import dev.astoris.ursa.data.model.KumaDockerHost
import dev.astoris.ursa.data.model.KumaGameType
import dev.astoris.ursa.data.model.KumaPm2Process
import dev.astoris.ursa.data.model.KumaNotification
import dev.astoris.ursa.data.model.KumaRemoteBrowser
import dev.astoris.ursa.data.model.KumaTag
import dev.astoris.ursa.data.model.Monitor
import dev.astoris.ursa.data.model.MonitorChartPoint
import dev.astoris.ursa.data.model.MonitorStatus
import dev.astoris.ursa.data.model.MonitorTagAssignment
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Pure normalization of Uptime Kuma wire payloads into domain models. Kept free of
 * Android/Socket.IO types (operates on kotlinx JsonObject) so it is unit-testable on
 * the JVM. Shapes verified live against Kuma 2.5.3 - see docs/references/uptime-kuma-api.mdx.
 */
object KumaParse {

    /** v3 batches the latest heartbeat for each monitor at login. */
    fun beatLists(obj: JsonObject): Map<Int, List<Heartbeat>> = buildMap {
        for ((key, value) in obj) {
            val id = key.toIntOrNull()?.takeIf { it > 0 } ?: continue
            val rows = value as? JsonArray ?: continue
            put(id, beatRows(rows).filter { it.monitorId == id })
        }
    }

    /** Public server metadata emitted by Kuma's unauthenticated `info` event. */
    fun serverVersion(obj: JsonObject): String? =
        (obj["version"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)

    fun serverIsContainer(obj: JsonObject): Boolean? =
        (obj["isContainer"] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.booleanOrNull

    /** Kuma serializes some positional Socket.IO IDs as JSON strings. */
    fun positionalInt(value: Any?): Int? = when (value) {
        is Number -> value.toInt()
        is String -> value.toIntOrNull()
        else -> null
    }

    /** Kuma positional metrics may arrive as either JSON numbers or numeric strings. */
    fun positionalDouble(value: Any?): Double? = when (value) {
        is Number -> value.toDouble()
        is String -> value.toDoubleOrNull()
        else -> null
    }

    /** `monitorList` / `updateMonitorIntoList`: id-keyed object of monitors. */
    fun monitorList(obj: JsonObject): Map<Int, Monitor> = buildMap {
        for ((_, value) in obj) {
            (value as? JsonObject)?.let(::monitor)?.let { put(it.id, it) }
        }
    }

    fun monitor(obj: JsonObject): Monitor? {
        val id = obj["id"]?.jsonPrimitive?.intOrNull ?: return null
        val assignments = tagAssignments(obj)
        return Monitor(
            id = id,
            name = obj["name"]?.jsonPrimitive?.contentOrNull ?: "",
            url = obj["url"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null },
            type = obj["type"]?.jsonPrimitive?.contentOrNull ?: "",
            active = obj["active"]?.jsonPrimitive?.booleanOrNull ?: true,
            tags = tags(obj),
            tagAssignments = assignments,
            parentId = obj["parent"]?.jsonPrimitive?.intOrNull,
            weight = obj["weight"]?.jsonPrimitive?.intOrNull ?: 0,
        )
    }

    fun tags(obj: JsonObject): List<String> =
        obj["tags"]?.jsonArray?.mapNotNull { el ->
            (el as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull?.trim()?.ifEmpty { null }
        }?.distinct().orEmpty()

    fun tagAssignments(obj: JsonObject): List<MonitorTagAssignment> {
        val monitorId = obj["id"]?.jsonPrimitive?.intOrNull ?: 0
        return obj["tags"]?.jsonArray?.mapNotNull { el ->
            val tag = el as? JsonObject ?: return@mapNotNull null
            val tagId = tag["tag_id"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
                ?: return@mapNotNull null
            val name = tag["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
                ?: return@mapNotNull null
            MonitorTagAssignment(
                tagId = tagId,
                monitorId = tag["monitor_id"]?.jsonPrimitive?.intOrNull ?: monitorId,
                name = name,
                color = tag["color"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                value = tag["value"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        }.orEmpty()
    }

    fun tagDefinitions(arr: JsonArray): List<KumaTag> = arr.mapNotNull { el ->
        val tag = el as? JsonObject ?: return@mapNotNull null
        val id = tag["id"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: return@mapNotNull null
        val name = tag["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
            ?: return@mapNotNull null
        KumaTag(id, name, tag["color"]?.jsonPrimitive?.contentOrNull.orEmpty())
    }.sortedBy { it.name.lowercase() }

    /** Exposes only fields needed to select an existing Docker host. */
    fun dockerHosts(arr: JsonArray): List<KumaDockerHost> = arr.mapNotNull { value ->
        val obj = value as? JsonObject ?: return@mapNotNull null
        val id = obj["id"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: return@mapNotNull null
        val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
            ?: return@mapNotNull null
        val type = obj["dockerType"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
            ?: return@mapNotNull null
        KumaDockerHost(id, name, type)
    }.sortedBy { it.name.lowercase() }

    /** Exposes only fields needed to select an existing remote browser. */
    fun remoteBrowsers(arr: JsonArray): List<KumaRemoteBrowser> = arr.mapNotNull { value ->
        val obj = value as? JsonObject ?: return@mapNotNull null
        val id = obj["id"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: return@mapNotNull null
        val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
            ?: return@mapNotNull null
        KumaRemoteBrowser(id, name)
    }.sortedBy { it.name.lowercase() }

    /** Exposes only the server-provided key and label needed by the monitor editor. */
    fun gameTypes(arr: JsonArray): List<KumaGameType> = arr.mapNotNull { value ->
        val obj = value as? JsonObject ?: return@mapNotNull null
        val key = (obj["keys"] as? JsonArray)
            ?.firstOrNull()
            ?.let { it as? JsonPrimitive }
            ?.contentOrNull
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: return@mapNotNull null
        val label = (obj["pretty"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
            ?: return@mapNotNull null
        KumaGameType(key, label)
    }.distinctBy(KumaGameType::key).sortedBy { it.label.lowercase() }

    fun pm2Processes(arr: JsonArray): List<KumaPm2Process> = arr.mapNotNull { value ->
        val obj = value as? JsonObject ?: return@mapNotNull null
        val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
            ?: return@mapNotNull null
        val name = (obj["name"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
            ?: return@mapNotNull null
        val status = (obj["status"] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
            ?: "unknown"
        KumaPm2Process(id, name, status)
    }.distinctBy(KumaPm2Process::name).sortedBy { it.name.lowercase() }

    /** `heartbeat` event (object, camelCase). */
    fun heartbeat(obj: JsonObject): Heartbeat? {
        val id = obj["monitorID"]?.jsonPrimitive?.intOrNull ?: return null
        return Heartbeat(
            monitorId = id,
            status = MonitorStatus.from(obj["status"]?.jsonPrimitive?.intOrNull ?: 2),
            time = obj["time"]?.jsonPrimitive?.contentOrNull ?: "",
            msg = obj["msg"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null },
            ping = obj["ping"]?.jsonPrimitive?.intOrNull,
            important = obj["important"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }

    /** Bean-serialized heartbeat arrays such as `monitorImportantHeartbeatListPaged`. */
    fun heartbeatRows(arr: JsonArray): List<Heartbeat> =
        arr.mapNotNull { (it as? JsonObject)?.let(::heartbeat) }

    /** Keeps only webhook providers explicitly marked as managed by URSA. */
    fun managedPushNotifications(arr: JsonArray): List<ManagedPushNotification> =
        arr.mapNotNull { value ->
            val obj = value as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            val rawConfig = obj["config"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val config = runCatching { Json.parseToJsonElement(rawConfig).jsonObject }.getOrNull()
                ?: return@mapNotNull null
            if (
                config[ManagedPushNotification.MANAGED_MARKER]?.jsonPrimitive?.booleanOrNull != true
            ) return@mapNotNull null
            if (config["type"]?.jsonPrimitive?.contentOrNull != "webhook") return@mapNotNull null
            val webhookUrl = config["webhookURL"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            ManagedPushNotification(
                id = id,
                name = obj["name"]?.jsonPrimitive?.contentOrNull
                    ?: config["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                webhookUrl = webhookUrl,
                isDefault = obj["isDefault"]?.jsonPrimitive?.booleanOrNull
                    ?: config["isDefault"]?.jsonPrimitive?.booleanOrNull
                    ?: false,
                serverId = config[ManagedPushNotification.SERVER_ID_FIELD]
                    ?.jsonPrimitive?.contentOrNull
                    ?.takeIf(ManagedPushNotification::isValidServerId),
                schemaVersion = config[ManagedPushNotification.SCHEMA_FIELD]
                    ?.jsonPrimitive?.intOrNull,
            )
        }.sortedBy(ManagedPushNotification::id)

    /** `getMonitorBeats` rows - SNAKE_CASE, `important` is 1/0 not a boolean. */
    fun beatRow(obj: JsonObject): Heartbeat? {
        val id = obj["monitor_id"]?.jsonPrimitive?.intOrNull ?: return null
        return Heartbeat(
            monitorId = id,
            status = MonitorStatus.from(obj["status"]?.jsonPrimitive?.intOrNull ?: 2),
            time = obj["time"]?.jsonPrimitive?.contentOrNull ?: "",
            msg = obj["msg"]?.jsonPrimitive?.contentOrNull?.ifEmpty { null },
            ping = obj["ping"]?.jsonPrimitive?.intOrNull,
            important = (obj["important"]?.jsonPrimitive?.intOrNull ?: 0) != 0,
        )
    }

    fun beatRows(arr: JsonArray): List<Heartbeat> =
        arr.mapNotNull { (it as? JsonObject)?.let(::beatRow) }

    /** `getMonitorChartData` buckets, aggregated by Kuma's uptime calculator. */
    fun chartRows(arr: JsonArray): List<MonitorChartPoint> = arr.mapNotNull { value ->
        val obj = value as? JsonObject ?: return@mapNotNull null
        val timestamp = obj["timestamp"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
        val up = obj["up"]?.jsonPrimitive?.longOrNull ?: 0L
        val down = obj["down"]?.jsonPrimitive?.longOrNull ?: 0L
        if (up < 0L || down < 0L) return@mapNotNull null
        val avgPing = obj["avgPing"]?.jsonPrimitive?.doubleOrNull
            ?.takeIf { it.isFinite() && it >= 0.0 }
        MonitorChartPoint(up, down, avgPing, timestamp)
    }

    /**
     * `certInfo` payload: `{ valid, certInfo: { subject:{CN}, issuer:{CN}, validTo,
     * daysRemaining } }`. `validTo`/`daysRemaining` drive the local expiry reminder.
     */
    fun cert(obj: JsonObject): CertInfo {
        val info = obj["certInfo"] as? JsonObject
        return CertInfo(
            valid = obj["valid"]?.jsonPrimitive?.booleanOrNull ?: false,
            subject = (info?.get("subject") as? JsonObject)?.get("CN")?.jsonPrimitive?.contentOrNull,
            issuer = (info?.get("issuer") as? JsonObject)?.get("CN")?.jsonPrimitive?.contentOrNull,
            validTo = info?.get("validTo")?.jsonPrimitive?.contentOrNull?.ifEmpty { null },
            daysRemaining = info?.get("daysRemaining")?.jsonPrimitive?.intOrNull,
        )
    }

    /** Exposes only fields needed for monitor assignment; provider secrets stay in the adapter. */
    fun notifications(arr: JsonArray): List<KumaNotification> = arr.mapNotNull { value ->
        val obj = value as? JsonObject ?: return@mapNotNull null
        val id = obj["id"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: return@mapNotNull null
        val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@mapNotNull null
        val rawConfig = obj["config"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val type = runCatching { Json.parseToJsonElement(rawConfig).jsonObject }
            .getOrNull()?.get("type")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return@mapNotNull null
        KumaNotification(
            id = id,
            name = name,
            type = type,
            isDefault = obj["isDefault"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }.sortedWith(compareByDescending<KumaNotification>(KumaNotification::isDefault).thenBy { it.name.lowercase() })
}
