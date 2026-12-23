package networking

import error_handling.DevengException
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import networking.session.RefreshCoordinator
import networking.util.DevengHttpMethod
import networking.util.createHttpClient

class DevengNetworkingModuleRequestBodyTest {

    private val sentRequests = mutableListOf<HttpRequestData>()

    @Test
    fun sendRequest_withFormUrlEncoded_postsTheEncodedFields() = runTest {
        val vehicle = createModule().sendRequest<Unit, Vehicle>(
            endpoint = ENDPOINT,
            requestMethod = DevengHttpMethod.FORM_URLENCODED,
            additionalFormFields = FORM_FIELDS
        )

        assertEquals(VEHICLE, vehicle)
        assertFormRequest(sentRequests.single())
    }

    @Test
    fun sendRequest_withFormUrlEncodedAndSerializers_postsTheEncodedFields() = runTest {
        val vehicle = createModule().sendRequest<Vehicle, Vehicle>(
            endpoint = ENDPOINT,
            requestMethod = DevengHttpMethod.FORM_URLENCODED,
            responseSerializer = Vehicle.serializer(),
            additionalFormFields = FORM_FIELDS
        )

        assertEquals(VEHICLE, vehicle)
        assertFormRequest(sentRequests.single())
    }

    @Test
    fun sendRequestForHttpResponse_withFormUrlEncoded_postsTheEncodedFields() = runTest {
        val response = createModule().sendRequestForHttpResponse<Unit>(
            endpoint = ENDPOINT,
            requestMethod = DevengHttpMethod.FORM_URLENCODED,
            additionalFormFields = FORM_FIELDS
        )

        assertEquals(VEHICLE_JSON, response.bodyAsText())
        assertFormRequest(sentRequests.single())
    }

    @Test
    fun sendRequest_withFormUrlEncodedAndNoFields_postsAnEmptyForm() = runTest {
        createModule().sendRequest<Unit, Vehicle>(
            endpoint = ENDPOINT,
            requestMethod = DevengHttpMethod.FORM_URLENCODED
        )

        val request = sentRequests.single()
        assertEquals(ContentType.Application.FormUrlEncoded, request.contentTypeWithoutParameters())
        assertEquals("", request.bodyText())
    }

    @Test
    fun sendRequest_withFormUrlEncodedAndErrorStatus_throwsTheStatusCode() = runTest {
        val module = createModule(statuses = listOf(HttpStatusCode.BadRequest))

        val exception = assertFailsWith<DevengException> {
            module.sendRequest<Unit, Vehicle>(
                endpoint = ENDPOINT,
                requestMethod = DevengHttpMethod.FORM_URLENCODED,
                additionalFormFields = FORM_FIELDS
            )
        }

        assertEquals(HttpStatusCode.BadRequest.value, exception.statusCode)
    }

    @Test
    fun sendRequest_withFormUrlEncodedAndExpiredSession_sendsTheSameFormAfterTheRefresh() = runTest {
        val module = createModule(statuses = listOf(HttpStatusCode.Unauthorized, HttpStatusCode.OK))

        module.sendRequest<Unit, Vehicle>(
            endpoint = ENDPOINT,
            requestMethod = DevengHttpMethod.FORM_URLENCODED,
            additionalFormFields = FORM_FIELDS
        )

        assertEquals(2, sentRequests.size)
        sentRequests.forEach { request -> assertFormRequest(request) }
    }

    @Test
    fun sendRequest_withPostAndRequestBody_stillSendsJson() = runTest {
        createModule().sendRequest<Vehicle, Vehicle>(
            endpoint = ENDPOINT,
            requestBody = VEHICLE,
            requestMethod = DevengHttpMethod.POST
        )

        val request = sentRequests.single()
        assertEquals(ContentType.Application.Json, request.contentTypeWithoutParameters())
        assertEquals(VEHICLE_JSON, request.bodyText())
    }

    @Test
    fun sendRequest_withMultipartFile_stillSendsMultipart() = runTest {
        createModule().sendRequest<Unit, Vehicle>(
            endpoint = ENDPOINT,
            requestMethod = DevengHttpMethod.MULTIPART,
            fileName = "plate.txt",
            fileContent = "file-content".encodeToByteArray(),
            additionalFormFields = mapOf("source" to "camera")
        )

        val request = sentRequests.single()
        val body = request.bodyText()
        assertEquals(ContentType.MultiPart.FormData, request.contentTypeWithoutParameters())
        assertTrue("file-content" in body)
        assertTrue("camera" in body)
    }

    private fun createModule(
        statuses: List<HttpStatusCode> = listOf(HttpStatusCode.OK)
    ): DevengNetworkingModule {
        val config = DevengNetworkingConfig(loggingEnabled = false)
        return DevengNetworkingModule().apply {
            initDevengNetworkingModule(REST_BASE_URL, config)
            client?.close()
            client = createHttpClient(
                engine = MockEngine { request ->
                    sentRequests += request
                    respond(
                        content = VEHICLE_JSON,
                        status = statuses[sentRequests.lastIndex],
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    )
                },
                config = config,
                currentAccessToken = { "" },
                refreshCoordinator = RefreshCoordinator(
                    refresher = { true },
                    refreshTimeoutMillis = REFRESH_TIMEOUT_MILLIS
                )
            )
        }
    }

    private suspend fun assertFormRequest(request: HttpRequestData) {
        assertEquals(HttpMethod.Post, request.method)
        assertEquals(ContentType.Application.FormUrlEncoded, request.contentTypeWithoutParameters())
        assertEquals(ENCODED_FORM, request.bodyText())
    }

    private fun HttpRequestData.contentTypeWithoutParameters(): ContentType? =
        body.contentType?.withoutParameters()

    private suspend fun HttpRequestData.bodyText(): String = body.toByteArray().decodeToString()

    @Serializable
    private data class Vehicle(val plate: String)

    private companion object {
        const val REST_BASE_URL = "https://example.test/"
        const val ENDPOINT = "vehicles"
        const val REFRESH_TIMEOUT_MILLIS = 30_000L
        const val VEHICLE_JSON = """{"plate":"34 ABC 123"}"""
        const val ENCODED_FORM = "plate=34+ABC+123&city=%C4%B0zmir+%C5%9Fehri&note=a%26b%3Dc%2Bd&empty="
        val VEHICLE = Vehicle(plate = "34 ABC 123")
        val FORM_FIELDS = mapOf(
            "plate" to "34 ABC 123",
            "city" to "İzmir şehri",
            "note" to "a&b=c+d",
            "empty" to ""
        )
    }
}
