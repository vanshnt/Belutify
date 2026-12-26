/* SPDX-License-Identifier: GPL-3.0-only */
package com.music.spotui.ui.look

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.bumptech.glide.Glide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure JVM-testable motion and lifecycle rules for [FluidLyricsBackdrop]:
 * - Smoothly damps playback velocity when paused or resumed so liquid motion glides rather than snaps.
 * - Tracks enter/exit mount state so the renderer only stays alive while fading in, visible, or fading out.
 */
internal class FluidMotionIntegrator {
    var timeSec: Float = 0f
        private set

    var speed: Float = 0f
        private set

    fun reset(initialPlaying: Boolean) {
        speed = if (initialPlaying) PLAYING_SPEED else PAUSED_IDLE_SPEED
    }

    /**
     * Advances phase by clamped [dtSec], damping velocity toward [targetSpeed] exponentially.
     * Frame spikes above [MAX_DT_SEC] are clamped so tab switches or lifecycle resumes never jump.
     */
    fun step(dtSec: Float, playing: Boolean, reduceMotion: Boolean, mixPulse: Float = 0f): Float {
        if (reduceMotion) {
            speed = 0f
            return timeSec
        }
        val clampedDt = dtSec.coerceIn(0f, MAX_DT_SEC)
        val target = if (playing) PLAYING_SPEED + mixPulse.coerceIn(0f, 1f) * 0.45f else PAUSED_IDLE_SPEED
        val blend = (clampedDt * VELOCITY_DAMP_RATE).coerceIn(0f, 1f)
        speed += (target - speed) * blend
        timeSec += clampedDt * speed
        return timeSec
    }

    companion object {
        const val PLAYING_SPEED = 1.0f
        const val PAUSED_IDLE_SPEED = 0.04f
        private const val VELOCITY_DAMP_RATE = 3.2f
        private const val MAX_DT_SEC = 0.05f
    }
}

internal object FluidLifecycleMath {
    /** Whether the background renderer should remain mounted (active or still fading out). */
    fun shouldStayMounted(active: Boolean, alpha: Float): Boolean = active || alpha > 0.005f

    /** Target fade alpha matching reduced-motion and active state. */
    fun targetAlpha(active: Boolean): Float = if (active) 1f else 0f
}

/**
 * AGSL shader inspired by Kawarp / Spicy Lyrics fluid artwork motion:
 * samples a pre-blurred artwork texture through a two-stage swirling domain-warp flow field,
 * boosts colour richness cleanly, caps peak brightness, and applies an atmospheric dark vignette
 * so white lyrics remain highly legible without flattening vibrant album tones.
 */
private const val FLUID_LYRICS_AGSL = """
    uniform shader uTexCurr;
    uniform shader uTexPrev;
    uniform float2 uResolution;
    uniform float2 uCurrSize;
    uniform float2 uPrevSize;
    uniform float uTime;
    uniform float uCrossfade;
    uniform float uPulse;
    uniform float uAlpha;

    float hash21(float2 p) {
        p = fract(p * float2(123.34, 456.21));
        p += dot(p, p + 45.32);
        return fract(p.x * p.y);
    }

    float valueNoise(float2 p) {
        float2 i = floor(p);
        float2 f = fract(p);
        float2 u = f * f * (3.0 - 2.0 * f);
        float a = hash21(i);
        float b = hash21(i + float2(1.0, 0.0));
        float c = hash21(i + float2(0.0, 1.0));
        float d = hash21(i + float2(1.0, 1.0));
        return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
    }

    float fbm(float2 p) {
        float v = 0.0;
        v += 0.56 * valueNoise(p);
        p = float2(p.x * 0.80 - p.y * 0.60, p.x * 0.60 + p.y * 0.80) * 1.65 + float2(19.7, 37.3);
        v += 0.30 * valueNoise(p);
        p = float2(p.x * 0.80 - p.y * 0.60, p.x * 0.60 + p.y * 0.80) * 1.65 + float2(19.7, 37.3);
        v += 0.14 * valueNoise(p);
        return v;
    }

    half4 main(float2 fragCoord) {
        float minDim = max(min(uResolution.x, uResolution.y), 1.0);
        float2 centered = (fragCoord - 0.5 * uResolution) / minDim;

        float t = uTime;
        // Slow continuous global rotation + low-frequency non-folding fluid advection.
        float rotAngle = t * 0.075;
        float ca = cos(rotAngle);
        float sa = sin(rotAngle);
        float2 pScaled = centered * 0.48;
        float2 p = float2(pScaled.x * ca - pScaled.y * sa, pScaled.x * sa + pScaled.y * ca);

        float2 q = float2(
            fbm(p + float2(t * 0.11, -t * 0.08)),
            fbm(p + float2(5.2 - t * 0.09, 1.3 + t * 0.12))
        );
        float2 r = float2(
            fbm(p + 0.58 * (q - 0.5) + float2(1.7 + t * 0.12, 9.2 - t * 0.08)),
            fbm(p + 0.58 * (q - 0.5) + float2(8.3 - t * 0.10, 2.8 + t * 0.11))
        );

        float swirl = (q.x - q.y) * 0.34 + 0.10 * sin(t * 0.16);
        float sc = cos(swirl);
        float ss = sin(swirl);
        float zoom = 0.62 - 0.02 * uPulse;
        float2 baseCentered = centered * zoom;
        float2 rotatedBase = float2(baseCentered.x * sc - baseCentered.y * ss, baseCentered.x * ss + baseCentered.y * sc);
        float2 warped = rotatedBase + 0.22 * (r - 0.5);
        float2 uv = warped + 0.5;
        float2 blurStep = float2(0.085, 0.085);

        // Wide 5-tap Gaussian neighborhood sample melts any remaining cover gradients into pure haze.
        half3 currRgb = (
            uTexCurr.eval(uv * uCurrSize).rgb * 0.32 +
            uTexCurr.eval((uv + float2(blurStep.x, 0.0)) * uCurrSize).rgb * 0.17 +
            uTexCurr.eval((uv - float2(blurStep.x, 0.0)) * uCurrSize).rgb * 0.17 +
            uTexCurr.eval((uv + float2(0.0, blurStep.y)) * uCurrSize).rgb * 0.17 +
            uTexCurr.eval((uv - float2(0.0, blurStep.y)) * uCurrSize).rgb * 0.17
        );

        half3 rgb = currRgb;
        if (uCrossfade < 0.999) {
            half3 prevRgb = (
                uTexPrev.eval(uv * uPrevSize).rgb * 0.32 +
                uTexPrev.eval((uv + float2(blurStep.x, 0.0)) * uPrevSize).rgb * 0.17 +
                uTexPrev.eval((uv - float2(blurStep.x, 0.0)) * uPrevSize).rgb * 0.17 +
                uTexPrev.eval((uv + float2(0.0, blurStep.y)) * uPrevSize).rgb * 0.17 +
                uTexPrev.eval((uv - float2(0.0, blurStep.y)) * uPrevSize).rgb * 0.17
            );
            rgb = mix(prevRgb, currRgb, uCrossfade);
        }

        // Vivid colour vibrancy + balanced midtone glow matching Spicy Lyrics without washing text contrast.
        float3 linearCol = float3(rgb);
        float luma = dot(linearCol, float3(0.2126, 0.7152, 0.0722));
        linearCol = mix(float3(luma), linearCol, 1.64);
        linearCol = max(linearCol, float3(0.001));
        linearCol = pow(linearCol, float3(0.92));
        // Soft highlight cap keeps pure-white covers legible while darker tones glow clearly.
        linearCol = linearCol / (1.0 + 0.42 * linearCol);

        float distSq = dot(centered, centered);
        float vignette = clamp(1.0 - 0.30 * distSq, 0.56, 1.0);
        float verticalVignette = mix(0.92, 0.74, fragCoord.y / max(uResolution.y, 1.0));
        float3 outRgb = linearCol * vignette * verticalVignette;

        return half4(half3(outRgb), 1.0) * half(uAlpha);
    }
"""

private const val ENTRY_FADE_MS = 420
private const val EXIT_FADE_MS = 360
private const val TRACK_CROSSFADE_MS = 560

/**
 * Lifecycle-scoped fluid animated album-artwork background inspired by Spicy Lyrics / Kawarp.
 *
 * Strictly mounts only when [active] becomes true, fades in smoothly, tracks artwork updates
 * with seamless texture crossfades, gently damps motion when paused, fades out completely when
 * [active] becomes false, and releases all bitmaps and render loops immediately once hidden.
 */
@Composable
fun FluidLyricsBackdrop(
    active: Boolean,
    coverUrl: String?,
    palette: MeshPalette,
    playing: Boolean,
    modifier: Modifier = Modifier,
    mixPulse: Float = 0f,
) {
    val reduceMotion = rememberReduceMotion()
    val fadeAlpha = remember { Animatable(if (active && reduceMotion) 1f else 0f) }
    var mounted by remember { mutableStateOf(active) }

    LaunchedEffect(active, reduceMotion) {
        if (active) {
            mounted = true
            if (reduceMotion) {
                fadeAlpha.snapTo(1f)
            } else {
                fadeAlpha.animateTo(1f, tween(ENTRY_FADE_MS, easing = FastOutSlowInEasing))
            }
        } else if (mounted) {
            if (reduceMotion) {
                fadeAlpha.snapTo(0f)
            } else {
                fadeAlpha.animateTo(0f, tween(EXIT_FADE_MS, easing = FastOutSlowInEasing))
            }
            mounted = false
        }
    }

    if (!FluidLifecycleMath.shouldStayMounted(active, fadeAlpha.value) && !mounted) return

    FluidLyricsRenderer(
        coverUrl = coverUrl,
        palette = palette,
        playing = playing,
        reduceMotion = reduceMotion,
        mixPulse = mixPulse,
        alpha = { fadeAlpha.value },
        modifier = modifier,
    )
}

@Composable
private fun FluidLyricsRenderer(
    coverUrl: String?,
    palette: MeshPalette,
    playing: Boolean,
    reduceMotion: Boolean,
    mixPulse: Float,
    alpha: () -> Float,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    var lifecycleResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            lifecycleResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Current & previous processed bitmaps, never retained outside this mounted scope.
    var currBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var prevBitmap by remember { mutableStateOf<Bitmap?>(null) }
    val crossfade = remember { Animatable(1f) }
    var loadedKey by remember { mutableStateOf<String?>(null) }

    // Seed initial texture from the track's palette immediately on entry so the first fade-in
    // frame is never blank or flashing while the cover art decodes & blurs. Bitmaps are intentionally
    // left to GC rather than calling recycle() while RenderThread may still draw recorded BitmapShaders.
    DisposableEffect(Unit) {
        currBitmap = FluidArtworkProcessor.createPaletteTexture(palette)
        onDispose {
            currBitmap = null
            prevBitmap = null
        }
    }

    val textureKey: Any = coverUrl?.takeIf { it.isNotBlank() } ?: palette
    DisposableEffect(textureKey) {
        val targetUrl = coverUrl?.takeIf { it.isNotBlank() }
        var processJob: Job? = null
        var fadeJob: Job? = null

        fun applyTexture(nextTex: Bitmap, key: String?) {
            if (loadedKey == key && currBitmap != null) return
            loadedKey = key
            prevBitmap = currBitmap
            currBitmap = nextTex
            fadeJob?.cancel()
            fadeJob = scope.launch {
                crossfade.snapTo(0f)
                crossfade.animateTo(
                    1f,
                    tween(if (reduceMotion) 1 else TRACK_CROSSFADE_MS, easing = LinearEasing),
                )
                prevBitmap = null
            }
        }

        val glideTarget = if (targetUrl == null) {
            processJob = scope.launch(Dispatchers.Default) {
                val tex = FluidArtworkProcessor.createPaletteTexture(palette)
                withContext(Dispatchers.Main) { applyTexture(tex, key = "palette:${palette.colors}") }
            }
            null
        } else {
            FluidArtworkProcessor.loadCoverBitmap(
                context = context,
                imageUrl = targetUrl,
                onReady = { raw ->
                    processJob?.cancel()
                    processJob = scope.launch(Dispatchers.Default) {
                        val blurred = FluidArtworkProcessor.createFluidTexture(raw)
                        withContext(Dispatchers.Main) { applyTexture(blurred, key = targetUrl) }
                    }
                },
                onError = {
                    if (currBitmap == null) {
                        val tex = FluidArtworkProcessor.createPaletteTexture(palette)
                        applyTexture(tex, key = "fallback:$targetUrl")
                    }
                },
            )
        }

        onDispose {
            processJob?.cancel()
            fadeJob?.cancel()
            glideTarget?.let { Glide.with(context.applicationContext).clear(it) }
        }
    }

    // Motion integrator driven strictly by Compose frame clock while mounted and foregrounded.
    val integrator = remember { FluidMotionIntegrator().apply { reset(playing && !reduceMotion) } }
    val frameTime = remember { mutableFloatStateOf(0f) }
    val frameTick = remember { mutableLongStateOf(0L) }
    val currentPlaying by rememberUpdatedState(playing)
    val currentPulse by rememberUpdatedState(mixPulse)

    LaunchedEffect(lifecycleResumed, reduceMotion) {
        if (!lifecycleResumed || reduceMotion) return@LaunchedEffect
        var lastNs = 0L
        while (isActive) {
            withFrameNanos { nowNs ->
                if (lastNs != 0L) {
                    val dt = (nowNs - lastNs) / 1_000_000_000f
                    frameTime.floatValue = integrator.step(
                        dtSec = dt,
                        playing = currentPlaying,
                        reduceMotion = false,
                        mixPulse = currentPulse,
                    )
                    frameTick.longValue = nowNs
                }
                lastNs = nowNs
            }
        }
    }

    val curr = currBitmap ?: return
    val prev = prevBitmap ?: curr
    if (curr.isRecycled || curr.width <= 0 || curr.height <= 0) return
    val safePrev = if (prev.isRecycled || prev.width <= 0 || prev.height <= 0) curr else prev

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val shader = remember { runCatching { RuntimeShader(FLUID_LYRICS_AGSL) }.getOrNull() }
        if (shader != null) {
            AgslFluidCanvas(
                shader = shader,
                curr = curr,
                prev = safePrev,
                crossfade = { crossfade.value },
                timeSec = { frameTime.floatValue },
                pulse = { currentPulse },
                alpha = alpha,
                tick = { frameTick.longValue },
                modifier = modifier,
            )
            return
        }
    }
    MeshFallbackFluidCanvas(
        curr = curr,
        prev = safePrev,
        crossfade = { crossfade.value },
        timeSec = { frameTime.floatValue },
        alpha = alpha,
        reduceMotion = reduceMotion,
        tick = { frameTick.longValue },
        modifier = modifier,
    )
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
@Composable
private fun AgslFluidCanvas(
    shader: RuntimeShader,
    curr: Bitmap,
    prev: Bitmap,
    crossfade: () -> Float,
    timeSec: () -> Float,
    pulse: () -> Float,
    alpha: () -> Float,
    tick: () -> Long,
    modifier: Modifier,
) {
    val currShader = remember(curr) {
        BitmapShader(curr, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR)
    }
    val prevShader = remember(prev) {
        BitmapShader(prev, Shader.TileMode.MIRROR, Shader.TileMode.MIRROR)
    }
    val brush = remember(shader) { ShaderBrush(shader) }

    Canvas(
        modifier
            .fillMaxSize()
            .clipToBounds()
            .graphicsLayer {
                scaleX = 1.16f
                scaleY = 1.16f
                renderEffect = BlurEffect(90f, 90f, TileMode.Mirror)
            },
    ) {
        tick()
        val a = alpha().coerceIn(0f, 1f)
        if (a <= 0.002f || size.width <= 1f || size.height <= 1f) return@Canvas

        shader.setInputShader("uTexCurr", currShader)
        shader.setInputShader("uTexPrev", prevShader)
        shader.setFloatUniform("uResolution", size.width, size.height)
        shader.setFloatUniform("uCurrSize", curr.width.toFloat(), curr.height.toFloat())
        shader.setFloatUniform("uPrevSize", prev.width.toFloat(), prev.height.toFloat())
        shader.setFloatUniform("uTime", timeSec())
        shader.setFloatUniform("uCrossfade", crossfade().coerceIn(0f, 1f))
        shader.setFloatUniform("uPulse", pulse().coerceIn(0f, 1f))
        shader.setFloatUniform("uAlpha", a)
        drawRect(brush)
    }
}

/**
 * Fallback fluid renderer for Android 10–12 (API 29–32) where AGSL `RuntimeShader` is unavailable:
 * deforms the pre-blurred album cover across an organic wave vertex mesh via `drawBitmapMesh`
 * with colour saturation enhancement and vignette shading, plus GPU `BlurEffect` on API 31–32.
 */
@Composable
private fun MeshFallbackFluidCanvas(
    curr: Bitmap,
    prev: Bitmap,
    crossfade: () -> Float,
    timeSec: () -> Float,
    alpha: () -> Float,
    reduceMotion: Boolean,
    tick: () -> Long,
    modifier: Modifier,
) {
    val cols = 10
    val rows = 10
    val verts = remember { FloatArray((cols + 1) * (rows + 1) * 2) }
    val paint = remember {
        val cm = ColorMatrix().apply { setSaturation(1.4f) }
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(cm)
        }
    }
    val blurModifier = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !reduceMotion) {
        Modifier.graphicsLayer {
            renderEffect = BlurEffect(56f, 56f, TileMode.Mirror)
        }
    } else {
        Modifier
    }

    Box(modifier.fillMaxSize().clipToBounds()) {
        Canvas(Modifier.fillMaxSize().then(blurModifier)) {
            tick()
            val a = alpha().coerceIn(0f, 1f)
            if (a <= 0.002f) return@Canvas

            val w = size.width
            val h = size.height
            val t = timeSec()
            val padX = w * 0.22f
            val padY = h * 0.22f
            var idx = 0
            for (r in 0..rows) {
                val fy = r.toFloat() / rows
                for (c in 0..cols) {
                    val fx = c.toFloat() / cols
                    val waveX = sin(fy * 4.2f + t * 0.55f + fx * 1.9f) * w * 0.14f +
                        cos((fx + fy) * 3.1f - t * 0.41f) * w * 0.08f
                    val waveY = cos(fx * 4.0f - t * 0.48f + fy * 1.7f) * h * 0.14f +
                        sin((fx - fy) * 3.4f + t * 0.37f) * h * 0.08f
                    verts[idx++] = -padX + fx * (w + padX * 2f) + waveX
                    verts[idx++] = -padY + fy * (h + padY * 2f) + waveY
                }
            }

            val cf = crossfade().coerceIn(0f, 1f)
            drawIntoCanvas { canvas ->
                val nc = canvas.nativeCanvas
                if (cf < 0.999f && prev !== curr && !prev.isRecycled) {
                    paint.alpha = ((1f - cf) * a * 255f).toInt().coerceIn(0, 255)
                    nc.drawBitmapMesh(prev, cols, rows, verts, 0, null, 0, paint)
                }
                paint.alpha = (cf * a * 255f).toInt().coerceIn(0, 255)
                nc.drawBitmapMesh(curr, cols, rows, verts, 0, null, 0, paint)
            }

            drawRect(
                color = Color.Black.copy(alpha = 0.44f * a),
            )
        }
    }
}
