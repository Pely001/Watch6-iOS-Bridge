package com.pmwatch.iosbridge.ancs

import java.util.UUID

/**
 * Standard GATT UUIDs, command identifiers, and bundle helpers for Apple ANCS.
 */
object AncsConstants {
    val ANCS_SERVICE_UUID: UUID = UUID.fromString("7905F431-B5CE-4E99-A40F-4B1E122D00D0")
    val NOTIFICATION_SOURCE_UUID: UUID = UUID.fromString("9FBF120D-6301-42D9-8C58-25E699A21DBD")
    val CONTROL_POINT_UUID: UUID = UUID.fromString("69D1D8F3-45E1-49A8-9821-9BBDFDAAD9D9")
    val DATA_SOURCE_UUID: UUID = UUID.fromString("22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB")

    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    // Minimal Device Information Service exposed by local GATT server so iOS identifies the watch
    val DEVICE_INFO_SERVICE_UUID: UUID = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb")
    val MANUFACTURER_NAME_CHAR_UUID: UUID = UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb")
    val MODEL_NUMBER_CHAR_UUID: UUID = UUID.fromString("00002a24-0000-1000-8000-00805f9b34fb")

    // Standard HID over GATT UUID (0x1812) and Apple Company ID (0x004C) for iOS discovery
    val HID_SERVICE_UUID: UUID = UUID.fromString("00001812-0000-1000-8000-00805f9b34fb")
    const val APPLE_COMPANY_ID: Int = 0x004C

    const val CMD_GET_NOTIFICATION_ATTRIBUTES: Int = 0x00
    const val CMD_GET_APP_ATTRIBUTES: Int = 0x01
    const val CMD_PERFORM_NOTIFICATION_ACTION: Int = 0x02

    const val ACTION_ID_POSITIVE: Int = 0x00
    const val ACTION_ID_NEGATIVE: Int = 0x01

    const val ATTR_APP_IDENTIFIER: Int = 0x00
    const val ATTR_TITLE: Int = 0x01
    const val ATTR_SUBTITLE: Int = 0x02
    const val ATTR_MESSAGE: Int = 0x03

    const val APP_ATTR_DISPLAY_NAME: Int = 0x00

    const val CATEGORY_OTHER: Int = 0
    const val CATEGORY_INCOMING_CALL: Int = 1
    const val CATEGORY_MISSED_CALL: Int = 2
    const val CATEGORY_VOICEMAIL: Int = 3
    const val CATEGORY_SOCIAL: Int = 4
    const val CATEGORY_SCHEDULE: Int = 5
    const val CATEGORY_EMAIL: Int = 6
    const val CATEGORY_NEWS: Int = 7
    const val CATEGORY_HEALTH_AND_FITNESS: Int = 8
    const val CATEGORY_BUSINESS_AND_FINANCE: Int = 9
    const val CATEGORY_LOCATION: Int = 10
    const val CATEGORY_ENTERTAINMENT: Int = 11

    /**
     * Converts an iOS bundle identifier into a human-friendly app name.
     */
    fun resolveAppDisplayName(bundleId: String, dynamicName: String? = null): String {
        return AppBrandCatalog.resolve(bundleId, dynamicName).displayName
    }
}
