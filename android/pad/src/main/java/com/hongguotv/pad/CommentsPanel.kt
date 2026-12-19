package com.hongguotv.pad

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/**
 * 播放页单集评论面板（与 PC 的评论面板对齐）：
 * 列表 + 回复内联展开 + 发送框。
 *
 * TV 只读（遥控器打字太痛苦）：`readOnly = true` 时隐藏发送框和回复输入，只看。
 * 数据接口在 core：`Api.episodeComments / sendEpisodeComment / commentReplies / sendCommentReply`。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Composable
fun EpisodeCommentsPanel(
    vid: String,
    seriesId: String,
    readOnly: Boolean,
    onClose: () -> Unit,
) {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    var items by remember { mutableStateOf<List<EpisodeComment>>(emptyList()) }
    var total by remember { mutableStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var reloadKey by remember { mutableStateOf(0) }
    var text by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var sendError by remember { mutableStateOf<String?>(null) }
    // 当前展开回复的评论 id；null = 没展开
    var openId by remember { mutableStateOf<String?>(null) }
    var replies by remember { mutableStateOf<List<CommentReply>>(emptyList()) }
    var repliesLoading by remember { mutableStateOf(false) }
    var repliesError by remember { mutableStateOf<String?>(null) }
    var replyText by remember { mutableStateOf("") }
    var replySending by remember { mutableStateOf(false) }
    var replySendError by remember { mutableStateOf<String?>(null) }
    var replyGeneration by remember { mutableStateOf(0) }
    var commentGeneration by remember { mutableStateOf(0) }
    var focusReplyId by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val closeFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val replyRetryFocus = remember { FocusRequester() }
    val replyButtonFocus = remember { FocusRequester() }
    val currentVid by rememberUpdatedState(vid)
    val currentSeriesId by rememberUpdatedState(seriesId)

    suspend fun focusAfterLayout(requester: FocusRequester) {
        androidx.compose.runtime.withFrameNanos { }
        androidx.compose.runtime.withFrameNanos { }
        runCatching { requester.requestFocus() }
    }

    suspend fun <T> ioResult(block: () -> T): Result<T> =
        try {
            Result.success(runInterruptible(Dispatchers.IO) { block() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }

    LaunchedEffect(isTv, vid) {
        if (isTv) {
            androidx.compose.runtime.withFrameNanos { }
            androidx.compose.runtime.withFrameNanos { }
            if (error == null) runCatching { closeFocus.requestFocus() }
        }
    }
    LaunchedEffect(error) {
        if (isTv && error != null) focusAfterLayout(retryFocus)
    }
    LaunchedEffect(focusReplyId, openId) {
        if (isTv && focusReplyId != null && openId == null) {
            focusAfterLayout(replyButtonFocus)
            focusReplyId = null
        }
    }

    LaunchedEffect(vid, reloadKey) {
        val generation = ++commentGeneration
        loading = true
        error = null
        items = emptyList()
        total = 0
        openId = null
        replies = emptyList()
        repliesLoading = false
        repliesError = null
        replySendError = null
        replyGeneration += 1
        sendError = null
        sending = false
        replySending = false
        val page = ioResult { Api.episodeCommentsStrict(vid, seriesId) }.getOrNull()
        if (commentGeneration != generation ||
            currentVid != vid ||
            currentSeriesId != seriesId
        ) {
            return@LaunchedEffect
        }
        if (page != null) {
            items = page.items
            total = page.total
            error = null
        } else {
            items = emptyList()
            total = 0
            error = "评论加载失败，检查网络后重试"
        }
        loading = false
    }

    fun reloadComments() {
        if (loading) return
        // 重试按钮马上会被加载态替换，先把焦点交给始终存在的关闭按钮。
        runCatching { closeFocus.requestFocus() }
        commentGeneration += 1
        reloadKey += 1
    }

    fun loadReplies(commentId: String) {
        val targetVid = currentVid
        replyGeneration += 1
        val generation = replyGeneration
        replies = emptyList()
        repliesError = null
        repliesLoading = true
        replySendError = null
        scope.launch {
            val fresh = ioResult { Api.commentRepliesStrict(commentId) }.getOrNull()
            if (replyGeneration != generation ||
                openId != commentId ||
                currentVid != targetVid
            ) {
                return@launch
            }
            repliesLoading = false
            if (fresh != null) {
                replies = fresh
                repliesError = null
            } else {
                repliesError = "回复加载失败，检查网络后重试"
            }
        }
    }

    fun toggleReplies(commentId: String, replyCount: Int) {
        if (openId == commentId) {
            replyGeneration += 1
            openId = null
            replies = emptyList()
            repliesLoading = false
            repliesError = null
            replyText = ""
            replySending = false
            replySendError = null
            return
        }
        focusReplyId = null
        replyGeneration += 1
        openId = commentId
        replies = emptyList()
        repliesError = null
        repliesLoading = false
        replyText = ""
        replySending = false
        replySendError = null
        if (replyCount > 0) loadReplies(commentId)
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0x66000000))
            .then(if (isTv) Modifier else Modifier.clickable { onClose() }),
    ) {
        Column(
            Modifier
                .align(Alignment.CenterEnd)
                .width(if (isTv) 520.dp else 420.dp)
                .fillMaxHeight()
                .background(Panel)
                .then(
                    if (isTv) Modifier.focusGroup()
                    else Modifier.clickable(enabled = false) { },
                )
                .padding(
                    horizontal = if (isTv) 20.dp else 16.dp,
                    vertical = if (isTv) 16.dp else 14.dp,
                ),
        ) {
            // 头部
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (total > 0) "评论 · $total" else "评论",
                    color = TextMain,
                    fontSize = if (isTv) 20.sp else 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.weight(1f))
                PageActionButton(
                    "关闭",
                    selected = false,
                    modifier = if (isTv) Modifier.focusRequester(closeFocus) else Modifier,
                ) { onClose() }
            }
            Spacer(Modifier.height(if (isTv) 14.dp else 10.dp))

            when {
                loading -> Box(
                    Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        LoadingSpinner(size = 28.dp, stroke = 2.5.dp)
                        Spacer(Modifier.height(10.dp))
                        Text("正在加载评论…", color = TextDim, fontSize = if (isTv) 15.sp else 13.sp)
                    }
                }
                error != null -> Box(
                    Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        modifier = Modifier.padding(horizontal = 24.dp),
                    ) {
                        Text(
                            error!!,
                            color = TextDim,
                            fontSize = if (isTv) 16.sp else 13.sp,
                            lineHeight = if (isTv) 24.sp else 19.sp,
                            textAlign = TextAlign.Center,
                        )
                        PageActionButton(
                            "重试",
                            primary = true,
                            modifier = Modifier.focusRequester(retryFocus),
                        ) { reloadComments() }
                    }
                }
                items.isEmpty() -> Box(
                    Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("还没有评论", color = TextDim, fontSize = if (isTv) 15.sp else 13.sp)
                }
                else -> LazyColumn(
                    Modifier.fillMaxWidth().weight(1f),
                    state = listState,
                    contentPadding = PaddingValues(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(if (isTv) 14.dp else 12.dp),
                ) {
                    items(items, key = { it.id }) { c ->
                        val hasReplies = c.replyCount > 0
                        val cardModifier = if (isTv) {
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(PanelHi)
                                .focusable()
                                .padding(14.dp)
                        } else {
                            Modifier.fillMaxWidth()
                        }
                        Column(cardModifier) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    c.user.ifBlank { "匿名" },
                                    color = TextMain,
                                    fontSize = if (isTv) 16.sp else 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (c.time.isNotBlank()) {
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        c.time,
                                        color = TextDim,
                                        fontSize = if (isTv) 14.sp else 12.sp,
                                    )
                                }
                            }
                            Spacer(Modifier.height(if (isTv) 6.dp else 3.dp))
                            Text(
                                c.text,
                                color = TextMain,
                                fontSize = if (isTv) 16.sp else 14.sp,
                                lineHeight = if (isTv) 24.sp else 20.sp,
                            )
                            Spacer(Modifier.height(if (isTv) 8.dp else 4.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (c.likes.isNotBlank() && c.likes != "0") {
                                    Text(
                                        "赞 ${c.likes}",
                                        color = TextDim,
                                        fontSize = if (isTv) 14.sp else 12.sp,
                                    )
                                    Spacer(Modifier.width(12.dp))
                                }
                                if (isTv) {
                                    if (hasReplies) {
                                        val wantsReplyFocus =
                                            openId == c.id || focusReplyId == c.id
                                        PageActionButton(
                                            if (openId == c.id) "收起回复" else "回复 ${c.replyCount}",
                                            selected = openId == c.id,
                                            modifier = if (wantsReplyFocus) {
                                                Modifier.focusRequester(replyButtonFocus)
                                            } else {
                                                Modifier
                                            },
                                        ) { toggleReplies(c.id, c.replyCount) }
                                    } else {
                                        Text("暂无回复", color = TextDim, fontSize = 14.sp)
                                    }
                                } else if (hasReplies || !readOnly) {
                                    Text(
                                        if (hasReplies) "回复 ${c.replyCount}" else "回复",
                                        color = Red,
                                        fontSize = 13.sp,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable {
                                                toggleReplies(c.id, c.replyCount)
                                            }
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                    )
                                }
                            }
                            if (openId == c.id) {
                                Spacer(Modifier.height(if (isTv) 10.dp else 6.dp))
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (isTv) Color(0x40000000) else PanelHi)
                                        .padding(if (isTv) 12.dp else 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(if (isTv) 8.dp else 6.dp),
                                ) {
                                    when {
                                        repliesLoading -> Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            LoadingSpinner(size = 18.dp, stroke = 2.dp)
                                            Text(
                                                "正在加载回复…",
                                                color = TextDim,
                                                fontSize = if (isTv) 15.sp else 12.sp,
                                            )
                                        }
                                        repliesError != null -> Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Text(
                                                repliesError!!,
                                                color = Color(0xFFFF8A8C),
                                                fontSize = if (isTv) 15.sp else 13.sp,
                                                lineHeight = if (isTv) 22.sp else 18.sp,
                                                modifier = Modifier.weight(1f),
                                            )
                                            if (isTv) {
                                                PageActionButton(
                                                    "重试回复",
                                                    primary = true,
                                                    modifier = Modifier.focusRequester(replyRetryFocus),
                                                ) {
                                                    runCatching { replyButtonFocus.requestFocus() }
                                                    loadReplies(c.id)
                                                }
                                            } else {
                                                Text(
                                                    "重试",
                                                    color = Red,
                                                    fontSize = 13.sp,
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(10.dp))
                                                        .clickable { loadReplies(c.id) }
                                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                                )
                                            }
                                        }
                                        replies.isEmpty() -> Text(
                                            "还没有回复",
                                            color = TextDim,
                                            fontSize = if (isTv) 15.sp else 12.sp,
                                        )
                                        else -> replies.forEach { r ->
                                            Text(
                                                "${r.user.ifBlank { "匿名" }}：${r.text}",
                                                color = TextMain,
                                                fontSize = if (isTv) 15.sp else 13.sp,
                                                lineHeight = if (isTv) 22.sp else 19.sp,
                                            )
                                        }
                                    }
                                    if (isTv && hasReplies) {
                                        PageActionButton("收起回复", selected = false) {
                                            focusReplyId = c.id
                                            toggleReplies(c.id, c.replyCount)
                                        }
                                    }
                                    if (!readOnly) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            BasicTextField(
                                                value = replyText,
                                                onValueChange = { replyText = it.take(100) },
                                                textStyle = TextStyle(color = TextMain, fontSize = 14.sp),
                                                cursorBrush = SolidColor(Red),
                                                singleLine = true,
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .height(40.dp)
                                                    .clip(RoundedCornerShape(20.dp))
                                                    .background(Color(0x22FFFFFF))
                                                    .padding(horizontal = 12.dp),
                                                decorationBox = { inner ->
                                                    Box(
                                                        Modifier.fillMaxSize(),
                                                        contentAlignment = Alignment.CenterStart,
                                                    ) {
                                                        if (replyText.isEmpty()) {
                                                            Text("回复…", color = TextDim, fontSize = 14.sp)
                                                        }
                                                        inner()
                                                    }
                                                },
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            PageActionButton(
                                                if (replySending) "发送中…" else "发送",
                                                primary = replyText.isNotBlank() && !replySending,
                                                selected = false,
                                            ) {
                                                if (replyText.isBlank() || replySending) {
                                                    return@PageActionButton
                                                }
                                                val body = replyText.trim()
                                                val targetVid = vid
                                                val targetSeriesId = seriesId
                                                val targetCommentId = c.id
                                                val targetGeneration = replyGeneration
                                                replySending = true
                                                replySendError = null
                                                scope.launch {
                                                    fun current(): Boolean =
                                                        currentVid == targetVid &&
                                                            currentSeriesId == targetSeriesId &&
                                                            openId == targetCommentId &&
                                                            replyGeneration == targetGeneration
                                                    val sent = ioResult {
                                                        Api.sendCommentReply(
                                                            targetVid,
                                                            targetSeriesId,
                                                            targetCommentId,
                                                            body,
                                                        )
                                                    }.getOrDefault(false)
                                                    if (!current()) return@launch
                                                    if (sent) {
                                                        val refreshed = ioResult {
                                                            Api.commentRepliesStrict(targetCommentId)
                                                        }.getOrNull()
                                                        if (!current()) return@launch
                                                        replySending = false
                                                        replyText = ""
                                                        if (refreshed != null) {
                                                            replies = refreshed
                                                            repliesError = null
                                                        } else {
                                                            repliesError = "回复已发送，但刷新列表失败，请重试"
                                                        }
                                                    } else {
                                                        replySending = false
                                                        replySendError = "回复没发出去，检查网络后重试"
                                                    }
                                                }
                                            }
                                        }
                                        replySendError?.let {
                                            Text(
                                                it,
                                                color = Color(0xFFFF8A8C),
                                                fontSize = 13.sp,
                                                lineHeight = 18.sp,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 发送框（TV 只读）
            if (!readOnly) {
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicTextField(
                        value = text,
                        onValueChange = { text = it.take(100) },
                        textStyle = TextStyle(color = TextMain, fontSize = 14.sp),
                        cursorBrush = SolidColor(Red),
                        singleLine = true,
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp)
                            .clip(RoundedCornerShape(21.dp))
                            .background(PanelHi)
                            .padding(horizontal = 14.dp),
                        decorationBox = { inner ->
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                                if (text.isEmpty()) {
                                    Text("发一条评论…", color = TextDim, fontSize = 14.sp)
                                }
                                inner()
                            }
                        },
                    )
                    Spacer(Modifier.width(8.dp))
                    PageActionButton(
                        if (sending) "发送中…" else "发送",
                        primary = text.isNotBlank() && !sending,
                        selected = false,
                    ) {
                        if (text.isBlank() || sending) return@PageActionButton
                        val body = text.trim()
                        val targetVid = vid
                        val targetSeriesId = seriesId
                        val targetGeneration = commentGeneration
                        sending = true
                        sendError = null
                        scope.launch {
                            fun current(): Boolean =
                                commentGeneration == targetGeneration &&
                                    currentVid == targetVid &&
                                    currentSeriesId == targetSeriesId
                            val sent = ioResult {
                                Api.sendEpisodeComment(targetVid, targetSeriesId, body)
                            }.getOrNull()
                            if (!current()) return@launch
                            sending = false
                            if (sent != null) {
                                text = ""
                                items = listOf(sent) + items
                                total += 1
                                sendError = null
                            } else {
                                sendError = if (Store.loggedIn) {
                                    "评论没发出去，检查网络后重试"
                                } else {
                                    "登录后才能发评论"
                                }
                            }
                        }
                    }
                }
                sendError?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = Color(0xFFFF8A8C), fontSize = 13.sp, lineHeight = 18.sp)
                }
            }
        }
    }
}
