package com.pyassist.ui.common

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.pyassist.data.ParamSpec
import com.pyassist.ui.theme.LiquidTokens
import com.pyassist.ui.theme.LocalLiquidIsDark

/**
 * 参数动态表单（Step 44，docs/参数表单化方案.md）：按脚本声明的 schema 渲染控件，告别手写 JSON。
 *
 * - values：key → 字符串值（bool 为 "true"/"false"），由调用方持有（hoisting）
 * - 校验行内红字（supportingText）；整表是否可提交用 [validateAll] 判定
 * - 提交时用 [buildParamsJson] 生成带类型 JSON（int/float/bool 为原生类型，字符串原样）
 * - 空值且非必填 → 该 key 不写入 JSON（脚本用自己的默认值），语义与手写 JSON 一致
 */

/** 表单初值：有默认值的预填。 */
fun initialParamValues(params: List<ParamSpec>): Map<String, String> =
    params.mapNotNull { p -> p.default?.let { p.key to it } }.toMap()

/** 单字段校验：返回错误文案，null = 通过。空值非必填一律通过（提交时省略该 key）。 */
fun validateParam(spec: ParamSpec, value: String): String? {
    val v = value.trim()
    if (v.isEmpty()) return if (spec.required) "必填" else null
    return when (spec.type) {
        "int" -> {
            val n = v.toLongOrNull() ?: return "需为整数"
            if (spec.min != null && n < spec.min) return "不能小于 ${spec.min.toLong()}"
            if (spec.max != null && n > spec.max) return "不能大于 ${spec.max.toLong()}"
            null
        }
        "float" -> {
            val n = v.toDoubleOrNull() ?: return "需为数字"
            if (spec.min != null && n < spec.min) return "不能小于 ${spec.min}"
            if (spec.max != null && n > spec.max) return "不能大于 ${spec.max}"
            null
        }
        "enum" -> if (spec.options.isNotEmpty() && v !in spec.options) "需为可选项之一" else null
        else -> null // str / bool 无额外校验
    }
}

/** 整表校验（提交按钮 enabled 判定用）。 */
fun validateAll(params: List<ParamSpec>, values: Map<String, String>): Boolean =
    params.all { validateParam(it, values[it.key].orEmpty()) == null }

/** 表单值 → 带类型 JSON 字符串（空值非必填省略；类型仅服务对端 UI/校验，extras 到脚本侧仍是字符串）。 */
fun buildParamsJson(params: List<ParamSpec>, values: Map<String, String>): String {
    val obj = org.json.JSONObject()
    params.forEach { p ->
        val v = values[p.key]?.trim().orEmpty()
        if (v.isEmpty()) return@forEach
        when (p.type) {
            "int" -> v.toLongOrNull()?.let { obj.put(p.key, it) } ?: obj.put(p.key, v)
            "float" -> v.toDoubleOrNull()?.let { obj.put(p.key, it) } ?: obj.put(p.key, v)
            "bool" -> obj.put(p.key, v == "true")
            else -> obj.put(p.key, v)
        }
    }
    return obj.toString()
}

/** 逐字段渲染：str→输入框（multiline 多行）、int/float→数字键盘、bool→开关、enum→chips（≤4）或下拉。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ParamForm(
    params: List<ParamSpec>,
    values: Map<String, String>,
    onChange: (Map<String, String>) -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        params.forEach { p ->
            val value = values[p.key].orEmpty()
            val error = validateParam(p, value)
            val labelText = if (p.required) "${p.label} *" else p.label
            when (p.type) {
                "bool" -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                ) {
                    Text(labelText, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    Switch(
                        checked = value == "true",
                        onCheckedChange = { onChange(values + (p.key to if (it) "true" else "false")) },
                        enabled = enabled
                    )
                }
                "enum" -> Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text(
                        labelText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (p.options.size <= 4) {
                        Row(modifier = Modifier.horizontalScroll(rememberScrollState())) {
                            p.options.forEach { opt ->
                                FilterChip(
                                    selected = value == opt,
                                    onClick = { onChange(values + (p.key to opt)) },
                                    label = { Text(opt) },
                                    enabled = enabled,
                                    modifier = Modifier.padding(end = 8.dp, top = 4.dp)
                                )
                            }
                        }
                    } else {
                        var expanded by remember { mutableStateOf(false) }
                        ExposedDropdownMenuBox(
                            expanded = expanded,
                            onExpandedChange = { if (enabled) expanded = it },
                            modifier = Modifier.padding(top = 4.dp)
                        ) {
                            OutlinedTextField(
                                value = value,
                                onValueChange = {},
                                readOnly = true,
                                label = { Text(labelText) },
                                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
                                enabled = enabled,
                                modifier = Modifier.menuAnchor().fillMaxWidth()
                            )
                            // 玻璃化：与 GlassDropdownMenu 同配方（ExposedDropdownMenu 是 Box 作用域成员无法换壳，逐参复刻）
                            val menuShape = RoundedCornerShape(16.dp)
                            ExposedDropdownMenu(
                                expanded = expanded,
                                onDismissRequest = { expanded = false },
                                modifier = Modifier.background(
                                    Brush.verticalGradient(
                                        listOf(
                                            MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.97f),
                                            MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.94f)
                                        )
                                    ),
                                    menuShape
                                ),
                                shape = menuShape,
                                containerColor = Color.Transparent,
                                tonalElevation = 0.dp,
                                shadowElevation = 10.dp,
                                border = BorderStroke(0.5.dp, LiquidTokens.specularBorderBrush(LocalLiquidIsDark.current))
                            ) {
                                p.options.forEach { opt ->
                                    DropdownMenuItem(
                                        text = { Text(opt) },
                                        onClick = {
                                            onChange(values + (p.key to opt))
                                            expanded = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                else -> OutlinedTextField(
                    value = value,
                    onValueChange = { onChange(values + (p.key to it)) },
                    label = { Text(labelText) },
                    placeholder = { if (p.placeholder.isNotEmpty()) Text(p.placeholder) },
                    isError = error != null,
                    supportingText = { error?.let { Text(it) } },
                    singleLine = !p.multiline,
                    minLines = if (p.multiline) 3 else 1,
                    enabled = enabled,
                    keyboardOptions = when (p.type) {
                        "int" -> KeyboardOptions(keyboardType = KeyboardType.Number)
                        "float" -> KeyboardOptions(keyboardType = KeyboardType.Decimal)
                        else -> KeyboardOptions.Default
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                )
            }
        }
    }
}
