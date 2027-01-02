package com.pmwatch.iosbridge.notification

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

data class ResolvedAgendaCaller(
    val displayName: String,
    val subtitle: String,
)

/**
 * Resolves incoming ANCS call numbers against the watch's local Contacts agenda
 * (`ContactsContract.PhoneLookup`) when `READ_CONTACTS` is granted, with zero network dependency.
 */
object WatchAgendaLookup {

    fun resolveCaller(
        context: Context,
        title: String,
        subtitle: String,
        message: String,
        brandDisplayName: String,
    ): ResolvedAgendaCaller {
        val rawTitle = title.trim()
        val rawSubtitle = subtitle.trim()
        val rawMessage = message.trim()

        val phoneCandidate = extractPhoneCandidate(rawTitle, rawSubtitle, rawMessage)
        val phoneText = phoneCandidate?.first.orEmpty()

        if (looksLikeRealName(rawTitle, brandDisplayName)) {
            val detail = rawMessage.ifBlank { rawSubtitle }.ifBlank { "Chamada recebida ($brandDisplayName)" }
            return ResolvedAgendaCaller(displayName = rawTitle, subtitle = detail)
        }

        if (phoneText.isNotBlank()) {
            val localContact = lookupWatchContacts(context, phoneText)
            if (!localContact.isNullOrBlank()) {
                return ResolvedAgendaCaller(displayName = localContact, subtitle = phoneText)
            }
            val detail = rawMessage.ifBlank { rawSubtitle }.ifBlank { "Chamada recebida ($brandDisplayName)" }
            return ResolvedAgendaCaller(displayName = phoneText, subtitle = detail)
        }

        val fallbackName = rawTitle.ifBlank { rawSubtitle }.ifBlank { brandDisplayName }
        val fallbackDetail = rawMessage.ifBlank { rawSubtitle }.ifBlank { "Chamada recebida ($brandDisplayName)" }
        return ResolvedAgendaCaller(displayName = fallbackName, subtitle = fallbackDetail)
    }

    internal fun extractPhoneCandidate(vararg texts: String): Pair<String, String>? {
        val phonePattern = Regex("""(?:\+?|\()\d[\d\s().-]{5,}\d""")
        for (raw in texts) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val match = phonePattern.find(trimmed)
            if (match != null) {
                val digits = match.value.filter(Char::isDigit)
                if (digits.length >= 7) {
                    return match.value.trim() to digits
                }
            }
            val pureDigits = trimmed.filter(Char::isDigit)
            if (pureDigits.length >= 7 && trimmed.count(Char::isLetter) <= 2) {
                return trimmed to pureDigits
            }
        }
        return null
    }

    internal fun looksLikeRealName(title: String, brandDisplayName: String): Boolean {
        val t = title.trim()
        if (t.isEmpty()) return false
        val lower = t.lowercase()
        val genericTitles = setOf(
            brandDisplayName.trim().lowercase(),
            "telefone",
            "phone",
            "chamada",
            "chamada recebida",
            "ligação",
            "ligacao",
            "incoming call",
            "chamada de voz",
            "chamada de vídeo",
            "desconhecido",
            "unknown",
            "número desconhecido",
            "numero desconhecido",
            "número privado",
            "privado",
        )
        if (lower in genericTitles) return false
        val digits = t.count(Char::isDigit)
        val letters = t.count(Char::isLetter)
        if (digits >= 7 && letters <= 2) return false
        return letters >= 2
    }

    private fun lookupWatchContacts(context: Context, phoneQuery: String): String? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return runCatching {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phoneQuery),
            )
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.trim()?.takeIf { it.isNotEmpty() }
                } else {
                    null
                }
            }
        }.getOrNull()
    }
}
