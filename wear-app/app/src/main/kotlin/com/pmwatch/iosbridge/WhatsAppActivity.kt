package com.pmwatch.iosbridge

import com.pmwatch.iosbridge.whatsapp.MessagingPlatform

/**
 * Standalone Wear OS launcher entry point for WhatsApp.
 */
class WhatsAppActivity : MessagingHostActivity(MessagingPlatform.WHATSAPP)
