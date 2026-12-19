package com.hongguotv.pad

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items as listItems
import androidx.compose.foundation.lazy.itemsIndexed as listItemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

@OptIn(ExperimentalCoroutinesApi::class)
@Composable
fun LoginScreen(onDone: () -> Unit) {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    var mobile by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf<String?>(null) }
    var msgIsError by remember { mutableStateOf(false) }
    var canRetry by remember { mutableStateOf(false) }
    var lastAction by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var wait by remember { mutableStateOf(0) }
    var mfa by remember { mutableStateOf<LoginApi.NeedMfa?>(null) }
    val scope = rememberCoroutineScope()
    val pairFocus = remember { FocusRequester() }
    val mobileFocus = remember { FocusRequester() }
    val codeFocus = remember { FocusRequester() }
    val sendFocus = remember { FocusRequester() }
    val loginFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }

    suspend fun focusAfterLayout(requester: FocusRequester) {
        androidx.compose.runtime.withFrameNanos { }
        androidx.compose.runtime.withFrameNanos { }
        runCatching { requester.requestFocus() }
    }

    fun focusSoon(requester: FocusRequester) {
        scope.launch { focusAfterLayout(requester) }
    }

    // TV 进页先落到「回我的用配对码」，不把焦点丢在空处，也不自动弹输入法。
    LaunchedEffect(isTv) {
        if (isTv) focusAfterLayout(pairFocus)
    }
    LaunchedEffect(msgIsError, canRetry) {
        if (isTv && msgIsError && canRetry) focusAfterLayout(retryFocus)
    }

    // 重发倒计时（服务端 retry_time，一般 60 秒）
    LaunchedEffect(wait) {
        if (wait > 0) {
            delay(1000)
            wait -= 1
        }
    }

    fun sendCode() {
        if (busy || wait > 0) return
        lastAction = "send"
        if (!LoginApi.isMobileOk(mobile)) {
            msg = "请输入 11 位手机号"
            msgIsError = true
            canRetry = false
            focusSoon(mobileFocus)
            return
        }
        busy = true
        msg = "正在发送验证码…"
        msgIsError = false
        canRetry = false
        val targetMobile = mobile
        scope.launch {
            val r = runCatching {
                runInterruptible(Dispatchers.IO) { LoginApi.sendCode(targetMobile) }
            }
            busy = false
            r.fold(
                {
                    wait = it.retryAfter
                    msg = it.message.ifBlank { "验证码已发送，请查看短信" }
                    msgIsError = false
                    canRetry = false
                },
                {
                    msg = it.message ?: "发送失败，请稍后重试"
                    msgIsError = true
                    canRetry = true
                },
            )
        }
    }

    fun submit() {
        if (busy) return
        lastAction = "login"
        if (!LoginApi.isMobileOk(mobile)) {
            msg = "请输入 11 位手机号"
            msgIsError = true
            canRetry = false
            focusSoon(mobileFocus)
            return
        }
        if (code.length < 4) {
            msg = "请输入短信里的验证码"
            msgIsError = true
            canRetry = false
            focusSoon(codeFocus)
            return
        }
        busy = true
        msg = "正在登录…"
        msgIsError = false
        canRetry = false
        val targetMobile = mobile
        val targetCode = code
        scope.launch {
            val r = runCatching {
                runInterruptible(Dispatchers.IO) { LoginApi.login(targetMobile, targetCode) }
            }
            busy = false
            r.fold(
                { acc ->
                    msg = "登录成功：${acc.name.ifBlank { "用户" }}"
                    msgIsError = false
                    canRetry = false
                    mfa = null
                    onDone()
                },
                { e ->
                    // 风控要求「手机发一条短信」时才走 MFA，不是错误，单独提示
                    if (e is LoginApi.NeedMfa) {
                        mfa = e
                        msg = e.hint
                        msgIsError = false
                        canRetry = false
                    } else {
                        msg = e.message ?: "登录失败，请重试"
                        msgIsError = true
                        canRetry = true
                    }
                },
            )
        }
    }

    fun retryLast() {
        val action = lastAction
        if (action.isBlank()) return
        msgIsError = false
        canRetry = false
        focusSoon(if (action == "send") sendFocus else loginFocus)
        when (action) {
            "send" -> sendCode()
            "login" -> submit()
        }
    }

    // MFA：每 3 秒问一次平台（最多 2 分钟），通过后 LoginApi 内部会重发登录换会话
    LaunchedEffect(mfa) {
        val cur = mfa ?: return@LaunchedEffect
        repeat(40) {
            delay(3000)
            val r = runCatching { runInterruptible(Dispatchers.IO) { LoginApi.pollMfa(cur) } }
            if (r.getOrNull() == true) {
                msg = "安全验证通过，已登录"
                msgIsError = false
                canRetry = false
                mfa = null
                onDone()
                return@LaunchedEffect
            }
            r.exceptionOrNull()?.let {
                msg = "等待安全验证时网络波动，正在自动重试"
                msgIsError = false
                canRetry = false
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        PageHeader(title = "登录")
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 电视上打字很痛苦：先把「用手机配对」这条路摆在最前面
            if (isTv) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(Star.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
                        .border(1.dp, Star.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                        .padding(16.dp),
                ) {
                    Column {
                        Text(
                            "电视上建议用手机配对登录",
                            color = Star,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "回到「我的」页，用手机扫那里的二维码或输入 6 位匹配码即可，不用在电视上打手机号和验证码。",
                            color = TextDim,
                            fontSize = 15.sp,
                            lineHeight = 24.sp,
                        )
                        Spacer(Modifier.height(12.dp))
                        PageActionButton(
                            "回「我的」用配对码",
                            primary = true,
                            modifier = Modifier.focusRequester(pairFocus),
                        ) { onDone() }
                    }
                }
            }

            // 手机号
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(Panel, RoundedCornerShape(12.dp))
                    .padding(16.dp),
            ) {
                Column {
                    Text("手机号", color = TextDim, fontSize = if (isTv) 15.sp else 12.sp)
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LoginField(
                            value = mobile,
                            placeholder = "11 位手机号",
                            maxLen = 11,
                            modifier = Modifier.weight(1f).focusRequester(mobileFocus),
                        ) { mobile = it.filter { ch -> ch.isDigit() } }
                        Spacer(Modifier.width(12.dp))
                        PageActionButton(
                            if (wait > 0) "${wait}s 后重发" else if (busy) "发送中…" else "获取验证码",
                            selected = wait == 0 && !busy,
                            modifier = Modifier.focusRequester(sendFocus),
                        ) { sendCode() }
                    }
                }
            }

            // 验证码 + 登录
            Box(
                Modifier
                    .fillMaxWidth()
                    .background(Panel, RoundedCornerShape(12.dp))
                    .padding(16.dp),
            ) {
                Column {
                    Text("验证码", color = TextDim, fontSize = if (isTv) 15.sp else 12.sp)
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        LoginField(
                            value = code,
                            placeholder = "短信里的 4–6 位数字",
                            maxLen = 6,
                            modifier = Modifier.weight(1f).focusRequester(codeFocus),
                        ) { code = it.filter { ch -> ch.isDigit() } }
                        Spacer(Modifier.width(12.dp))
                        PageActionButton(
                            if (busy) "登录中…" else "登录",
                            selected = code.length >= 4 && !busy,
                            modifier = Modifier.focusRequester(loginFocus),
                        ) {
                            submit()
                        }
                    }
                }
            }

            msg?.let { message ->
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        message,
                        color = when {
                            msgIsError -> Color(0xFFFF8A8C)
                            mfa != null -> Star
                            else -> TextDim
                        },
                        fontSize = if (isTv) 16.sp else 13.sp,
                        lineHeight = if (isTv) 24.sp else 19.sp,
                        modifier = Modifier.weight(1f),
                    )
                    if (msgIsError && canRetry) {
                        PageActionButton(
                            "重试",
                            primary = true,
                            modifier = Modifier.focusRequester(retryFocus),
                        ) { retryLast() }
                    }
                }
            }

            // 需要上行短信验证时，把号码和内容直接摊开给用户
            mfa?.let { m ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(Star.copy(alpha = 0.10f), RoundedCornerShape(12.dp))
                        .border(1.dp, Star.copy(alpha = 0.40f), RoundedCornerShape(12.dp))
                        .padding(16.dp),
                ) {
                    Column {
                        Text(
                            "需要一次安全验证",
                            color = Star,
                            fontSize = if (isTv) 18.sp else 14.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "平台判断这次登录有风险，需要你用手里的手机给下面号码发一条短信，发送后这里会自动继续。",
                            color = TextDim,
                            fontSize = if (isTv) 15.sp else 12.sp,
                            lineHeight = if (isTv) 24.sp else 18.sp,
                        )
                        if (m.channel.isNotBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Text("号码：${m.channel}", color = TextMain, fontSize = if (isTv) 16.sp else 13.sp)
                        }
                        if (m.content.isNotBlank()) {
                            Text("内容：${m.content}", color = TextMain, fontSize = if (isTv) 16.sp else 13.sp)
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "正在等待验证结果…",
                            color = TextDim,
                            fontSize = if (isTv) 15.sp else 12.sp,
                        )
                    }
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                PageActionButton("返回", selected = false) { onDone() }
                Spacer(Modifier.width(12.dp))
                Text(
                    "电视上打字不便，可回「我的」用 6 位配对码同步。",
                    color = TextDim,
                    fontSize = if (isTv) 15.sp else 12.sp,
                    lineHeight = if (isTv) 22.sp else 18.sp,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** 登录页输入框（数字键盘、无下划线，与账号页匹配码输入同一套外观）。 */
@Composable
internal fun LoginField(
    value: String,
    placeholder: String,
    maxLen: Int,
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
    BasicTextField(
        value = value,
        onValueChange = { onChange(it.take(maxLen)) },
        textStyle = TextStyle(color = TextMain, fontSize = if (isTv) 22.sp else 20.sp, letterSpacing = 3.sp),
        cursorBrush = SolidColor(Red),
        singleLine = true,
        readOnly = isTv && !typing,
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
            imeAction = androidx.compose.ui.text.input.ImeAction.Done,
        ),
        keyboardActions = androidx.compose.foundation.text.KeyboardActions(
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
                    Text(placeholder, color = Color(0x66FFFFFF), fontSize = if (isTv) 16.sp else 14.sp)
                }
                inner()
            }
        },
    )
}

/**
 * 本轮全站基础页共用的主操作按钮。
 * TV 统一 48dp 高 / 16sp 字，Pad 保持 40dp 高 / 14sp 字；触屏与遥控器都能用。
 */
@Composable
internal fun PageActionButton(
    text: String,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    primary: Boolean = false,
    onClick: () -> Unit,
) {
    val isTv = Store.appContext.packageName.endsWith("nativeapp")
    val shape = RoundedCornerShape(if (isTv) 10.dp else 8.dp)
    val background = when {
        primary -> Red
        selected -> Red.copy(alpha = 0.16f)
        else -> Panel
    }
    val borderColor = when {
        primary -> Red
        selected -> Red.copy(alpha = 0.45f)
        else -> Color(0x1AFFFFFF)
    }
    val textColor = when {
        primary -> Color.White
        selected -> Color(0xFFFF6B6D)
        else -> TextMain
    }
    Box(
        modifier
            .height(if (isTv) 48.dp else 40.dp)
            .clip(shape)
            .background(background)
            .border(1.dp, borderColor, shape)
            .clickable { onClick() }
            .padding(horizontal = if (isTv) 20.dp else 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = textColor,
            fontSize = if (isTv) 16.sp else 14.sp,
            fontWeight = if (primary || selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            textAlign = TextAlign.Center,
        )
    }
}
