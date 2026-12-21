@file:OptIn(ExperimentalMaterial3Api::class)

package com.kaminari.imagine

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private const val GITHUB_URL = "https://github.com/kaminarich/imagine"
private const val GITHUB_ISSUES_URL = "$GITHUB_URL/issues"
private const val REAL_ESRGAN_URL = "https://github.com/xinntao/Real-ESRGAN"
private const val NCNN_URL = "https://github.com/Tencent/ncnn"

@Composable
internal fun AboutSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Bg,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(68.dp)
                    .shadow(6.dp, RoundedCornerShape(22.dp))
                    .clip(RoundedCornerShape(22.dp))
                    .background(BrandContainer),
                contentAlignment = Alignment.Center
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_launcher_foreground),
                    contentDescription = "Imagine app icon",
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(14.dp))
                )
            }

            Spacer(Modifier.height(14.dp))
            Text(
                "Imagine",
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                color = TextPrimary,
                fontFamily = FontFamily.Serif
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "v${BuildConfig.VERSION_NAME}",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = BrandDark,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(BrandContainer)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "On-device AI photo & video enhancer",
                fontSize = 13.sp,
                color = TextSecondary,
                textAlign = TextAlign.Center
            )

            Spacer(Modifier.height(20.dp))
            FlatCard(Modifier.fillMaxWidth()) {
                AboutRow("Version", "v${BuildConfig.VERSION_NAME}")
                AboutDivider()
                AboutRow("Developer", "kaminarich")
                AboutDivider()
                AboutRow("GitHub", "github.com/kaminarich/imagine") {
                    openUrl(context, GITHUB_URL)
                }
                AboutDivider()
                AboutRow("Report an issue", "GitHub Issues") {
                    openUrl(context, GITHUB_ISSUES_URL)
                }
                AboutDivider()
                AboutRow("License", "MIT") {
                    openUrl(context, "$GITHUB_URL/blob/main/LICENSE")
                }
            }

            Spacer(Modifier.height(16.dp))
            SectionLabel("Open-source components")
            Spacer(Modifier.height(8.dp))
            FlatCard(Modifier.fillMaxWidth()) {
                AboutRow("Real-ESRGAN", "MIT") {
                    openUrl(context, REAL_ESRGAN_URL)
                }
                AboutDivider()
                AboutRow("ncnn", "MIT") {
                    openUrl(context, NCNN_URL)
                }
            }

            Spacer(Modifier.height(20.dp))
            SecondaryButton(
                label = "View on GitHub",
                onClick = { openUrl(context, GITHUB_URL) },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "Made by kaminarich",
                fontSize = 11.sp,
                color = TextSecondary
            )
        }
    }
}

@Composable
private fun AboutRow(
    label: String,
    value: String,
    onClick: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (onClick != null) {
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onClick)
                } else {
                    Modifier
                }
            )
            .padding(horizontal = 2.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            fontSize = 13.sp,
            color = TextSecondary
        )
        Spacer(Modifier.weight(1f))
        Text(
            value,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = if (onClick != null) BrandDark else TextPrimary,
            textAlign = TextAlign.End
        )
        if (onClick != null) {
            Spacer(Modifier.width(6.dp))
            Text("↗", fontSize = 12.sp, color = BrandDark)
        }
    }
}

@Composable
private fun AboutDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(BorderSubtle)
    )
}

private fun openUrl(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "No browser found", Toast.LENGTH_SHORT).show()
    }
}
