package app.myspoti.host.android

import android.content.Context
import android.net.http.HttpEngine
import android.net.http.HttpException
import android.net.http.UploadDataProvider
import android.net.http.UploadDataSink
import android.net.http.UrlRequest
import android.net.http.UrlResponseInfo
import androidx.annotation.RequiresApi
import okhttp3.Headers
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * The platform's own HTTP stack (android.net.http, Cronet in the system since Android 14): the
 * first way a refused relayed command is sent again (see RelayRoutes). Chromium's network stack,
 * like the WebView's, without a new dependency.
 *
 * The request carries the headers the OkHttp relay sends, built in the same place, less
 * Accept-Encoding: this stack writes its own, as Chrome does, and decodes what it asked for. It
 * adds no "X-Requested-With" (that header is the WebView's own) and no cookie: the real Web
 * Player sends none to spclient.
 */
/** A body from memory (the platform has no ready-made one). */
@RequiresApi(34)
private class BytesUpload(private val bytes: ByteArray) : UploadDataProvider() {
    private var at = 0
    override fun getLength(): Long = bytes.size.toLong()
    override fun read(sink: UploadDataSink, buffer: ByteBuffer) {
        val n = minOf(buffer.remaining(), bytes.size - at)
        buffer.put(bytes, at, n)
        at += n
        sink.onReadSucceeded(false)
    }
    override fun rewind(sink: UploadDataSink) {
        at = 0
        sink.onRewindSucceeded()
    }
}

@RequiresApi(34)
internal object PlatformStack {
    @Volatile private var engine: HttpEngine? = null
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "relay-platform").apply { isDaemon = true } }

    private fun engine(context: Context): HttpEngine =
        engine ?: synchronized(this) { engine ?: HttpEngine.Builder(context).setEnableBrotli(true).build().also { engine = it } }

    fun fetch(
        context: Context,
        url: String,
        method: String,
        headers: Headers,
        sentBytes: ByteArray?,
        isBinaryBody: Boolean = false,
        done: (code: Int, headers: List<Pair<String, String>>, rawBytes: ByteArray, protocol: String, error: String?) -> Unit,
    ) {
        val out = ByteArrayOutputStream()
        val callback = object : UrlRequest.Callback {
            override fun onRedirectReceived(request: UrlRequest, info: UrlResponseInfo, newLocationUrl: String) = request.followRedirect()

            override fun onResponseStarted(request: UrlRequest, info: UrlResponseInfo) = request.read(ByteBuffer.allocateDirect(32 * 1024))

            override fun onReadCompleted(request: UrlRequest, info: UrlResponseInfo, buffer: ByteBuffer) {
                buffer.flip()
                val bytes = ByteArray(buffer.remaining())
                buffer.get(bytes)
                out.write(bytes)
                buffer.clear()
                request.read(buffer)
            }

            override fun onSucceeded(request: UrlRequest, info: UrlResponseInfo) =
                done(info.httpStatusCode, info.headers.asList.map { it.key to it.value }, out.toByteArray(), info.negotiatedProtocol, null)

            override fun onFailed(request: UrlRequest, info: UrlResponseInfo?, error: HttpException) =
                done(0, emptyList(), ByteArray(0), "", error.message ?: "failed")

            override fun onCanceled(request: UrlRequest, info: UrlResponseInfo?) = done(0, emptyList(), ByteArray(0), "", "canceled")
        }
        runCatching {
            val builder = engine(context).newUrlRequestBuilder(url, executor, callback).setHttpMethod(method)
            headers.forEach { (name, value) -> if (!name.equals("Accept-Encoding", true)) builder.addHeader(name, value) }
            if (method != "GET" && method != "HEAD") {
                // This stack refuses a body without a type: binary bodies default to octet-stream, strings to text/plain.
                if (headers["Content-Type"] == null) {
                    builder.addHeader("Content-Type", if (isBinaryBody) "application/octet-stream" else "text/plain;charset=UTF-8")
                }
                builder.setUploadDataProvider(BytesUpload(sentBytes ?: ByteArray(0)), executor)
            }
            builder.build().start()
        }.onFailure { done(0, emptyList(), ByteArray(0), "", it.message ?: "not sent") }
    }
}
