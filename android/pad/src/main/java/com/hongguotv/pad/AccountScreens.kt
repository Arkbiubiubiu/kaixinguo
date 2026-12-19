package com.hongguotv.pad

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import java.util.concurrent.atomic.AtomicLong

/**
 * 「账号与同步」页（TV/Pad 共用，接新公网配对服务 BASE）。
 *
 * 严格按「是否登录」二选一，绝不同时显示两块（文案与 PC 逐字一致）：
 *  - 已登录：进页按 uid 取 canonical 匹配码（pairByUid，没则 pairEnsure 建）；大号显示；
 *            「换个码」=pairRotate(uid)；手动改 6 位码 +「保存并共享」=pairRotate(uid,新码)。
 *  - 未登录：输入 6 位码「同步」=pairFetch(code)（落 cookies/uid/name → 已登录）；手机号登录见账户行。
 * 账户行（头像/昵称/副标题 + 手机号登录/退出）与收藏/点赞入口始终保留。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Composable
fun AccountScreen(
    onOpen: (String) -> Unit,
    onLogin: () -> Unit,
    /** 跳到「历史」页并落到指定 tab（0 历史 / 1 收藏 / 2 点赞） */
    onGoHistory: (Int) -> Unit = {},
) {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    var syncMsg by remember { mutableStateOf<String?>(null) }
    var syncError by remember { mutableStateOf(false) }
    var lastFailedOp by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pairLoading by remember { mutableStateOf(false) }
    var pairRetryTick by remember { mutableStateOf(0) }
    // 未登录：要输入的匹配码
    var inputCode by remember { mutableStateOf("") }
    // 已登录：本机 canonical 匹配码
    var shareCode by remember { mutableStateOf(Store.pairCode) }
    var confirmExit by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val accountActionFocus = remember { FocusRequester() }
    val rotateFocus = remember { FocusRequester() }
    val saveFocus = remember { FocusRequester() }
    val syncFocus = remember { FocusRequester() }
    val shareCodeFocus = remember { FocusRequester() }
    val inputCodeFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    var previousLoggedIn by remember { mutableStateOf(Store.loggedIn) }

    suspend fun focusAfterLayout(requester: FocusRequester) {
        androidx.compose.runtime.withFrameNanos { }
        androidx.compose.runtime.withFrameNanos { }
        runCatching { requester.requestFocus() }
    }

    fun focusSoon(requester: FocusRequester) {
        scope.launch { focusAfterLayout(requester) }
    }

    fun refreshMsg(msg: String?, error: Boolean = false, retryOp: String? = null) {
        syncMsg = msg
        syncError = error
        lastFailedOp = retryOp
    }

    suspend fun <T> ioResult(block: () -> T): Result<T> =
        try {
            Result.success(runInterruptible(Dispatchers.IO) { block() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }

    // 网络调用离开主线程（clickable 回调在主线程，直接发请求会 NetworkOnMainThread）
    fun <T> runAsync(
        operation: String,
        busyText: String,
        accountUid: String? = null,
        block: () -> T,
        onSuccess: (T) -> Unit,
        successMessage: (T) -> String,
    ) {
        if (busy) return
        busy = true
        refreshMsg(busyText)
        scope.launch {
            val r = ioResult(block)
            busy = false
            if (accountUid != null &&
                (!Store.loggedIn || Store.accountUid != accountUid)
            ) {
                return@launch
            }
            r.fold(
                { value ->
                    onSuccess(value)
                    refreshMsg(successMessage(value).ifBlank { "操作成功" })
                },
                { error ->
                    refreshMsg(
                        error.message ?: "操作失败，请重试",
                        error = true,
                        retryOp = operation,
                    )
                },
            )
        }
    }

    fun rotateShareCode() {
        if (pairLoading) return
        val uid = Store.accountUid
        if (uid.isBlank()) {
            refreshMsg("账号信息缺少用户ID，请重新登录", error = true)
            focusSoon(accountActionFocus)
            return
        }
        runAsync(
            operation = "rotate",
            busyText = "正在更换匹配码…",
            accountUid = uid,
            block = { Api.pairRotate(uid) },
            onSuccess = { code ->
                shareCode = code
                Store.pairCode = code
            },
            successMessage = { code -> "已保存并共享，其它设备输入 $code 即可同步" },
        )
    }

    fun saveShareCode() {
        if (pairLoading) return
        if (shareCode.length != 6) {
            refreshMsg("匹配码是 6 位字母或数字", error = true)
            focusSoon(shareCodeFocus)
            return
        }
        val uid = Store.accountUid
        if (uid.isBlank()) {
            refreshMsg("账号信息缺少用户ID，请重新登录", error = true)
            focusSoon(accountActionFocus)
            return
        }
        val want = shareCode
        runAsync(
            operation = "save",
            busyText = "正在保存匹配码…",
            accountUid = uid,
            block = { Api.pairRotate(uid, want) },
            onSuccess = { code ->
                shareCode = code
                Store.pairCode = code
            },
            successMessage = { code -> "已保存并共享，其它设备输入 $code 即可同步" },
        )
    }

    fun syncWithCode() {
        if (inputCode.length != 6) {
            refreshMsg("匹配码是 6 位字母或数字", error = true)
            focusSoon(inputCodeFocus)
            return
        }
        val code = inputCode
        runAsync(
            operation = "sync",
            busyText = "正在同步账号…",
            block = { Api.pairFetch(code) },
            onSuccess = { inputCode = "" },
            successMessage = { result -> "同步成功：${result.name}" },
        )
    }

    fun retryFailed(operation: String) {
        when (operation) {
            "pairInit" -> pairRetryTick += 1
            "rotate" -> rotateShareCode()
            "save" -> saveShareCode()
            "sync" -> syncWithCode()
        }
    }

    fun retryLastFailure() {
        val operation = lastFailedOp ?: return
        val target = when (operation) {
            "pairInit", "rotate" -> rotateFocus
            "save" -> saveFocus
            "sync" -> syncFocus
            else -> accountActionFocus
        }
        // 先把焦点送回稳定按钮，再让「重试」节点消失，避免焦点落到空处。
        focusSoon(target)
        syncError = false
        lastFailedOp = null
        retryFailed(operation)
    }

    // 已登录进入本页：取 uid → pairByUid 拿 canonical code；没有就 pairEnsure 新建。不再本地随机。
    // key 用 Store.loggedIn：本页内用匹配码登录成功(false→true)也会触发一次。
    val pairGeneration = remember { AtomicLong(0L) }
    LaunchedEffect(Store.loggedIn, pairRetryTick) {
        val generation = pairGeneration.incrementAndGet()
        if (!Store.loggedIn) {
            pairLoading = false
            return@LaunchedEffect
        }
        // 副设备（通过匹配码同步来的，accountSource=pair）不再生成/显示匹配码——它已登录、没法再匹配
        if (Store.accountSource == "pair") {
            pairLoading = false
            return@LaunchedEffect
        }
        val uid = Store.accountUid
        if (uid.isBlank()) {
            pairLoading = false
            refreshMsg("账号信息缺少用户ID，请重新登录", error = true)
            return@LaunchedEffect
        }
        pairLoading = true
        refreshMsg(null)
        val name = Store.accountName
        val cookies = Store.accountCookies
        fun current(): Boolean =
            pairGeneration.get() == generation &&
                Store.loggedIn &&
                Store.accountUid == uid &&
                Store.accountSource != "pair"
        try {
            val existing = ioResult { Api.pairByUid(uid) }.getOrNull()
            if (!current()) return@LaunchedEffect
            if (!existing.isNullOrBlank()) {
                shareCode = existing
                Store.pairCode = existing
                return@LaunchedEffect
            }
            val r = ioResult { Api.pairEnsure(uid, name, cookies) }
            if (!current()) return@LaunchedEffect
            r.onSuccess { code ->
                if (current()) {
                    shareCode = code
                    Store.pairCode = code
                    refreshMsg(null)
                }
            }.onFailure {
                if (current()) {
                    refreshMsg(
                        "获取匹配码失败：${it.message ?: "请重试"}",
                        error = true,
                        retryOp = "pairInit",
                    )
                }
            }
        } finally {
            if (pairGeneration.get() == generation) {
                pairLoading = false
            }
        }
    }
    LaunchedEffect(Store.loggedIn) {
        if (isTv && Store.loggedIn != previousLoggedIn) {
            focusAfterLayout(accountActionFocus)
        }
        previousLoggedIn = Store.loggedIn
    }
    LaunchedEffect(syncError, lastFailedOp, busy, pairLoading) {
        if (isTv && syncError && lastFailedOp != null && !busy && !pairLoading) {
            focusAfterLayout(retryFocus)
        }
    }
    LaunchedEffect(confirmExit) {
        if (confirmExit) { delay(3_000); confirmExit = false }
    }

    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize(),
            state = UiMemo.settingsList,
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 账户行：头像 + 昵称 + 副标题 + 手机号登录/退出
            item {
                Row(
                    Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(12.dp)).padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(if (isTv) 48.dp else 44.dp).clip(RoundedCornerShape(50)).background(PanelHi),
                        contentAlignment = Alignment.Center,
                    ) { Text("👤", fontSize = if (isTv) 22.sp else 20.sp) }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (Store.loggedIn) Store.accountName.ifBlank { "用户" } else "未登录",
                            color = TextMain,
                            fontSize = if (isTv) 18.sp else 16.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            if (Store.loggedIn) "收藏 / 历史 / 追更 都跟着账号走"
                            else "登录后收藏 / 历史 / 追更 跟着账号走",
                            color = TextDim,
                            fontSize = if (isTv) 15.sp else 12.sp,
                            lineHeight = if (isTv) 22.sp else 18.sp,
                        )
                    }
                    if (!Store.loggedIn) {
                        PageActionButton(
                            "手机号登录",
                            primary = true,
                            modifier = Modifier.focusRequester(accountActionFocus),
                        ) { onLogin() }
                    } else {
                        PageActionButton(
                            if (confirmExit) "确认退出？" else "退出",
                            primary = confirmExit,
                            modifier = Modifier.focusRequester(accountActionFocus),
                        ) {
                            if (confirmExit) {
                                pairGeneration.incrementAndGet()
                                pairLoading = false
                                Store.clearAccount()
                                refreshMsg("已退出登录")
                                confirmExit = false
                            } else {
                                confirmExit = true
                                refreshMsg("再点一次确认退出（本机收藏列表会清空）")
                            }
                        }
                    }
                }
            }

            // 收藏 / 点赞入口（功能入口，保留）
            item {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PageActionButton("收藏", selected = false) { onGoHistory(1) }
                    PageActionButton("点赞", selected = false) { onGoHistory(2) }
                }
            }

            // —— 只按登录态二选一；副设备(pair)两块都不显示，只留上面的账号行+退出 ——
            if (Store.loggedIn && Store.accountSource != "pair") {
                item {
                    SyncCard(
                        title = "在其它设备上同步",
                        desc = "在需要同步的设备上输入这 6 位码，就能用这个账号看收藏 / 历史 / 追更。",
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            AccountCodeField(
                                value = shareCode,
                                placeholder = "6 位匹配码",
                                largeRed = true,
                                modifier = Modifier
                                    .width(if (isTv) 210.dp else 190.dp)
                                    .focusRequester(shareCodeFocus),
                            ) { shareCode = it }
                            Spacer(Modifier.weight(1f))
                            PageActionButton(
                                "换个码",
                                selected = false,
                                modifier = Modifier.focusRequester(rotateFocus),
                            ) { rotateShareCode() }
                            Spacer(Modifier.width(10.dp))
                            PageActionButton(
                                "保存并共享",
                                selected = shareCode.length == 6,
                                modifier = Modifier.focusRequester(saveFocus),
                            ) { saveShareCode() }
                        }
                    }
                }
            } else if (!Store.loggedIn) {
                item {
                    SyncCard(
                        title = "用其它设备的账号同步",
                        desc = "在已登录的设备上生成 6 位匹配码，填到这里。",
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            AccountCodeField(
                                value = inputCode,
                                placeholder = "输入 6 位匹配码",
                                largeRed = false,
                                modifier = Modifier.weight(1f).focusRequester(inputCodeFocus),
                            ) { inputCode = it }
                            Spacer(Modifier.width(10.dp))
                            PageActionButton(
                                "同步",
                                selected = inputCode.length == 6,
                                modifier = Modifier.focusRequester(syncFocus),
                            ) { syncWithCode() }
                        }
                    }
                }
            }

            item {
                val statusText = if (pairLoading) "正在获取匹配码…" else syncMsg
                if (statusText != null) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (busy || pairLoading) {
                            LoadingSpinner(size = 18.dp, stroke = 2.dp)
                        }
                        Text(
                            statusText,
                            color = if (syncError && !pairLoading) Color(0xFFFF8A8C) else TextDim,
                            fontSize = if (isTv) 15.sp else 13.sp,
                            lineHeight = if (isTv) 22.sp else 18.sp,
                            modifier = Modifier.weight(1f),
                        )
                        if (!pairLoading && !busy && lastFailedOp != null) {
                            PageActionButton(
                                "重试",
                                primary = true,
                                modifier = Modifier.focusRequester(retryFocus),
                            ) { retryLastFailure() }
                        }
                    }
                }
            }
        }
    }
}

/** 账号同步卡片：标题 + 说明 + 内容。 */
@Composable
private fun SyncCard(title: String, desc: String, content: @Composable () -> Unit) {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    Box(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(12.dp)).padding(16.dp)) {
        Column {
            Text(
                title,
                color = TextMain,
                fontSize = if (isTv) 18.sp else 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                desc,
                color = TextDim,
                fontSize = if (isTv) 15.sp else 12.sp,
                lineHeight = if (isTv) 22.sp else 18.sp,
            )
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

/** 账号匹配码输入框：TV 聚焦时不自动弹输入法，按确定后再输入。 */
@Composable
private fun AccountCodeField(
    value: String,
    placeholder: String,
    largeRed: Boolean,
    modifier: Modifier = Modifier,
    onChange: (String) -> Unit,
) {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var focused by remember { mutableStateOf(false) }
    var typing by remember { mutableStateOf(false) }
    LaunchedEffect(isTv, typing) {
        if (isTv) {
            if (typing) keyboardController?.show() else keyboardController?.hide()
        }
    }
    val textStyle = if (largeRed) {
        TextStyle(
            color = Red,
            fontSize = if (isTv) 28.sp else 26.sp,
            letterSpacing = 4.sp,
            fontWeight = FontWeight.Bold,
        )
    } else {
        TextStyle(
            color = TextMain,
            fontSize = if (isTv) 22.sp else 20.sp,
            letterSpacing = 3.sp,
        )
    }
    BasicTextField(
        value = value,
        onValueChange = { onChange(it.filter { ch -> ch.isLetterOrDigit() }.take(6)) },
        textStyle = textStyle,
        cursorBrush = SolidColor(Red),
        singleLine = true,
        readOnly = isTv && !typing,
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(
            onDone = {
                typing = false
                focusManager.moveFocus(FocusDirection.Down)
            },
        ),
        modifier = modifier
            .height(if (isTv) 52.dp else 46.dp)
            .onFocusChanged {
                focused = it.isFocused
                if (!it.isFocused) typing = false
            }
            .clip(RoundedCornerShape(10.dp))
            .background(PanelHi)
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) Color.White else Color(0x1AFFFFFF),
                shape = RoundedCornerShape(10.dp),
            )
            .onPreviewKeyEvent { ev ->
                if (!isTv || ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.key) {
                    Key.DirectionCenter, Key.Enter -> {
                        if (!typing) {
                            typing = true
                            true
                        } else false
                    }
                    Key.Back -> {
                        if (typing) {
                            typing = false
                            keyboardController?.hide()
                            true
                        } else false
                    }
                    Key.DirectionLeft -> if (!typing) focusManager.moveFocus(FocusDirection.Left) else false
                    Key.DirectionRight -> if (!typing) focusManager.moveFocus(FocusDirection.Right) else false
                    Key.DirectionUp -> if (!typing) focusManager.moveFocus(FocusDirection.Up) else false
                    Key.DirectionDown -> if (!typing) focusManager.moveFocus(FocusDirection.Down) else false
                    else -> false
                }
            }
            .padding(horizontal = 14.dp),
        decorationBox = { inner ->
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    Text(
                        placeholder,
                        color = Color(0x66FFFFFF),
                        fontSize = if (isTv) 16.sp else 14.sp,
                    )
                }
                inner()
            }
        },
    )
}
