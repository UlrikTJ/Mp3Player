package com.mp3player.data.network

import android.content.Context
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

class WrongPasswordException : IOException("The server wants a password. Check it in Settings")

/** The server's address and password. The password only ever goes to that address. */
object ServerAccess {
    const val PASSWORD_KEY = "server_password"

    @Volatile
    private var password: String = ""

    @Volatile
    private var baseUrl: String? = null

    fun load(context: Context, defaultAddress: String) {
        val prefs = context.getSharedPreferences("Mp3PlayerPrefs", Context.MODE_PRIVATE)
        set(prefs.getString("server_ip", null) ?: defaultAddress, prefs.getString(PASSWORD_KEY, null).orEmpty())
    }

    fun set(address: String, password: String) {
        baseUrl = ServerAddress.toBaseUrl(address)
        this.password = password.trim()
    }

    /** What to send along with a request to [url]; null when it does not go to the server or there is no password. */
    fun authorizationFor(url: String): String? {
        val server = baseUrl?.toHttpUrlOrNull() ?: return null
        val target = url.toHttpUrlOrNull() ?: return null
        val isServer = target.scheme == server.scheme && target.host == server.host && target.port == server.port
        return if (isServer && password.isNotEmpty()) Credentials.basic("mp3player", password, Charsets.UTF_8) else null
    }
}

/** Sends the password, and turns a refusal into an error that says what to do. */
class ServerAccessInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val authorization = ServerAccess.authorizationFor(request.url.toString())
        val response = chain.proceed(if (authorization == null) request else request.newBuilder().header("Authorization", authorization).build())
        if (response.code == 401) {
            response.close()
            throw WrongPasswordException()
        }
        return response
    }
}
