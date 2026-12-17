package com.nabd.agent

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

private val NabdBlue = Color(0xFF3478F6)
private val OnboardingInk = Color(0xFF142844)
private val OnboardingMuted = Color(0xFF61748E)

@Composable
internal fun OnboardingScreen(onContinue: () -> Unit) {
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = NabdBlue,
            onPrimary = Color.White,
            background = Color(0xFFF8FBFF),
            onBackground = OnboardingInk,
            surface = Color.White,
            onSurface = OnboardingInk,
            surfaceVariant = Color(0xFFEAF2FF),
            onSurfaceVariant = OnboardingMuted
        )
    ) {
        var stage by remember { mutableIntStateOf(0) }
        var phrase by remember { mutableIntStateOf(0) }
        LaunchedEffect(Unit) {
            delay(220)
            stage = 1
            delay(240)
            stage = 2
            delay(240)
            stage = 3
        }
        LaunchedEffect(Unit) {
            while (true) {
                delay(2300)
                phrase = (phrase + 1) % mascotPhrases.size
            }
        }

        Box(modifier = Modifier.fillMaxSize().background(Color(0xFFF8FBFF))) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(390.dp)
                    .background(
                        Brush.verticalGradient(
                            0f to Color(0x00D9E8FF),
                            0.28f to Color(0x66D9E8FF),
                            1f to Color(0xFFD7E7FF)
                        )
                    )
            )
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 28.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                BrandMark()

                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    AnimatedContent(
                        targetState = phrase,
                        label = "mascot speech",
                        transitionSpec = {
                            (fadeIn(tween(320)) + slideInVertically(tween(320)) { it / 5 }) togetherWith
                                fadeOut(tween(220))
                        }
                    ) { index ->
                        Surface(
                            color = Color.White.copy(alpha = 0.92f),
                            shape = RoundedCornerShape(22.dp),
                            shadowElevation = 8.dp,
                            modifier = Modifier.padding(bottom = 10.dp)
                        ) {
                            Text(
                                text = mascotPhrases[index],
                                color = OnboardingInk,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 18.dp, vertical = 11.dp)
                            )
                        }
                    }
                    NabdMascot()
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "نبّوض",
                        color = NabdBlue,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }

                Column(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    AnimatedVisibility(
                        visible = stage >= 1,
                        enter = fadeIn(tween(550)) + slideInVertically(tween(550)) { it / 3 }
                    ) {
                        Text(
                            text = "أهلاً بك في نبض",
                            color = OnboardingInk,
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    AnimatedVisibility(
                        visible = stage >= 2,
                        enter = fadeIn(tween(550)) + slideInVertically(tween(550)) { it / 3 }
                    ) {
                        Text(
                            text = "رفيقك الذكي يفهم ما تحتاجه، ويساعدك على إنجاز يومك خطوة بخطوة.",
                            color = OnboardingMuted,
                            style = MaterialTheme.typography.bodyLarge,
                            lineHeight = 27.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 8.dp)
                        )
                    }
                    Spacer(Modifier.height(22.dp))
                    AnimatedVisibility(
                        visible = stage >= 3,
                        enter = fadeIn(tween(550)) + slideInVertically(tween(550)) { it / 3 }
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Button(
                                onClick = onContinue,
                                modifier = Modifier.fillMaxWidth().height(56.dp),
                                shape = RoundedCornerShape(18.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = NabdBlue)
                            ) {
                                Text("ابدأ المحادثة", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                            }
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = "أنت تقرر دائماً؛ لن تعمل أي أداة دون موافقتك.",
                                color = OnboardingMuted,
                                style = MaterialTheme.typography.bodySmall,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }
        }
    }
}

private val mascotPhrases = listOf(
    "أهلاً، أنا نبّوض!",
    "أنا هنا لأساعدك.",
    "شنو نبدأ بيه اليوم؟"
)

@Composable
private fun BrandMark() {
    Surface(
        color = Color.White.copy(alpha = 0.8f),
        shape = RoundedCornerShape(18.dp),
        shadowElevation = 2.dp
    ) {
        Text(
            text = "نَبْض  •  مساعدك الذكي",
            color = OnboardingInk,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
        )
    }
}

@Composable
private fun NabdMascot() {
    val motion = rememberInfiniteTransition(label = "mascot float")
    val bob by motion.animateFloat(
        initialValue = -7f,
        targetValue = 7f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "gentle bob"
    )
    val gaze by motion.animateFloat(
        initialValue = -2f,
        targetValue = 2f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2800, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "eye movement"
    )
    var eyesClosed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(3100)
            eyesClosed = true
            delay(130)
            eyesClosed = false
        }
    }

    Canvas(modifier = Modifier.size(width = 250.dp, height = 210.dp).padding(top = 2.dp)) {
        drawNabdCharacter(bob = bob, gaze = gaze, eyesClosed = eyesClosed)
    }
}

private fun DrawScope.drawNabdCharacter(bob: Float, gaze: Float, eyesClosed: Boolean) {
    val scale = size.width / 250f
    val cx = size.width / 2f
    val cy = size.height * 0.51f + bob * scale
    val bodyWidth = 142f * scale
    val bodyHeight = 158f * scale

    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(Color(0x553A8BFF), Color(0x003A8BFF)),
            center = Offset(cx, cy + 8f * scale),
            radius = 118f * scale
        ),
        radius = 118f * scale,
        center = Offset(cx, cy + 8f * scale)
    )
    drawOval(
        color = Color(0x263964A8),
        topLeft = Offset(cx - 54f * scale, cy + bodyHeight * 0.54f),
        size = Size(108f * scale, 15f * scale)
    )

    val top = cy - bodyHeight / 2f
    val left = cx - bodyWidth / 2f
    val right = cx + bodyWidth / 2f
    val bottom = cy + bodyHeight / 2f
    val drop = Path().apply {
        moveTo(cx, top)
        cubicTo(cx - 15f * scale, top + 14f * scale, left, top + 44f * scale, left, cy + 18f * scale)
        cubicTo(left, bottom - 14f * scale, cx - 47f * scale, bottom, cx, bottom)
        cubicTo(cx + 47f * scale, bottom, right, bottom - 14f * scale, right, cy + 18f * scale)
        cubicTo(right, top + 44f * scale, cx + 15f * scale, top + 14f * scale, cx, top)
        close()
    }
    drawPath(
        path = drop,
        brush = Brush.linearGradient(
            colors = listOf(Color(0xFF8BC4FF), Color(0xFF4A91F7), Color(0xFF2864D8)),
            start = Offset(left, top),
            end = Offset(right, bottom)
        )
    )
    drawPath(path = drop, color = Color(0x6682B7FF), style = Stroke(width = 1.3f * scale))

    // A small glint and orbiting spark make this a distinct Nabd character, not a borrowed mascot.
    drawOval(
        color = Color.White.copy(alpha = 0.45f),
        topLeft = Offset(cx - 39f * scale, top + 25f * scale),
        size = Size(18f * scale, 43f * scale)
    )
    drawCircle(Color(0xFFFFD978), radius = 6f * scale, center = Offset(cx + 77f * scale, cy - 57f * scale))
    drawCircle(Color.White.copy(alpha = 0.88f), radius = 2.2f * scale, center = Offset(cx + 78f * scale, cy - 59f * scale))

    val eyeY = cy + 8f * scale
    val eyeDx = 24f * scale
    if (eyesClosed) {
        drawLine(Color(0xFF18365F), Offset(cx - eyeDx - 5f * scale, eyeY), Offset(cx - eyeDx + 5f * scale, eyeY), 2.2f * scale)
        drawLine(Color(0xFF18365F), Offset(cx + eyeDx - 5f * scale, eyeY), Offset(cx + eyeDx + 5f * scale, eyeY), 2.2f * scale)
    } else {
        drawOval(
            color = Color(0xFF18365F),
            topLeft = Offset(cx - eyeDx - 4f * scale + gaze * scale, eyeY - 6f * scale),
            size = Size(8f * scale, 13f * scale)
        )
        drawOval(
            color = Color(0xFF18365F),
            topLeft = Offset(cx + eyeDx - 4f * scale + gaze * scale, eyeY - 6f * scale),
            size = Size(8f * scale, 13f * scale)
        )
        drawCircle(Color.White, radius = 1.6f * scale, center = Offset(cx - eyeDx - 1f * scale + gaze * scale, eyeY - 3f * scale))
        drawCircle(Color.White, radius = 1.6f * scale, center = Offset(cx + eyeDx - 1f * scale + gaze * scale, eyeY - 3f * scale))
    }
    drawCircle(Color(0xFFEF93A4).copy(alpha = 0.55f), radius = 7f * scale, center = Offset(cx - 45f * scale, eyeY + 16f * scale))
    drawCircle(Color(0xFFEF93A4).copy(alpha = 0.55f), radius = 7f * scale, center = Offset(cx + 45f * scale, eyeY + 16f * scale))
    drawArc(
        color = Color(0xFF18365F),
        startAngle = 15f,
        sweepAngle = 150f,
        useCenter = false,
        topLeft = Offset(cx - 12f * scale, eyeY + 15f * scale),
        size = Size(24f * scale, 15f * scale),
        style = Stroke(width = 2f * scale)
    )
}
