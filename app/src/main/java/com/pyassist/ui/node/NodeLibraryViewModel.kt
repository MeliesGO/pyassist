package com.pyassist.ui.node

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pyassist.data.db.NodeEntity
import com.pyassist.node.NodeRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 节点库 ViewModel：管理节点列表、搜索、分类筛选 + 创建/删除自定义节点。 */
@HiltViewModel
class NodeLibraryViewModel @Inject constructor(
    private val nodeRepository: NodeRepository
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _selectedCategory = MutableStateFlow<String?>(null)
    val selectedCategory: StateFlow<String?> = _selectedCategory.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    /** 所有节点（按分类排序）。 */
    val nodes: StateFlow<List<NodeEntity>> = nodeRepository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 过滤后的节点（搜索 + 分类）。 */
    val filteredNodes: StateFlow<List<NodeEntity>> = combine(nodes, searchQuery, selectedCategory) { all, query, category ->
        all.filter { node ->
            (category == null || node.category == category) &&
                (query.isEmpty() || node.name.contains(query, ignoreCase = true) ||
                    node.description.contains(query, ignoreCase = true))
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** 所有分类列表。 */
    val categories: StateFlow<List<String>> = nodes.let { nodesFlow ->
        combine(nodesFlow, MutableStateFlow(Unit)) { all, _ ->
            all.map { it.category }.distinct().sorted()
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun setSelectedCategory(category: String?) {
        _selectedCategory.value = category
    }

    fun clearMessage() {
        _message.value = null
    }

    /** 创建自定义节点。 */
    fun createNode(
        name: String,
        category: String,
        nodeType: String,
        description: String,
        scriptContent: String,
        manifestJson: String
    ) {
        viewModelScope.launch {
            try {
                nodeRepository.register(
                    name = name,
                    category = category,
                    description = description,
                    nodeType = nodeType,
                    scriptContent = scriptContent,
                    manifestJson = manifestJson,
                    isBuiltIn = false
                )
                _message.value = "节点「$name」已创建"
            } catch (e: Exception) {
                _message.value = "创建失败: ${e.message}"
            }
        }
    }

    /** 删除自定义节点。 */
    fun deleteNode(nodeId: Long) {
        viewModelScope.launch {
            try {
                nodeRepository.delete(nodeId)
                _message.value = "已删除"
            } catch (e: Exception) {
                _message.value = "删除失败: ${e.message}"
            }
        }
    }
}
