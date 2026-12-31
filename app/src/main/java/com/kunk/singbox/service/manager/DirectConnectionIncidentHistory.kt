package com.kunk.singbox.service.manager

import android.content.Context
import com.google.gson.Gson
import java.io.File
import java.security.MessageDigest
import java.util.ArrayDeque

internal data class DirectConnectionIncident(
    val timestampEpochMs: Long,
    val connectionId: String,
    val uid: Int?,
    val packageNames: List<String>,
    val outbound: String?,
    val chain: List<String>,
    val routeRuleHash: String?,
    val domainHash: String?,
    val destinationHash: String?,
    val routeRuleSemantic: String,
    val attributionStatus: String
)

internal class DirectConnectionIncidentHistory(
    private val historyFile: File,
    private val maxSnapshots: Int = MAX_DIRECT_INCIDENTS,
    saltValue: String = java.util.UUID.randomUUID().toString()
) {
    constructor(context: Context, saltValue: String = java.util.UUID.randomUUID().toString()) : this(
        File(context.filesDir, DIRECT_INCIDENT_RELATIVE_PATH),
        saltValue = saltValue
    )

    private val gson = Gson()
    // 有界去重集合，防止长驻 VPN 时 seenConnectionIds 无限增长。
    private val seenConnectionIds = LinkedHashSet<String>(MAX_SEEN_CONNECTION_IDS)
    private var cachedIncidents: ArrayDeque<DirectConnectionIncident>? = null
    private val salt = saltValue.toByteArray(Charsets.UTF_8)

    @Synchronized
    fun recordNew(events: List<ConnectionTrafficEventData>): List<DirectConnectionIncident> {
        val incidents = buildList {
            for (event in events) {
                if (isDirectNewEvent(event) && rememberSeenConnectionIdLocked(event.id)) {
                    add(toIncident(event))
                }
            }
        }
        if (incidents.isEmpty()) return emptyList()
        val retained = ensureCachedIncidentsLocked()
        incidents.forEach { incident ->
            retained.addLast(incident)
            while (retained.size > maxSnapshots) {
                retained.removeFirst()
            }
        }
        writeAtomically(retained.toList())
        return incidents
    }

    @Synchronized
    fun read(): List<DirectConnectionIncident> {
        return readFromDisk()
    }

    private fun ensureCachedIncidentsLocked(): ArrayDeque<DirectConnectionIncident> {
        cachedIncidents?.let { return it }
        val loaded = ArrayDeque<DirectConnectionIncident>(maxSnapshots)
        readFromDisk().takeLast(maxSnapshots).forEach(loaded::addLast)
        cachedIncidents = loaded
        return loaded
    }

    private fun rememberSeenConnectionIdLocked(connectionId: String): Boolean {
        if (!seenConnectionIds.add(connectionId)) return false
        while (seenConnectionIds.size > MAX_SEEN_CONNECTION_IDS) {
            val iterator = seenConnectionIds.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
        return true
    }

    private fun readFromDisk(): List<DirectConnectionIncident> {
        if (!historyFile.isFile) return emptyList()
        return historyFile.useLines(Charsets.UTF_8) { lines ->
            lines.filter(String::isNotBlank)
                .mapNotNull { line ->
                    runCatching { gson.fromJson(line, DirectConnectionIncident::class.java) }.getOrNull()
                }
                .toList()
        }
    }

    companion object {
        internal const val MAX_SEEN_CONNECTION_IDS = 2048

        internal fun isDirectNewEvent(event: ConnectionTrafficEventData): Boolean {
            return event.type == ConnectionTrafficAttributor.EVENT_NEW &&
                (event.outbound == "direct" || "direct" in event.chain || "direct" in event.tags)
        }
    }

    private fun toIncident(event: ConnectionTrafficEventData): DirectConnectionIncident {
        return DirectConnectionIncident(
            timestampEpochMs = System.currentTimeMillis(),
            connectionId = event.id,
            uid = event.uid,
            packageNames = event.packageNames,
            outbound = event.outbound,
            chain = event.chain,
            routeRuleHash = hash(event.routeRule),
            domainHash = hash(event.domain),
            destinationHash = hash(event.destination),
            routeRuleSemantic = event.routeRuleSemantic,
            attributionStatus = event.attributionStatus
        )
    }

    private fun hash(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(salt)
        return digest.digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun writeAtomically(incidents: List<DirectConnectionIncident>) {
        val parent = checkNotNull(historyFile.absoluteFile.parentFile)
        check(parent.exists() || parent.mkdirs()) { "无法创建直连诊断目录: ${parent.absolutePath}" }
        val temporary = File(parent, "${historyFile.name}.tmp")
        temporary.writeText(
            incidents.joinToString(separator = "\n", postfix = "\n", transform = gson::toJson),
            Charsets.UTF_8
        )
        if (!temporary.renameTo(historyFile)) {
            temporary.copyTo(historyFile, overwrite = true)
            check(temporary.delete()) { "无法删除直连诊断临时文件: ${temporary.absolutePath}" }
        }
    }
}

internal const val DIRECT_INCIDENT_RELATIVE_PATH = "diagnostics/direct_incidents.jsonl"
internal const val MAX_DIRECT_INCIDENTS = 256
