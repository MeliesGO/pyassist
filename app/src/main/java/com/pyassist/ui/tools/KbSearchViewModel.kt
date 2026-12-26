package com.pyassist.ui.tools

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.api.VectorDbApi
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject

/**
 * 知识库检索页 ViewModel：recallText（shared:kb，topk 20）+ meta 解析成可展示的出处
 * （文档名/段落号/题号）。检索是只读操作，结果页只做展示不做写。
 */
@HiltViewModel
class KbSearchViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    savedStateHandle: SavedStateHandle
) : ViewModel() {

    /** 一条检索结果（content 完整保留，展示层决定预览/全文）。 */
    data class Hit(
        val pk: String, val score: Double, val content: String,
        val docName: String, val segIdx: Int?, val qNo: Int?
    )

    val query = MutableStateFlow(savedStateHandle.get<String>("query") ?: "")

    private val _hits = MutableStateFlow<List<Hit>>(emptyList())
    val hits: StateFlow<List<Hit>> = _hits

    private val _searching = MutableStateFlow(false)
    val searching: StateFlow<Boolean> = _searching

    private val _searched = MutableStateFlow(false)
    val searched: StateFlow<Boolean> = _searched

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    init {
        if (query.value.isNotBlank()) search(query.value)
    }

    /** 语义+全文融合检索（VectorDbApi.recallText，双库兜底）。 */
    fun search(q: String) {
        val text = q.trim()
        query.value = text
        if (text.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            _searching.value = true
            _error.value = null
            try {
                val arr = JSONArray(VectorDbApi(ctx).recallText(text, "shared:kb", 20))
                _hits.value = (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    val meta = o.opt("meta") as? JSONObject
                    Hit(
                        pk = o.getString("pk"),
                        score = o.optDouble("score"),
                        content = o.optString("content"),
                        docName = meta?.optString("doc_name") ?: "",
                        segIdx = meta?.takeIf { it.has("seg_idx") }?.optInt("seg_idx"),
                        qNo = meta?.takeIf { it.has("q_no") }?.optInt("q_no")
                    )
                }
            } catch (t: Throwable) {
                _error.value = t.message ?: t.javaClass.simpleName
                _hits.value = emptyList()
            } finally {
                _searching.value = false
                _searched.value = true
            }
        }
    }
}
