package tachiyomi.source.local.io

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONObject
import java.net.URI

enum class RemoteComicProtocol(val id: String, val label: String) {
    WebDav("webdav", "WebDAV"),
    Smb("smb", "SMB"),
}

class RemoteComicConnection private constructor(
    val protocol: RemoteComicProtocol,
    val address: String,
    val username: String,
    val password: String,
    val domain: String,
    internal val endpoint: HttpUrl,
) {
    val id: String = JSONObject()
        .put("address", address)
        .put("username", username)
        .put("domain", domain)
        .toString().encodeUtf8().sha256().hex()

    internal fun serialize(): String = JSONObject()
        .put("address", address)
        .put("username", username)
        .put("password", password)
        .put("domain", domain)
        .toString()

    companion object {
        fun create(
            protocol: RemoteComicProtocol,
            address: String,
            username: String,
            password: String,
            domain: String = "",
        ): RemoteComicConnection? {
            val input = address.trim().replace(" ", "%20")
            val raw = runCatching { URI(input) }.getOrNull() ?: return null
            val authority = raw.rawAuthority ?: return null
            if ('@' in authority || raw.rawQuery != null || raw.rawFragment != null) return null
            val scheme = raw.scheme?.lowercase()
            val endpoint = when (protocol) {
                RemoteComicProtocol.WebDav -> {
                    if (scheme != "http" && scheme != "https") return null
                    input.toHttpUrlOrNull() ?: return null
                }
                RemoteComicProtocol.Smb -> {
                    if (scheme != "smb") return null
                    val url = ("http:" + input.substringAfter(':')).toHttpUrlOrNull() ?: return null
                    val segments = url.pathSegments.dropLastWhile(String::isEmpty)
                    if (segments.isEmpty() || segments.any { !isRemotePathComponent(it) }) return null
                    val hasPort = ':' in authority.substringAfterLast(']')
                    url.newBuilder().port(if (hasPort) url.port else 445).build()
                }
            }
            if (endpoint.username.isNotEmpty() || endpoint.password.isNotEmpty()) return null
            val canonical = if (protocol == RemoteComicProtocol.Smb) {
                val host = if (':' in endpoint.host) "[${endpoint.host}]" else endpoint.host
                val port = if (endpoint.port == 445) "" else ":${endpoint.port}"
                "smb://$host$port${endpoint.encodedPath.trimEnd('/')}"
            } else {
                endpoint.toString().trimEnd('/')
            }
            return RemoteComicConnection(
                protocol,
                canonical,
                username.trim(),
                password,
                if (protocol == RemoteComicProtocol.Smb) domain.trim() else "",
                endpoint,
            )
        }

        internal fun deserialize(protocol: RemoteComicProtocol, serialized: String): RemoteComicConnection? =
            runCatching {
                val data = JSONObject(serialized)
                create(
                    protocol,
                    data.getString("address"),
                    data.optString("username"),
                    data.optString("password"),
                    data.optString("domain"),
                )
            }.getOrNull()
    }
}

internal fun isRemotePathComponent(name: String): Boolean =
    name.isNotEmpty() && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.isISOControl() }
