/* SPDX-License-Identifier: GPL-3.0-only */
package com.music.spotui.ui.look

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Drawable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.bumptech.glide.Glide
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import kotlin.math.max
import kotlin.math.min

/**
 * Prepares compact, deeply softened square textures from album artwork or fallback palettes for
 * [FluidLyricsBackdrop]. Pre-blurring once per track change into a small [FLUID_TEX_SIZE] buffer
 * keeps the per-frame GPU shader single-pass and smooth without allocating during playback.
 */
internal object FluidArtworkProcessor {
    const val FLUID_TEX_SIZE = 128
    private const val FALLBACK_SIZE = 64

    fun loadCoverBitmap(
        context: Context,
        imageUrl: String,
        onReady: (Bitmap) -> Unit,
        onError: () -> Unit,
    ): CustomTarget<Bitmap> =
        Glide.with(context.applicationContext)
            .asBitmap()
            .load(imageUrl)
            .override(256, 256)
            .disallowHardwareConfig()
            .into(object : CustomTarget<Bitmap>() {
                override fun onResourceReady(resource: Bitmap, transition: Transition<in Bitmap>?) {
                    onReady(resource)
                }

                override fun onLoadFailed(errorDrawable: Drawable?) {
                    onError()
                }

                override fun onLoadCleared(placeholder: Drawable?) = Unit
            })

    /**
     * Scales [source] to a [FLUID_TEX_SIZE] square ARGB_8888 bitmap and runs three fast separable
     * box-blur passes (approximating a Gaussian / Kawase field) so artwork details dissolve into
     * broad, liquid colour zones before domain warping. Runs on a background thread.
     */
    fun createFluidTexture(source: Bitmap, outSize: Int = FLUID_TEX_SIZE): Bitmap {
        val scaled = Bitmap.createScaledBitmap(source, outSize, outSize, true)
        val working = if (scaled.config == Bitmap.Config.ARGB_8888 && scaled.isMutable) {
            scaled
        } else {
            scaled.copy(Bitmap.Config.ARGB_8888, true)
        }
        val pixels = IntArray(outSize * outSize)
        val temp = IntArray(outSize * outSize)
        working.getPixels(pixels, 0, outSize, 0, 0, outSize, outSize)

        // Heavy multi-pass blur reduces sharp artwork details into broad, creamy colour regions
        // before GPU domain warping so no crisp contours or ribbons ever fold into hard edges.
        boxBlurPass(pixels, temp, outSize, outSize, radius = 16)
        boxBlurPass(pixels, temp, outSize, outSize, radius = 20)
        boxBlurPass(pixels, temp, outSize, outSize, radius = 24)

        working.setPixels(pixels, 0, outSize, 0, 0, outSize, outSize)
        return working
    }

    /**
     * Generates a soft multi-stop gradient texture from [palette] so entering lyrics or playing
     * tracks without artwork still render fluid organic shapes rather than a flat rectangle.
     */
    fun createPaletteTexture(palette: MeshPalette, outSize: Int = FALLBACK_SIZE): Bitmap {
        val colors = (palette.colors.ifEmpty {
            listOf(Color(0xFF3A1C71), Color(0xFFD76D77), Color(0xFF2B5876), Color(0xFF1E3C72))
        }).take(4).map { it.toArgb() }
        val bmp = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(colors[0])
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val centers = arrayOf(
            0.22f to 0.25f,
            0.80f to 0.22f,
            0.76f to 0.78f,
            0.24f to 0.76f,
        )
        for (i in colors.indices) {
            val cx = centers[i].first * outSize
            val cy = centers[i].second * outSize
            val radius = outSize * 0.72f
            val base = colors[i]
            val transparent = base and 0x00FFFFFF
            paint.shader = RadialGradient(
                cx, cy, radius,
                intArrayOf(base, transparent),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(cx, cy, radius, paint)
        }
        return bmp
    }

    private fun boxBlurPass(pixels: IntArray, temp: IntArray, width: Int, height: Int, radius: Int) {
        val window = radius * 2 + 1
        // Horizontal pass: pixels -> temp
        for (y in 0 until height) {
            val rowOffset = y * width
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (dx in -radius..radius) {
                val c = pixels[rowOffset + dx.coerceIn(0, width - 1)]
                rSum += (c ushr 16) and 0xFF
                gSum += (c ushr 8) and 0xFF
                bSum += c and 0xFF
            }
            for (x in 0 until width) {
                temp[rowOffset + x] = (0xFF shl 24) or
                    ((rSum / window) shl 16) or
                    ((gSum / window) shl 8) or
                    (bSum / window)
                val addX = min(x + radius + 1, width - 1)
                val remX = max(x - radius, 0)
                val cAdd = pixels[rowOffset + addX]
                val cRem = pixels[rowOffset + remX]
                rSum += ((cAdd ushr 16) and 0xFF) - ((cRem ushr 16) and 0xFF)
                gSum += ((cAdd ushr 8) and 0xFF) - ((cRem ushr 8) and 0xFF)
                bSum += (cAdd and 0xFF) - (cRem and 0xFF)
            }
        }
        // Vertical pass: temp -> pixels
        for (x in 0 until width) {
            var rSum = 0
            var gSum = 0
            var bSum = 0
            for (dy in -radius..radius) {
                val y = dy.coerceIn(0, height - 1)
                val c = temp[y * width + x]
                rSum += (c ushr 16) and 0xFF
                gSum += (c ushr 8) and 0xFF
                bSum += c and 0xFF
            }
            for (y in 0 until height) {
                pixels[y * width + x] = (0xFF shl 24) or
                    ((rSum / window) shl 16) or
                    ((gSum / window) shl 8) or
                    (bSum / window)
                val addY = min(y + radius + 1, height - 1)
                val remY = max(y - radius, 0)
                val cAdd = temp[addY * width + x]
                val cRem = temp[remY * width + x]
                rSum += ((cAdd ushr 16) and 0xFF) - ((cRem ushr 16) and 0xFF)
                gSum += ((cAdd ushr 8) and 0xFF) - ((cRem ushr 8) and 0xFF)
                bSum += (cAdd and 0xFF) - (cRem and 0xFF)
            }
        }
    }
}
