package com.vera.pinkvoice.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 设置面板里的**可折叠分组**标题行。
 *
 * 整行可点：点一下展开 / 收起下面的内容。
 *
 * ## 为什么要有这个
 *
 * 有些设置**平时用不上、偶尔要改**（AI 对话配置是一例）。
 * 铺开的话面板会长到三四屏，天天要改的东西反而被挤到中间；
 * 藏进别的页面吧，又多一次点击、多一层「我在哪」的困惑。
 *
 * 折叠是中间那档：**平时一屏就够，想改时点一下就在原地展开**。
 *
 * ## 指示符号
 *
 * 展开/收起用 Unicode 符号（› / ⌄）—— 项目里没有 material-icons-extended，
 * 为了一个箭头去加一个依赖不值得（项目里已有的 ⟲ / ▶ / ■ 也是这个路子）。
 */
@Composable
fun CollapsibleGroupHeader(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(
                // 无障碍：告诉读屏软件这个点击是干什么的
                onClickLabel = if (expanded) "收起$title" else "展开$title",
                onClick = onToggle,
            )
            // 整行都是点击区，高度给到 48 dp（无障碍最小点击区）
            .heightIn(min = 48.dp)
            // 上边距把这一组和上一组拉开（组内的项就贴着走）
            .padding(top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = if (expanded) "收起" else "展开",
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = if (expanded) "⌄" else "›",
            fontSize = 14.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
