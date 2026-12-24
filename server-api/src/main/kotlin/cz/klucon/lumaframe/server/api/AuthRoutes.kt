/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Copyright (C) 2026 Ondřej Klučka
 */
package cz.klucon.lumaframe.server.api

import cz.klucon.lumaframe.server.auth.AuthService
import cz.klucon.lumaframe.server.auth.AuthenticatedSession
import cz.klucon.lumaframe.server.auth.LoginResult
import cz.klucon.lumaframe.server.domain.User
import cz.klucon.lumaframe.server.platform.ClientAddress
import cz.klucon.lumaframe.server.platform.IpRange
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.renderSetCookieHeader
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.net.URLDecoder
import java.security.MessageDigest

const val SESSION_COOKIE = "lf_session"
const val CSRF_HEADER = "X-CSRF-Token"

@Serializable
data class LoginRequest(
    val username: String,
    val password: String,
)

@Serializable
data class UserResponse(
    val id: Long,
    val username: String,
    val displayName: String,
    val role: String,
)

@Serializable
data class TokenRequest(
    val username: String,
    val password: String,
    /** The device name for the "Devices and sign-ins" overview (for example "Sony Android TV"). */
    val device: String? = null,
)

/** The app token; sent in the `Authorization: Bearer <token>` header. */
@Serializable
data class TokenResponse(
    val token: String,
    val user: UserResponse,
)

@Serializable
data class SessionResponse(
    val user: UserResponse,
    val csrfToken: String,
    /** The active profile; null = the main profile (the account itself). */
    val profileId: Long? = null,
    val profileName: String? = null,
    /** The active profile is a kids profile: the client hides settings. */
    val child: Boolean = false,
)

private const val MAX_DEVICE = 120

fun User.toResponse() = UserResponse(id, username, displayName, role.code)

/** Request network data evaluated with regard to trusted proxies. */
class RequestContext(
    private val trustedProxies: List<IpRange>,
) {
    fun clientIp(call: ApplicationCall): String = clientIp(call.request.local.remoteAddress, call.request.header("X-Forwarded-For"))

    fun isHttps(call: ApplicationCall): Boolean =
        isHttps(call.request.local.scheme, call.request.local.remoteAddress, call.request.header("X-Forwarded-Proto"))

    internal fun clientIp(
        remote: String,
        forwardedFor: String?,
    ): String = ClientAddress.resolve(remote, forwardedFor, trustedProxies)

    /** HTTPS directly, or by X-Forwarded-Proto – but only from a trusted proxy. */
    internal fun isHttps(
        scheme: String,
        remote: String,
        forwardedProto: String?,
    ): Boolean =
        scheme == "https" ||
            (trustedProxies.any { it.contains(remote) } && forwardedProto.equals("https", ignoreCase = true))
}

/**
 * The session token: from a cookie (web interface) or from the `Authorization: Bearer …` header (TV and mobile apps,
 * token from `POST /api/v1/auth/token`).
 */
fun ApplicationCall.sessionToken(): String? = request.cookies[SESSION_COOKIE] ?: bearerToken()

/** The token from the Authorization header; only for apps, the browser never gets it. */
fun ApplicationCall.bearerToken(): String? =
    request
        .header(HttpHeaders.Authorization)
        ?.takeIf {
            it.startsWith(BEARER, ignoreCase = true)
        }?.substring(BEARER.length)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

private const val BEARER = "Bearer "

/** The header the app reports with on every request (for example "Android TV · Sony BRAVIA", URL encoded). */
const val DEVICE_HEADER = "X-Lumaframe-Device"

/** The device name from the header; only apps with a token, the browser keeps the name from sign-in. */
private fun ApplicationCall.deviceName(): String? =
    request
        .header(DEVICE_HEADER)
        ?.takeIf { request.cookies[SESSION_COOKIE] == null }
        ?.let { runCatching { URLDecoder.decode(it, Charsets.UTF_8) }.getOrNull() }
        ?.filterNot(Char::isISOControl)
        ?.trim()
        ?.take(MAX_DEVICE)
        ?.takeIf { it.isNotEmpty() }

/** The signed-in session (cookie or token in the header), or null. */
fun AuthService.sessionOf(call: ApplicationCall): AuthenticatedSession? = call.sessionToken()?.let { session(it, call.deviceName()) }

/** The session for a modifying request: with a cookie also a matching CSRF token in a header. On error it answers and returns null. */
suspend fun AuthService.requireSessionWithCsrf(call: ApplicationCall): AuthenticatedSession? {
    val session = sessionOf(call)
    val header = call.request.header(CSRF_HEADER)
    // CSRF protects only cookie sessions (the browser sends them by itself); a token in the Authorization header must be sent deliberately.
    val bearer = call.request.cookies[SESSION_COOKIE] == null && call.bearerToken() != null
    val csrfOk =
        session != null && (bearer || header != null && MessageDigest.isEqual(header.toByteArray(), session.csrfToken.toByteArray()))
    when {
        session == null -> call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        !csrfOk ->
            call.respondProblem(
                HttpStatusCode.Forbidden,
                "csrf",
                "The request protection token ($CSRF_HEADER) is missing or does not match",
            )
    }
    return session.takeIf { csrfOk }
}

fun Route.authRoutes(
    auth: AuthService,
    context: RequestContext,
) {
    post("/api/v1/auth/login") {
        val body = runCatching { call.receive<LoginRequest>() }.getOrNull()
        if (body == null || body.username.isBlank() || body.password.isEmpty()) {
            // Diagnostics of third-party clients (Streamlet): content type and length, without values and the password.
            tokenLog.info(
                "Sign-in (cookie) rejected (missing name / password): Content-Type={}, length={}, User-Agent={}",
                call.request.contentType(),
                call.request.header(HttpHeaders.ContentLength),
                call.request.header(HttpHeaders.UserAgent),
            )
            call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Enter the name and password", "credentials-missing")
            return@post
        }
        when (val result = auth.login(body.username, body.password, context.clientIp(call), call.request.header(HttpHeaders.UserAgent))) {
            is LoginResult.Success -> {
                call.setSessionCookie(sessionCookie(result.token, context.isHttps(call)))
                call.respond(SessionResponse(result.user.toResponse(), result.csrfToken))
            }
            LoginResult.InvalidCredentials ->
                call.respondProblem(HttpStatusCode.Unauthorized, "invalid-credentials", "Invalid name or password")
            is LoginResult.TooManyAttempts -> {
                call.response.header(HttpHeaders.RetryAfter, result.retryAfter.seconds.toString())
                call.respondProblem(
                    HttpStatusCode.TooManyRequests,
                    "too-many-attempts",
                    "Too many failed attempts, try again later",
                )
            }
        }
    }
    tokenRoute(auth, context)
    get("/api/v1/auth/me") {
        val session = auth.sessionOf(call)
        if (session == null) {
            call.respondProblem(HttpStatusCode.Unauthorized, "unauthorized", "You are not signed in")
        } else {
            // the browser cookie is extended so it does not expire before the sign-in on the server
            call.request.cookies[SESSION_COOKIE]?.let { call.setSessionCookie(sessionCookie(it, context.isHttps(call))) }
            call.respond(
                SessionResponse(session.user.toResponse(), session.csrfToken, session.profileId, session.profileName, session.child),
            )
        }
    }
    post("/api/v1/auth/logout") {
        auth.requireSessionWithCsrf(call) ?: return@post
        call.sessionToken()?.let(auth::logout)
        call.setSessionCookie(sessionCookie("", context.isHttps(call), maxAge = 0))
        call.respond(HttpStatusCode.NoContent)
    }
}

/** Ktor would add the internal `$x-enc` marker to the header; the header is therefore composed without it. */
internal fun ApplicationCall.setSessionCookie(cookie: Cookie) {
    val header =
        renderSetCookieHeader(
            name = cookie.name,
            value = cookie.value,
            maxAge = cookie.maxAge,
            path = cookie.path,
            secure = cookie.secure,
            httpOnly = cookie.httpOnly,
            extensions = cookie.extensions,
            includeEncoding = false,
        )
    response.header(HttpHeaders.SetCookie, header)
}

internal fun sessionCookie(
    value: String,
    secure: Boolean,
    maxAge: Int = SESSION_MAX_AGE,
) = Cookie(
    name = SESSION_COOKIE,
    value = value,
    maxAge = maxAge,
    path = "/",
    secure = secure, // only over HTTPS: over HTTP in the LAN the browser would not send a cookie with the Secure flag
    httpOnly = true,
    extensions = mapOf("SameSite" to "Lax"),
)

/** 400 days = the most browsers allow; the server decides when the sign-in ends. */
private const val SESSION_MAX_AGE = 400 * 24 * 60 * 60

private fun Route.tokenRoute(
    auth: AuthService,
    context: RequestContext,
) {
    // App sign-in (TV, mobile): a token for the Authorization: Bearer header; no cookie, no CSRF.
    post("/api/v1/auth/token") {
        // JSON, or a form (clients such as Streamlet send sign-in steps as x-www-form-urlencoded).
        val body =
            if (call.request.contentType().match(ContentType.Application.FormUrlEncoded)) {
                runCatching { call.receiveParameters() }.getOrNull()?.let { p ->
                    TokenRequest(p["username"].orEmpty(), p["password"].orEmpty(), p["device"])
                }
            } else {
                runCatching { call.receive<TokenRequest>() }.getOrNull()
            }
        if (body == null || body.username.isBlank() || body.password.isEmpty()) {
            // Diagnostics of third-party clients (Streamlet): content type and length, without values and the password.
            tokenLog.info(
                "Token sign-in rejected (missing name / password): Content-Type={}, length={}, User-Agent={}",
                call.request.contentType(),
                call.request.header(HttpHeaders.ContentLength),
                call.request.header(HttpHeaders.UserAgent),
            )
            call.respondProblem(HttpStatusCode.BadRequest, "invalid-request", "Enter the name and password", "credentials-missing")
            return@post
        }
        val device =
            body.device
                ?.trim()
                ?.take(MAX_DEVICE)
                ?.takeIf { it.isNotEmpty() } ?: call.request.header(HttpHeaders.UserAgent)
        when (val result = auth.login(body.username, body.password, context.clientIp(call), device)) {
            is LoginResult.Success -> call.respond(TokenResponse(result.token, result.user.toResponse()))
            LoginResult.InvalidCredentials ->
                call.respondProblem(HttpStatusCode.Unauthorized, "invalid-credentials", "Invalid name or password")
            is LoginResult.TooManyAttempts -> {
                call.response.header(HttpHeaders.RetryAfter, result.retryAfter.seconds.toString())
                call.respondProblem(
                    HttpStatusCode.TooManyRequests,
                    "too-many-attempts",
                    "Too many failed attempts, try again later",
                )
            }
        }
    }
}

private val tokenLog = LoggerFactory.getLogger("cz.klucon.lumaframe.server.api.Auth")
