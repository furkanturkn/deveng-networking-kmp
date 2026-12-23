package networking

import di.NetworkModule
import error_handling.DevengException
import error_handling.DevengUiError
import error_handling.ErrorKey
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.call.body
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlin.concurrent.Volatile
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import networking.csrf.DevengCsrfTokenProvider
import networking.di.CoreModule
import networking.exception_handling.ExceptionHandler
import networking.localization.Locale
import networking.localization.LocalizationManager
import networking.session.DevengSessionRefresher
import networking.session.RefreshCoordinator
import networking.util.DevengHttpMethod
import networking.util.buildRequestUrl
import networking.session.excludeFromSessionRefresh
import networking.util.createFormUrlEncodedContent
import networking.util.createMultipartContent
import networking.util.logDebug
import networking.util.setupAllHeaders
import networking.util.setupQueryParameters
import networking.util.toKtorHttpMethod
import util.ErrorResponse
import websocket.WebSocketConnection

public data class DevengNetworkingConfig(
    val loggingEnabled: Boolean = true,
    val requestTimeoutMillis: Long = 30_000L,
    val connectTimeoutMillis: Long = 10_000L,
    val socketTimeoutMillis: Long = 30_000L,
    val token: String = "",
    val locale: Locale? = null,
    val customHeaders: Map<String, String> = emptyMap(),
    val socketBaseUrl: String = "",
    val customErrorMessages: Map<Locale, Map<ErrorKey, String>>? = null,
    val wasmJsIncludeCredentials: Boolean = false,
    val onUnauthorized: (() -> Unit)? = null,
    val sessionRefresher: DevengSessionRefresher? = null,
    val refreshTimeoutMillis: Long = 30_000L,
    val csrfTokenProvider: DevengCsrfTokenProvider? = null,
    val csrfHeaderName: String = "X-CSRF-TOKEN",
    val httpClientConfig: (HttpClientConfig<*>.() -> Unit)? = null
)

public class DevengNetworkingModule {
    public var client: HttpClient? = null
    public var exceptionHandler: ExceptionHandler? = null
    public var sharedJson: Json? = null

    @Volatile
    private var config: DevengNetworkingConfig? = null

    @Volatile
    private var refreshCoordinator: RefreshCoordinator? = null
    private var restBaseUrl: String = ""
    private var dynamicHeadersProvider: (() -> Map<String, String>)? = null

    // Internal getters for HTTP client configuration
    internal val loggingEnabled: Boolean get() = config?.loggingEnabled ?: true
    internal val requestTimeoutMillis: Long get() = config?.requestTimeoutMillis ?: 30_000L
    internal val connectTimeoutMillis: Long get() = config?.connectTimeoutMillis ?: 10_000L
    internal val socketTimeoutMillis: Long get() = config?.socketTimeoutMillis ?: 30_000L

    public fun initDevengNetworkingModule(
        restBaseUrl: String,
        config: DevengNetworkingConfig
    ) {
        this.config = config
        this.restBaseUrl = restBaseUrl

        // A re-initialisation — a background worker in the same process, for example — must keep the
        // coordinator a refresh may be in flight on. A fresh one would let both present the same
        // refresh token, and the rotation the backend rejects signs the user out.
        refreshCoordinator = config.sessionRefresher?.let { refresher ->
            refreshCoordinator
                ?.takeIf { existingCoordinator ->
                    existingCoordinator.isConfiguredWith(refresher, config.refreshTimeoutMillis)
                }
                ?: RefreshCoordinator(
                    refresher = refresher,
                    refreshTimeoutMillis = config.refreshTimeoutMillis
                )
        }

        client?.close()
        client = NetworkModule.createHttpClient(
            config = config,
            currentAccessToken = ::getToken,
            refreshCoordinator = refreshCoordinator
        )

        exceptionHandler = CoreModule.exceptionHandler
        sharedJson = CoreModule.sharedJson

        if (config.locale != null) {
            exceptionHandler?.locale = config.locale
        }

        if (config.customErrorMessages != null) {
            LocalizationManager.setCustomTranslations(config.customErrorMessages)
        }
    }

    // Internal getters for request handling
    public fun getRestBaseUrl(): String = restBaseUrl
    public fun getSocketBaseUrl(): String = config?.socketBaseUrl ?: ""
    public fun getToken(): String = config?.token ?: ""
    public fun getCustomHeaders(): Map<String, String> = config?.customHeaders ?: emptyMap()

    /**
     * Renews the session without waiting for a 401, for callers that know the access token is
     * about to expire — a background upload whose request the OS may run much later, for example.
     *
     * It runs through the same single-flight coordinator as the 401 interceptor, so a concurrent
     * 401 and a proactive call cannot rotate the refresh token twice, and a refresh that is
     * already in flight is awaited rather than repeated. Returns false when no
     * [networking.session.DevengSessionRefresher] is configured or the refresh failed.
     */
    public suspend fun refreshSession(): Boolean {
        val coordinator = refreshCoordinator ?: return false
        return coordinator.refresh(coordinator.currentGeneration)
    }

    public fun setToken(newToken: String) {
        config = config?.copy(token = newToken)
    }

    public fun notifyUnauthorized() {
        config?.onUnauthorized?.invoke()
    }

    public fun setDynamicHeadersProvider(provider: () -> Map<String, String>) {
        dynamicHeadersProvider = provider
    }

    internal fun getDynamicHeaders(): Map<String, String> = dynamicHeadersProvider?.invoke() ?: emptyMap()

    public suspend inline fun <reified T, reified R> sendRequest(
        endpoint: String,
        requestBody: T? = null,
        requestMethod: DevengHttpMethod,
        queryParameters: Map<String, Any>? = null,
        pathParameters: Map<String, Any>? = null,
        // File upload parameters
        fileName: String? = null,
        fileContent: ByteArray? = null,
        fileFieldName: String = "File",
        additionalFormFields: Map<String, String>? = null,
        requestHeaders: Map<String, String>? = null,
        isSessionAuthenticated: Boolean = true
    ): R {
        return try {
            if (client == null) {
                throw (IllegalStateException("Client is not initialized"))
            }

            val response: HttpResponse = client!!.request(
                urlString = buildRequestUrl(this, endpoint, pathParameters)
            ) {
                method = requestMethod.toKtorHttpMethod()

                setupAllHeaders(
                    module = this@DevengNetworkingModule,
                    requestHeaders = requestHeaders,
                    isSessionAuthenticated = isSessionAuthenticated
                )
                if (!isSessionAuthenticated) {
                    excludeFromSessionRefresh()
                }

                setupQueryParameters(queryParameters)

                // Handle file upload for MULTIPART requests
                if (requestMethod == DevengHttpMethod.MULTIPART && fileName != null && fileContent != null) {
                    val multipartContent = createMultipartContent(
                        fileName = fileName,
                        fileContent = fileContent,
                        fileFieldName = fileFieldName,
                        additionalFields = additionalFormFields
                    )
                    setBody(multipartContent)
                } else if (requestMethod == DevengHttpMethod.FORM_URLENCODED) {
                    setBody(createFormUrlEncodedContent(formFields = additionalFormFields.orEmpty()))
                } else if (requestBody != null) {
                    contentType(ContentType.Application.Json)
                    setBody(requestBody)
                }
            }

            when {
                response.status.isSuccess() -> response.body() as R

                else -> {
                    if (response.status == HttpStatusCode.Unauthorized && isSessionAuthenticated) {
                        notifyUnauthorized()
                    }

                    var errorResponse: ErrorResponse? = null
                    try {
                        errorResponse = sharedJson?.decodeFromString<ErrorResponse>(response.body())
                    } catch (e: Exception) {
                        logDebug(module = this, message = "Cannot decode error response")
                    }

                    val error = exceptionHandler?.handleHttpException(
                        errorMessage = errorResponse?.message,
                        status = response.status
                    )
                    throw DevengException(
                        error = error ?: DevengUiError.UnknownError("Unknown error"),
                        statusCode = response.status.value
                    )
                }
            }
        } catch (e: Exception) {
            if (e is DevengException) {
                throw e
            } else {
                val error = exceptionHandler?.handleNetworkException(e)
                logDebug(module = this, message = e.message)
                logDebug(module = this, message = e.cause)
                throw DevengException(error ?: DevengUiError.UnknownError("Unknown error"))
            }
        }
    }

    public suspend fun <T : Any, R : Any> sendRequest(
        endpoint: String,
        requestBody: T? = null,
        requestMethod: DevengHttpMethod,
        queryParameters: Map<String, Any>? = null,
        pathParameters: Map<String, Any>? = null,
        requestSerializer: KSerializer<T>? = null,
        responseSerializer: KSerializer<R>,
        // File upload parameters
        fileName: String? = null,
        fileContent: ByteArray? = null,
        fileFieldName: String = "File",
        additionalFormFields: Map<String, String>? = null,
        requestHeaders: Map<String, String>? = null,
        isSessionAuthenticated: Boolean = true
    ): R {
        if (client == null) {
            throw (IllegalStateException("Client is not initialized"))
        }

        return try {
            val response: HttpResponse = client!!.request(
                urlString = buildRequestUrl(this, endpoint, pathParameters)
            ) {
                method = requestMethod.toKtorHttpMethod()

                setupAllHeaders(
                    module = this@DevengNetworkingModule,
                    requestHeaders = requestHeaders,
                    isSessionAuthenticated = isSessionAuthenticated
                )
                if (!isSessionAuthenticated) {
                    excludeFromSessionRefresh()
                }

                setupQueryParameters(queryParameters)

                // Handle file upload for MULTIPART requests
                if (requestMethod == DevengHttpMethod.MULTIPART && fileName != null && fileContent != null) {
                    val multipartContent = createMultipartContent(
                        fileName = fileName,
                        fileContent = fileContent,
                        fileFieldName = fileFieldName,
                        additionalFields = additionalFormFields
                    )
                    setBody(multipartContent)
                } else if (requestMethod == DevengHttpMethod.FORM_URLENCODED) {
                    setBody(createFormUrlEncodedContent(formFields = additionalFormFields.orEmpty()))
                } else if (requestBody != null && requestSerializer != null) {
                    contentType(ContentType.Application.Json)
                    setBody(sharedJson?.encodeToString(requestSerializer, requestBody))
                }
            }

            when {
                response.status.isSuccess() -> sharedJson!!.decodeFromString(
                    responseSerializer,
                    response.bodyAsText()
                )

                else -> {
                    if (response.status == HttpStatusCode.Unauthorized && isSessionAuthenticated) {
                        notifyUnauthorized()
                    }

                    var errorResponse: ErrorResponse? = null
                    try {
                        errorResponse =
                            sharedJson?.decodeFromString(
                                ErrorResponse.serializer(),
                                response.bodyAsText()
                            )
                    } catch (e: Exception) {
                        logDebug(module = this, message = "Cannot decode error response")
                    }

                    val error = exceptionHandler?.handleHttpException(
                        errorMessage = errorResponse?.message,
                        status = response.status
                    )
                    throw DevengException(
                        error = error ?: DevengUiError.UnknownError("Unknown error"),
                        statusCode = response.status.value
                    )
                }
            }
        } catch (e: Exception) {
            if (e is DevengException) {
                throw e
            } else {
                val error = exceptionHandler?.handleNetworkException(e)
                logDebug(module = this, message = e.message.toString())
                throw DevengException(error ?: DevengUiError.UnknownError("Unknown error"))
            }
        }
    }

    public suspend inline fun <reified T> sendRequestForHttpResponse(
        endpoint: String,
        requestBody: T? = null,
        requestMethod: DevengHttpMethod,
        queryParameters: Map<String, Any>? = null,
        pathParameters: Map<String, Any>? = null,
        // File upload parameters
        fileName: String? = null,
        fileContent: ByteArray? = null,
        fileFieldName: String = "File",
        additionalFormFields: Map<String, String>? = null,
        requestHeaders: Map<String, String>? = null,
        isSessionAuthenticated: Boolean = true
    ): HttpResponse {
        if (client == null) {
            throw (IllegalStateException("Client is not initialized"))
        }

        return try {
            val response: HttpResponse = client!!.request(
                urlString = buildRequestUrl(this, endpoint, pathParameters)
            ) {
                method = requestMethod.toKtorHttpMethod()

                setupAllHeaders(
                    module = this@DevengNetworkingModule,
                    requestHeaders = requestHeaders,
                    isSessionAuthenticated = isSessionAuthenticated
                )
                if (!isSessionAuthenticated) {
                    excludeFromSessionRefresh()
                }

                setupQueryParameters(queryParameters)

                // Handle file upload for MULTIPART requests
                if (requestMethod == DevengHttpMethod.MULTIPART && fileName != null && fileContent != null) {
                    val multipartContent = createMultipartContent(
                        fileName = fileName,
                        fileContent = fileContent,
                        fileFieldName = fileFieldName,
                        additionalFields = additionalFormFields
                    )
                    setBody(multipartContent)
                } else if (requestMethod == DevengHttpMethod.FORM_URLENCODED) {
                    setBody(createFormUrlEncodedContent(formFields = additionalFormFields.orEmpty()))
                } else if (requestBody != null) {
                    contentType(ContentType.Application.Json)
                    setBody(requestBody)
                }
            }

            when {
                response.status.isSuccess() -> response

                else -> {
                    if (response.status == HttpStatusCode.Unauthorized && isSessionAuthenticated) {
                        notifyUnauthorized()
                    }

                    var errorResponse: ErrorResponse? = null
                    try {
                        errorResponse = sharedJson?.decodeFromString<ErrorResponse>(response.body())
                    } catch (e: Exception) {
                        logDebug(module = this, message = "Cannot decode error response")
                    }

                    val error = exceptionHandler?.handleHttpException(
                        errorMessage = errorResponse?.message,
                        status = response.status
                    )
                    throw DevengException(
                        error = error ?: DevengUiError.UnknownError("Unknown error"),
                        statusCode = response.status.value
                    )
                }
            }
        } catch (e: Exception) {
            if (e is DevengException) {
                throw e
            } else {
                val error = exceptionHandler?.handleNetworkException(e)
                logDebug(module = this, message = e.message)
                logDebug(module = this, message = e.cause)
                throw DevengException(error ?: DevengUiError.UnknownError("Unknown error"))
            }
        }
    }

    public suspend fun connectToWebSocket(
        endpoint: String,
        onConnected: suspend WebSocketConnection.() -> Unit,
        onMessageReceived: (String) -> Unit,
        onError: (Throwable) -> Unit,
        onClose: (() -> Unit)? = null
    ): WebSocketConnection {
        if (client == null) {
            throw (IllegalStateException("Client is not initialized"))
        }

        if (exceptionHandler == null) {
            throw (IllegalStateException("Exception handler is not initialized"))
        }

        val fullUrl = "${getSocketBaseUrl()}$endpoint"
        val connection = WebSocketConnection.getConnection(
            endpoint = endpoint,
            client = client!!,
            url = fullUrl,
            exceptionHandler = exceptionHandler!!
        )
        connection.start(
            token = getToken(),
            onConnected = onConnected,
            onMessageReceived = onMessageReceived,
            onError = onError,
            onClose = onClose
        )
        return connection
    }

    public suspend fun closeWebSocketConnection(endpoint: String) {
        WebSocketConnection.closeConnection(endpoint)
    }

    public suspend fun closeAllWebSocketConnections() {
        WebSocketConnection.closeAll()
    }
}
