package networking.util

import io.ktor.http.HttpMethod

public enum class DevengHttpMethod {
    GET,
    POST,
    PUT,
    PATCH,
    DELETE,
    MULTIPART,

    /** Always a POST. The body holds only the `additionalFormFields`, so a `requestBody` is not sent. */
    FORM_URLENCODED
}

public fun DevengHttpMethod.toKtorHttpMethod(): HttpMethod {
    return when (this) {
        DevengHttpMethod.GET -> HttpMethod.Get
        DevengHttpMethod.POST -> HttpMethod.Post
        DevengHttpMethod.PUT -> HttpMethod.Put
        DevengHttpMethod.PATCH -> HttpMethod.Patch
        DevengHttpMethod.DELETE -> HttpMethod.Delete
        DevengHttpMethod.MULTIPART -> HttpMethod.Post
        DevengHttpMethod.FORM_URLENCODED -> HttpMethod.Post
    }
}