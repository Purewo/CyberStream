package com.purewo.cyberstream.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.purewo.cyberstream.AppContainer
import com.purewo.cyberstream.data.LatestSearch
import com.purewo.cyberstream.data.PagerState
import com.purewo.cyberstream.ui.CyberActions
import com.purewo.cyberstream.ui.LoadingBox
import com.purewo.cyberstream.ui.MessageBox
import com.purewo.cyberstream.ui.PagePadding
import com.purewo.cyberstream.ui.containerViewModel
import com.purewo.cyberstream.ui.theme.skin
import com.purewo.cyberstream.ui.topBarPadding

class SearchViewModel(container: AppContainer) : ViewModel() {
    val search = LatestSearch(viewModelScope) { container.api.search(it) }
}

@Composable
fun SearchScreen(actions: CyberActions) {
    val search = containerViewModel { SearchViewModel(it) }.search
    val state by search.state.collectAsStateWithLifecycle()
    var text by rememberSaveable { mutableStateOf("") }
    var blank by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    // 从详情页返回结果列表时不再弹出键盘。
    LaunchedEffect(Unit) {
        if (state.query.isEmpty()) {
            withFrameNanos { }
            focus.requestFocus()
            keyboard?.show()
        }
    }
    fun submit() {
        blank = !search.submit(text)
        if (blank) focus.requestFocus() else {
            text = text.trim()
            focusManager.clearFocus()
            keyboard?.hide()
        }
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        Row(
            Modifier.fillMaxWidth().topBarPadding().padding(start = PagePadding, end = 4.dp, top = 6.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                text, { text = it; blank = false }, Modifier.weight(1f).focusRequester(focus), singleLine = true,
                placeholder = { Text("搜索片名", color = skin.textMuted) },
                leadingIcon = { Icon(Icons.Filled.Search, null, tint = skin.textMuted) },
                trailingIcon = {
                    if (text.isNotEmpty()) {
                        IconButton({ text = ""; focus.requestFocus(); keyboard?.show() }) {
                            Icon(Icons.Filled.Clear, "清空", tint = skin.textMuted)
                        }
                    }
                },
                isError = blank, shape = RoundedCornerShape(50),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = skin.surface, unfocusedContainerColor = skin.surface,
                    errorContainerColor = skin.surface, focusedBorderColor = skin.highlightBorder, unfocusedBorderColor = skin.border,
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { submit() }),
            )
            TextButton({ search.cancel(); actions.back() }) { Text("取消", color = skin.primary, fontSize = 15.sp) }
        }
        val results = state.results
        when {
            blank -> MessageBox("请输入片名")
            state.loading -> LoadingBox(Modifier.padding(top = 60.dp))
            state.error != null -> MessageBox("搜索失败", detail = state.error, action = "重试") { search.submit(state.query) }
            results == null -> MessageBox("输入片名后点击键盘上的搜索")
            results.isEmpty() -> MessageBox("没有找到「${state.query}」", detail = "换个片名或关键词试试。")
            else -> {
                Text(
                    "「${state.query}」共 ${results.size} 个结果", Modifier.padding(horizontal = PagePadding, vertical = 6.dp),
                    color = skin.textMuted, fontSize = 13.sp,
                )
                MovieGrid(
                    PagerState(results, hasMore = false), hasBottomBar = false, onOpen = actions::open,
                    onRefresh = { search.submit(state.query) }, onMore = {}, onRetry = {}, emptyTitle = "", emptyDetail = "",
                )
            }
        }
    }
}
