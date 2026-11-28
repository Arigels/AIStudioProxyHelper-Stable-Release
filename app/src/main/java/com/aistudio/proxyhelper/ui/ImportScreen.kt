package com.aistudio.proxyhelper.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Login
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aistudio.proxyhelper.login.AiStudioLoginActivity
import com.aistudio.proxyhelper.login.AiStudioLoginSession
import com.aistudio.proxyhelper.termux.TermuxBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ImportScreen(
    uiState: MainUiState,
    onImportCookies: (rawCookies: String, probeMulti: Boolean, namePrefix: String?) -> Unit,
    onBuiltInLoginResult: (success: Boolean, message: String, importedCount: Int) -> Unit,
    onGoToAccounts: () -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cookieText by rememberSaveable { mutableStateOf("") }
    var firstGuideExpanded by rememberSaveable { mutableStateOf(true) }
    var multiGuideExpanded by rememberSaveable { mutableStateOf(false) }

    // 仅在收到本次手动导入成功时清空输入框，失败时保留以便重试
    LaunchedEffect(uiState.lastImportSeq) {
        if (uiState.lastImportSeq > 0L &&
            uiState.lastImportResult?.success == true &&
            !uiState.lastImportFromBuiltIn
        ) {
            cookieText = ""
        }
    }

    val loginLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val data = result.data
            val success = data?.getBooleanExtra(AiStudioLoginActivity.EXTRA_RESULT_SUCCESS, false) == true
            val message = data?.getStringExtra(AiStudioLoginActivity.EXTRA_RESULT_MESSAGE).orEmpty()
            val count = data?.getIntExtra(AiStudioLoginActivity.EXTRA_RESULT_COUNT, if (success) 1 else 0) ?: 0
            onBuiltInLoginResult(success, message, count)
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        val maxBytes = 2 * 1024 * 1024
                        val buffer = ByteArray(8192)
                        val output = java.io.ByteArrayOutputStream()
                        var total = 0
                        while (true) {
                            val readCount = stream.read(buffer)
                            if (readCount < 0) break
                            total += readCount
                            if (total > maxBytes) {
                                error("文件超过 2MB，请确认选择的是 Cookie JSON 文件")
                            }
                            output.write(buffer, 0, readCount)
                        }
                        String(output.toByteArray(), Charsets.UTF_8)
                    } ?: error("无法打开所选文件")
                }
            }
            result.onSuccess { text ->
                if (text.isBlank()) {
                    onShowMessage("选中的文件是空的")
                } else {
                    cookieText = text
                    onShowMessage("已从文件读取（${text.length} 字符），点击下方按钮即可导入")
                }
            }.onFailure { e ->
                onShowMessage("读取文件失败：${e.message ?: "未知错误"}")
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // ── 1. 内置登录 AI Studio 主入口 ──
        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "内置登录导入账号",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "使用 App 内置全屏浏览器登录 Google AI Studio 并导入本机反代，无需另外安装外部浏览器或扩展。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (!uiState.service.online) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "反代服务未运行。请启动服务后再导入。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }

                Button(
                    onClick = {
                        if (!uiState.service.online) {
                            onShowMessage("反代服务未运行。请启动服务后再导入。")
                            return@Button
                        }
                        AiStudioLoginSession.cleanupStaleProfiles(context)
                        loginLauncher.launch(Intent(context, AiStudioLoginActivity::class.java))
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Login,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "登录 AI Studio",
                        fontWeight = FontWeight.Bold
                    )
                }

                uiState.lastImportResult?.let { res ->
                    Surface(
                        color = if (res.success) {
                            Color(0xFFDCFCE7)
                        } else {
                            MaterialTheme.colorScheme.errorContainer
                        },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(verticalAlignment = Alignment.Top) {
                                Icon(
                                    imageVector = if (res.success) {
                                        Icons.Filled.CheckCircle
                                    } else {
                                        Icons.Filled.ErrorOutline
                                    },
                                    contentDescription = null,
                                    tint = if (res.success) Color(0xFF15803D) else MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = res.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (res.success) Color(0xFF14532D) else MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            if (res.success && uiState.showViewAccountsAction) {
                                FilledTonalButton(
                                    onClick = onGoToAccounts,
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Text("查看账号")
                                }
                            }
                        }
                    }
                }
            }
        }

        // ── 2. 第一次登录逐步指引 ──
        ImportGuideCard(
            title = "第一次登录",
            expanded = firstGuideExpanded,
            onToggle = { firstGuideExpanded = !firstGuideExpanded },
            steps = listOf(
                "确认「反代」页显示服务正在运行，再回到「导入」页点击「登录 AI Studio」。",
                "如果页面显示「Start」「Get started」或「开始使用」，请点击页面上的按钮。用自己的 Google 账号登录，按网页提示完成验证码、安全确认和使用条款。",
                "如果仍在欢迎页，请打开网页左上角菜单并选择「Playground」，也可以点击「打开 Playground」。出现可以输入提示词的页面后，点击「导入到本机反代」。",
                "看到「账号已导入本机反代」后，在「账号」页核对刚导入的账号。内置登录已包含 Cookie 获取功能。"
            )
        )

        // ── 3. 导入多个账号指引 ──
        ImportGuideCard(
            title = "导入多个账号",
            expanded = multiGuideExpanded,
            onToggle = { multiGuideExpanded = !multiGuideExpanded },
            steps = listOf(
                "完成一个账号的导入后，回到「导入」页，再次点击「登录 AI Studio」。App 会开启新的登录会话。",
                "在 Google 账号选择页选择下一个账号。如果显示上一账号，请返回「导入」页重新打开登录，在 Google 页面选择「使用其他账号」。进入 Playground 并确认当前账号，再点击「导入到本机反代」。",
                "回到「账号」页确认两个账号均已显示。需要切换反代使用的账号时，点击「切换下一账号」。"
            )
        )

        // ── 4. 手动导入备用入口（已有 Cookie JSON） ──
        ElevatedCard(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "手动导入",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "已有 Cookie JSON 时，请在「导入」页点击「粘贴 Cookie」或「从文件导入」。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = {
                            val clip = TermuxBridge.readFromClipboard(context)
                            if (clip.isBlank()) {
                                onShowMessage("剪贴板是空的，请先复制 Cookie JSON")
                            } else {
                                cookieText = clip
                                onShowMessage("已从系统剪贴板读取（${clip.length} 字符）")
                            }
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(
                            Icons.Filled.ContentPaste,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("粘贴 Cookie", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = {
                            filePickerLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Icon(
                            Icons.Filled.FolderOpen,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("从文件导入", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                OutlinedTextField(
                    value = cookieText,
                    onValueChange = { cookieText = it },
                    label = { Text("Cookie JSON 内容") },
                    placeholder = { Text("在这里粘贴...") },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    onClick = {
                        if (!uiState.service.online) {
                            onShowMessage("反代服务未运行。请启动服务后再导入。")
                            return@Button
                        }
                        onImportCookies(cookieText, true, null)
                    },
                    enabled = !uiState.importingCookie && cookieText.isNotBlank(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    if (uiState.importingCookie) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("正在导入账号。")
                    } else {
                        Icon(
                            Icons.Filled.VpnKey,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("导入并自动识别所有账号", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))
    }
}

@Composable
private fun ImportGuideCard(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    steps: List<String>
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
        ),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggle() },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = null
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    steps.forEachIndexed { index, stepText ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.Top
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(20.dp)
                                    .background(
                                        color = MaterialTheme.colorScheme.primary,
                                        shape = CircleShape
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "${index + 1}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stepText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
            }
        }
    }
}
