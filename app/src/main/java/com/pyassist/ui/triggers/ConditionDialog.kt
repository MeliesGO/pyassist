package com.pyassist.ui.triggers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import com.pyassist.ui.theme.GlassDialog
import com.pyassist.ui.theme.GlassDropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.pyassist.data.db.TriggerEntity
import com.pyassist.trigger.condition.TriggerCondition
import kotlinx.serialization.json.JsonPrimitive

/** 电量比较符选项（值 → 中文标签）。 */
private val BATTERY_OP_OPTIONS = listOf(">=" to "≥（不低于）", "<=" to "≤（不高于）")

/** 充电状态选项（值 → 中文标签）。 */
private val CHARGING_OPTIONS = listOf("true" to "充电中", "false" to "未充电")

/** 网络类型选项（值 → 中文标签）。 */
private val NETWORK_OPTIONS = listOf(
    TriggerCondition.NETWORK_WIFI to "Wi-Fi",
    TriggerCondition.NETWORK_CELLULAR to "蜂窝网络",
    TriggerCondition.NETWORK_DISCONNECTED to "断网"
)

/** 屏幕状态选项（值 → 中文标签）。 */
private val SCREEN_OPTIONS = listOf("on" to "屏幕亮", "off" to "屏幕灭")

/** 蓝牙耳机连接状态选项（值 → 中文标签）。 */
private val BT_CONN_OPTIONS = listOf("true" to "已连接", "false" to "未连接")

/** 校验 "HH:mm" 时间格式。 */
private fun isHmValid(s: String): Boolean {
    val m = Regex("^(\\d{1,2}):(\\d{2})$").matchEntire(s.trim()) ?: return false
    return m.groupValues[1].toInt() in 0..23 && m.groupValues[2].toInt() in 0..59
}

/** 条件编辑弹窗：现有条件列表（可删）+ 添加条件（类型下拉 → 按类型出参数表单），保存写回 conditionsJson。脚本触发器与工作流触发器共用。 */
@Composable
fun ConditionDialog(
    trigger: TriggerEntity,
    onSave: (List<TriggerCondition>) -> Unit,
    onDismiss: () -> Unit
) {
    var conditions by remember(trigger.id) {
        mutableStateOf(TriggerCondition.parseList(trigger.conditionsJson))
    }
    var addType by remember { mutableStateOf(TriggerCondition.TYPE_TIME_RANGE) }
    // 各类型参数表单状态（切类型时保留输入，互不影响）
    var timeFrom by remember { mutableStateOf("22:00") }
    var timeTo by remember { mutableStateOf("07:00") }
    var chargingValue by remember { mutableStateOf("true") }
    var networkValue by remember { mutableStateOf(TriggerCondition.NETWORK_WIFI) }
    var batteryOp by remember { mutableStateOf(">=") }
    var batteryValue by remember { mutableStateOf("80") }
    var screenValue by remember { mutableStateOf("on") }
    var btMac by remember { mutableStateOf("") }
    var btConnValue by remember { mutableStateOf("true") }
    var llmPrompt by remember { mutableStateOf("") }

    /** 按当前类型与参数构造新条件；参数非法返回 null（"添加"按钮置灰）。 */
    fun buildNew(): TriggerCondition? = when (addType) {
        TriggerCondition.TYPE_TIME_RANGE ->
            if (isHmValid(timeFrom) && isHmValid(timeTo)) {
                TriggerCondition(TriggerCondition.TYPE_TIME_RANGE, from = timeFrom.trim(), to = timeTo.trim())
            } else null
        TriggerCondition.TYPE_CHARGING ->
            TriggerCondition(TriggerCondition.TYPE_CHARGING, value = JsonPrimitive(chargingValue == "true"))
        TriggerCondition.TYPE_NETWORK ->
            TriggerCondition(TriggerCondition.TYPE_NETWORK, value = JsonPrimitive(networkValue))
        TriggerCondition.TYPE_BATTERY_LEVEL ->
            batteryValue.trim().toIntOrNull()?.takeIf { it in 0..100 }?.let {
                TriggerCondition(TriggerCondition.TYPE_BATTERY_LEVEL, op = batteryOp, value = JsonPrimitive(it))
            }
        TriggerCondition.TYPE_SCREEN ->
            TriggerCondition(TriggerCondition.TYPE_SCREEN, value = JsonPrimitive(screenValue))
        TriggerCondition.TYPE_BT_MAC ->
            btMac.trim().takeIf { it.isNotEmpty() }
                ?.let { TriggerCondition(TriggerCondition.TYPE_BT_MAC, mac = it) }
        TriggerCondition.TYPE_BT_CONNECTED ->
            TriggerCondition(
                TriggerCondition.TYPE_BT_CONNECTED,
                mac = btMac.trim().takeIf { it.isNotEmpty() },
                value = JsonPrimitive(btConnValue == "true")
            )
        TriggerCondition.TYPE_LLM ->
            llmPrompt.trim().takeIf { it.isNotEmpty() }
                ?.let { TriggerCondition(TriggerCondition.TYPE_LLM, prompt = it) }
        else -> null
    }

    GlassDialog(
        onDismissRequest = onDismiss,
        title = { Text("触发条件（全部满足才执行）") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (conditions.isEmpty()) {
                    Text(
                        "无条件：触发即执行",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    conditions.forEachIndexed { index, cond ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                TriggerCondition.ALL.firstOrNull { it.first == cond.type }?.second
                                    ?: cond.type,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                cond.summary(),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 8.dp)
                            )
                            IconButton(onClick = {
                                conditions = conditions.toMutableList().also { it.removeAt(index) }
                            }) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = "删除条件",
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
                HorizontalDivider()
                Text("添加条件", style = MaterialTheme.typography.titleSmall)
                OptionDropdown(
                    options = TriggerCondition.ALL,
                    selected = addType,
                    onSelect = { addType = it }
                )
                when (addType) {
                    TriggerCondition.TYPE_TIME_RANGE -> Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = timeFrom,
                            onValueChange = { timeFrom = it },
                            singleLine = true,
                            label = { Text("从（HH:mm）") },
                            isError = !isHmValid(timeFrom),
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = timeTo,
                            onValueChange = { timeTo = it },
                            singleLine = true,
                            label = { Text("到（HH:mm）") },
                            isError = !isHmValid(timeTo),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    TriggerCondition.TYPE_CHARGING -> OptionDropdown(
                        options = CHARGING_OPTIONS,
                        selected = chargingValue,
                        onSelect = { chargingValue = it }
                    )
                    TriggerCondition.TYPE_NETWORK -> OptionDropdown(
                        options = NETWORK_OPTIONS,
                        selected = networkValue,
                        onSelect = { networkValue = it }
                    )
                    TriggerCondition.TYPE_BATTERY_LEVEL -> Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            OptionDropdown(
                                options = BATTERY_OP_OPTIONS,
                                selected = batteryOp,
                                onSelect = { batteryOp = it }
                            )
                        }
                        OutlinedTextField(
                            value = batteryValue,
                            onValueChange = { batteryValue = it },
                            singleLine = true,
                            label = { Text("电量 0-100") },
                            isError = batteryValue.trim().toIntOrNull()?.let { it !in 0..100 } ?: true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    TriggerCondition.TYPE_SCREEN -> OptionDropdown(
                        options = SCREEN_OPTIONS,
                        selected = screenValue,
                        onSelect = { screenValue = it }
                    )
                    TriggerCondition.TYPE_BT_MAC -> OutlinedTextField(
                        value = btMac,
                        onValueChange = { btMac = it },
                        singleLine = true,
                        label = { Text("设备 MAC（如 40:72:18:D1:E8:63）") },
                        supportingText = { Text("仅蓝牙事件触发时生效；其他触发源不带 MAC，恒不满足") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    TriggerCondition.TYPE_BT_CONNECTED -> Column {
                        OptionDropdown(
                            options = BT_CONN_OPTIONS,
                            selected = btConnValue,
                            onSelect = { btConnValue = it }
                        )
                        OutlinedTextField(
                            value = btMac,
                            onValueChange = { btMac = it },
                            singleLine = true,
                            label = { Text("限定设备 MAC（留空=任意蓝牙音频设备）") },
                            supportingText = { Text("状态条件：耳机当前连着才放行；用于语音播报类场景") },
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        )
                    }
                    TriggerCondition.TYPE_LLM -> OutlinedTextField(
                        value = llmPrompt,
                        onValueChange = { llmPrompt = it },
                        label = { Text("判定问题（如：这是重要的工作通知吗）") },
                        supportingText = {
                            Text("触发内容喂给 AI 判定，答「是」才执行；AI 不可用/歧义时不执行。用语音助手的 LLM 配置（设置 → 语音助手）")
                        },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                TextButton(
                    enabled = buildNew() != null,
                    onClick = { buildNew()?.let { conditions = conditions + it } }
                ) { Text("添加") }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(conditions) }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

/** 选项下拉：OutlinedButton 当前选中项 + DropdownMenu 选项列表（值 → 中文标签）。 */
@Composable
fun OptionDropdown(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { expanded = true }, modifier = Modifier.fillMaxWidth()) {
            Text(options.firstOrNull { it.first == selected }?.second ?: selected)
        }
        GlassDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (value, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = { onSelect(value); expanded = false }
                )
            }
        }
    }
}
