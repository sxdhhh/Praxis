package dev.praxis.feature.settings.env

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.praxis.core.linux.CapabilityStatus
import dev.praxis.core.linux.ContainerCapability
import dev.praxis.core.linux.ContainerCapabilities
import dev.praxis.core.linux.ContainerShape
import dev.praxis.core.linux.containerCapabilityGroups
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 容器能力边界卡。
 *
 * ## 为什么这块要显式摆出来
 *
 * 用户装完 tcpdump、nmap，看到它们「能启动」，就会去用 —— 然后撞上
 * `Permission denied`。他会以为是 Praxis 的容器坏了、或者自己没装对，
 * 而实际上是 **proot 本身拿不到 `CAP_NET_RAW`**，跟装什么都没关系。
 *
 * 这块就是把这件事提前说清楚：三组（能用 / 装了才能用 / 做不了），
 * 每组逐项列出，做不了的还给出替代做法。
 *
 * ## 为什么默认只展开「做不了」那一组
 *
 * 「能用」是用户默认的期待，不需要强调；「做不了」是他**会去试、
 * 会失败**的地方，必须第一眼看到 —— 默认展开把它放在目光最常落的位置，
 * 其余两组收起，点开再看。
 *
 * ## 为什么收起的组也能看到数量
 *
 * `ArrowPreference` 的 summary 里写「N 项」，用户不用点开就知道有内容 ——
 * 不然一个只有箭头、没有信息的行会被当成装饰。
 *
 * @param installed 环境是否已安装。未安装时整块不渲染（没有容器就谈不上能力）。
 */
@Composable
fun CapabilityBoundaryCard(installed: Boolean) {
    if (!installed) return

    val groups = containerCapabilityGroups()
    // 「做不了」默认展开：它是用户最需要提前知道的一组。
    var expanded by rememberSaveable { mutableStateOf<Set<String>>(setOf("做不了（容器形态限制）")) }

    val shape = ContainerCapabilities.containerShape
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(bottom = 12.dp),
    ) {
        Column {
            // 形态说明一行：告诉用户「这是 proot 伪 root」。
            // 不做成可点条目 —— 它不跳任何地方，带箭头就是在骗人。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (shape == ContainerShape.Proot) "proot 伪 root（零内核能力）" else "真 root",
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "名义 uid 0 · CapEff 0",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }

            groups.forEach { group ->
                val isOpen = group.title in expanded
                ArrowPreference(
                    title = group.title,
                    // summary 用「N 项」：收起时也有信息量。
                    summary = group.items.size.toString() + " 项",
                    onClick = {
                        expanded = if (isOpen) {
                            expanded - group.title
                        } else {
                            expanded + group.title
                        }
                    },
                )
                if (isOpen) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 8.dp),
                    ) {
                        group.items.forEach { item -> CapabilityItemRow(item) }
                    }
                }
            }
        }
    }
}

/**
 * 单条能力。
 *
 * ## 为什么状态用文字而不是只靠颜色
 *
 * 颜色在深色主题、色弱、低对比度下都不可靠 —— 一条只靠颜色区分
 * 「能做/不能做」的列表，在深色模式下会变成一串看不出差别的字。
 * 用状态词（可用 / 需装包 / 做不了）领先，颜色只做辅助。
 */
@Composable
private fun CapabilityItemRow(item: ContainerCapability) {
    val (statusText, statusColor) = when (item.status) {
        CapabilityStatus.Available -> "可用" to MiuixTheme.colorScheme.primary
        CapabilityStatus.NeedsPackage -> "装包后可用" to MiuixTheme.colorScheme.onSurfaceVariantSummary
        CapabilityStatus.Blocked -> "做不了" to MiuixTheme.colorScheme.error
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = item.title,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = statusText,
                style = MiuixTheme.textStyles.footnote1,
                color = statusColor,
            )
        }
        Text(
            text = item.detail,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(top = 2.dp),
        )
        // 替代做法只给「做不了」的项 —— 可用项没有替代问题。
        item.hint?.let { hint ->
            Text(
                text = "→ " + hint,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}