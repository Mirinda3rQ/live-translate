package com.livetranslate.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.livetranslate.app.audio.LocalAsr
import com.livetranslate.app.ui.components.SectionCard
import com.livetranslate.app.ui.components.SettingSwitchRow
import com.livetranslate.app.ui.components.StatusPill
import com.livetranslate.app.ui.components.StatusTone
import com.livetranslate.app.ui.theme.Booth
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Settings block for on-device transcription (SenseVoice): on/off switch, language hint and
 * the model download. Shown only for the Groq provider, the only path that transcribes audio.
 */
@Composable
fun LocalAsrSection(
    enabled: Boolean,
    language: String,
    onEnabledChange: (Boolean) -> Unit,
    onLanguageChange: (String) -> Unit,
) {
    val state by LocalAsr.modelState.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { LocalAsr.refreshState() }

    SmallTitle(
        text = "ถอดเสียงในเครื่อง (SenseVoice CJK)",
        modifier = Modifier.padding(horizontal = 24.dp),
    )
    SectionCard {
        SettingSwitchRow(
            title = "ใช้ SenseVoice แทน Groq Whisper",
            summary = "ถอดเสียงบนมือถือ ไม่ใช้อินเทอร์เน็ตและไม่กินโควตา Groq ส่วนการแปลเป็นไทยยังต้องออนไลน์",
            checked = enabled,
            onCheckedChange = onEnabledChange,
        )
        Column(
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (val s = state) {
                is LocalAsr.ModelState.Ready -> {
                    StatusPill(
                        label = if (enabled) "พร้อมใช้งาน · กำลังใช้ SenseVoice" else "ดาวน์โหลดโมเดลแล้ว · ยังไม่ได้เปิดใช้งาน",
                        tone = if (enabled) StatusTone.Ok else StatusTone.Idle,
                    )
                    TextButton(
                        text = "ลบโมเดลออกจากเครื่อง",
                        onClick = { LocalAsr.deleteModel() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                is LocalAsr.ModelState.Downloading -> {
                    StatusPill(label = downloadLabel(s), tone = StatusTone.Working)
                    TextButton(
                        text = "หยุดดาวน์โหลด (เก็บส่วนที่โหลดแล้วไว้)",
                        onClick = { LocalAsr.cancelDownload() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                is LocalAsr.ModelState.Error -> {
                    StatusPill(label = "ดาวน์โหลดไม่สำเร็จ", tone = StatusTone.Error)
                    Hint(s.message)
                    DownloadButton("ลองดาวน์โหลดต่อ")
                }
                is LocalAsr.ModelState.NotDownloaded -> {
                    StatusPill(
                        label = if (enabled) "ยังไม่มีโมเดล · ตอนนี้ยังใช้ Groq Whisper อยู่" else "ยังไม่ได้ดาวน์โหลดโมเดล",
                        tone = StatusTone.Warn,
                    )
                    DownloadButton("ดาวน์โหลดโมเดล (~230 MB)")
                    Hint("ถ้าเปิดสวิตช์ไว้และต่อ Wi-Fi แอปจะโหลดให้เองอัตโนมัติ (ไม่โหลดบนเน็ตมือถือ) ถ้าหลุดกดอีกครั้งจะโหลดต่อจากเดิม")
                }
            }

            Text("ภาษาที่พูดในวิดีโอ", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("auto" to "Auto", "ja" to "JA", "en" to "EN", "zh" to "ZH", "ko" to "KO", "yue" to "YUE")
                    .forEach { (code, label) ->
                        LanguageChip(
                            label = label,
                            selected = language == code,
                            modifier = Modifier.weight(1f),
                        ) { onLanguageChange(code) }
                    }
            }
            Hint(
                "ถ้าดูแต่หนังญี่ปุ่นให้เลือก JA จะแม่นกว่าและไม่เดาภาษาผิด · " +
                    "รองรับญี่ปุ่น อังกฤษ จีน เกาหลี กวางตุ้ง (ไม่รองรับเสียงภาษาไทย) · " +
                    "ถ้าถอดเสียงในเครื่องไม่ได้ แอปจะสลับไปใช้ Groq Whisper เอง",
            )
        }
    }
}

@Composable
private fun DownloadButton(text: String) {
    Button(
        onClick = { LocalAsr.startDownload() },
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColorsPrimary(),
    ) {
        Text(text = text, fontWeight = FontWeight.SemiBold)
    }
}

private fun downloadLabel(s: LocalAsr.ModelState.Downloading): String {
    val doneMb = s.downloadedBytes / 1_048_576L
    return if (s.totalBytes > 0L) {
        val totalMb = s.totalBytes / 1_048_576L
        val percent = (s.downloadedBytes * 100L / s.totalBytes).coerceIn(0L, 100L)
        "กำลังดาวน์โหลด $percent% ($doneMb/$totalMb MB)"
    } else {
        "กำลังดาวน์โหลด ($doneMb MB)"
    }
}

@Composable
private fun Hint(text: String) {
    Text(
        text = text,
        fontSize = 12.sp,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    )
}

@Composable
private fun LanguageChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(if (selected) Booth.Accent.copy(alpha = 0.14f) else MiuixTheme.colorScheme.secondaryContainer)
            .border(
                width = if (selected) 1.5.dp else 0.dp,
                color = if (selected) Booth.Accent else Color.Transparent,
                shape = shape,
            )
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) Booth.Accent else MiuixTheme.colorScheme.onSurface,
        )
    }
}
