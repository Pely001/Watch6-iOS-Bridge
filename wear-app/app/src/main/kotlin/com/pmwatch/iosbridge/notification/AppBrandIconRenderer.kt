package com.pmwatch.iosbridge.notification

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Shader
import android.graphics.Typeface
import android.util.LruCache
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import com.pmwatch.iosbridge.R
import com.pmwatch.iosbridge.ancs.AppBrandInfo
import com.pmwatch.iosbridge.ancs.AppIconCategory

/**
 * Resolves per-app monochrome vector icons and renders/caches full-color circular badge bitmaps
 * for Wear OS notifications.
 */
object AppBrandIconRenderer {
    private const val BADGE_SIZE_PX = 96
    private const val GLYPH_SIZE_PX = 52
    private const val CACHE_CAPACITY = 48

    private val badgeCache = object : LruCache<String, Bitmap>(CACHE_CAPACITY) {}

    /**
     * Returns the 24dp monochrome drawable resource matching [category].
     */
    @DrawableRes
    fun getSmallIconRes(category: AppIconCategory): Int = when (category) {
        AppIconCategory.WHATSAPP -> R.drawable.ic_app_whatsapp
        AppIconCategory.YOUTUBE -> R.drawable.ic_app_youtube
        AppIconCategory.INSTAGRAM -> R.drawable.ic_app_instagram
        AppIconCategory.TELEGRAM -> R.drawable.ic_app_telegram
        AppIconCategory.MESSAGES -> R.drawable.ic_app_messages
        AppIconCategory.MAIL -> R.drawable.ic_app_mail
        AppIconCategory.PHONE -> R.drawable.ic_app_phone
        AppIconCategory.BANK -> R.drawable.ic_app_bank
        AppIconCategory.MUSIC -> R.drawable.ic_app_music
        AppIconCategory.SHOPPING -> R.drawable.ic_app_shopping
        AppIconCategory.CALENDAR -> R.drawable.ic_app_calendar
        AppIconCategory.GENERIC -> R.drawable.ic_app_generic
    }

    /**
     * Renders and caches a 96x96 circular gradient badge with the app glyph or monogram centered inside.
     */
    fun getBadgeBitmap(context: Context, brand: AppBrandInfo): Bitmap {
        val key = "${brand.category.name}:${brand.primaryColor}:${brand.monogram}"
        synchronized(badgeCache) {
            badgeCache.get(key)?.let { cached ->
                if (!cached.isRecycled) return cached
            }
        }

        val bitmap = Bitmap.createBitmap(BADGE_SIZE_PX, BADGE_SIZE_PX, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val sizeF = BADGE_SIZE_PX.toFloat()
        val radius = sizeF / 2f

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f,
                0f,
                sizeF,
                sizeF,
                brand.primaryColor,
                brand.secondaryColor,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawCircle(radius, radius, radius, bgPaint)

        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.argb(48, 255, 255, 255)
        }
        canvas.drawCircle(radius, radius, radius - 1.5f, ringPaint)

        val drawMonogram = brand.category == AppIconCategory.GENERIC &&
            brand.monogram.isNotBlank() &&
            brand.monogram != "AP" &&
            brand.monogram != "AI"

        if (drawMonogram) {
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 36f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            val baseline = radius - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(brand.monogram, radius, baseline, textPaint)
        } else {
            val drawable = ContextCompat.getDrawable(context, getSmallIconRes(brand.category))?.mutate()
            if (drawable != null) {
                val inset = (BADGE_SIZE_PX - GLYPH_SIZE_PX) / 2
                drawable.setBounds(inset, inset, inset + GLYPH_SIZE_PX, inset + GLYPH_SIZE_PX)
                drawable.colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN)
                drawable.draw(canvas)
            }
        }

        synchronized(badgeCache) {
            badgeCache.put(key, bitmap)
        }
        return bitmap
    }
}
