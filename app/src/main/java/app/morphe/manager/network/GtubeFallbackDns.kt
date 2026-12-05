/*
 * G Tube addition: DNS that survives a blocking Private DNS (DNS-over-TLS) setting.
 *
 * Android's system Private DNS is used first, so normal setups behave exactly as
 * before. If the system resolver fails (UnknownHostException — e.g. an ad-blocking
 * Private DNS provider blocks the patch-bundle / update hosts, or the provider is
 * unreachable), the same hostname is retried over DNS-over-HTTPS, first Cloudflare
 * then Google, using their dns-json APIs. The DoH clients use a bootstrap resolver
 * with literal IPs for the DoH hosts themselves, so they never recurse into this
 * resolver.
 *
 * This only fixes DNS-level blocking of the *manager's own* connections (patch
 * bundles, update checks). It cannot change how the patched YouTube app itself
 * resolves Innertube / googlevideo inside YouTube's own networking (Cronet), and
 * it cannot change DNS inside MicroG either. In particular it does NOT cover
 * the SponsorBlock domains (sponsor.ajay.app, sb.ltn.fi) or the Return YouTube
 * Dislike API (returnyoutubedislikeapi.com) when those are called from inside
 * the patched YouTube app — e.g. under ControlD Free p2 (p2.freedns.controld.com,
 * Ads and Tracking filter) those stay blocked. SponsorBlock is therefore off by
 * default in G Tube, and the user has to switch Private DNS (to ControlD p0/p1
 * or dns.google) or whitelist those domains for it to work — see the Private
 * DNS help in Settings > About.
 */

package app.morphe.manager.network

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

object GtubeFallbackDns : Dns {

    private val json = Json { ignoreUnknownKeys = true }

    /** Literal IPs for the DoH endpoints, so the bootstrap client never needs DNS. */
    private val bootstrapHosts = mapOf(
        "cloudflare-dns.com" to listOf("1.1.1.1", "1.0.0.1"),
        "dns.google" to listOf("8.8.8.8", "8.8.4.4"),
    )

    private val bootstrapDns = Dns { hostname ->
        bootstrapHosts[hostname]?.map { InetAddress.getByName(it) }
            ?: Dns.SYSTEM.lookup(hostname)
    }

    private val bootstrapClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(bootstrapDns)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** DoH JSON endpoints, tried in order. Both answer application/dns-json. */
    private val dohEndpoints = listOf(
        "https://cloudflare-dns.com/dns-query",
        "https://dns.google/resolve",
    )

    override fun lookup(hostname: String): List<InetAddress> {
        // System DNS first, IPv4 preferred (as the manager did before).
        try {
            val addresses = Dns.SYSTEM.lookup(hostname)
            val ipv4 = addresses.filterIsInstance<Inet4Address>()
            return ipv4.ifEmpty { addresses }
        } catch (e: SecurityException) {
            // A firewall or revoked network permission fails with EPERM; keep the
            // old behaviour of failing fast instead of hiding it behind DoH.
            throw UnknownHostException(hostname).apply { initCause(e) }
        } catch (_: UnknownHostException) {
            // Fall through to DNS-over-HTTPS below.
        }
        var lastError: Exception? = null
        for (endpoint in dohEndpoints) {
            try {
                return lookupOverHttps(endpoint, hostname)
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw UnknownHostException(
            "G Tube DNS: system DNS and DNS-over-HTTPS both failed for $hostname" +
                (lastError?.let { ": ${it.message}" } ?: "")
        )
    }

    private fun lookupOverHttps(endpoint: String, hostname: String): List<InetAddress> {
        val url = "$endpoint?name=$hostname&type=A"
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .build()
        bootstrapClient.newCall(request).execute().use { response ->
            val body = response.body?.string()
                ?: throw UnknownHostException("Empty DoH response for $hostname")
            if (!response.isSuccessful) {
                throw UnknownHostException("DoH query failed for $hostname: HTTP ${response.code}")
            }
            val answers = json.parseToJsonElement(body).jsonObject["Answer"]?.jsonArray
                ?: throw UnknownHostException("No DoH answer for $hostname")
            val addresses = answers.mapNotNull { element ->
                val obj = element.jsonObject
                if (obj["type"]?.jsonPrimitive?.int == 1) {
                    obj["data"]?.jsonPrimitive?.content?.let { InetAddress.getByName(it) }
                } else null
            }
            if (addresses.isEmpty()) throw UnknownHostException("No A record for $hostname")
            return addresses
        }
    }
}
