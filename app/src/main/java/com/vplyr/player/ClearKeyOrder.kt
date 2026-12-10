package com.vplyr.player

import android.util.Log

/**
 * Which way round a source writes its ClearKey pair, learned on the device.
 *
 * The Ostora suffix is written <kid>:<key> as far as we know, but a wrong guess
 * does not fail loudly: the samples decrypt to noise and the decoder throws a
 * bare CodecException. So the first decoding failure on a URL retries that URL
 * once with the pair swapped, and whichever order then plays is remembered per
 * host for the rest of the session.
 */
internal object ClearKeyOrder {
    private const val TAG = "VplyrDrm"

    private val swapped = HashMap<String, Boolean>()
    private val retried = HashSet<String>()

    fun isSwapped(host: String): Boolean = swapped[host] == true

    fun markSwapped(host: String, value: Boolean) {
        swapped[host] = value
        Log.i(TAG, "clearkey order for " + host + ": " + (if (value) "key:kid (swapped)" else "kid:key (as sent)"))
    }

    /** True the first time this URL asks for the swap retry, false after that. */
    fun claimRetry(url: String): Boolean = retried.add(url)

    fun hostOf(url: String): String = runCatching {
        java.net.URI(url).host.orEmpty().lowercase()
    }.getOrDefault("")
}
