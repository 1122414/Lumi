package com.lumi.camera

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

internal open class FakeHttp : HttpURLConnection(URL("https://example.test")) {
    override fun connect() {}
    override fun disconnect() {}
    override fun usingProxy() = false
    override fun getResponseCode() = 200
    override fun getContentLengthLong() = -1L
    override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
    override fun getInputStream(): InputStream = byteArrayOf(1, 2, 3).inputStream()
}
