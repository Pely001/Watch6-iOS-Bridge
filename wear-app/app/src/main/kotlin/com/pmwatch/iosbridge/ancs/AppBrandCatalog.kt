package com.pmwatch.iosbridge.ancs

import java.util.Locale
import kotlin.math.abs

/**
 * Monochrome notification glyph categories mapped to per-app vector drawables.
 */
enum class AppIconCategory {
    WHATSAPP,
    YOUTUBE,
    INSTAGRAM,
    TELEGRAM,
    MESSAGES,
    MAIL,
    PHONE,
    BANK,
    MUSIC,
    SHOPPING,
    CALENDAR,
    GENERIC,
}

/**
 * Visual branding metadata (display name, vector category, gradient colors, and monogram)
 * resolved purely in JVM without Android resource dependencies.
 */
data class AppBrandInfo(
    val displayName: String,
    val category: AppIconCategory,
    val primaryColor: Int,
    val secondaryColor: Int,
    val monogram: String,
)

/**
 * Catalog mapping iOS bundle IDs and dynamic app display names to visual branding metadata.
 */
object AppBrandCatalog {

    private data class BrandEntry(
        val displayName: String,
        val category: AppIconCategory,
        val primaryColor: Int,
        val secondaryColor: Int,
        val monogram: String,
    )

    private val BUNDLE_MAP: Map<String, BrandEntry> = mapOf(
        // Messengers & Social
        "net.whatsapp.WhatsApp" to BrandEntry("WhatsApp", AppIconCategory.WHATSAPP, 0xFF25D366.toInt(), 0xFF128C7E.toInt(), "WA"),
        "net.whatsapp.WhatsAppSMB" to BrandEntry("WhatsApp Business", AppIconCategory.WHATSAPP, 0xFF00A884.toInt(), 0xFF075E54.toInt(), "WB"),
        "ph.telegra.Telegraph" to BrandEntry("Telegram", AppIconCategory.TELEGRAM, 0xFF29B6F6.toInt(), 0xFF0088CC.toInt(), "TG"),
        "com.apple.MobileSMS" to BrandEntry("Mensagens", AppIconCategory.MESSAGES, 0xFF34C759.toInt(), 0xFF248A3D.toInt(), "MS"),
        "com.burbn.instagram" to BrandEntry("Instagram", AppIconCategory.INSTAGRAM, 0xFFE1306C.toInt(), 0xFF833AB4.toInt(), "IG"),
        "com.facebook.Messenger" to BrandEntry("Messenger", AppIconCategory.MESSAGES, 0xFF00B2FF.toInt(), 0xFF006AFF.toInt(), "MG"),
        "com.facebook.Facebook" to BrandEntry("Facebook", AppIconCategory.MESSAGES, 0xFF1877F2.toInt(), 0xFF0D47A1.toInt(), "FB"),
        "com.atebits.Tweetie2" to BrandEntry("X", AppIconCategory.MESSAGES, 0xFF263238.toInt(), 0xFF000000.toInt(), "X"),
        "com.HammerAndChisel.Discord" to BrandEntry("Discord", AppIconCategory.MESSAGES, 0xFF5865F2.toInt(), 0xFF3C45A5.toInt(), "DC"),
        "com.tinyspeck.chatlyio" to BrandEntry("Slack", AppIconCategory.MESSAGES, 0xFF611F69.toInt(), 0xFF4A154B.toInt(), "SL"),
        "com.microsoft.skype.teams" to BrandEntry("Teams", AppIconCategory.MESSAGES, 0xFF6264A7.toInt(), 0xFF464775.toInt(), "TM"),
        "com.zhiliaoapp.musically" to BrandEntry("TikTok", AppIconCategory.MUSIC, 0xFFEE1D52.toInt(), 0xFF010101.toInt(), "TT"),
        "com.linkedin.LinkedIn" to BrandEntry("LinkedIn", AppIconCategory.MESSAGES, 0xFF0A66C2.toInt(), 0xFF004182.toInt(), "IN"),
        "com.reddit.Reddit" to BrandEntry("Reddit", AppIconCategory.MESSAGES, 0xFFFF4500.toInt(), 0xFFCC3700.toInt(), "RD"),

        // Video & Music
        "com.google.ios.youtube" to BrandEntry("YouTube", AppIconCategory.YOUTUBE, 0xFFFF0000.toInt(), 0xFFB71C1C.toInt(), "YT"),
        "com.google.ios.youtubemusic" to BrandEntry("YT Music", AppIconCategory.MUSIC, 0xFFFF1744.toInt(), 0xFFC51162.toInt(), "YM"),
        "com.spotify.client" to BrandEntry("Spotify", AppIconCategory.MUSIC, 0xFF1DB954.toInt(), 0xFF15883E.toInt(), "SP"),
        "com.netflix.Netflix" to BrandEntry("Netflix", AppIconCategory.YOUTUBE, 0xFFE50914.toInt(), 0xFF8E0000.toInt(), "NF"),

        // Mail & Productivity
        "com.google.Gmail" to BrandEntry("Gmail", AppIconCategory.MAIL, 0xFFEA4335.toInt(), 0xFFC5221F.toInt(), "GM"),
        "com.apple.mobilemail" to BrandEntry("Mail", AppIconCategory.MAIL, 0xFF1E88E5.toInt(), 0xFF1565C0.toInt(), "ML"),
        "com.microsoft.Office.Outlook" to BrandEntry("Outlook", AppIconCategory.MAIL, 0xFF0078D4.toInt(), 0xFF005A9E.toInt(), "OL"),
        "com.apple.mobilecal" to BrandEntry("Calendário", AppIconCategory.CALENDAR, 0xFFFF3B30.toInt(), 0xFFC62828.toInt(), "CL"),
        "com.apple.reminders" to BrandEntry("Lembretes", AppIconCategory.CALENDAR, 0xFFFF9500.toInt(), 0xFFE65100.toInt(), "LB"),
        "com.apple.mobiletimer" to BrandEntry("Relógio", AppIconCategory.CALENDAR, 0xFFFF9F0A.toInt(), 0xFFCC7A00.toInt(), "RL"),
        "com.github.StormHammer" to BrandEntry("GitHub", AppIconCategory.GENERIC, 0xFF24292E.toInt(), 0xFF0D1117.toInt(), "GH"),

        // Phone & Calls
        "com.apple.mobilephone" to BrandEntry("Telefone", AppIconCategory.PHONE, 0xFF34C759.toInt(), 0xFF1B8E3E.toInt(), "TF"),
        "com.apple.InCallService" to BrandEntry("Chamada", AppIconCategory.PHONE, 0xFF30D158.toInt(), 0xFF1B8E3E.toInt(), "CH"),
        "com.apple.facetime" to BrandEntry("FaceTime", AppIconCategory.PHONE, 0xFF32D74B.toInt(), 0xFF1B8E3E.toInt(), "FT"),

        // Banks & Finance (Brazil & Global)
        "com.nubank.nuapp" to BrandEntry("Nubank", AppIconCategory.BANK, 0xFF820AD1.toInt(), 0xFF4C067D.toInt(), "NU"),
        "br.com.intermedium" to BrandEntry("Inter", AppIconCategory.BANK, 0xFFFF7A00.toInt(), 0xFFD84315.toInt(), "IN"),
        "com.itau.pers" to BrandEntry("Itaú", AppIconCategory.BANK, 0xFFEC7000.toInt(), 0xFF003399.toInt(), "IT"),
        "br.com.bradesco.next" to BrandEntry("Bradesco", AppIconCategory.BANK, 0xFFCC092F.toInt(), 0xFF880E4F.toInt(), "BR"),
        "com.santander.brasil" to BrandEntry("Santander", AppIconCategory.BANK, 0xFFEC0000.toInt(), 0xFF9B0000.toInt(), "ST"),
        "com.picpay.PicPay" to BrandEntry("PicPay", AppIconCategory.BANK, 0xFF11C76F.toInt(), 0xFF0B8F4E.toInt(), "PP"),
        "com.c6bank.app" to BrandEntry("C6 Bank", AppIconCategory.BANK, 0xFF2B2B2B.toInt(), 0xFF121212.toInt(), "C6"),

        // Delivery, Shopping & Mobility
        "br.com.brainweb.ifood" to BrandEntry("iFood", AppIconCategory.SHOPPING, 0xFFEA1D2C.toInt(), 0xFFB71C1C.toInt(), "IF"),
        "com.mercadolibre.mlapp" to BrandEntry("Mercado Livre", AppIconCategory.SHOPPING, 0xFFFFE600.toInt(), 0xFFF57F17.toInt(), "ML"),
        "com.shopee.br" to BrandEntry("Shopee", AppIconCategory.SHOPPING, 0xFFEE4D2D.toInt(), 0xFFC62828.toInt(), "SH"),
        "com.amazon.Amazon" to BrandEntry("Amazon", AppIconCategory.SHOPPING, 0xFFFF9900.toInt(), 0xFFE65100.toInt(), "AZ"),
        "com.ubercab.UberClient" to BrandEntry("Uber", AppIconCategory.SHOPPING, 0xFF212121.toInt(), 0xFF000000.toInt(), "UB"),
    )

    private val KEYWORD_BRANDS: List<Pair<String, BrandEntry>> = listOf(
        "whatsapp" to BrandEntry("WhatsApp", AppIconCategory.WHATSAPP, 0xFF25D366.toInt(), 0xFF128C7E.toInt(), "WA"),
        "youtubemusic" to BrandEntry("YT Music", AppIconCategory.MUSIC, 0xFFFF1744.toInt(), 0xFFC51162.toInt(), "YM"),
        "yt music" to BrandEntry("YT Music", AppIconCategory.MUSIC, 0xFFFF1744.toInt(), 0xFFC51162.toInt(), "YM"),
        "youtube" to BrandEntry("YouTube", AppIconCategory.YOUTUBE, 0xFFFF0000.toInt(), 0xFFB71C1C.toInt(), "YT"),
        "instagram" to BrandEntry("Instagram", AppIconCategory.INSTAGRAM, 0xFFE1306C.toInt(), 0xFF833AB4.toInt(), "IG"),
        "telegram" to BrandEntry("Telegram", AppIconCategory.TELEGRAM, 0xFF29B6F6.toInt(), 0xFF0088CC.toInt(), "TG"),
        "gmail" to BrandEntry("Gmail", AppIconCategory.MAIL, 0xFFEA4335.toInt(), 0xFFC5221F.toInt(), "GM"),
        "outlook" to BrandEntry("Outlook", AppIconCategory.MAIL, 0xFF0078D4.toInt(), 0xFF005A9E.toInt(), "OL"),
        "mail" to BrandEntry("Mail", AppIconCategory.MAIL, 0xFF1E88E5.toInt(), 0xFF1565C0.toInt(), "ML"),
        "nubank" to BrandEntry("Nubank", AppIconCategory.BANK, 0xFF820AD1.toInt(), 0xFF4C067D.toInt(), "NU"),
        "inter" to BrandEntry("Inter", AppIconCategory.BANK, 0xFFFF7A00.toInt(), 0xFFD84315.toInt(), "IN"),
        "itau" to BrandEntry("Itaú", AppIconCategory.BANK, 0xFFEC7000.toInt(), 0xFF003399.toInt(), "IT"),
        "itaú" to BrandEntry("Itaú", AppIconCategory.BANK, 0xFFEC7000.toInt(), 0xFF003399.toInt(), "IT"),
        "bradesco" to BrandEntry("Bradesco", AppIconCategory.BANK, 0xFFCC092F.toInt(), 0xFF880E4F.toInt(), "BR"),
        "santander" to BrandEntry("Santander", AppIconCategory.BANK, 0xFFEC0000.toInt(), 0xFF9B0000.toInt(), "ST"),
        "picpay" to BrandEntry("PicPay", AppIconCategory.BANK, 0xFF11C76F.toInt(), 0xFF0B8F4E.toInt(), "PP"),
        "ifood" to BrandEntry("iFood", AppIconCategory.SHOPPING, 0xFFEA1D2C.toInt(), 0xFFB71C1C.toInt(), "IF"),
        "mercado" to BrandEntry("Mercado Livre", AppIconCategory.SHOPPING, 0xFFFFE600.toInt(), 0xFFF57F17.toInt(), "ML"),
        "shopee" to BrandEntry("Shopee", AppIconCategory.SHOPPING, 0xFFEE4D2D.toInt(), 0xFFC62828.toInt(), "SH"),
        "amazon" to BrandEntry("Amazon", AppIconCategory.SHOPPING, 0xFFFF9900.toInt(), 0xFFE65100.toInt(), "AZ"),
        "spotify" to BrandEntry("Spotify", AppIconCategory.MUSIC, 0xFF1DB954.toInt(), 0xFF15883E.toInt(), "SP"),
        "discord" to BrandEntry("Discord", AppIconCategory.MESSAGES, 0xFF5865F2.toInt(), 0xFF3C45A5.toInt(), "DC"),
        "slack" to BrandEntry("Slack", AppIconCategory.MESSAGES, 0xFF611F69.toInt(), 0xFF4A154B.toInt(), "SL"),
        "teams" to BrandEntry("Teams", AppIconCategory.MESSAGES, 0xFF6264A7.toInt(), 0xFF464775.toInt(), "TM"),
        "messenger" to BrandEntry("Messenger", AppIconCategory.MESSAGES, 0xFF00B2FF.toInt(), 0xFF006AFF.toInt(), "MG"),
        "mensagens" to BrandEntry("Mensagens", AppIconCategory.MESSAGES, 0xFF34C759.toInt(), 0xFF248A3D.toInt(), "MS"),
        "telefone" to BrandEntry("Telefone", AppIconCategory.PHONE, 0xFF34C759.toInt(), 0xFF1B8E3E.toInt(), "TF"),
        "facetime" to BrandEntry("FaceTime", AppIconCategory.PHONE, 0xFF32D74B.toInt(), 0xFF1B8E3E.toInt(), "FT"),
        "calend" to BrandEntry("Calendário", AppIconCategory.CALENDAR, 0xFFFF3B30.toInt(), 0xFFC62828.toInt(), "CL"),
        "lembrete" to BrandEntry("Lembretes", AppIconCategory.CALENDAR, 0xFFFF9500.toInt(), 0xFFE65100.toInt(), "LB"),
    )

    private val FALLBACK_PALETTE: List<Pair<Int, Int>> = listOf(
        0xFF29B6F6.toInt() to 0xFF0277BD.toInt(),
        0xFF66BB6A.toInt() to 0xFF2E7D32.toInt(),
        0xFFAB47BC.toInt() to 0xFF6A1B9A.toInt(),
        0xFFFF7043.toInt() to 0xFFD84315.toInt(),
        0xFF26A69A.toInt() to 0xFF00695C.toInt(),
        0xFF5C6BC0.toInt() to 0xFF283593.toInt(),
    )

    /**
     * Returns true if [bundleId] is statically known without querying iOS `GetAppAttributes`.
     */
    fun hasStaticName(bundleId: String): Boolean {
        val trimmed = bundleId.trim()
        if (trimmed.isEmpty()) return false
        if (BUNDLE_MAP.containsKey(trimmed)) return true
        val lower = trimmed.lowercase(Locale.ROOT)
        return KEYWORD_BRANDS.any { (keyword, _) -> lower.contains(keyword) }
    }

    /**
     * Resolves display name, icon category, colors, and monogram from an iOS bundle ID and optional
     * dynamic display name fetched via ANCS `CommandIDGetAppAttributes`.
     */
    fun resolve(bundleId: String, dynamicName: String? = null): AppBrandInfo {
        val trimmedId = bundleId.trim()
        val cleanDynamic = dynamicName?.trim()?.takeIf { it.isNotEmpty() }

        BUNDLE_MAP[trimmedId]?.let { entry ->
            return AppBrandInfo(
                displayName = cleanDynamic ?: entry.displayName,
                category = entry.category,
                primaryColor = entry.primaryColor,
                secondaryColor = entry.secondaryColor,
                monogram = entry.monogram,
            )
        }

        val lowerDynamic = cleanDynamic?.lowercase(Locale.ROOT).orEmpty()
        val lowerId = trimmedId.lowercase(Locale.ROOT)
        KEYWORD_BRANDS.firstOrNull { (keyword, _) ->
            lowerDynamic.contains(keyword) || lowerId.contains(keyword)
        }?.second?.let { entry ->
            return AppBrandInfo(
                displayName = cleanDynamic ?: entry.displayName,
                category = entry.category,
                primaryColor = entry.primaryColor,
                secondaryColor = entry.secondaryColor,
                monogram = entry.monogram,
            )
        }

        val fallbackName = when {
            cleanDynamic != null && !isOpaqueHexIdentifier(cleanDynamic) -> cleanDynamic
            trimmedId.isEmpty() -> "iPhone"
            isOpaqueHexIdentifier(trimmedId) -> "App iOS"
            else -> humanizeBundleSegment(trimmedId)
        }

        val paletteIndex = abs((trimmedId.ifEmpty { fallbackName }).hashCode()) % FALLBACK_PALETTE.size
        val (primary, secondary) = FALLBACK_PALETTE[paletteIndex]
        return AppBrandInfo(
            displayName = fallbackName,
            category = AppIconCategory.GENERIC,
            primaryColor = primary,
            secondaryColor = secondary,
            monogram = buildMonogram(fallbackName),
        )
    }

    private fun isOpaqueHexIdentifier(value: String): Boolean {
        if (value.length < 20 || value.contains('.')) return false
        return value.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' || ch == '-' }
    }

    private fun humanizeBundleSegment(bundleId: String): String {
        val segment = bundleId.substringAfterLast('.').ifBlank { bundleId }
        return segment.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase(Locale.getDefault()) else ch.toString()
        }
    }

    private fun buildMonogram(name: String): String {
        val words = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return when {
            words.size >= 2 -> "${words[0].first()}${words[1].first()}".uppercase(Locale.ROOT)
            words.size == 1 -> words[0].take(2).uppercase(Locale.ROOT)
            else -> "AP"
        }
    }
}
