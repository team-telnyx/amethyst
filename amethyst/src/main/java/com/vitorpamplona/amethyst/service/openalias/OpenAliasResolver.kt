/**
 * Copyright (c) 2025 Vitor Pamplona
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of
 * this software and associated documentation files (the "Software"), to deal in
 * the Software without restriction, including without limitation the rights to use,
 * copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the
 * Software, and to permit persons to whom the Software is furnished to do so,
 * subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS
 * FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN
 * AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION
 * WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package com.vitorpamplona.amethyst.service.openalias

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.vitorpamplona.quartz.utils.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.coroutines.executeAsync
import kotlin.coroutines.cancellation.CancellationException

/**
 * OpenAlias resolver for cryptocurrency addresses.
 * Resolves user@domain.com format addresses to actual crypto addresses via DNS TXT records.
 * 
 * OpenAlias TXT record format:
 * oa1:xmr recipient_address=<ADDRESS>; recipient_name=<NAME>; tx_description=<DESC>;
 * 
 * See: https://openalias.org/
 */
class OpenAliasResolver {
    
    companion object {
        private const val TAG = "OpenAliasResolver"
        private const val DOH_CLOUDFLARE = "https://cloudflare-dns.com/dns-query"
    }

    /**
     * Result of an OpenAlias resolution
     */
    data class OpenAliasResult(
        val address: String,
        val recipientName: String? = null,
        val txDescription: String? = null,
        val cryptoType: String = "xmr"
    )

    /**
     * Resolve an OpenAlias address to an XMR address.
     * 
     * @param openAliasAddress Address in format: user@domain.com
     * @param okHttpClient OkHttpClient factory for making DNS-over-HTTPS requests
     * @return Resolved XMR address result, or null if resolution failed
     */
    suspend fun resolveXmr(
        openAliasAddress: String,
        okHttpClient: (String) -> OkHttpClient
    ): OpenAliasResult? {
        return resolve(openAliasAddress, "xmr", okHttpClient)
    }

    /**
     * Resolve an OpenAlias address for any cryptocurrency type.
     * 
     * @param openAliasAddress Address in format: user@domain.com
     * @param cryptoType Cryptocurrency prefix (e.g., "xmr", "btc")
     * @param okHttpClient OkHttpClient factory for making DNS-over-HTTPS requests
     * @return Resolved address result, or null if resolution failed
     */
    suspend fun resolve(
        openAliasAddress: String,
        cryptoType: String,
        okHttpClient: (String) -> OkHttpClient
    ): OpenAliasResult? {
        val fqdn = toFqdn(openAliasAddress) ?: return null
        
        val txtRecords = fetchDnsTxtRecords(fqdn, okHttpClient)
        
        return txtRecords
            .filter { it.startsWith("oa1:$cryptoType") }
            .firstNotNullOfOrNull { parseOpenAliasRecord(it, cryptoType) }
    }

    /**
     * Convert user@domain.com to FQDN for DNS lookup.
     * For OpenAlias, user@domain.com resolves to user.domain.com
     */
    private fun toFqdn(openAliasAddress: String): String? {
        val parts = openAliasAddress.split("@")
        if (parts.size != 2) {
            Log.d(TAG, "Invalid OpenAlias format: $openAliasAddress")
            return null
        }
        val user = parts[0].trim()
        val domain = parts[1].trim()
        if (user.isEmpty() || domain.isEmpty()) {
            return null
        }
        return "$user.$domain"
    }

    /**
     * Fetch DNS TXT records using DNS-over-HTTPS (Cloudflare).
     * This avoids issues with Android's limited DNS API access.
     */
    private suspend fun fetchDnsTxtRecords(
        fqdn: String,
        okHttpClient: (String) -> OkHttpClient
    ): List<String> {
        val url = "$DOH_CLOUDFLARE?name=$fqdn&type=TXT"
        val client = okHttpClient(url)
        
        return try {
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/dns-json")
                .build()
            
            client.newCall(request).executeAsync().use { response ->
                withContext(Dispatchers.IO) {
                    if (response.isSuccessful) {
                        parseDnsJsonResponse(response.body.string())
                    } else {
                        Log.d(TAG, "DNS lookup failed: ${response.code} for $fqdn")
                        emptyList()
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Error fetching DNS TXT for $fqdn", e)
            emptyList()
        }
    }

    /**
     * Parse Cloudflare DNS-over-HTTPS JSON response.
     * Response format: { "Answer": [{ "data": "\"txt record content\"" }] }
     */
    private fun parseDnsJsonResponse(json: String): List<String> {
        return try {
            val mapper = jacksonObjectMapper()
            val tree = mapper.readTree(json)
            val answers = tree.get("Answer") ?: return emptyList()
            
            answers.mapNotNull { answer ->
                val data = answer.get("data")?.asText()
                // DNS TXT records are quoted in the JSON response
                data?.trim('"')
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing DNS JSON response", e)
            emptyList()
        }
    }

    /**
     * Parse an OpenAlias TXT record.
     * Format: oa1:xmr recipient_address=<addr>; recipient_name=<name>; tx_description=<desc>;
     */
    private fun parseOpenAliasRecord(record: String, cryptoType: String): OpenAliasResult? {
        if (!record.startsWith("oa1:$cryptoType")) {
            return null
        }
        
        val address = extractField(record, "recipient_address") ?: return null
        
        return OpenAliasResult(
            address = address,
            recipientName = extractField(record, "recipient_name"),
            txDescription = extractField(record, "tx_description"),
            cryptoType = cryptoType
        )
    }

    /**
     * Extract a field value from an OpenAlias record.
     * Fields are in format: field_name=value;
     */
    private fun extractField(record: String, fieldName: String): String? {
        val regex = Regex("""$fieldName=([^;]+)""")
        val match = regex.find(record) ?: return null
        return match.groupValues[1].trim()
    }

    /**
     * Validate an XMR address format.
     * Standard addresses start with 4, subaddresses with 8.
     */
    fun isValidXmrAddress(address: String): Boolean {
        val trimmed = address.trim()
        // Standard address: 95 chars starting with 4
        // Subaddress: 95 chars starting with 8
        // Integrated address: 106 chars starting with 4
        return when {
            trimmed.length == 95 && (trimmed.startsWith("4") || trimmed.startsWith("8")) -> true
            trimmed.length == 106 && trimmed.startsWith("4") -> true
            else -> false
        }
    }

    /**
     * Check if a string looks like an OpenAlias address (user@domain.com format).
     */
    fun isOpenAliasFormat(address: String): Boolean {
        val parts = address.split("@")
        return parts.size == 2 && parts[0].isNotEmpty() && parts[1].contains(".")
    }
}
