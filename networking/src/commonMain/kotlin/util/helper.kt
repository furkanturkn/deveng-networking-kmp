package networking.util

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.headers
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMessageBuilder
import io.ktor.http.URLBuilder
import io.ktor.http.parameters
import networking.DevengNetworkingModule

public fun logDebug(
    module: DevengNetworkingModule? = null,
    tag: String? = null,
    message: Any?
) {
    // If module is null, always log (for cases like WebSocketConnection where module isn't available)
    val shouldLog = module?.loggingEnabled ?: true
    if (shouldLog) {
        if (tag != null) {
            println("[$tag] $message")
        } else {
            println(message)
        }
    }
}

/**
 * Extension function to add query parameters to the URL builder.
 * Supports both single String values and List<String> for repeated query parameters.
 */
public fun URLBuilder.addQueryParameters(queryParameters: Map<String, Any>?) {
    queryParameters?.forEach { (key, value) ->
        when (value) {
            is String -> parameters.append(key, value)
            is List<*> -> {
                value.forEach { item ->
                    if (item is String) {
                        parameters.append(key, item)
                    }
                    else {
                        parameters.append(key, item.toString())
                    }
                }
            }
            else -> {
                parameters.append(key, value.toString())
            }
        }
    }
}

/**
 * Extension function to add path parameters to an endpoint.
 * Supports any type of value, converting it to String for URL replacement.
 */
public fun String.addPathParameters(pathParameters: Map<String, Any>?): String {
    return pathParameters?.entries?.fold(this) { acc, (key, value) ->
        acc.replace("{$key}", value.toString())
    } ?: this
}

/**
 * Extension function to set the authorization header in the request builder.
 */
public fun HttpMessageBuilder.setupAuthorizationHeader(token: String) {
    this.headers {
        append("Authorization", "Bearer $token")
    }

}

/**
 * Extension function to set the locale header in the request builder.
 */
public fun HttpMessageBuilder.setupLocaleHeader(locale: String) {
    this.headers {
        append("language", locale)
    }
}

/**
 * Extension function to set extra custom headers in the request builder.
 */
public fun HttpMessageBuilder.setupCustomHeaders(customHeaders: Map<String, String>) {
    this.headers {
        customHeaders.forEach { (key, value) ->
            append(key, value)
        }
    }
}

/**
 * Sets the headers of one request. [requestHeaders] apply to this request only and win over the
 * module's custom and dynamic headers with the same name. A request that is not
 * [isSessionAuthenticated] carries no session token, for endpoints that authenticate some other way.
 */
public fun HttpMessageBuilder.setupAllHeaders(
    module: DevengNetworkingModule,
    requestHeaders: Map<String, String>? = null,
    isSessionAuthenticated: Boolean = true
) {
    val token = module.getToken()
    if (isSessionAuthenticated && token.isNotBlank()) {
        setupAuthorizationHeader(token = token)
    }

    if (module.exceptionHandler?.locale != null) {
        setupLocaleHeader(
            locale = module.exceptionHandler?.locale.toString()
        )
    }

    setupCustomHeaders(module.getCustomHeaders() + module.getDynamicHeaders() + requestHeaders.orEmpty())
}

public fun buildRequestUrl(
    module: DevengNetworkingModule,
    endpoint: String,
    pathParameters: Map<String, Any>? = null
): String {
    val resolvedEndpoint = endpoint.addPathParameters(pathParameters = pathParameters)
    return "${module.getRestBaseUrl()}$resolvedEndpoint"
}

/**
 * Helper function to create multipart content for file uploads
 */
public fun createMultipartContent(
    fileName: String,
    fileContent: ByteArray,
    fileFieldName: String = "File",
    additionalFields: Map<String, String>? = null,
    mimeType: String? = null
): MultiPartFormDataContent {
    return MultiPartFormDataContent(
        formData {
            // Add file
            append(
                key = fileFieldName,
                value = fileContent,
                headers = Headers.build {
                    append(
                        HttpHeaders.ContentDisposition,
                        "form-data; name=\"$fileFieldName\"; filename=\"$fileName\""
                    )
                    append(
                        HttpHeaders.ContentType, 
                        mimeType ?: detectMimeType(fileName)
                    )
                }
            )
            
            // Add additional fields
            additionalFields?.forEach { (key, value) ->
                append(key, value)
            }
        }
    )
}

@PublishedApi
internal fun createFormUrlEncodedContent(formFields: Map<String, String>): FormDataContent {
    return FormDataContent(
        parameters {
            formFields.forEach { (key, value) ->
                append(key, value)
            }
        }
    )
}

/**
 * Detects MIME type based on file extension
 */
public fun detectMimeType(fileName: String): String {
    return when (fileName.substringAfterLast('.').lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "pdf" -> "application/pdf"
        "txt" -> "text/plain"
        "json" -> "application/json"
        "xml" -> "application/xml"
        "doc" -> "application/msword"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "xls" -> "application/vnd.ms-excel"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "mp4" -> "video/mp4"
        "mp3" -> "audio/mpeg"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }
}

public fun HttpRequestBuilder.setupQueryParameters(queryParameters: Map<String, Any>?) {
    url {
        addQueryParameters(queryParameters = queryParameters)
    }
}