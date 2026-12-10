package com.youshu.ledger.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.youshu.ledger.data.local.entity.AccountEntity
import com.youshu.ledger.data.local.entity.CategoryEntity
import com.youshu.ledger.data.local.entity.TxnType
import com.youshu.ledger.data.local.entity.TransactionWithDetails
import com.youshu.ledger.data.local.entity.effectiveEnableMillis
import com.youshu.ledger.data.local.entity.effectiveTimeMillis
import com.youshu.ledger.domain.util.formatDay
import com.youshu.ledger.domain.util.formatMinuteOfDay
import com.youshu.ledger.domain.util.toYuan
import com.youshu.ledger.domain.util.weekDayCn
import com.youshu.ledger.ui.theme.expense
import com.youshu.ledger.ui.theme.income
import java.time.LocalDate

/** 流水列表项展示模型（流水页 / 单账户流水页共用） */
data class TxnDisplay(
    val id: Long,
    val type: TxnType,
    val amount: Long,
    val businessDate: Long,
    /** 当天分钟数（0~1439），-1 = 未记录（旧数据不显示时间） */
    val timeOfDay: Int = -1,
    val note: String,
    /** 项目名称（可空） */
    val project: String = "",
    val category: CategoryEntity?,
    /** 分类两级路径（「一级 · 二级」，无父级时仅分类名），账户流水行直接展示用 */
    val categoryPath: String = "",
    val accountName: String,
    val toAccountName: String?,
    val refundSum: Long,
    val attachmentCount: Int,
    /** 转账手续费（分，带符号：<0 = 收入/返现） */
    val fee: Long = 0,
    /** 补录：生效时刻（业务日期+时间）早于账户启用时刻（转账不判定） */
    val backfill: Boolean,
)

/** 按天分组：一天内的流水列表 */
data class DayGroup(val date: LocalDate, val items: List<TxnDisplay>) {
    val dayIncome: Long get() = items.filter { it.type == TxnType.INCOME }.sumOf { it.amount }
    val dayExpense: Long get() = items.filter { it.type == TxnType.EXPENSE }.sumOf { it.amount }
}

fun TransactionWithDetails.toTxnDisplay(
    accounts: List<AccountEntity>,
    categories: List<CategoryEntity>,
): TxnDisplay {
    val accountById = accounts.associateBy { it.id }
    val categoryById = categories.associateBy { it.id }
    val account = accountById[transaction.accountId]
    val category = transaction.categoryId?.let(categoryById::get)
    return TxnDisplay(
        id = transaction.id,
        type = transaction.type,
        amount = transaction.amount,
        businessDate = transaction.businessDate,
        timeOfDay = transaction.timeOfDay,
        note = transaction.note,
        project = transaction.project,
        category = category,
        categoryPath = category?.let { leaf ->
            categoryById[leaf.parentId]?.let { "${it.name} · ${leaf.name}" } ?: leaf.name
        }.orEmpty(),
        accountName = account?.name ?: "未知账户",
        toAccountName = transaction.toAccountId?.let { accountById[it]?.name },
        refundSum = refunds.sumOf { it.amount },
        attachmentCount = attachments.size,
        fee = transaction.fee,
        backfill = transaction.type != TxnType.TRANSFER && account != null &&
            transaction.effectiveTimeMillis() < account.effectiveEnableMillis(),
    )
}

@Composable
fun DayHeader(group: DayGroup) {
    Column {
        HorizontalDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text(
                    text = group.date.formatDay() + " " + group.date.weekDayCn(),
                    fontWeight = FontWeight.Medium,
                )
                if (group.date == LocalDate.now()) {
                    Text(
                        "今天",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Spacer(modifier = Modifier.weight(1f))
            if (group.dayIncome > 0) {
                Text(
                    "+${group.dayIncome.toYuan()}  ",
                    color = MaterialTheme.colorScheme.income,
                    fontSize = MaterialTheme.typography.bodySmall.fontSize,
                )
            }
            if (group.dayExpense > 0) {
                Text(
                    "-${group.dayExpense.toYuan()}",
                    color = MaterialTheme.colorScheme.expense,
                    fontSize = MaterialTheme.typography.bodySmall.fontSize,
                )
            }
        }
    }
}

/**
 * 流水列表行（v1.7.9 起按 PPT 样式）：
 * 左侧图标（转账显示「转账」文字徽标）；右侧从上到下——具体时间 / 项目名称+金额（同一行）/
 * 账户行（普通：账户|分类路径＋该账户余额；转账：原账户→现账户＋两账户余额）/
 * 备注（省略号截断；展开后在原位显示完整内容，不下移；转账条目此行显示手续费）+ 展开箭头；展开显示各账户余额（两列排布）。
 * [balancesAfter] 为空（如单账户流水页）时不显示余额。
 */
@Composable
fun TxnRow(
    item: TxnDisplay,
    balancesAfter: Map<String, Long>? = null,
    onClick: () -> Unit,
) {
    var expanded by remember(item.id) { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        // 顶部对齐：图标固定在展开前的位置，不随展开内容变高而移动
        Row(verticalAlignment = Alignment.Top) {
            if (item.type == TxnType.TRANSFER) {
                // 转账：圆形徽标显示「转账」文字
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("转账", fontSize = 13.sp)
                }
            } else {
                CategoryBadge(item.category, size = 44.dp)
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                // 具体时间
                if (item.timeOfDay >= 0) {
                    Text(
                        text = formatMinuteOfDay(item.timeOfDay),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
                // 项目名称 + 金额（同一行，互不争抢）
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = when (item.type) {
                            TxnType.TRANSFER -> item.project.ifBlank { "转账" }
                            else -> item.project.ifBlank {
                                item.category?.name ?: when (item.type) {
                                    TxnType.EXPENSE -> "支出"; TxnType.INCOME -> "收入"; TxnType.TRANSFER -> "转账"
                                }
                            }
                        },
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    val sign = when (item.type) {
                        TxnType.EXPENSE -> "-"
                        TxnType.INCOME -> "+"
                        TxnType.TRANSFER -> "↔"
                    }
                    val color = when (item.type) {
                        TxnType.EXPENSE -> MaterialTheme.colorScheme.expense
                        TxnType.INCOME -> MaterialTheme.colorScheme.income
                        TxnType.TRANSFER -> MaterialTheme.colorScheme.onSurface
                    }
                    Text(
                        text = "$sign${item.amount.toYuan()}",
                        style = MaterialTheme.typography.titleSmall,
                        color = color,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
                // 账户 | 一级分类 · 二级分类 ＋ 该账户此刻余额
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val accountLine = when (item.type) {
                        TxnType.TRANSFER -> "${item.accountName} → ${item.toAccountName ?: ""}"
                        else -> {
                            val cat = item.categoryPath.ifBlank { item.category?.name ?: "" }
                            if (item.accountName.isBlank()) cat
                            else if (cat.isBlank()) item.accountName
                            else "${item.accountName} | $cat"
                        }
                    }
                    Text(
                        text = accountLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    // 右侧余额：普通=该账户余额；转账=两个账户余额「a | b」
                    val balanceText = when {
                        item.type == TxnType.TRANSFER -> {
                            val a = balancesAfter?.get(item.accountName)
                            val b = item.toAccountName?.let { balancesAfter?.get(it) }
                            if (a != null && b != null) "${a.toYuan()} | ${b.toYuan()}" else null
                        }
                        item.accountName.isNotBlank() ->
                            balancesAfter?.get(item.accountName)?.let { it.toYuan() + " 元" }
                        else -> null
                    }
                    if (balanceText != null) {
                        Text(
                            text = balanceText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline,
                            maxLines = 1,
                        )
                    }
                }
                // 备注：始终在原位；展开后同位置显示完整内容（不隐藏、不下移），箭头固定顶部
                // 转账条目不显示备注，改显示手续费（>0 支出 / <0 收入返现）
                Row(verticalAlignment = Alignment.Top) {
                    val lineText: String = when {
                        item.type == TxnType.TRANSFER && item.fee > 0 -> "手续费：${item.fee.toYuan()} 元"
                        item.type == TxnType.TRANSFER && item.fee < 0 -> "手续费收入：${(-item.fee).toYuan()} 元"
                        item.type == TxnType.TRANSFER -> ""
                        else -> item.note
                    }
                    if (lineText.isNotBlank()) {
                        Text(
                            text = lineText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline,
                            maxLines = if (expanded) Int.MAX_VALUE else 1,
                            overflow = if (expanded) TextOverflow.Clip else TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .padding(top = 2.dp),
                        )
                    } else {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                    IconButton(
                        onClick = { expanded = !expanded },
                        modifier = Modifier.size(22.dp),
                    ) {
                        Icon(
                            if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                            contentDescription = if (expanded) "收起" else "展开",
                            tint = MaterialTheme.colorScheme.outline,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                // 展开：各账户余额（两列排布）；备注保持原位，不再重复
                if (expanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp),
                    ) {
                        // 各账户余额：两列排布
                        balancesAfter?.toList()?.chunked(2)?.forEach { pairs ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                pairs.forEach { (name, bal) ->
                                    Row(
                                        modifier = Modifier.weight(1f),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            name,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            bal.toYuan(),
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.Medium,
                                            color = if (bal < 0) MaterialTheme.colorScheme.expense
                                            else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                        )
                                    }
                                }
                                repeat(2 - pairs.size) { Spacer(modifier = Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
    }
}
