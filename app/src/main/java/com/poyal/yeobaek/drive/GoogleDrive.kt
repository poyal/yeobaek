package com.poyal.yeobaek.drive

import android.accounts.Account
import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import android.os.SystemClock
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.auth.api.identity.RevokeAccessRequest
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

@Serializable internal data class DriveAccount(val permissionId: String, val emailAddress: String)
@Serializable private data class About(val user: DriveAccount)

internal class GoogleAuthorization(private val context: Context) {
    private val client by lazy { Identity.getAuthorizationClient(context) }
    private val scopes = listOf(Scope(DRIVE_SCOPE))
    @Volatile private var cached: String? = null
    private var acquired = 0L
    private var account: Account? = null
    private val again get() = DriveError("설정에서 Google Drive를 다시 인증해 주세요.")

    private fun request(email: String?): AuthorizationResult {
        if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) != 0)
            throw DriveError("Google Play 서비스를 설치하거나 업데이트해 주세요.")
        val builder = AuthorizationRequest.builder().setRequestedScopes(scopes)
        if (email != null) builder.setAccount(Account(email, "com.google"))
        return Tasks.await(client.authorize(builder.build()), 40, TimeUnit.SECONDS)
    }

    @Synchronized fun start(email: String?): PendingIntent? {
        val result = request(email)
        return if (result.hasResolution()) result.pendingIntent ?: throw again
        else { accept(result); null }
    }

    @Synchronized fun finish(data: Intent) = accept(client.getAuthorizationResultFromIntent(data))

    private fun accept(result: AuthorizationResult) {
        val token = result.accessToken ?: throw again
        val user = DriveRest({ token }, {}).account()
        val expected = account
        if (expected != null && expected.name != user.emailAddress) throw again
        account = Account(user.emailAddress, "com.google")
        cached = token
        acquired = SystemClock.elapsedRealtime()
    }

    @Synchronized fun token(root: DriveRoot?): String {
        val current = cached
        if (current != null && (root == null || account?.name == root.email) &&
            SystemClock.elapsedRealtime() - acquired < 45 * 60_000L) return current
        if (root == null) throw again
        try {
            val result = request(root.email)
            val token = result.accessToken ?: throw again
            val user = DriveRest({ token }, {}).account()
            if (hash(user.permissionId) != root.owner) throw again
            account = Account(user.emailAddress, "com.google")
            cached = token
            acquired = SystemClock.elapsedRealtime()
            return token
        } catch (e: DriveError) { throw e }
        catch (_: Exception) { throw again }
    }

    @Synchronized fun expired(token: String) {
        if (cached == token) {
            cached = null
            client.clearToken(ClearTokenRequest.builder().setToken(token).build())
        }
    }

    @Synchronized fun disconnect(email: String?): Boolean {
        val owner = account ?: email?.let { Account(it, "com.google") }
        cached = null
        account = null
        if (owner == null) return true
        return runCatching {
            val request = RevokeAccessRequest.builder().setAccount(owner).setScopes(scopes).build()
            Tasks.await(client.revokeAccess(request), 12, TimeUnit.SECONDS)
        }.isSuccess
    }
}

/** No caller-supplied URLs, write methods, external redirects or tokens in query strings. */
internal class DriveRest(
    private val token: () -> String, private val expired: (String) -> Unit,
    private val link: FolderLink? = null,
) : DriveApi {
    private val json = Json { ignoreUnknownKeys = true }
    private val fields = "id,name,mimeType,parents,trashed,size,modifiedTime,version,sha256Checksum,capabilities(canDownload)"
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
    private fun get(path: String, offset: Long = 0): InputStream {
        val auth = token()
        val connection = URL("https://www.googleapis.com/drive/v3/$path").openConnection() as HttpURLConnection
        try {
            connection.apply {
                connectTimeout = 15_000
                readTimeout = 25_000
                useCaches = false
                instanceFollowRedirects = false
                setRequestProperty("Authorization", "Bearer $auth")
                setRequestProperty("Accept-Encoding", "identity")
                if (offset > 0) setRequestProperty("Range", "bytes=$offset-")
                if (link?.resourceKey != null)
                    setRequestProperty("X-Goog-Drive-Resource-Keys", "${link.id}/${link.resourceKey}")
            }
            val code = connection.responseCode
            when (code) {
                200 -> if (offset != 0L) throw DriveError("다운로드를 이어갈 수 없습니다. 다시 열어 주세요.")
                206 -> if (connection.getHeaderField("Content-Range")?.startsWith("bytes $offset-") != true)
                    throw DriveError("다운로드 범위가 달라졌습니다.")
                401 -> { expired(auth); throw DriveError("Google 인증이 만료됐습니다. 다시 시도해 주세요.") }
                403, 404 -> throw DriveError("항목을 찾지 못했거나 읽을 권한이 없습니다. 폴더와 공유 설정을 확인해 주세요.")
                429, in 500..599 -> throw DriveError("Google Drive가 혼잡합니다. 잠시 후 다시 시도해 주세요.")
                else -> throw DriveError("Google Drive 요청을 완료하지 못했습니다. ($code)")
            }
            return object : FilterInputStream(connection.inputStream) {
                override fun close() { try { super.close() } finally { connection.disconnect() } }
            }
        } catch (e: Exception) {
            connection.disconnect()
            if (e is DriveError) throw e
            throw DriveError("Google Drive에 연결하지 못했습니다. 인터넷 연결을 확인해 주세요.")
        }
    }
    private inline fun <reified T> read(path: String): T = get(path).bufferedReader().use {
        json.decodeFromString<T>(it.readText())
    }

    fun account() = read<About>("about?fields=user(permissionId,emailAddress)").user
    override fun item(id: String): DriveItem {
        if (!validId.matches(id)) invalidFolder()
        return read("files/$id?supportsAllDrives=true&fields=$fields")
    }
    override fun list(parent: String, page: String?, imagesOnly: Boolean): DrivePage {
        if (!validId.matches(parent)) invalidFolder()
        val query = encode("'$parent' in parents and trashed = false" +
            if (imagesOnly) " and mimeType != '$DIRECTORY'" else "")
        val pageSize = if (imagesOnly) 50 else 1000
        val projection = if (imagesOnly) "id,name,mimeType,parents,trashed" else "id,name,mimeType,parents,trashed,size,modifiedTime"
        val cursor = if (page == null) "" else "&pageToken=" + encode(page)
        return read("files?q=$query&spaces=drive&pageSize=$pageSize&supportsAllDrives=true&includeItemsFromAllDrives=true" +
            "&fields=nextPageToken,incompleteSearch,files($projection)$cursor")
    }
    override fun media(id: String, offset: Long): InputStream {
        if (!validId.matches(id)) invalidFolder()
        return get("files/$id?alt=media&supportsAllDrives=true", offset)
    }
}
