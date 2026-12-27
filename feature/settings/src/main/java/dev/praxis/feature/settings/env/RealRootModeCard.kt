package dev.praxis.feature.settings.env

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.praxis.core.linux.ChrootCommand
import dev.praxis.core.linux.RealRootState
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 真 root 模式卡（内核级 chroot）。
 *
 * ## 为什么这块必须自己解释「为什么做不了」
 *
 * 用户装了 tcpdump 用不了，来这里开真 root 模式 —— 若设备没有 root，
 * 界面必须说清「去装 KernelSU / Magisk」，而不是只显示一个不可点的开关。
 * 三种失败原因（无 root / 无 rootfs / chroot 被 SELinux 拒）处置完全不同，
 * 所以文案直接用 [ChrootCommand.describe]（与模型看到的是同一份，不会各说各话）。
 *
 * ## 为什么探测按钮与开关分成两个控件
 *
 * 「设备能不能」与「用户想不想」是两件事（见 UiState 的 useRealRoot）。
 * 合成一个开关的话，探测成功就自动开、探测失败就自动关 —— 后者会把用户
 * 刚打开的选择抹掉，前者则替用户做了一个安全相关的决定。
 *
 * @param installed 环境是否已装。未装时不渲染（没有 rootfs 就无从 chroot）。
 */
@Composable
fun RealRootModeCard(
    installed: Boolean,
    state: RealRootState,
    detecting: Boolean,
    enabled: Boolean,
    onDetect: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    if (!installed) return
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(bottom = 12.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "真 root 模式（chroot）",
                    style = MiuixTheme.textStyles.subtitle,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = enabled,
                    onCheckedChange = onToggle,
                    // 只有探明可用才让拨 —— 见 setUseRealRoot 的 KDoc：
                    // 让用户在不可用时拨开，得到的是「界面说开了、实际没用」。
                    enabled = state == RealRootState.Available,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = ChrootCommand.describe(state),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = onDetect,
                enabled = !detecting,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text(if (detecting) "正在检测…" else "检测是否有真 root")
            }
        }
    }
}